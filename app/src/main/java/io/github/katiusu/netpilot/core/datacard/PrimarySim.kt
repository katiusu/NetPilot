package io.github.katiusu.netpilot.core.datacard

/**
 * 「哪张卡是真正的主卡（上网卡）」的唯一判定。
 *
 * 以前 [InactiveSimLte] 直接拿手动设置的 subId（或系统默认数据卡）和卡列表比较：
 * 换卡 / 重新插卡后 subId 会变，手动值失效时既不等于任何一张卡，循环里的
 * `if (sim.subId == primarySubId) continue` 就一张都命中不了 —— 结果是把**两张卡
 * 都锁成仅 4G**，上网卡也被一起锁掉。这里把判定收敛成一个纯函数：
 *
 * 1. [defaultDataSubId] > 0 且确实在卡列表里 —— 就是它（系统 / 用户指定优先）；
 * 2. 否则取 [SimSlotInfo.slotIndex] 最小且 subId > 0 的卡（物理卡槽 1 是可解释的兜底，
 *    比「谁都不是」安全：至少不会把主卡当成次卡去锁）；
 * 3. 一张可用的卡都没有 —— 返回 [UNKNOWN]，调用方必须放弃锁卡。
 *
 * 纯函数、不读 Android：换卡场景可以在 JVM 单测里完整覆盖。
 */
object PrimarySim {

    /** 判定失败：调用方必须把它当「不知道」，不能当成 0 或某张具体卡。 */
    const val UNKNOWN = -1

    fun resolve(sims: List<SimSlotInfo>, defaultDataSubId: Int): Int {
        if (defaultDataSubId > 0 && sims.any { it.subId == defaultDataSubId }) {
            return defaultDataSubId
        }
        return sims
            .filter { it.subId > 0 }
            .minByOrNull { it.slotIndex }
            ?.subId
            ?: UNKNOWN
    }
}
