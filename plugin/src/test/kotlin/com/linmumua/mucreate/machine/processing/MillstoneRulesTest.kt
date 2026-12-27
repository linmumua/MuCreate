package com.linmumua.mucreate.machine.processing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 石磨转速换算的单测。
 *
 * 业务原因：石磨的转速公式决定"玩家给石磨配多快的传动才合适"。
 * Create 6.0.10 `MillstoneBlockEntity.getProcessingSpeed()` 是
 * `clamp((int) |RPM| / 16, 1, 512)` —— **每 tick 扣 |RPM|/16 的计时量，最少 1**。
 * 曾经这里错用了 [ProcessingSpeed] 的统一近似（时长 ∝ 1/RPM，32 RPM 等于基准时长），
 * 结果是：小齿轮直驱（32 RPM）的石磨比原版**慢一倍**，而低转速时会被放大几十倍，
 * 玩家看到的是"石磨在转但半天不出东西"。这两条都必须被钉住。
 *
 * @author linmumua
 */
class MillstoneRulesTest {

    // ============================================== 每 tick 进度

    @Test
    fun `32 RPM 每 tick 扣 2 —— 小齿轮直驱的石磨比基准时长快一倍`() {
        // 业务原因：32 RPM 是单小齿轮 / 手摇曲柄的基准档，也是玩家最常搭的一档。
        // 上游 `(int) |32/16| = 2`，即基准 150 tick 的配方 75 tick 磨完。
        assertEquals(2, MillstoneRules.progressPerTick(32.0))
        assertEquals(75, MillstoneRules.durationTicks(150, 32.0))
    }

    @Test
    fun `低于 16 RPM 时进度夹到 1 —— 转速再低也不会更慢`() {
        // 业务原因：上游 `Mth.clamp(..., 1, 512)` 的下限是 1。
        // 若漏掉这个下限（或沿用 1/RPM 近似），1 RPM 会把 150 tick 的配方拖成 4800 tick，
        // 玩家无法区分"机器在慢慢磨"和"机器卡住了"。
        assertEquals(1, MillstoneRules.progressPerTick(1.0))
        assertEquals(1, MillstoneRules.progressPerTick(15.9))
        assertEquals(150, MillstoneRules.durationTicks(150, 1.0))
        assertEquals(150, MillstoneRules.durationTicks(150, 0.01))
    }

    @Test
    fun `转速按上游口径向下截断、不四舍五入`() {
        // 业务原因：上游是 `(int) Math.abs(speed / 16f)`，Java 的窄化转换向零截断。
        // 若改成 round，31.9 RPM 会得到 2 而不是 1，与原文逐 tick 行为差一倍进度。
        assertEquals(1, MillstoneRules.progressPerTick(31.9))
        assertEquals(2, MillstoneRules.progressPerTick(32.0))
        assertEquals(2, MillstoneRules.progressPerTick(47.9))
        assertEquals(3, MillstoneRules.progressPerTick(48.0))
    }

    @Test
    fun `转向不影响进度`() {
        // 业务原因：反转只是磨盘转反，照样该磨。
        assertEquals(MillstoneRules.progressPerTick(32.0), MillstoneRules.progressPerTick(-32.0))
        assertEquals(75, MillstoneRules.durationTicks(150, -32.0))
    }

    @Test
    fun `超高速被夹到 512 每 tick`() {
        // 业务原因：上游上限 512。不夹的话创造模式测试用的天文数字转速会让
        // 时长变成 0 或负数，进而把"每周期推进 10 tick"的进度直接判定完成。
        assertEquals(512, MillstoneRules.progressPerTick(1_000_000.0))
        assertEquals(1, MillstoneRules.durationTicks(150, 1_000_000.0))
        assertTrue(MillstoneRules.durationTicks(150, 1_000_000.0)!! >= 1)
    }

    // ============================================== 停转

    @Test
    fun `停转与未求解转速不工作`() {
        // 业务原因：原版 `tick()` 在 `getSpeed() == 0` 时直接 return，计时冻结。
        // 这里必须返回 0 / null，让调用方区分"冻结"与"极慢"。
        assertEquals(0, MillstoneRules.progressPerTick(0.0))
        assertEquals(0, MillstoneRules.progressPerTick(null))
        assertEquals(0, MillstoneRules.progressPerTick(ProcessingSpeed.MIN_WORKING_RPM))
        assertNull(MillstoneRules.durationTicks(150, 0.0))
        assertNull(MillstoneRules.durationTicks(150, null))
    }

    // ============================================== 与通用公式的边界

    @Test
    fun `石磨不能用 ProcessingSpeed 的统一近似`() {
        // 业务原因（回归锚点）：这两条结果**必须不同**。
        // 谁把石磨改回 ProcessingSpeed.durationTicks，这条就会失败 ——
        // 那正是"32 RPM 慢一倍"的老问题。
        assertEquals(150, ProcessingSpeed.durationTicks(150, ProcessingSpeed.REFERENCE_RPM))
        assertEquals(75, MillstoneRules.durationTicks(150, ProcessingSpeed.REFERENCE_RPM))
        // 低转速差异更大：通用公式在 1 RPM 会放大 32 倍，石磨则夹在基准时长。
        assertEquals(4800, ProcessingSpeed.durationTicks(150, 1.0))
        assertEquals(150, MillstoneRules.durationTicks(150, 1.0))
    }

    @Test
    fun `时长向上取整且至少 1 tick`() {
        // 业务原因：上游是"每 tick 扣一点，扣到 ≤0 才产出"，所以余数也要占满一整 tick。
        assertEquals(2, MillstoneRules.durationTicks(3, 32.0))
        assertEquals(1, MillstoneRules.durationTicks(2, 32.0))
        assertEquals(1, MillstoneRules.durationTicks(1, 32.0))
    }
}
