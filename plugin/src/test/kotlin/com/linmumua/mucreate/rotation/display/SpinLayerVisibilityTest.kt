package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.model.TrackerRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 视锥剔除与高速解耦阈值的纯函数回归。
 *
 * 为什么要钉：视锥判定决定"看不见的层停止算角度与发包"，判错的后果不对称——
 * 把看得见的判成看不见 = 玩家看到齿轮不转（硬错误）；反之只是多发包。所以测试同时钉
 * "背后远处必须剔除"（省包的意义）与"近身 / 视野边缘必须保留"（不能冻住可见件）。
 *
 * ## 改坏哪一行会变红
 * - `withinViewCone` 去掉近身豁免 `distSq <= NEAR²` → `近身背后仍算可见` 变红；
 * - 把 `dot >= VIEW_CONE_COS * sqrt(distSq)` 的 `>=` 改成 `>` 0 或丢掉 sqrt → 边缘 / 侧方用例变红；
 * - `VIEW_CONE_COS` 写成 cos(80°) 等更窄角 → `正侧方 90° 仍算可见` 变红；
 * - `isHighSpeedMultiplier` 的 `>=` 写成 `>` → `阈值恰好 128 RPM 进入高速档` 变红；
 * - 阈值常量改离 128 RPM（如改回旧的 240 RPM = 8.0）→ 阈值用例变红。
 */
class SpinLayerVisibilityTest {

    // 玩家看向 +X（单位向量）。
    private val lx = 1.0
    private val ly = 0.0
    private val lz = 0.0

    @Test
    fun `正前方远处可见`() {
        assertTrue(SpinLayerTicker.withinViewCone(30.0, 0.0, 0.0, lx, ly, lz))
    }

    @Test
    fun `正后方远处被剔除`() {
        assertFalse(SpinLayerTicker.withinViewCone(-30.0, 0.0, 0.0, lx, ly, lz))
    }

    @Test
    fun `近身背后仍算可见`() {
        // 大件中心在背后、边缘可能在屏幕里；近处转身最快，必须豁免。
        assertTrue(SpinLayerTicker.withinViewCone(-3.0, 0.0, 0.0, lx, ly, lz))
        assertFalse(SpinLayerTicker.withinViewCone(-4.5, 0.0, 0.0, lx, ly, lz))
    }

    @Test
    fun `正侧方 90 度仍算可见`() {
        // 宽屏对角视角 + 转头余量：90° 必须保留，否则斜着走时侧前方的件会冻住。
        assertTrue(SpinLayerTicker.withinViewCone(0.0, 0.0, 20.0, lx, ly, lz))
    }

    @Test
    fun `视锥边界在 100 度`() {
        fun at(deg: Double): Boolean {
            val r = Math.toRadians(deg)
            return SpinLayerTicker.withinViewCone(20.0 * Math.cos(r), 0.0, 20.0 * Math.sin(r), lx, ly, lz)
        }
        assertTrue(at(99.0), "99° 应在视锥内")
        assertFalse(at(101.0), "101° 应在视锥外")
    }

    @Test
    fun `阈值恰好 128 RPM 进入高速档`() {
        // 阈值 = 128 RPM = 128/30 倍率。改回旧的 240 RPM(8.0) 时下面两条 assertTrue 都会变红。
        assertEquals(128.0 / 30.0, TrackerRegistry.HIGH_SPEED_DECOUPLE_MULTIPLIER, 0.0)
        // 恰好 128 RPM 必须命中（判据用 >=）。
        assertTrue(TrackerRegistry.isHighSpeedMultiplier(128.0 / 30.0), "恰好 128 RPM 必须进入高速档")
        // 单精度存储的 128 RPM（float(128/30) 略大于理论值）也必须命中，防止现场漏判。
        assertTrue(
            TrackerRegistry.isHighSpeedMultiplier((128.0 / 30.0).toFloat().toDouble()),
            "单精度存储的 128 RPM 必须命中",
        )
        // 128 RPM 以上（256 RPM = 8.533）也在高速档。
        assertTrue(TrackerRegistry.isHighSpeedMultiplier(256.0 / 30.0))
        // 127 RPM 及以下不在高速档（0.033 倍率差 >> 容差）。
        assertFalse(TrackerRegistry.isHighSpeedMultiplier(127.0 / 30.0), "127 RPM 不应进入高速档")
        assertFalse(TrackerRegistry.isHighSpeedMultiplier(64.0 / 30.0))
        assertFalse(TrackerRegistry.isHighSpeedMultiplier(0.0))
    }
}
