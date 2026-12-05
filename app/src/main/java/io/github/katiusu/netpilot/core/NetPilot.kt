package io.github.katiusu.netpilot.core

import io.github.katiusu.netpilot.core.datacard.InactiveSimLte
import io.github.katiusu.netpilot.prefs.ConfigState
import android.content.Context
import io.github.katiusu.netpilot.core.datacard.DataCardEngine
import io.github.katiusu.netpilot.core.datacard.DataCardStore
import io.github.katiusu.netpilot.core.datacard.SimReader
import io.github.katiusu.netpilot.core.datacard.SimSlotInfo
import io.github.katiusu.netpilot.core.keepalive.KeepAliveScheduler
import io.github.katiusu.netpilot.core.mode.NetworkMode
import io.github.katiusu.netpilot.core.mode.NetworkModeBitmaskMapper
import io.github.katiusu.netpilot.core.monitor.AutoDowngradeEngine
import io.github.katiusu.netpilot.core.monitor.CarrierInfo
import io.github.katiusu.netpilot.core.monitor.DowngradeState
import io.github.katiusu.netpilot.core.monitor.DowngradeThresholds
import io.github.katiusu.netpilot.core.monitor.LogEntry
import io.github.katiusu.netpilot.core.monitor.LogStore
import io.github.katiusu.netpilot.core.monitor.MonitorEngine
import io.github.katiusu.netpilot.core.monitor.MonitorSettings
import io.github.katiusu.netpilot.core.monitor.SignalSnapshot
import io.github.katiusu.netpilot.core.priv.ControlManager
import io.github.katiusu.netpilot.core.priv.WriteDiag
import io.github.katiusu.netpilot.core.radio.BasebandDetector
import io.github.katiusu.netpilot.core.state.Effective
import io.github.katiusu.netpilot.prefs.PrefsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * NetPilot 的统一门面。
 *
 * 存在的理由有三个：
 *  1. 界面和外部自动化（广播 / Locale 插件 / QS 磁贴）都只跟它打交道，
 *     内核换实现不影响调用方；
 *  2. 「Root 优先 Shizuku 兜底」的选择、日志、错误兜底都在这一层收口，
 *     不需要每个调用点都写一遍 try/catch；
 *  3. Tasker 那类外部调用者拿不到 suspend 上下文，也需要一个同步可用的
 *     `statusText()` 快照。
 *
 * 约定：所有可能失败的操作返回 Boolean 或带单位的字符串，绝不抛异常给调用方。
 */
object NetPilot {

    private const val TAG = "NetPilot"

    /**
     * 进程级后台作用域，只跑启动期的只读探测。
     *
     * 为什么不用 GlobalScope：那在审查里等于放弃泄漏责任。这个 scope 不随界面销毁 ——
     * 它跑的是进程级初始化，进程活多久它就该活多久；SupervisorJob 保证一次失败
     * 不会吊销后续投进来的任务。
     */
    private val bootScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 1.5.4：最近一次 [setMode] 是否被**回读**确认真的生效了。
     *
     * 为什么需要它：写入链路的口径是「三条策略里有一条成功调用就算成功」
     * （见 `TelephonyReflection.setNetworkMode` 的 KDoc —— modem 返回 false 也照样算成功）。
     * 在权限更严格的机型（用户实测 OriginOS）上就会出现「应用说已切换为仅 4G，系统里其实还是
     * 5G 自动」。这个字段只用来**把界面提示与日志说诚实**，不参与任何判定：写入链路的返回值、
     * 降级/恢复的语义完全不变（用户 2026-10 明确要求先别动判定）。
     *
     * 回读失败（-1）时按「确认不了就不吓人」处理，仍然算 true。
     */
    @Volatile
    var lastModeWriteEffective: Boolean = true
        private set

    // ---------------- 安装 ----------------

