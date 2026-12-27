package com.linmumua.mucreate.windmill

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 风车帆采样窗口的**客户端行为**回归：直接按 vanilla `Display` 的插值模型逐 tick 播放，
 * 量测"渲染点偏离圆周"的程度，并用**生产函数**（[WindmillSailRender.sampleIntervalFor] /
 * [WindmillSailRender.interpolationFor]）当输入 —— 不是对策略函数自证。
 *
 * ## 客户端模型（server-26.3 反编译，`.tmp_r19_display/Display.java`）
 *
 * ```java
 * // Display#createInterpolatedRenderState
 * Transformation currentTransform = previousState.transformation.get(progress);
 * new TransformationInterpolator(currentTransform, Display.createTransformation(entityData))
 * // Display#calculateInterpolationProgress
 * progress = clamp(inverseLerp(tickCount - interpolationStartClientTick + partial, 0, duration))
 * // Display$TransformationInterpolator#get
 * progress >= 1 ? current : previous.slerp(current, progress)
 * ```
 *
 * 三条要点，本测试逐条照它们推进：
 *
 * 1. **起点是"当前渲染值"**，不是上一帧的目标 —— 新包到达时客户端把自己正在显示的那个
 *    姿态当成起点，再向新目标补 `duration`。
 * 2. **跨度是 `duration`**，不是采样间隔。
 * 3. 因此 `duration > interval` 时，客户端每次补不完就**重新定目标**，渲染点落成
 *    多个圆周点的凸组合 —— 向心塌陷远大于单段弦高（实测约 8~9 倍）。
 *
 * ## 这个文件证明什么
 *
 * - 窗口 = 间隔（同源，父裁决的方案 A）时，实测径向偏差与闸门公式
 *   `r(1 − cos(Δθ/2))` **逐位吻合**，且都 ≤ 1/16 格（1 个模型像素）；
 * - 窗口 = 2 × 间隔时，实测偏差**超过**容差（同一个 r=8 / 16 RPM 场景：0.45 px → 3.9 px），
 *   所以"给抖动留 2 倍余量"这个看似稳妥的写法会真的把误差放上屏幕；
 * - r=24 / 16 RPM 必须回退到每 tick 提交（同源下 2 tick 就超容差）。
 *
 * ## 不证明什么
 *
 * 不产生任何网络/字节收益数字。降频的收益必须实机用 `VirtualDiagnostics` 计数。
 *
 * @author linmumua
 */
class WindmillSailClientInterpolationTest {

    /** 允许的径向偏差（格）：1 个模型像素，与 [com.linmumua.mucreate.rotation.display.AnimationSampleBudget] 同一口径。 */
    private val tolerance = 1.0 / 16.0

    private fun degPerTick(rpm: Int): Double = WindmillRenderPlan.degreesPerTick(rpm.toDouble())

    /**
     * 按 vanilla 模型播放 [ticks] 个 tick，返回**最大径向偏差**（渲染点到圆周的距离，格）。
     *
     * @param interval 采样间隔（帧到达间隔，tick）
     * @param duration 客户端插值窗口（`Display#interpolationDuration`）
     */
    private fun playRadialDeviation(
        radius: Double,
        ratePerTick: Double,
        interval: Long,
        duration: Long,
        ticks: Int = 4_000,
    ): Double {
        var startX = radius
        var startY = 0.0
        var targetX = radius
        var targetY = 0.0
        var startTick = 0L
        var nextPacket = 0L
        var maxDeviation = 0.0
        for (t in 0 until ticks.toLong()) {
            if (t >= nextPacket) {
                // progress 用**旧**窗口归一化（Display.calculateInterpolationProgress）
                val progressNow = progressOf(t - startTick, duration)
                // 起点 = 当前渲染值（Display#createInterpolatedRenderState 的 currentTransform）
                startX = startX + (targetX - startX) * progressNow
                startY = startY + (targetY - startY) * progressNow
                // 目标 = 这一帧采到的真实角度（无前视：tick = t）
                val angle = Math.toRadians(ratePerTick * t)
                targetX = radius * cos(angle)
                targetY = radius * sin(angle)
                startTick = t
                nextPacket = t + interval
            }
            val progress = progressOf(t - startTick, duration)
            val x = startX + (targetX - startX) * progress
            val y = startY + (targetY - startY) * progress
            maxDeviation = maxOf(maxDeviation, abs(radius - hypot(x, y)))
        }
        return maxDeviation
    }

