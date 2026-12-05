package io.github.katiusu.netpilot.prefs

import io.github.katiusu.netpilot.core.datacard.SimPolicy
import io.github.katiusu.netpilot.core.datacard.SimPolicyMode
import io.github.katiusu.netpilot.core.datacard.SimSlotInfo

/**
 * 备份文件里的一张卡策略（v3 起多一个 `iccid`）。
 *
 * 和运行时的 [SimPolicy] 分开，是为了让「备份结构 → 运行时结构」这一步可以做成
 * 纯函数：备份里可能有 iccid、也可能是没有 iccid 的旧格式，运行时的卡则以当前
 * subId 为准，两者的差异全部收敛在 [BackupPolicyMap]。
 *
 * [iccid] 为空 = 旧备份（或导出时那张卡不在）→ 回退到 [subId]。
 */
data class BackupPolicyEntry(
    val subId: Int,
    val slotIndex: Int,
    val iccid: String = "",
    val mode: String = SimPolicyMode.NETWORK_QUALITY.name,
    val enabled: Boolean = true,
    val dataAllowed: Boolean = true,
    val downgradeModeValue: Int = 9,
    val customNetworkQuality: Boolean = true,
    val customWifiDowngrade: Boolean = false,
)

/**
 * 备份结构与运行时结构之间的映射（纯函数，无 Android 依赖）。
 *
 * 为什么需要它：subId 不是卡的稳定身份 —— 换 SIM、恢复出厂、部分机型重启后都会变。
 * 只按 subId 恢复备份，轻则策略套到另一张卡上，重则整条策略丢失。ICCID 写在卡里，
 * 换卡前后不变，所以**优先按 ICCID 找当前卡**，找不到（旧备份 / 卡不在）才回退 subId。
 *
 * 这里刻意不碰 org.json：JSON 的读写留在 [ConfigBackup]，映射逻辑才能在 JVM 单测里
 * 用构造出来的假卡完整覆盖。
 */
object BackupPolicyMap {

    /**
     * 解析卡策略模式，并兼容旧备份里的历史枚举名。
     *
     * `AUTO_DOWNGRADE` 是本项目早期的「假 5G 自动降级」，现已改名为
     * [SimPolicyMode.NETWORK_QUALITY]；`FIXED_MODE`（固定制式）这个功能已经整体删除，
     * 老备份里锁了制式的卡退回「跟随系统」，而不是让整份配置导入失败。
     */
    fun parseMode(raw: String): SimPolicyMode = when (raw) {
        "AUTO_DOWNGRADE" -> SimPolicyMode.NETWORK_QUALITY
        "FIXED_MODE" -> SimPolicyMode.FOLLOW_SYSTEM
        else -> runCatching { SimPolicyMode.valueOf(raw) }
            .getOrDefault(SimPolicyMode.NETWORK_QUALITY)
    }

    /**
     * 这条备份策略现在应该落到哪张卡上：ICCID 命中优先，否则回退备份里存的 subId。
     * 返回的仍然是 subId（运行时策略以 subId 为键）；映射不出当前卡时原样返回，
     * 由 [toSimPolicy] 决定 slotIndex 用哪个。
     */
    fun resolveSubId(iccid: String, storedSubId: Int, sims: List<SimSlotInfo>): Int {
        if (iccid.isNotBlank()) {
            sims.firstOrNull { it.iccid.equals(iccid, ignoreCase = true) }
                ?.let { return it.subId }
        }
        return storedSubId
    }

    /**
     * 备份条目 → 运行时 [SimPolicy]。
     *
     * ICCID 命中时 subId / slotIndex 都取**当前**那张卡的值（系统重排卡槽后也不能用旧值）；
     * 命不中则沿用备份里的值 —— 旧备份（无 iccid）走的正是这条分支，行为与 2.0.3 一致。
     */
    fun toSimPolicy(entry: BackupPolicyEntry, sims: List<SimSlotInfo>): SimPolicy {
        val subId = resolveSubId(entry.iccid, entry.subId, sims)
        // 身份定了之后槽位也要跟着当前卡走：备份里的 slotIndex 只在这张卡已经不在时才有意义。
        val slotIndex = sims.firstOrNull { it.subId == subId }?.slotIndex ?: entry.slotIndex
        return SimPolicy(
            subId = subId,
            slotIndex = slotIndex,
            mode = parseMode(entry.mode),
            enabled = entry.enabled,
            dataAllowed = entry.dataAllowed,
            downgradeModeValue = entry.downgradeModeValue,
            customNetworkQuality = entry.customNetworkQuality,
            customWifiDowngrade = entry.customWifiDowngrade,
        )
    }
}