    /**
     * 进程启动时调用一次：初始化内核并接线事件。
     * 幂等，重复调用安全。
     */
    fun install(context: Context) {
        val app = context.applicationContext
        PrefsStore.init(app)
        ConfigState.init(app)
        ControlManager.init(app)
        MonitorEngine.init(app)
        // 为什么：LogStore 的落盘与冷启动回填都挂在 appContext 上 —— persist() 第一句就是
        // `appContext ?: return`，load() 同理。此前这里只接线了 MonitorEngine，
        // 唯独漏掉 LogStore.init ⇒ 应用内日志从来没有落过盘，每次冷启动日志页都是空的。
        LogStore.init(app)
        // 详细诊断开关同样要在启动时读进内存，否则第一次打点会被当成「关」。
        WriteDiag.attach(app)
        NetPilotEvents.onSample = { ctx, snap ->
            val cardMessage = DataCardEngine.onSample(ctx, snap)
            // 1.6.0：次卡 4G 守护挂在每轮采样之后（内部按卡节流，不会变成写风暴）。
            // 放在 onSample 而不是独立的定时器：它需要的输入（哪张卡是上网卡、各卡当前制式）
            // 每轮采样本来就要读，再加一个定时器只会多一份唤醒。
            runCatching { InactiveSimLte.guard(ctx) }
                .onFailure {
                    LogStore.warn("次卡 4G", "守护异常：${it.message ?: it.javaClass.simpleName}")
                }
            cardMessage
        }
        // 反向门控：网络质量降级的执行者在 monitor 侧，但「当前默认数据卡开没开这条
        // 策略」在 datacard 侧。这里把判定注入 hub，engine 只问结果，不 import datacard，
        // 两个包因此不会成环。关掉策略后已有降级仍会走正常恢复路径，不会被永久锁在 4G。
        // 判定本身收敛在 Effective：没配置过的卡按默认策略（允许），不再因为
        // policies 里没有这条记录就判 null 跳过 —— 那正是「界面有默认、执行侧判不存在」的分叉。
        NetPilotEvents.qualityDowngradeAllowed = { subId ->
            Effective.allowsQualityDowngrade(app, subId)
        }
        NetPilotEvents.onMonitorStateChanged = { running ->
            LogStore.debug(TAG, "监控状态变化：running=$running")
        }
        // 保活心跳：总开关关着就不注册；这里发现关着时顺手把残留闹钟撤掉，
        // 免得「关掉总开关后重启应用」又把它悄悄带回来（用户会以为开关失灵）。
        runCatching {
            if (ServicesGate.enabled(app)) {
                KeepAliveScheduler.schedule(app)
            } else {
                KeepAliveScheduler.cancel(app)
            }
        }.onFailure {
            LogStore.warn(TAG, "保活闹钟初始化失败：${it.message ?: it.javaClass.simpleName}")
        }
        LogStore.info(TAG, "核心已就绪，首选特权通道：${ControlManager.cachedLabel()}")
        // 基带只读探测：纯属性读 + stat + getService，最坏 3 秒，不能挡启动，所以投到后台。
        // 结论由探测侧写进配置缓存，这里只负责把探测原文写进日志页。
        bootScope.launch {
            runCatching { BasebandDetector.detect(app) }
                .onSuccess { profile -> LogStore.info(TAG, profile.logText()) }
                .onFailure { e ->
                    LogStore.warn(TAG, "基带探测异常：" + (e.message ?: e.javaClass.simpleName))
                }
        }
    }

    // ---------------- 制式 ----------------

    suspend fun currentModeValue(subId: Int): Int = ControlManager.getMode(subId)

    suspend fun currentModeLabel(subId: Int): String = NetworkMode.labelOf(ControlManager.getMode(subId))

    suspend fun currentModeShort(subId: Int): String = NetworkMode.shortLabelOf(ControlManager.getMode(subId))

