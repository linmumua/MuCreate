package com.linmumua.mucreate.rotation.display

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 旋转层与运动层共用的时间口径（[TickClock]）。
 *
 * 这组测试锁的是**为什么**必须共用一套：
 * - 前视量必须等于插值窗口：目标取"未来的某一刻"，客户端补间终点才落在那一刻；
 *   两者不一致时客户端永远在追过时的目标（运动层原来就在 `now` 采样却给 3 tick 插值）；
 * - 单段角位移必须 < 180°：四元数插值走最短弧，≥180° 时客户端判不出转向，
 *   高速半轴会**反向**转一下（这就是"高速下板条箱内部反向/抽搐"这类现象的数值根因之一）；
 * - 旋转层的既有数值关系不能被这次统一改动动到：`lodFactor = 1` 时必须逐位等于基准值。
 *
 * @author linmumua
 */
class TickClockTest {

    @Test
    fun `旋转层 LOD 关闭时逐位等于基准插值`() {
        for (rpm in listOf(4.0, 8.0, 32.0, 64.0, 128.0, 256.0)) {
            assertEquals(
                SpinLayerDisplay.interpolationTicksFor(rpm),
                TickClock.foresightTicksFor(rpm, 1),
                "rpm=$rpm 时 LOD=1 不能改变基准插值",
            )
        }
    }

    @Test
    fun `LOD 只能放大不能缩短`() {
        for (rpm in listOf(4.0, 32.0, 128.0, 256.0)) {
            val base = SpinLayerDisplay.interpolationTicksFor(rpm)
            for (factor in listOf(1, 2, 4)) {
                val foresight = TickClock.foresightTicksFor(rpm, factor)
                assertTrue(foresight >= base, "rpm=$rpm ×$factor 前视量 $foresight 不应小于基准 $base")
                assertTrue(
                    TickClock.segmentSafe(rpm, foresight),
                    "rpm=$rpm ×$factor 前视 $foresight tick 的单段角位移必须仍在安全线内",
                )
            }
        }
    }

    @Test
    fun `更新间隔恒为前视量的一半且至少一 tick`() {
        assertEquals(30L, TickClock.updateIntervalTicks(60))
        assertEquals(7L, TickClock.updateIntervalTicks(15))
        assertEquals(1L, TickClock.updateIntervalTicks(2))
        assertEquals(1L, TickClock.updateIntervalTicks(1))
        assertEquals(1L, TickClock.updateIntervalTicks(0))
    }

    @Test
    fun `分桶按全局 tick 取整不会同 tick 重复触发`() {
        // 同一个桶内多次调用必须得到同一个 bucket（同间隔的层才能对齐同一 tick 下发）
        assertEquals(TickClock.bucketOf(100.0, 7), TickClock.bucketOf(103.0, 7))
        assertTrue(TickClock.bucketOf(107.0, 7) > TickClock.bucketOf(103.0, 7))
        // 间隔 0 不能除零
        assertEquals(TickClock.bucketOf(5.0, 0), TickClock.bucketOf(5.0, 1))
    }

    @Test
    fun `目标时刻等于 now 加前视量`() {
        assertEquals(112.0, TickClock.targetTick(100.0, 12), 1e-9)
        assertEquals(100.0, TickClock.targetTick(100.0, 0), 1e-9)
    }

    @Test
    fun `运动层前视在默认上限内收窄到安全窗口`() {
        // 32 RPM = 9.6°/tick：3 tick 只有 28.8°，用满基准窗口
        assertEquals(3, TickClock.motionForesightTicks(32.0))
        // 256 RPM = 76.8°/tick：3 tick 会到 230.4°（> 180°，四元数反向），必须收到 2 tick
        assertEquals(2, TickClock.motionForesightTicks(256.0))
        assertTrue(TickClock.segmentSafe(256.0, TickClock.motionForesightTicks(256.0)))
        // 停转 / 非有限值退回基准窗口（停转不需要前视，但窗口要保持稳定）
        assertEquals(TickClock.MOTION_BASE_FORESIGHT_TICKS, TickClock.motionForesightTicks(0.0))
        assertEquals(TickClock.MOTION_BASE_FORESIGHT_TICKS, TickClock.motionForesightTicks(Double.NaN))
    }

    @Test
    fun `运动层前视不会低于两 tick`() {
        // 极高转速（远超默认 max-rotation-speed=256）时角度上限会比 2 更小，
        // 但窗口不能低于全局扫描周期，否则等于没有余量；剩下的一点由视觉降速兜底。
        assertEquals(TickClock.MOTION_MIN_FORESIGHT_TICKS, TickClock.motionForesightTicks(2000.0))
    }

    @Test
    fun `默认上限内视觉降速恒为一`() {
        for (rpm in listOf(1.0, 30.0, 128.0, 256.0)) {
            assertEquals(1.0, TickClock.visualRateScale(rpm, false), 1e-12, "rpm=$rpm 默认配置下不得降速")
        }
        // 停转/非法输入不改变倍率
        assertEquals(1.0, TickClock.visualRateScale(0.0, true), 1e-12)
        assertEquals(1.0, TickClock.visualRateScale(Double.NaN, true), 1e-12)
    }

    @Test
    fun `超界转速视觉降速单调且收敛到安全窗口`() {
        val scale512 = TickClock.visualRateScale(512.0, true)
        assertTrue(scale512 < 1.0, "超过 SAFE_VISUAL_RPM 必须降速")
        // 降速后的视觉转速仍要保持单调区分，并且单段角位移回到安全线内
        val visualRpm = 512.0 * scale512
        assertTrue(visualRpm > TickClock.visualRateScale(300.0, true) * 300.0, "更快必须仍显示更快")
        assertTrue(
            TickClock.segmentSafe(visualRpm, TickClock.motionForesightTicks(visualRpm)),
            "降速后视觉转速 $visualRpm 的单段角位移必须安全",
        )
    }

    @Test
    fun `单段角位移安全线是 180 度硬边界`() {
        // 170 是"算窗口时"的设计目标，180 才是物理硬边界（四元数正反歧义点）
        assertTrue(TickClock.segmentSafe(179.9 / 0.3 / 2, 2))
        assertFalse(TickClock.segmentSafe(180.0 / 0.3 / 2, 2))
        assertFalse(TickClock.segmentSafe(181.0 / 0.3 / 2, 2))
        // 停转没有角位移，永远安全
        assertTrue(TickClock.segmentSafe(0.0, 60))
        assertEquals(0.0, TickClock.segmentDegrees(0.0, 60), 1e-12)
        // 设计目标与硬边界的关系必须保持"目标 < 硬边界"（改任一常量都会让窗口算法失去余量）
        assertTrue(TickClock.MAX_SEGMENT_DEGREES < TickClock.HARD_SEGMENT_LIMIT)
    }
}
