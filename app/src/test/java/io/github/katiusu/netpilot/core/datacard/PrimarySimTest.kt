package io.github.katiusu.netpilot.core.datacard

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [PrimarySim.resolve] 的 JVM 矩阵。
 *
 * 这个判定的失效形态是「两张卡都被锁成仅 4G」，代价高且不容易在真机上复现，
 * 所以把换卡后 subId 失效的场景固化成单测。
 */
class PrimarySimTest {

    private fun sim(slotIndex: Int, subId: Int, iccid: String = "iccid-$slotIndex"): SimSlotInfo =
        SimSlotInfo(
            slotIndex = slotIndex,
            subId = subId,
            carrierName = "Carrier",
            displayName = "SIM " + (slotIndex + 1),
            isDefaultData = false,
            isActive = true,
            iccid = iccid,
        )

    /** 系统默认数据卡真实存在：直接用它，不看槽位。 */
    @Test
    fun validDefaultDataSubIdWins() {
        val sims = listOf(sim(slotIndex = 0, subId = 10), sim(slotIndex = 1, subId = 20))
        assertEquals(20, PrimarySim.resolve(sims, 20))
    }

    /** 换卡后 subId 失效（不在列表里）：退回槽位最小的可用卡，而不是「谁都不是」。 */
    @Test
    fun staleDefaultDataSubIdFallsBackToLowestSlot() {
        val sims = listOf(sim(slotIndex = 1, subId = 20), sim(slotIndex = 0, subId = 10))
        assertEquals(10, PrimarySim.resolve(sims, 99))
    }

    /** 默认卡编号是 0 / -1 等哨兵：同样按槽位兜底。 */
    @Test
    fun nonPositiveDefaultDataSubIdFallsBackToLowestSlot() {
        val sims = listOf(sim(slotIndex = 1, subId = 20), sim(slotIndex = 0, subId = 10))
        assertEquals(10, PrimarySim.resolve(sims, 0))
        assertEquals(10, PrimarySim.resolve(sims, -1))
    }

    /** subId 无效（<= 0）的卡不能当主卡，也不能阻止另一张有效卡被选中。 */
    @Test
    fun invalidSubIdCardsAreIgnored() {
        val sims = listOf(sim(slotIndex = 0, subId = -1), sim(slotIndex = 1, subId = 20))
        assertEquals(20, PrimarySim.resolve(sims, -1))
    }

    /** 一张可用的卡都没有：返回 -1，调用方必须放弃锁卡。 */
    @Test
    fun noUsableCardReturnsUnknown() {
        val sims = listOf(sim(slotIndex = 0, subId = 0), sim(slotIndex = 1, subId = -1))
        assertEquals(PrimarySim.UNKNOWN, PrimarySim.resolve(sims, 7))
    }

    /** 空列表（没权限 / 读卡失败）：同样返回 -1。 */
    @Test
    fun emptyListReturnsUnknown() {
        assertEquals(PrimarySim.UNKNOWN, PrimarySim.resolve(emptyList(), 10))
    }
}