    /** 按枚举切制式。 */
    suspend fun setMode(subId: Int, mode: NetworkMode): Boolean {
        if (subId < 0) {
            LogStore.error(TAG, "无效的 subId=$subId，拒绝切换制式")
            return false
        }
        val ok = ControlManager.setMode(subId, mode)
        // 1.5.1：失败原因必须跟着结论一起落进日志页。
        // 原因产生在写入链路深处（WriteDiag 的 warn/detail），这里只拿得到 Boolean，所以由
        // WriteDiag 把最近一条原因暂存起来、结论行取走 —— 不开详细开关也能看到「卡在哪一步、
        // 为什么」；取走后清空，避免下一次失败带上过期的原因。
        val why = io.github.katiusu.netpilot.core.priv.WriteDiag.consumeFailure()
        if (ok) {
            // 1.5.4：写完再回读一次**真值**（绕过 5 分钟记忆、也不回写记忆，见
            // ControlManager.getMode 的注释）。为什么非做不可：写入成功只代表「系统收下了这次
            // 调用」，不代表 modem 接受了它 —— 用户实测另一台 OriginOS 设备上就出现「日志说已
            // 切换为仅 4G，实际制式没变」。日志必须自己把这件事说清楚，而不是等用户去对比系统设置。
            val actual = runCatching { ControlManager.getMode(subId, useMemo = false) }.getOrDefault(-1)
            lastModeWriteEffective = modeWriteAccepted(mode.value, actual)
            // 实验通道：AT 直写改的是 modem，不经过 framework，所以系统回读必然还是旧值。
            // 这种情况不能报「写入被系统收下但未被接受」—— 那是误导：真正被写的是 modem，
            // 回读确认已经在子进程里紧跟写入之后做过（MtkAtBackend.verify）。
            val viaAt = io.github.katiusu.netpilot.core.priv.AtWriteSettings.recentlyApplied() &&
                io.github.katiusu.netpilot.core.priv.AtWriteSettings.lastAppliedMode() == mode.value
            if (!lastModeWriteEffective && viaAt) {
                lastModeWriteEffective = true
                LogStore.info(
                    TAG,
                    "卡 " + subId + " 已由 AT 直写切换为 " + mode.label +
                        "（绕过 framework，系统回读仍是 " + NetworkMode.labelOf(actual) +
                        "（" + actual + "），属已知现象；重启后会回到运营商默认制式）",
                )
            } else if (!lastModeWriteEffective) {
                LogStore.warn(
                    TAG,
                    "卡 $subId 制式未真正生效：已请求 ${mode.label}（${mode.value}），" +
                        "系统回读是 ${NetworkMode.labelOf(actual)}（$actual）。" +
                        "写入被系统收下但未被接受 —— 权限更严格的机型（OriginOS 等）上常见，" +
                        "可在设置页打开「写入详细诊断日志」查看逐策略过程",
                )
            } else {
                LogStore.info(TAG, "卡 $subId 制式已切换为 ${mode.label}")
            }
        } else {
            LogStore.error(
                TAG,
                "卡 $subId 切换 ${mode.label} 失败：" +
                    why.ifBlank { "通道没有报出具体原因（可在设置页打开「写入详细诊断日志」后重试）" },
            )
        }
        return ok
    }

    /**
     * 1.5.4：判断「刚写下的制式」与「系统回读到的制式」是不是同一件事。
     *
     * 为什么不直接比 RIL 数值：位掩码表**不是单射** —— 模式 3（GSM/UMTS 自动）与模式 0
     * （WCDMA 优先）的可选制式完全一致，算出的位掩码也完全相同，系统回读时只能给出较小的那个
     * （见 `NetworkMode.GSM_UMTS` 第 24-25 行的注释与 `NetworkModeBitmaskMapper.exactModes`）。
     * 直接比数值会把「请求 3、回读 0」误判成没生效，连界面提示都会跟着说错。比位掩码则天然把
     * 这类同义模式视为相等。
     *
     * 「确认不了就当生效」：回读失败（-1），或某个模式算不出掩码（表外模式）时返回 true ——
     * 这条提示存在的意义是报出**确凿**的「写了但没生效」，而不是制造噪音。
     */
    private fun modeWriteAccepted(requested: Int, actual: Int): Boolean {
        if (actual < 0 || actual == requested) return true
        val mapper = NetworkModeBitmaskMapper.platform
        val want = runCatching { mapper.toBitmask(requested) }.getOrNull() ?: return true
        val got = runCatching { mapper.toBitmask(actual) }.getOrNull() ?: return true
        return want == got
    }

