package com.linmumua.mucreate.rotation.display

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 旋转层减包手段的不变式。
 *
 * 每条都对应一个"改错就会卡顿或漏发"的点：
 * - 角度死区必须以**上次已发**为基准，否则微小增量永远被吞掉，极低速件看起来不动；
 * - 插值时长变化时必须重发，否则前视量与客户端插值时长错位；
 * - 批量分段必须把同一 Folia section 内的方块归到一组，且负坐标向下取整；
 * - 更新间隔必须 ≤ 插值时长 / 2，保留抖动余量，单段角位移 < 180°。
 */
class SpinLayerPacketBudgetTest {

    @Test
    fun `首次写入永不跳过`() {
        assertFalse(SpinLayerTicker.shouldSkipAngleWrite(Double.NaN, 10.0, -1, 6))
    }

    @Test
    fun `死区内且插值时长不变时跳过`() {
        assertTrue(SpinLayerTicker.shouldSkipAngleWrite(100.0, 100.2, 6, 6))
        assertTrue(SpinLayerTicker.shouldSkipAngleWrite(100.0, 99.8, 6, 6))
    }

    @Test
    fun `达到死区阈值必须发出`() {
        assertFalse(SpinLayerTicker.shouldSkipAngleWrite(100.0, 100.0 + SpinLayerTicker.ANGLE_SKIP_DEGREES, 6, 6))
        assertFalse(SpinLayerTicker.shouldSkipAngleWrite(100.0, 101.0, 6, 6))
    }

    @Test
    fun `插值时长变化时即使角度不变也必须重发`() {
        assertFalse(SpinLayerTicker.shouldSkipAngleWrite(100.0, 100.0, 6, 4))
    }

    /**
     * 模拟 0.1 RPM（每 tick 0.03°）连续 100 tick、每 3 tick 一次更新：
     * 以"上次已发"为基准时，累计误差恒 < 0.25° 且最终会发出若干次；
     * 若实现改成和"上次算出"比较，每次增量 0.09° 永远 < 0.25°，发送次数会是 1。
     */
    @Test
    fun `极低速下被跳过的增量会累积并最终发出`() {
        var lastSent = Double.NaN
        var sends = 0
        for (step in 0 until 34) {
            val angle = step * 3 * 0.03
            if (!SpinLayerTicker.shouldSkipAngleWrite(lastSent, angle, 6, 6)) {
                lastSent = angle
                sends++
            }
            assertTrue(angle - lastSent < SpinLayerTicker.ANGLE_SKIP_DEGREES)
        }
        assertTrue(sends >= 3, "累计角 2.97° 至少应发出 3 次，实际 $sends")
        assertTrue(sends < 34, "死区应吞掉部分更新，实际 $sends")
    }

    @Test
    fun `同一 4x4 区块方格归入同一分段`() {
        val a = SpinLayerTicker.sectionKeyOf("w", 0, 0)
        val b = SpinLayerTicker.sectionKeyOf("w", SpinLayerTicker.SECTION_SIZE_CHUNKS * 16 - 1, 63)
        assertEquals(a, b)
        assertNotEquals(a, SpinLayerTicker.sectionKeyOf("w", SpinLayerTicker.SECTION_SIZE_CHUNKS * 16, 0))
        assertNotEquals(a, SpinLayerTicker.sectionKeyOf("other", 0, 0))
    }

    @Test
    fun `负坐标向下取整不与正侧合并`() {
        assertNotEquals(SpinLayerTicker.sectionKeyOf("w", -1, 0), SpinLayerTicker.sectionKeyOf("w", 0, 0))
        assertEquals(SpinLayerTicker.sectionKeyOf("w", -1, 0), SpinLayerTicker.sectionKeyOf("w", -64, 0))
    }

    /** 分段不能大于 Folia 默认 section（16 区块），否则一批会跨 region。 */
    @Test
    fun `分段大小能整除 Folia 默认 section`() {
        assertTrue(SpinLayerTicker.SECTION_SIZE_CHUNKS <= 16)
        assertEquals(0, 16 % SpinLayerTicker.SECTION_SIZE_CHUNKS)
    }

