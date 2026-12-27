package com.linmumua.mucreate.preview

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 呼吸动画曲线的回归测试。
 *
 * 锁的是需求里最容易"看起来差不多、实际不对"的四个点：
 * 1. 缩放必须严格落在 0.8 ~ 0.9 之间（越界会让预览比实物大，起不到"幽灵"的区分作用）；
 * 2. 一个周期必须回到起点（否则长时间预览会越来越小/越来越大）；
 * 3. 0 / 半周期 / 整周期三个特征点的值（0.85 / 0.9 / 0.85 / 0.8）；
 * 4. 曲线连续（相邻采样不跳变，肉眼看不到"台阶"）。
 *
 * 这些都是纯函数，不需要起服务器。
 *
 * @author linmumua
 */
class PreviewAnimationTest {

    @Test
    fun `缩放始终在 0_8 到 0_9 之间`() {
        for (t in 0L until 2_000L step 5L) {
            val scale = PreviewAnimation.scaleAt(t)
            assertTrue(
                scale >= PreviewAnimation.MIN_SCALE - 1.0e-5f &&
                    scale <= PreviewAnimation.MAX_SCALE + 1.0e-5f,
                "t=$t 的缩放 $scale 越界（应在 0.8 ~ 0.9）",
            )
        }
    }

    @Test
    fun `特征点取值符合 0_85 基准与 0_05 振幅`() {
        // t=0 → sin(0)=0 → 0.85
        assertEquals(0.85f, PreviewAnimation.scaleAt(0L), 1.0e-5f)
        // t=500ms（1/4 周期）→ sin(π/2)=1 → 0.90
        assertEquals(0.90f, PreviewAnimation.scaleAt(500L), 1.0e-5f)
        // t=1000ms（半周期）→ sin(π)=0 → 0.85
        assertEquals(0.85f, PreviewAnimation.scaleAt(1_000L), 1.0e-5f)
        // t=1500ms（3/4 周期）→ sin(3π/2)=-1 → 0.80
        assertEquals(0.80f, PreviewAnimation.scaleAt(1_500L), 1.0e-5f)
    }

    @Test
    fun `周期为 2 秒且首尾相接`() {
        for (t in 0L until 2_000L step 50L) {
            val a = PreviewAnimation.scaleAt(t)
            val b = PreviewAnimation.scaleAt(t + PreviewAnimation.PERIOD_MILLIS)
            assertEquals(a, b, 1.0e-5f, "t=$t 与下一周期同相位应完全一致")
        }
    }

    @Test
    fun `曲线连续无跳变`() {
        var previous = PreviewAnimation.scaleAt(0L)
        for (t in 10L until 2_000L step 10L) {
            val current = PreviewAnimation.scaleAt(t)
            // 10ms 内最多变化 2π*0.05*10/2000 ≈ 0.0016，留 0.01 的余量
            assertTrue(
                abs(current - previous) < 0.01f,
                "t=$t 处缩放从 $previous 跳到 $current，曲线不连续",
            )
            previous = current
        }
    }
}