    /** 按裸值切制式（广播 / Locale 插件传进来的都是数字）。 */
    suspend fun setModeByValue(subId: Int, value: Int): Boolean {
        val mode = NetworkMode.fromValue(value)
        if (mode == null) {
            LogStore.error(TAG, "未知的制式值 $value，已忽略")
            return false
        }
        return setMode(subId, mode)
    }

    /**
     * 按预设名切制式。支持：5g / 5g_auto / 5g_only / 4g / 4g_auto / 4g_only /
     * lte_only / 3g / 2g。大小写、连字符、空格都做了归一化，Tasker 里手打不容易失败。
     */
    suspend fun applyPreset(subId: Int, preset: String): Boolean {
        val key = preset.trim().lowercase().replace('-', '_').replace(' ', '_')
        val mode = when (key) {
            "5g", "5g_auto", "nr_auto", "auto_5g" -> NetworkMode.NR_LTE_CDMA_EVDO_GSM_WCDMA
            "5g_only", "nr_only", "only_5g", "sa" -> NetworkMode.NR_ONLY
            "5g_4g", "nr_lte" -> NetworkMode.NR_LTE
            "4g", "4g_auto", "lte_auto", "auto_4g" -> NetworkMode.DEFAULT_DOWNGRADE
            "4g_only", "lte_only", "only_4g", "only_lte" -> NetworkMode.DEFAULT_LOCK_LTE
            "3g", "3g_auto", "wcdma" -> NetworkMode.WCDMA_PREF
            "3g_only", "wcdma_only" -> NetworkMode.WCDMA_ONLY
            "2g", "2g_only", "gsm", "gsm_only" -> NetworkMode.GSM_ONLY
            else -> null
        }
        if (mode == null) {
            LogStore.error(TAG, "未知预设「$preset」，可选：5g/5g_only/4g/4g_only/3g/2g")
            return false
        }
        return setMode(subId, mode)
    }

    /**
     * 游戏模式：锁 LTE 防跳频。
     *
     * 开启时写「仅 4G」，关闭时回到留档的运营商默认制式（拿不到就按 MCC/MNC 推）。
     */
    suspend fun lockLte(context: Context, on: Boolean): Boolean {
        val subId = SimReader.defaultDataSubId().takeIf { it >= 0 }
            ?: run {
                LogStore.error(TAG, "拿不到默认数据卡，无法锁 LTE")
                return false
            }
        return if (on) {
            setMode(subId, NetworkMode.DEFAULT_LOCK_LTE)
        } else {
            // 0 = 跟随运营商（5G 自动）：按 MCC/MNC 推导，而不是硬写某个窄制式。
            val configured = MonitorSettings.thresholds().lockLteMode
            val fallback = CarrierInfo.defaultModeForActiveSubscription(context, subId)
            val value = if (configured > 0) configured else fallback
            val target = NetworkMode.fromValue(value) ?: NetworkMode.NR_LTE_CDMA_EVDO_GSM_WCDMA
            setMode(subId, target)
            true
        }
    }

    // ---------------- 网络质量自动降级 ----------------

    /**
     * 配置层开关（不看运行时「用户停止」）。
     *
     * 读的是 [Effective] 的真源，不再自己拼 ConfigState —— 否则界面/磁贴/门面的
     * 「开启」会各说各话。要不要真的跑请用 [Effective.autoDowngradeRequested]。
     */
    fun autoDowngradeEnabled(): Boolean = Effective.configured()

    fun thresholds(): DowngradeThresholds = MonitorSettings.thresholds()