    /** `clamp(inverseLerp(ticksSinceUpdate, 0, duration))`；duration ≤ 0 时恒为 1。 */
    private fun progressOf(ticksSinceUpdate: Long, duration: Long): Double {
        if (duration <= 0L) return 1.0
        return (ticksSinceUpdate.toDouble() / duration.toDouble()).coerceIn(0.0, 1.0)
    }

    // ------------------------------------------------------------------ 同源：公式与实测必须吻合

    @Test
    fun `r8 十六RPM 同源窗口 实测偏差等于弦高公式`() {
        val radius = 8.0
        val rate = degPerTick(16)
        val interval = WindmillSailRender.sampleIntervalFor(rate, radius)
        assertEquals(2L, interval, "r=8 / 16 RPM 应当降到 2 tick（弦高允许）")

        val duration = WindmillSailRender.interpolationFor(interval).toLong()
        assertEquals(interval, duration, "窗口必须与间隔同源（父裁决方案 A）")

        val measured = playRadialDeviation(radius, rate, interval, duration)
        val formula = radius * (1 - cos(Math.toRadians(rate * interval) / 2))
        assertEquals(formula, measured, 1e-9, "同源窗口下实测偏差必须等于 r(1-cos(Δθ/2))")
        assertTrue(measured <= tolerance, "实测 $measured 格必须 ≤ 1 个模型像素")
    }

    @Test
    fun `r8 二RPM 同源窗口 实测偏差等于弦高公式`() {
        val radius = 8.0
        val rate = degPerTick(2)
        val interval = WindmillSailRender.sampleIntervalFor(rate, radius)
        assertEquals(4L, interval, "低速小结构吃满跟手性上限")

        val duration = WindmillSailRender.interpolationFor(interval).toLong()
        val measured = playRadialDeviation(radius, rate, interval, duration)
        val formula = radius * (1 - cos(Math.toRadians(rate * interval) / 2))
        assertEquals(formula, measured, 1e-9)
        assertTrue(measured <= tolerance)
    }

    // ------------------------------------------------------------------ 对照：2 倍窗口为什么坏

    @Test
    fun `两倍窗口会让偏差超出容差 这不是余量而是可见误差`() {
        val radius = 8.0
        val rate = degPerTick(16)
        val interval = WindmillSailRender.sampleIntervalFor(rate, radius) // 2
        val doubled = interval * 2

        val sameSource = playRadialDeviation(radius, rate, interval, interval)
        val doubleWindow = playRadialDeviation(radius, rate, interval, doubled)

        assertTrue(sameSource <= tolerance, "同源 $sameSource 应当合格")
        assertTrue(doubleWindow > tolerance, "2 倍窗口 $doubleWindow 必须超容差（0.0625 格）")
        // 差距必须显著：这不是"稍微差一点"，而是把误差放大一个数量级
        assertTrue(
            doubleWindow > sameSource * 5,
            "2 倍窗口的偏差应比同源大数倍（同源=$sameSource，2倍=$doubleWindow）",
        )
    }

    // ------------------------------------------------------------------ 大半径：必须回退

    @Test
    fun `r24 十六RPM 必须回退到每tick`() {
        val radius = 24.0
        val rate = degPerTick(16)
        val interval = WindmillSailRender.sampleIntervalFor(rate, radius)
        assertEquals(1L, interval, "大半径 + 高速：2 tick 就超容差，必须回退")

        // 若真按 2 tick 跑，实测偏差必须能证明它不合格（否则回退没有依据）
        val twoTick = playRadialDeviation(radius, rate, 2L, WindmillSailRender.interpolationFor(2L).toLong())
        assertTrue(twoTick > tolerance, "2 tick / r=24 的实测偏差 $twoTick 必须超容差")

        // 每 tick 提交时进度恒为 0（帧间无插值），渲染点始终在圆周上
        val oneTick = playRadialDeviation(radius, rate, 1L, WindmillSailRender.interpolationFor(1L).toLong())
        assertEquals(0.0, oneTick, 1e-12, "每 tick 提交时没有插值跨度，偏差必须为 0")
    }

    @Test
    fun `窗口恒等于间隔 不得大于`() {
        // 这条是"同源"本身的不变式：任何人都不能把窗口悄悄放大而不重算闸门
        for (interval in 1L..8L) {
            assertEquals(interval.toInt(), WindmillSailRender.interpolationFor(interval))
        }
        // 保护 0 / 负数不会把窗口压成 0（duration ≤ 0 在 vanilla 里等于"不插值"，会变成硬跳）
        assertTrue(WindmillSailRender.interpolationFor(0L) >= 1)
    }
}
