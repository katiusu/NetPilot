package io.github.katiusu.netpilot.prefs

import io.github.katiusu.netpilot.core.datacard.SimPolicyMode
import io.github.katiusu.netpilot.core.datacard.SimSlotInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 备份「新结构（带 iccid）→ 运行时 [io.github.katiusu.netpilot.core.datacard.SimPolicy]」
 * 的纯函数矩阵。
 *
 * 重点不是「能解析」，而是换卡后 subId 变了也把策略落回**同一张卡**；
 * 以及没有 iccid 的旧备份仍然按 subId 正常导入。
 */
class BackupPolicyMapTest {

    private fun sim(slotIndex: Int, subId: Int, iccid: String): SimSlotInfo =
        SimSlotInfo(
            slotIndex = slotIndex,
            subId = subId,
            carrierName = "Carrier",
            displayName = "SIM " + (slotIndex + 1),
            isDefaultData = false,
            isActive = true,
            iccid = iccid,
        )

    private fun entry(
        subId: Int,
        slotIndex: Int,
        iccid: String = "",
        mode: String = SimPolicyMode.WIFI_DOWNGRADE.name,
    ): BackupPolicyEntry = BackupPolicyEntry(
        subId = subId,
        slotIndex = slotIndex,
        iccid = iccid,
        mode = mode,
        enabled = false,
        dataAllowed = false,
        downgradeModeValue = 11,
        customNetworkQuality = false,
        customWifiDowngrade = true,
    )

    /** 换卡后 subId 变了，但 ICCID 能对上：落到当前那张卡的新 subId / 新槽位上。 */
    @Test
    fun iccidMatchWinsOverStoredSubId() {
        val sims = listOf(sim(slotIndex = 0, subId = 7, iccid = "8986001"))
        val policy = BackupPolicyMap.toSimPolicy(
            entry(subId = 5, slotIndex = 1, iccid = "8986001"),
            sims,
        )

        assertEquals(7, policy.subId)
        assertEquals(0, policy.slotIndex)
        assertEquals(SimPolicyMode.WIFI_DOWNGRADE, policy.mode)
        // 其余字段原样保留：映射只负责换卡身份，不偷偷改用户配置。
        assertEquals(false, policy.enabled)
        assertEquals(false, policy.dataAllowed)
        assertEquals(11, policy.downgradeModeValue)
        assertEquals(false, policy.customNetworkQuality)
        assertEquals(true, policy.customWifiDowngrade)
    }

    /** 备份里的 ICCID 当前不在机器上：回退备份里存的 subId / slotIndex。 */
    @Test
    fun iccidMissFallsBackToStoredSubId() {
        val sims = listOf(sim(slotIndex = 0, subId = 7, iccid = "8986001"))
        val policy = BackupPolicyMap.toSimPolicy(
            entry(subId = 5, slotIndex = 1, iccid = "8986099"),
            sims,
        )

        assertEquals(5, policy.subId)
        assertEquals(1, policy.slotIndex)
    }

    /** 旧备份完全没有 iccid 字段（解析出来是空串）：行为与 2.0.3 一致，按 subId 导入。 */
    @Test
    fun oldBackupWithoutIccidUsesStoredSubId() {
        val sims = listOf(sim(slotIndex = 0, subId = 7, iccid = "8986001"))
        val policy = BackupPolicyMap.toSimPolicy(
            entry(subId = 5, slotIndex = 1, iccid = ""),
            sims,
        )

        assertEquals(5, policy.subId)
        assertEquals(1, policy.slotIndex)
    }

    /** 读不到任何卡（无权限 / 卡未就绪）时不能用「当前卡」覆盖备份内容。 */
    @Test
    fun emptySimListKeepsBackupValues() {
        val policy = BackupPolicyMap.toSimPolicy(
            entry(subId = 5, slotIndex = 1, iccid = "8986001"),
            emptyList(),
        )

        assertEquals(5, policy.subId)
        assertEquals(1, policy.slotIndex)
    }

    /** 历史枚举名不能把整份配置打回默认：旧备份仍然可导入。 */
    @Test
    fun legacyModeNamesStillMap() {
        assertEquals(SimPolicyMode.NETWORK_QUALITY, BackupPolicyMap.parseMode("AUTO_DOWNGRADE"))
        assertEquals(SimPolicyMode.FOLLOW_SYSTEM, BackupPolicyMap.parseMode("FIXED_MODE"))
        assertEquals(SimPolicyMode.NETWORK_QUALITY, BackupPolicyMap.parseMode("NOT_A_MODE"))
    }
}