    fun downgradeState(): DowngradeState = MonitorEngine.downgrade.value

    fun snapshot(): SignalSnapshot? = MonitorEngine.snapshot.value

    fun monitorRunning(): Boolean = MonitorEngine.running.value

    /** 开关自动降级；顺带起停前台服务，避免「开关开着但服务没跑」的假状态。 */
    fun setAutoDowngrade(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        if (enabled) {
            // 开启 = 「现在就要它跑」：必须同时撤销运行时的停止意图。
            // 只改配置钥匙不清 userStopped 的话，Effective.monitor().active 恒为 false，
            // 磁贴一直显示 INACTIVE、循环每轮开头也会立刻 break —— 开关开了却不跑。
            // 只在开启方向清：关闭方向顺手清会把「用户停过」这条意图覆盖掉。
            MonitorSettings.setUserStopped(app, false)
        }
        if (enabled && !ServicesGate.enabled(app)) {
            // 总开关关着：用户的意图要落盘，但服务不能起（否则总开关就没意义了）。
            // 等用户在设置里打开总开关时，[setServicesEnabled] 会按这个配置把服务拉起来，
            // 于是不会留下「自动降级显示开启、服务却没跑」的假状态。
            ConfigState.set(MonitorSettings.KEY_ENABLED, true)
            LogStore.info(TAG, "后台服务总开关已关闭，自动降级开关已记录，暂不启动监控服务")
            return
        }
        ConfigState.set(MonitorSettings.KEY_ENABLED, enabled)
        MonitorEngine.setEnabled(app, enabled)
        LogStore.info(TAG, if (enabled) "已开启网络质量自动降级" else "已关闭网络质量自动降级")
    }

    fun toggleAutoDowngrade(context: Context): Boolean {
        val next = !autoDowngradeEnabled()
        setAutoDowngrade(context, next)
        return next
    }

    /** 只起停监控（不改自动降级开关），给「监控」页用。 */
    fun setMonitorOnly(context: Context, enabled: Boolean) {
        // 只拦「启动」：总开关关着时不允许任何入口把服务拉起来；
        // 但「停止」永远放行，否则关掉总开关之后就再也没法停服务了。
        if (enabled && !ServicesGate.enabled(context.applicationContext)) {
            LogStore.warn(TAG, "后台服务总开关已关闭，拒绝启动监控服务")
            return
        }
        MonitorEngine.setEnabled(context.applicationContext, enabled)
    }

    // ---------------- 后台服务总开关 ----------------

    fun servicesEnabled(context: Context): Boolean = ServicesGate.enabled(context)

