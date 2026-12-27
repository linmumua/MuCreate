package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.model.RotationDrive
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 视觉转速映射的不变式（回归「创造马达轴恒慢」）。
 *
 * 旧实现把 ≥128 RPM 且 >64 RPM 的件硬钳到 64 RPM：128/160/256 RPM 全显示成 64 RPM（19.2°/tick），
 * 且 127 RPM 跨到 128 RPM 时反而骤降到 19.2°/tick —— 于是创造马达"不管调到多少都很慢"。
 *
 * 这里钉住修复后的两条规则：
 * 1. **默认上限内（≤ [SpinLayerDisplay.SAFE_VISUAL_RPM] = 256 RPM）视觉转速 = 实际转速**（与 RPM 成比例）；
 * 2. 超过软上限（服主把 max-rotation-speed 调过 256）后**严格单调递增**、渐近软上限，
 *    且 `interpolationTicksFor` 的单段角位移恒 < 180°（不混叠）。
 *
 * 若把硬钳（`rateScale = 64/rpm`）改回来，`默认上限内成比例`、`超过128不再固定64`、
 * `不同RPM的实测视觉角速度成比例` 三条都会变红。
 */
class SpinLayerVisualCapTest {

    private val eps = 1.0e-9

    /** 旧行为会把高转速钳到 64；这里断言默认处理范围内**按真实转速**显示。 */
    @Test
    fun `默认上限内视觉转速与实际转速成比例`() {
        // 逐档：视觉转速必须逐位等于实际转速，rateScale 恒为 1（不降速）。
        for (rpm in listOf(1.0, 4.0, 8.0, 16.0, 32.0, 64.0, 100.0, 127.0, 128.0, 200.0, 256.0)) {
            assertEquals(rpm, SpinLayerDisplay.visualRpmFor(rpm), 1.0e-9, "rpm=$rpm 视觉转速应等于实际转速")
            assertEquals(1.0, SpinLayerDisplay.visualRateScaleFor(rpm, highSpeed = rpm >= 128.0), 0.0, "rpm=$rpm 不应降速")
        }
    }

    /** 128 / 256 RPM 绝不能被钳成同一个 64 RPM（旧 bug 的核心）。 */
    @Test
    fun `超过128RPM不再被钳到固定64`() {
        assertTrue(abs(SpinLayerDisplay.visualRpmFor(128.0) - 64.0) > 1.0, "128 RPM 不该显示成 64 RPM")
        assertEquals(128.0, SpinLayerDisplay.visualRpmFor(128.0), 1.0e-9)
        assertEquals(256.0, SpinLayerDisplay.visualRpmFor(256.0), 1.0e-9)
        // 关键可区分性：更高的 RPM 必须显示得更快。
        assertTrue(
            SpinLayerDisplay.visualRpmFor(256.0) > SpinLayerDisplay.visualRpmFor(200.0) + 1.0,
            "256 RPM 视觉转速必须明显高于 200 RPM（旧实现两者都是 64）",
        )
        assertTrue(
            SpinLayerDisplay.visualRpmFor(128.0) > SpinLayerDisplay.visualRpmFor(127.0),
            "127→128 RPM 必须变快而不是骤降",
        )
    }

    /** 全范围严格单调递增（不同转速能明显区分；极端高转速只要求非递减且有界）。 */
    @Test
    fun `视觉转速随实际转速严格单调递增`() {
        // 现实范围（覆盖默认上限及常见调高后的 max-rotation-speed）内逐 1 RPM 严格递增。
        var prev = 0.0
        var rpm = 1.0
        while (rpm <= 512.0) {
            val v = SpinLayerDisplay.visualRpmFor(rpm)
            assertTrue(v > prev + 1.0e-9, "visualRpmFor 必须严格递增：rpm=$rpm -> $v（上一个 $prev）")
            prev = v
            rpm += 1.0
        }
        // 极端高转速（远超任何实际配置）只要求非递减且被软上限压住（浮点饱和属预期）。
        var prevHigh = SpinLayerDisplay.visualRpmFor(512.0)
        var r = 520.0
        while (r <= 4096.0) {
            val v = SpinLayerDisplay.visualRpmFor(r)
            assertTrue(v >= prevHigh - 1.0e-9, "极端高转速应非递减：rpm=$r -> $v（上一个 $prevHigh）")
            assertTrue(v <= SpinLayerDisplay.MAX_VISUAL_RPM + 1.0e-6, "视觉转速不得超过软上限：rpm=$r -> $v")
            prevHigh = v
            r += 20.0
        }
    }

    /** 软上限之后仍单调、被压住且绝不混叠：单段角位移恒 < 180°。 */
    @Test
    fun `软上限后仍单调且单段角位移小于180度`() {
        assertTrue(SpinLayerDisplay.visualRpmFor(100000.0) < SpinLayerDisplay.MAX_VISUAL_RPM + 1.0e-6)
        for (rpm in listOf(256.0, 300.0, 400.0, 512.0, 1024.0, 100000.0)) {
            val v = SpinLayerDisplay.visualRpmFor(rpm)
            assertTrue(v < 180.0 / 0.3 / 2.0 + 1.0e-6, "visualRpmFor($rpm)=$v 超过 interp=2 的混叠上限(≈300 RPM)")
            val ticks = SpinLayerDisplay.interpolationTicksFor(v)
            val segment = ticks * 0.3 * v
            assertTrue(segment < 180.0, "rpm=$rpm 视觉 $v 单段 ${segment}° 必须 < 180°")
        }
    }

