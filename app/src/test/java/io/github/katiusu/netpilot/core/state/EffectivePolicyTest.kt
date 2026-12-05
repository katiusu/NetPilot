package io.github.katiusu.netpilot.core.state

import io.github.katiusu.netpilot.core.datacard.SimPolicy
import io.github.katiusu.netpilot.core.datacard.SimPolicyMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Effective.allowsQualityDowngrade] 的纯函数矩阵。
 *
 * 刻意不碰 Android：只构造 [SimPolicy]，让「未配置 = 默认允许」这条语义有回归保护 ——
 * 它一旦写回「未配置 = 跳过」，界面与执行侧就会重新分叉。
 */
class EffectivePolicyTest {

    private fun policy(
        mode: SimPolicyMode = SimPolicyMode.NETWORK_QUALITY,
        enabled: Boolean = true,
        customNetworkQuality: Boolean = true,
    ): SimPolicy = SimPolicy(
        subId = 1,
        slotIndex = 0,
        mode = mode,
        enabled = enabled,
        customNetworkQuality = customNetworkQuality,
    )

    /** 默认构造 = 未配置过的卡：必须允许降级（默认策略就是网络质量自动降级）。 */
    @Test
    fun defaultPolicyAllows() {
        assertTrue(Effective.allowsQualityDowngrade(SimPolicy(subId = 1, slotIndex = 0)))
    }

    /** 卡的总开关关掉：所有策略都不作用在这张卡上。 */
    @Test
    fun disabledPolicyDenies() {
        assertFalse(Effective.allowsQualityDowngrade(policy(enabled = false)))
    }

    /** 跟随系统：完全不动这张卡。 */
    @Test
    fun followSystemDenies() {
        assertFalse(
            Effective.allowsQualityDowngrade(policy(mode = SimPolicyMode.FOLLOW_SYSTEM)),
        )
    }

    /** 自定义模式但没勾「网络质量自动降级」：不允许。 */
    @Test
    fun customWithoutQualityDenies() {
        assertFalse(
            Effective.allowsQualityDowngrade(
                policy(mode = SimPolicyMode.CUSTOM, customNetworkQuality = false),
            ),
        )
    }

    /** 自定义模式勾了「网络质量自动降级」：允许。 */
    @Test
    fun customWithQualityAllows() {
        assertTrue(
            Effective.allowsQualityDowngrade(
                policy(mode = SimPolicyMode.CUSTOM, customNetworkQuality = true),
            ),
        )
    }
}
