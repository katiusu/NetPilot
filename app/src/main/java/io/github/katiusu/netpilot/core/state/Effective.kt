package io.github.katiusu.netpilot.core.state

import android.content.Context
import io.github.katiusu.netpilot.core.datacard.DataCardEngine
import io.github.katiusu.netpilot.core.datacard.DataCardStore
import io.github.katiusu.netpilot.core.datacard.DataCardStrategy
import io.github.katiusu.netpilot.core.datacard.SimPolicy
import io.github.katiusu.netpilot.core.datacard.SimReader
import io.github.katiusu.netpilot.core.monitor.MonitorEngine
import io.github.katiusu.netpilot.core.monitor.MonitorSettings
import io.github.katiusu.netpilot.prefs.ConfigState

/**
 * 「开关显示 / 配置 / 实际执行」的唯一真源。
 *
 * 背景：同一个开关曾经有三处各读一份 —— 界面读默认策略、磁贴只读配置键、
 * 执行侧判 null 直接跳过。于是出现「界面写着开启、引擎其实没跑」的假状态。
 * 现在所有「是否启用 / 是否允许」的判定都收敛到本对象，调用方只读结论，
 * 不再自己拼配置；写操作仍然只走唯一 setter（如 [io.github.katiusu.netpilot.core.NetPilot.setAutoDowngrade]）。
 *
 * 三条正交的状态必须分开看，不能合成一个 Boolean：
 * - [MonitorState.configured]：用户在设置里「允不允许它跑」；
 * - [MonitorState.userStopped]：用户在通知栏按过「停止」的运行时意图；
 * - [MonitorState.running]：前台服务里的循环到底在不在转。
 */
object Effective {

    /**
     * 监控开关的合成状态。
     *
     * [active] 才是「真的在跑」：配置开着、用户没按停止、循环也确实在转，三个条件缺一不可。
     * 磁贴 / 监控页都该显示 [active]，而不是只看 [configured] —— 那正是「磁贴亮着但没采样」的来源。
     */
    data class MonitorState(
        val configured: Boolean,
        val userStopped: Boolean,
        val running: Boolean,
    ) {
        val active: Boolean = configured && !userStopped && running
    }

    fun monitor(context: Context): MonitorState = MonitorState(
        configured = configured(),
        userStopped = MonitorSettings.userStopped(context),
        running = MonitorEngine.running.value,
    )

    /**
     * 配置层的开关（不看运行时「用户停止」）。
     *
     * 单独留一个无 Context 的入口，是因为不少调用点拿不到 Context（Locale 条件、
     * 门面里的同步判断），而它们要读的本来就是同一份配置。
     */
    fun configured(): Boolean =
        ConfigState.bool(MonitorSettings.KEY_ENABLED, MonitorSettings.DEFAULT_ENABLED)

    /**
     * 「该跑」的判定：配置开着且用户没按停止。
     *
     * 注意它**不**包含 running —— 循环重启、服务刚起的前几秒 running 还是 false，
     * 用 running 去否决只会让判断跟着进程状态抖。这个值供 UI 与磁贴表达三态，
     * 循环自身也用它在每轮开头复查「还要不要继续跑」。
     */
    fun autoDowngradeRequested(context: Context): Boolean {
        val state = monitor(context)
        return state.configured && !state.userStopped
    }

    /**
     * 某张卡的策略；没有配置过时返回默认策略。
     *
     * 「未配置」在语义上等于「默认开启」，不是「关闭」：用户插上卡的第一秒就该被策略覆盖，
     * 而不是要先去设置页点一遍。slotIndex 只影响显示与写回（新造的默认策略要带一个槽位），
     * 不参与这里的匹配 —— 匹配永远按 subId 做。
     */
    fun policyFor(context: Context, subId: Int, slotIndex: Int): SimPolicy =
        DataCardStore.policyOf(context, subId, slotIndex)

    /**
     * 这张卡是否允许网络质量降级（纯函数，便于 JVM 单测）。
     *
     * 两个条件缺一不可：卡的总开关 [SimPolicy.enabled] 打开，且模式/自定义开关算出来的
     * 生效策略里包含 [DataCardStrategy.NETWORK_QUALITY]。判定只用
     * [DataCardEngine.effectiveStrategies]，不在别处重写一遍那套映射。
     */
    fun allowsQualityDowngrade(policy: SimPolicy): Boolean =
        policy.enabled &&
            DataCardStrategy.NETWORK_QUALITY in DataCardEngine.effectiveStrategies(policy)

    fun allowsQualityDowngrade(context: Context, subId: Int, slotIndex: Int): Boolean =
        allowsQualityDowngrade(policyFor(context, subId, slotIndex))

    /** 只知道 subId 时的便捷入口（磁贴 / 事件门控拿不到 slotIndex）。 */
    fun allowsQualityDowngrade(context: Context, subId: Int): Boolean =
        allowsQualityDowngrade(policyForSubId(context, subId))

    /**
     * 按 subId 取策略：slotIndex 从当前 SIM 列表里找，读不到就用 0。
     *
     * 读不到（SIM 未就绪、权限不足）时不能因此判「不允许降级」—— 那会把「读不到」
     * 变成「关闭」。slotIndex 只用于新造默认策略的显示与写回，用 0 兜底不影响判定。
     */
    fun policyForSubId(context: Context, subId: Int): SimPolicy {
        val slotIndex = SimReader.sims(context).firstOrNull { it.subId == subId }?.slotIndex ?: 0
        return policyFor(context, subId, slotIndex)
    }
}
