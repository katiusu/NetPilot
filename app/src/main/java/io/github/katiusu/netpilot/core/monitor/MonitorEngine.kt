package io.github.katiusu.netpilot.core.monitor

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import io.github.katiusu.netpilot.core.NetPilotEvents
import io.github.katiusu.netpilot.core.PowerSaveWatcher
import io.github.katiusu.netpilot.core.keepalive.KeepAliveState
import io.github.katiusu.netpilot.core.keepalive.ScreenStateGate
import io.github.katiusu.netpilot.core.priv.ControlManager
import io.github.katiusu.netpilot.core.state.Effective
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 监控引擎：把「采样 → 判定 → 降级/恢复」这个循环固定在进程里的唯一入口。
 *
 * 状态对外一律用 StateFlow 暴露，界面直接 collect，不用自己轮询；循环本身
 * 挂在前台服务 [MonitorService] 上，服务活着循环就活着，服务被杀循环自动停，
 * 避免出现「界面显示在监控，实际早就不转了」这种假状态。
 */
object MonitorEngine {

    private const val TAG = "监控引擎"

    /** 静止退避（2.0.2）：连续多少轮读到同一组读数才开始拉长间隔。 */
    private const val STILL_STREAK_BEFORE_BACKOFF = 3

    /** 静止退避的倍率上限：60 秒 × 30 = 1800 秒，与自适应间隔的封顶值一致。 */
    private const val STILL_BACKOFF_MAX_FACTOR = 30.0

    /** 省电模式下采样间隔的技术下限：从 15 秒抬到 30 秒。 */
    private const val POWER_SAVE_MIN_INTERVAL_SEC = 30

    // IO 而不是 Default：循环里既做 HTTP 探测（Ping）又跑特权 shell，都是阻塞调用。
    // 之前用 Default 虽然不在主线程上、不会抛 NetworkOnMainThreadException，
    // 但会占住 CPU 线程池；统一放 IO，语义也跟调用内容对得上。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var engine: AutoDowngradeEngine? = null
    private var loop: Job? = null

    /**
     * 串行化 [AutoDowngradeEngine.tick]。
     *
     * 后台循环与 [sampleOnce]（界面「立即检测」、监控页 5 秒快采、Tasker 触发）跑在两个
     * 不同协程上，却共用同一个降级状态机。tick 内部是「读当前态 → 判定 → 写回制式 → 落盘」
     * 的读改写序列，并发进入会让同一轮降级被记两次、恢复计数被重复累加。
     *
     * 互斥区只包 tick 本身：它内部本来就是阻塞 IO，锁外不安排任何等待，
     * 循环的 delay 节拍因此完全不受影响（最坏只是等另一轮采样跑完）。
     */
    private val tickMutex = Mutex()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _snapshot = MutableStateFlow<SignalSnapshot?>(null)
    val snapshot: StateFlow<SignalSnapshot?> = _snapshot.asStateFlow()

    private val _judgement = MutableStateFlow<FakeJudgement?>(null)
    val judgement: StateFlow<FakeJudgement?> = _judgement.asStateFlow()

    private val _downgrade = MutableStateFlow(DowngradeState())
    val downgrade: StateFlow<DowngradeState> = _downgrade.asStateFlow()

    private val _lastTickAt = MutableStateFlow(0L)
    val lastTickAt: StateFlow<Long> = _lastTickAt.asStateFlow()

    private val _channelLabel = MutableStateFlow("未探测")
    val channelLabel: StateFlow<String> = _channelLabel.asStateFlow()

    fun init(context: Context) {
        if (engine == null) {
            engine = AutoDowngradeEngine(context.applicationContext)
            LogStore.info(TAG, "监控引擎已初始化")
        }
        publish(engine!!)
    }

    private fun ensure(context: Context): AutoDowngradeEngine {
        init(context)
        return engine!!
    }