    /**
     * 后台服务总开关（设置页「后台服务」卡片）。**唯一会真正「全部停下」的入口**：
     * [ServicesGate] 只负责配置读写，服务与闹钟的起停收口在这里 ——
     * 这样 ServicesGate 不必反向依赖 MonitorService，依赖图里不会出现环。
     *
     * 关掉时按「先落配置 → 再停服务 → 最后撤闹钟」的顺序：
     * 服务会在 onDestroy 里读总开关，先落配置它读到的才是「已关闭」，
     * 于是不会再排一个刚被撤掉的重启闹钟。
     */
    fun setServicesEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        ServicesGate.setEnabled(app, enabled)
        if (enabled) {
            KeepAliveScheduler.schedule(app)
            // 总开关本身不代表「要跑监控」。若自动降级开关开着，就把服务拉回来 ——
            // 否则界面显示「开启」而服务没跑，正是本门面一直在避免的假状态。
            if (autoDowngradeEnabled()) MonitorEngine.setEnabled(app, true)
        } else {
            MonitorEngine.setEnabled(app, false)
            KeepAliveScheduler.cancel(app)
        }
    }

    suspend fun sampleNow(context: Context): SignalSnapshot = MonitorEngine.sampleOnce(context)

    fun resetDowngradeState(context: Context) = MonitorEngine.resetState(context)

    // ---------------- 双卡 / 数据卡 ----------------

    fun sims(context: Context): List<SimSlotInfo> = SimReader.sims(context)

    suspend fun defaultDataSubId(): Int {
        // 1.6.0：次卡设置里「上网卡编号自动检测」关掉时，一律使用用户指定的卡号 ——
        // 否则界面上写着「次卡 = 卡 2」，写制式却发到系统默认卡，用户永远对不上账。
        if (!ConfigState.bool(
                MonitorSettings.KEY_SUBSIM_AUTO_DETECT,
                MonitorSettings.DEFAULT_SUBSIM_AUTO_DETECT,
            )
        ) {
            val manual = ConfigState.int(
                MonitorSettings.KEY_SUBSIM_MANUAL_SUB_ID,
                MonitorSettings.DEFAULT_SUBSIM_MANUAL_SUB_ID,
            )
            if (manual > 0) return manual
        }
        return ControlManager.getDefaultDataSubId()
    }

    suspend fun setDefaultDataSubId(context: Context, subId: Int): Boolean {
        if (subId < 0) return false
        DataCardStore.setHomeSubId(context.applicationContext, subId)
        val ok = ControlManager.setDefaultDataSubId(subId)
        LogStore.log(
            TAG,
            if (ok) "默认数据卡已切到 subId $subId" else "切换默认数据卡到 subId $subId 失败",
            if (ok) io.github.katiusu.netpilot.core.monitor.LogLevel.INFO
            else io.github.katiusu.netpilot.core.monitor.LogLevel.ERROR,
        )
        return ok
    }

    /** 双卡一键互换：切到「当前不是默认数据卡」的那张。返回切换后的 subId，失败 -1。 */
    suspend fun switchDataSim(context: Context): Int {
        val current = SimReader.defaultDataSubId()
        val other = SimReader.sims(context).firstOrNull { it.subId != current } ?: run {
            LogStore.warn(TAG, "只有一张卡，无法互换数据卡")
            return -1
        }
        return if (setDefaultDataSubId(context, other.subId)) other.subId else -1
    }

    // ---------------- 状态快照（给磁贴 / 通知 / Tasker） ----------------

    /** 单行状态，形如 `5G 自动 · RSRP -92 dBm · 35 ms · 未降级`。 */
    fun statusText(): String {
        val snap = snapshot() ?: return "尚未采样"
        val state = downgradeState()
        return buildString {
            append(snap.networkType)
            append(" · ")
            append(snap.rsrp?.let { "RSRP $it dBm" } ?: "RSRP 未知")
            append(" · ")
            append(
                snap.pingMs?.let { "$it ms" }
                    // 与通知栏同一处理：跳过探测的轮次说明原因，不伪装成无响应。
                    // 这里沿用本文件既有的硬编码中文风格（statusText 本来就是
                    // 给磁贴/Tasker 看的单行中文状态串）。
                    ?: if (snap.probeSkipped) "已跳过探测（屏幕关闭）" else "无响应",
            )
            append(" · ")
            append(if (state.active) "已降级" else "未降级")
        }
    }

    fun channelLabel(): String = ControlManager.cachedLabel()

    suspend fun channelSummary(): String =
        ControlManager.statuses().joinToString("；") { "${it.label}: ${it.note}" }

    suspend fun refreshChannel(): String {
        ControlManager.invalidate()
        val ch = ControlManager.acquire(forceRefresh = true)
        return ch?.label ?: "无可用特权通道"
    }

    fun requestShizukuPermission(): Boolean = ControlManager.requestShizukuPermission()

    // ---------------- 日志 ----------------

    fun logs(limit: Int = 200): List<LogEntry> = LogStore.snapshot(limit)

    fun clearLogs() = LogStore.clear()

    /** 直接引 AutoDowngradeEngine 的类型，避免调用方还要 import 一遍。 */
    fun engineForDebug(context: Context): AutoDowngradeEngine = AutoDowngradeEngine(context)
}