    /** 在 SAFE_VISUAL_RPM 处 C1 连续：不产生可见跳变。 */
    @Test
    fun `直通段与压缩段在阈值处连续`() {
        assertEquals(256.0, SpinLayerDisplay.visualRpmFor(256.0), 1.0e-9)
        assertEquals(256.0 + 1.0e-4, SpinLayerDisplay.visualRpmFor(256.0 + 1.0e-4), 1.0e-3)
        // 导数在阈值附近接近 1（limiting slope）
        val slopeNear = (SpinLayerDisplay.visualRpmFor(256.0 + 1e-3) - SpinLayerDisplay.visualRpmFor(256.0)) / 1e-3
        assertTrue(abs(slopeNear - 1.0) < 1.0e-2, "阈值右侧斜率应≈1，实际 $slopeNear")
    }

    /** 非法 / 停转输入不降速。 */
    @Test
    fun `非法输入与停转不降速`() {
        assertEquals(1.0, SpinLayerDisplay.visualRateScaleFor(0.0, highSpeed = true), 0.0)
        assertEquals(1.0, SpinLayerDisplay.visualRateScaleFor(Double.NaN, highSpeed = true), 0.0)
        assertEquals(1.0, SpinLayerDisplay.visualRateScaleFor(-32.0, highSpeed = true), 0.0)
    }

    /** 降速（rateScale<1）只缩放角速度分量，phase/offset 常量保持不变（Drive 契约）。 */
    @Test
    fun `视觉降速只缩放角速度不改相位与补偿`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        clock.retime(RotationDrive.rateOf(128.0 / 30.0), 0.0) // 38.4°/tick
        val drive = RotationDrive.Drive(clock, ratio = 1.0, phase = 22.5, offset = 10.0)
        // t=10：clock 角度 384°，raw = 384 + 22.5 + 10 = 416.5。
        assertEquals(416.5, drive.rawAngleAt(10.0), 1e-6)
        // scale=0.5：只把 384 半减为 192，常量 32.5 不变 → 224.5。
        assertEquals(224.5, drive.scaledRawAngleAt(10.0, 0.5), 1e-6)
        // scale=1 必须逐字等于原值（快路径）。
        assertEquals(drive.rawAngleAt(10.0), drive.scaledRawAngleAt(10.0, 1.0), 0.0)
    }

    /**
     * 端到端回归：直接驱动 `advanceAngle`（与生产 `computeUpdate` 同一路径，含节流/前视/gate），
     * 实测下发角速度。断言与 RPM 成比例（0.3°/tick/RPM）且严格递增。
     *
     * 旧实现（高转速 rateScale=64/rpm）会让 128/192/256 RPM 实测角速度全部等于 19.2°/tick，
     * 使下面两条断言同时失败。
     */
    @Test
    fun `不同RPM的实测视觉角速度与RPM成比例且递增`() {
        fun measureRate(rpm: Double): Double {
            val clock = RotationDrive.Clock(0.0, 0.0)
            clock.retime(RotationDrive.rateOf(rpm / 30.0), 0.0) // 真实转速
            val drive = RotationDrive.Drive(clock, ratio = 1.0, phase = 0.0)
            val state = SpinLayerTicker.AngleState()
            val highSpeed = rpm >= 128.0
            val rateScale = SpinLayerDisplay.visualRateScaleFor(rpm, highSpeed)
            var firstTick = -1L
            var firstAngle = 0.0
            var lastTick = -1L
            var lastAngle = 0.0
            for (i in 0..600) {
                val a = SpinLayerTicker.advanceAngle(
                    state = state,
                    drive = drive,
                    multiplier = (rpm / 30.0).toFloat(),
                    phase = 0.0,
                    now = i.toDouble(),
                    lodFactor = 1,
                    label = "reg",
                    rateScale = rateScale,
                )
                if (a != null) {
                    if (firstTick < 0 && i >= 100) { firstTick = i.toLong(); firstAngle = a }
                    lastTick = i.toLong(); lastAngle = a
                }
            }
            assertTrue(firstTick in 0..599 && lastTick > firstTick, "rpm=$rpm 采样不足")
            return (lastAngle - firstAngle) / (lastTick - firstTick).toDouble()
        }

        val rpms = listOf(16.0, 32.0, 64.0, 128.0, 192.0, 256.0)
        val rates = rpms.map { measureRate(it) }
        for ((rpm, rate) in rpms.zip(rates)) {
            val expected = 0.3 * rpm // 30 RPM = 9°/tick ⇒ 0.3°/tick per RPM
            assertEquals(expected, rate, expected * 0.05 + 0.1, "rpm=$rpm 实测视觉角速度 $rate°/tick 应≈$expected")
        }
        for (i in 1 until rates.size) {
            assertTrue(
                rates[i] > rates[i - 1] + 1.0e-6,
                "视觉角速度必须随 RPM 递增：${rpms[i - 1]}RPM=${rates[i - 1]}°/tick < ${rpms[i]}RPM=${rates[i]}°/tick",
            )
        }
    }

    /** 改前 / 改后每秒包数表（如实记录取舍）：默认上限内高转速用 1 tick 间隔即 20 包/秒。 */
    @Test
    fun `默认上限内高转速的更新间隔`() {
        // 256 RPM：interp=2，间隔=1 tick，逐 tick 下发（20 包/秒）——换来"看到即真实转速"。
        assertEquals(2, SpinLayerDisplay.interpolationTicksFor(256.0))
        assertEquals(1L, SpinLayerDisplay.updateIntervalTicksFor(256.0))
        // 128 RPM：interp=3，间隔=1。
        assertEquals(1L, SpinLayerDisplay.updateIntervalTicksFor(128.0))
    }
}