    fun startLoop(context: Context, reason: String) {
        val e = ensure(context)
        if (loop?.isActive == true) return
        val ctx = context.applicationContext
        _running.value = true
        val interval = MonitorSettings.thresholds().monitorIntervalSec
        LogStore.info(TAG, "启动监控循环（$reason，采样间隔 ${interval}s）")
        loop = scope.launch {
            // 启动自愈：上次退出时如果还停在降级态，先无条件把完整制式写回去
            runCatching { e.selfHeal() }.onFailure {
                LogStore.warn(TAG, "启动自愈失败：${it.message ?: it.javaClass.simpleName}")
            }
            publish(e)
            // 连续「读数靠近门限」的轮数。0 = 用配置的间隔；每多靠近一轮就乘一次
            // thresholds.adaptiveStepFactor（默认 0.85，可在功能页调），任何一轮不靠近立刻归零。
            var nearStreak = 0
            // 静止退避（2.0.2）：息屏、未降级、读数一轮比一轮完全没变，说明网络当前
            // 没有任何变化可等，继续按原节奏查 modem + 探测只是白耗电。任何一项变化
            // （含「靠近门限」）都立刻把 stillStreak 清零。
            var stillStreak = 0
            var lastStillKey: String? = null
            while (isActive) {
                // 每轮开头复查「该不该跑」：关掉开关或用户按了停止后，循环不能再采样。
                // 只在开关处停服务是不够的 —— 服务可能因保活/自愈被重新拉起，而这里
                // 每轮都读一次真源，是最后一道闸。日志只打一次（break 出去）。
                if (!Effective.autoDowngradeRequested(ctx)) {
                    LogStore.info(TAG, "自动降级已关闭或用户停止，监控循环退出")
                    break
                }
                val t = MonitorSettings.thresholds()
                // 后台循环允许在「屏幕关闭 + 未降级 + 信号非强」时跳过 HTTP 探测；
                // 界面/Tasker 主动触发的 sampleOnce() 走 tick() 的默认值，永远真探。
                val snap = runCatching {
                    tickMutex.withLock { e.tick(allowProbeSkip = true) }
                }.getOrElse {
                    LogStore.error(TAG, "采样失败：${it.message ?: it.javaClass.simpleName}")
                    null
                }
                publish(e)
                // 采样结果向外播（数据卡规则等）：走事件钩子而不是直接 import，
                // 保持 monitor 与 datacard 两个包单向依赖。
                if (snap != null) {
                    runCatching { NetPilotEvents.onSample?.invoke(ctx, snap) }
                        .onSuccess { msg ->
                            if (msg != null) LogStore.info("数据卡规则", msg)
                        }
                        .onFailure {
                            LogStore.warn(
                                "数据卡规则",
                                "后处理异常：${it.message ?: it.javaClass.simpleName}",
                            )
                        }
                }
                // 自适应采样间隔：读数靠近门限时逐轮缩短，远离时立刻恢复。
                // 只有「这一轮真的量到了东西」才算靠近 —— 采样失败（snap == null）时
                // 没有任何读数可以判断远近，此时保持原间隔，而不是假装远离。
                val near = snap != null && t.adaptiveIntervalEnabled && snap.isNearThreshold(t)
                val wasNear = nearStreak > 0
                nearStreak = if (near) nearStreak + 1 else 0
                // 静止退避（2.0.2）：屏幕关闭 + 未降级 + 本轮读数与上一轮完全相同，
                // 连续 3 轮起把间隔按 1.5 倍逐轮放大（封顶 1800 秒）。屏幕一亮、
                // 读数一变、或读数靠近门限，立刻回到正常节奏。
                val stillKey = snap?.let { stillKeyOf(it) }
                val still = stillKey != null &&
                    !ScreenStateGate.isScreenOn(ctx) &&
                    !e.state.value.active &&
                    !near &&
                    stillKey == lastStillKey
                lastStillKey = stillKey
                stillStreak = if (still) stillStreak + 1 else 0
                val intervalMs = (adaptiveIntervalMs(t, nearStreak) * stillBackoffFactor(stillStreak))
                    .toLong()
                    .coerceIn(15_000L, 1_800_000L)
                // 只在「节奏发生变化」的那一轮记日志，靠近期间不会每轮都刷一条。
                if (near != wasNear) {
                    LogStore.debug(
                        TAG,
                        if (near) {
                            "读数靠近判定门限，采样间隔开始逐轮缩短（本轮 ${intervalMs / 1000}s）"
                        } else {
                            "读数已远离判定门限，采样间隔恢复为 ${intervalMs / 1000}s"
                        },
                    )
                }
                delay(intervalMs)
            }
            // 循环是被上面那条 break 结束的（停止 / 关闭）：running 必须跟着落下，
            // 否则 Effective.monitor() 会看到「循环已停、running 还是 true」的假状态。
            _running.value = false
        }
    }