    @Test
    fun `可见半径边界为 32 格且与实体 viewRange 同源`() {
        assertTrue(SpinLayerTicker.withinViewRange(32.0, 0.0, 0.0))
        assertFalse(SpinLayerTicker.withinViewRange(32.01, 0.0, 0.0))
        assertEquals(32.0, SpinLayerDisplay.VIEW_RADIUS_BLOCKS)
        // 原版 viewRange 1.0 = 64 格；倍率若不跟着半径走，客户端会渲染 ticker 已停更的层（静止不转）。
        assertEquals(0.5f, SpinLayerDisplay.VIEW_RANGE_MULTIPLIER)
    }

    @Test
    fun `LOD 档位 近 16 格内 x1 中 16 到 32 x2 远 x4`() {
        assertEquals(1, SpinLayerTicker.lodFactorFor(0.0))
        assertEquals(1, SpinLayerTicker.lodFactorFor(15.99 * 15.99))
        assertEquals(2, SpinLayerTicker.lodFactorFor(16.0 * 16.0))
        assertEquals(2, SpinLayerTicker.lodFactorFor(31.99 * 31.99))
        assertEquals(4, SpinLayerTicker.lodFactorFor(32.0 * 32.0))
        assertEquals(4, SpinLayerTicker.lodFactorFor(63.0 * 63.0))
        assertEquals(1, SpinLayerTicker.lodFactorFor(Double.POSITIVE_INFINITY))
    }

    /** 近档必须逐位等于无 LOD 的基础值：近处观感是硬约束。 */
    @Test
    fun `近档 LOD 不改变插值时长`() {
        var rpm = 0.5
        while (rpm <= 256.0) {
            assertEquals(
                SpinLayerDisplay.interpolationTicksFor(rpm),
                SpinLayerTicker.lodInterpolationTicksFor(rpm, 1),
                "rpm=$rpm",
            )
            rpm += 0.5
        }
    }

    /**
     * 远档放大间隔后单段角位移同倍变大；必须仍 < 180°，且 LOD 只能放大不能缩短。
     * 若实现去掉角度上限，32 RPM ×4 = 60 tick → 576°，此测试必然失败。
     */
    @Test
    fun `LOD 放大后单段仍小于 180 度且不短于基础值`() {
        for (factor in listOf(2, 4)) {
            var rpm = 0.5
            while (rpm <= 256.0) {
                val base = SpinLayerDisplay.interpolationTicksFor(rpm)
                val lod = SpinLayerTicker.lodInterpolationTicksFor(rpm, factor)
                assertTrue(lod >= base, "rpm=$rpm x$factor lod=$lod < base=$base")
                assertTrue(lod <= SpinLayerTicker.LOD_MAX_INTERPOLATION_TICKS, "rpm=$rpm x$factor lod=$lod")
                assertTrue(lod * 0.3 * rpm < 180.0, "rpm=$rpm x$factor 单段 ${lod * 0.3 * rpm}°")
                assertTrue((lod / 2).coerceAtLeast(1) * 2 <= lod, "rpm=$rpm x$factor 间隔余量")
                rpm += 0.5
            }
        }
    }

    @Test
    fun `LOD 典型值`() {
        assertEquals(120, SpinLayerTicker.lodInterpolationTicksFor(4.0, 4), "4 RPM 远档受 120 tick 时长上限")
        assertEquals(17, SpinLayerTicker.lodInterpolationTicksFor(32.0, 2), "32 RPM 中档受 170° 角度上限")
        assertEquals(4, SpinLayerTicker.lodInterpolationTicksFor(128.0, 2))
        assertEquals(2, SpinLayerTicker.lodInterpolationTicksFor(256.0, 4), "256 RPM 已到角度极限，不再放大")
    }

    /** 玩家快照周期不能长到让走进视野的玩家明显看到"先静止再转"。 */
    @Test
    fun `玩家快照周期不超过半秒`() {
        assertTrue(SpinLayerTicker.VIEWER_SNAPSHOT_PERIOD_TICKS in 1..10)
    }

    /** 全转速段：更新间隔 ≤ 插值时长 / 2，单段角位移 < 180°。 */
    @Test
    fun `更新间隔保留两倍插值余量且单段不超过 180 度`() {
        var rpm = 0.5
        while (rpm <= 256.0) {
            val interval = SpinLayerDisplay.updateIntervalTicksFor(rpm)
            val duration = SpinLayerDisplay.interpolationTicksFor(rpm)
            assertTrue(interval * 2 <= duration, "rpm=$rpm interval=$interval duration=$duration")
            assertTrue(duration * 0.3 * rpm < 180.0, "rpm=$rpm 单段 ${duration * 0.3 * rpm}°")
            rpm += 0.5
        }
    }
}