    /**
     * 把「连续靠近门限的轮数」换算成本轮实际等待的毫秒数。
     *
     * 每多靠近一轮就乘一次 [DowngradeThresholds.adaptiveStepFactor]（默认 0.85，可调），
     * 但**最多只缩到配置值的一半**（[MonitorSettings.ADAPTIVE_MIN_FACTOR]）。为什么必须有下限：判定阈值是
     * 固定的，采样再密也不会让读数更准，反而让 modem 查询与 HTTP 探测本身变成耗电源 ——
     * 自适应可以变快，但不能变成「一直快」。
     *
     * 仍然走原来的 `coerceIn(15, 3600)`：自适应既不能突破技术下限 15 秒，也不会把间隔
     * 放大到超过用户配置（[nearStreak] 为 0 时原样返回）。
     */
    private fun adaptiveIntervalMs(t: DowngradeThresholds, nearStreak: Int): Long {
        // 2.0.2 省电模式：配置间隔翻倍、技术下限从 15 秒抬到 30 秒。
        // 省电模式下用户本来就在抠功耗，60 秒的配置值按 120 秒跑完全够用；
        // 自适应缩短仍然生效，但同样不会低于 30 秒。
        val powerSave = PowerSaveWatcher.isPowerSave
        val minSec = if (powerSave) POWER_SAVE_MIN_INTERVAL_SEC else 15
        val rawBase = if (powerSave) t.monitorIntervalSec * 2 else t.monitorIntervalSec
        val base = rawBase.coerceIn(minSec, 3600)
        if (!t.adaptiveIntervalEnabled || nearStreak <= 0) {
            return base * 1000L
        }
        // 倍率来自用户配置（1.4.0 起可调），下限仍用常量夹住：
        // 无论用户把倍率调多小，间隔都不会缩到配置值一半以下。
        val factor = Math.pow(
            t.adaptiveStepFactor.toDouble(),
            nearStreak.toDouble(),
        ).coerceAtLeast(MonitorSettings.ADAPTIVE_MIN_FACTOR.toDouble())
        return (base * factor).toInt().coerceIn(minSec, 3600) * 1000L
    }

    /**
     * 静止退避倍率：连续 streak 轮「读数完全没变」时把采样间隔放大多少倍。
     *
     * 不足 STILL_STREAK_BEFORE_BACKOFF 轮返回 1.0（不放大）——前两轮就放大，
     * 遇到「刚息屏、网络正在静默切换」的窗口会错过一次本该记录的变化。
     * 之后每轮 ×1.5：3 轮 ×1.5、4 轮 ×2.25 …… 第 11 轮起撞上封顶。
     */
    private fun stillBackoffFactor(streak: Int): Double {
        if (streak < STILL_STREAK_BEFORE_BACKOFF) return 1.0
        val growth = streak - STILL_STREAK_BEFORE_BACKOFF + 1
        return Math.pow(1.5, growth.toDouble()).coerceAtMost(STILL_BACKOFF_MAX_FACTOR)
    }

    /**
     * 把一轮读数压成「有没有变化」用的键。
     *
     * 只取会真正影响判定的三样：制式（含 NSA 下「看到过 NR 小区」）、RSRP、探测往返。
     * 刻意不包含运营商名与时戳 —— 前者在网络切换时会变但往往与质量无关，后者每轮
     * 都不同，带上就等于退避永远不生效。
     */
    private fun stillKeyOf(s: SignalSnapshot): String =
        s.rawNetworkType.toString() + "|" + s.sawNr.toString() + "|" +
            (s.rsrp?.toString() ?: "-") + "|" + (s.pingMs?.toString() ?: "-")

    fun stopLoop(reason: String) {
        if (loop == null) return
        loop?.cancel()
        loop = null
        _running.value = false
        LogStore.info(TAG, "停止监控循环（$reason）")
    }

    private fun publish(e: AutoDowngradeEngine) {
        _snapshot.value = e.snapshot.value
        _judgement.value = e.judgement.value
        _downgrade.value = e.state.value
        _channelLabel.value = ControlManager.cachedLabel()
        _lastTickAt.value = System.currentTimeMillis()
    }

    /**
     * 立即采样一次（不依赖循环是否在跑），给界面「立即检测」、监控页 5 秒快采和 Tasker 用。
     *
     * **必须切到 IO**：界面调用点都在主线程上（Compose 的 LaunchedEffect / 组合作用域，
     * 或 BroadcastReceiver.onReceive），而 tick() 里会做 HTTP 探测和特权 shell。
     * 不切的话 HttpURLConnection 直接抛 NetworkOnMainThreadException —— 它没有 message，
     * 界面上只能看到一句「…失败：android.os.NetworkOnMainThreadException」，看不出所以然。
     */
    suspend fun sampleOnce(context: Context): SignalSnapshot = withContext(Dispatchers.IO) {
        val e = ensure(context)
        // 与后台循环互斥：两边共用同一个状态机，不能同时进去读改写。
        val snap = tickMutex.withLock { e.tick() }
        publish(e)
        snap
    }

    /**
     * 总开关。刻意只走前台服务：循环的起停由服务生命周期决定，
     * 这样「APP 被划掉」「服务被杀」这些情况下的状态永远是一致的。
     */
    fun setEnabled(context: Context, enabled: Boolean) {
        val ctx = context.applicationContext
        if (enabled) {
            // 「用户要它跑」这条意图只认显式入口：总开关、磁贴、Tasker 最终都走这里。
            // 先落意图再起服务，服务起来后才判断得出这是用户要的而不是被谁拉起的。
            // 显式开启 = 用户现在就要它跑：清掉「用户停过」的标记，解除自动路径的抑制。
            MonitorSettings.setUserStopped(ctx, false)
            KeepAliveState.setMonitorWanted(ctx, true)
            // a17：specialUse 的 app-op 为 ignore 时 startForeground 必抛 SecurityException。
            // 服务里有兜底（自愈 + 降级），但启动的前几秒只有一次机会，先把 app-op 补好
            // 再起服务最稳。补授权要跑 root，放 IO 上；补不上也照样起，让服务自己降级。
            if (FgsGate.isSpecialUseAllowed(ctx)) {
                startMonitorService(ctx)
            } else {
                fgsScope.launch {
                    FgsGate.heal(ctx)
                    startMonitorService(ctx)
                }
            }
        } else {
            // 关总开关同样要落 false：onDestroy 会读它决定要不要排一次保活重启，
            // 留在 true 的话刚关掉的监控会被自己的重启闹钟拉回来。
            KeepAliveState.setMonitorWanted(ctx, false)
            runCatching { ctx.stopService(Intent(ctx, MonitorService::class.java)) }
        }
    }

    /** 「起前台服务」这件事在两处用（直接起 / 补完授权再起），收成一个入口。 */
    private fun startMonitorService(ctx: Context) {
        runCatching {
            ContextCompat.startForegroundService(ctx, Intent(ctx, MonitorService::class.java))
        }.onFailure {
            LogStore.error(TAG, "启动前台服务失败：${it.message ?: it.javaClass.simpleName}")
        }
    }

    /** 只跑「补前台服务授权」的短任务，不参与监控循环的生命周期。 */
    private val fgsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 清空降级状态机（不动网络，只清留档）。 */
    fun resetState(context: Context) {
        val e = ensure(context)
        e.resetState()
        publish(e)
    }
}
