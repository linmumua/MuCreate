package com.linmumua.mucreate.machine.logistics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 机械臂**视觉时间线**回归测试（A9）。
 *
 * 锁定的业务结果（每一条都对应玩家能看到的一种故障，不是实现细节）：
 *
 * 1. 采样周期、前视、插值长度**同源** —— 三者只要有一个走歪，画面就退化成台阶或拖影；
 * 2. **新段从当前连续姿态开始** —— 否则每段第一帧从旧目标跳变（原实现在
 *    `ArmCycle.select` 归零 `progress` 之后才读状态，起点已陈旧）；
 * 3. **搜索段不回硬 REST** —— 原来 `chasing == null → pose = REST` 是瞬移；
 * 4. **底座全程插值、半程不跳** —— 组合层把 `hasTarget` 显式传对；
 * 5. **单帧旋转角有界** —— 超过 180° 客户端 slerp 会绕远路（手臂反向转）；
 * 6. **停转不蠕动、不反向** —— 进度只增不减，停转时姿态不动。
 *
 * 纯数学，无 Bukkit 调用。
 *
 * @author linmumua
 */
class ArmTimelineTest {

    private val arm = BPos("world", 0, 64, 0)
    private val inputPoint = BPos("world", 3, 64, 0)
    private val outputPoint = BPos("world", -3, 64, 2)

    /**
     * 走完整的一帧：算 → （假装）发包 → 结算。
     *
     * @param handled 模拟 `ArmAnimator.update` 的返回值；`false` = 本帧没落地
     */
    private fun ArmVisualSampler.VisualState.step(
        seg: Long,
        targetPhase: Boolean,
        point: BPos?,
        want: Double,
        rpm: Double,
        handled: Boolean = true,
    ): ArmVisualSampler.Sample {
        val sample = plan(arm, seg, targetPhase, point, want, rpm)
        settle(sample, handled)
        return sample
    }

    // ---------------------------------------------------------------- 同源常量

    @Test
    fun `采样周期前视与插值长度同源`() {
        // 三者必须都等于 A8 的 ArmAnimator.STEP_TICKS：A8 用它写实体的 interpolationDuration，
        // 视觉层用它决定多久采一帧、提前多久采。任何一个不同源都会在客户端表现为台阶或拖影。
        assertEquals(ArmAnimator.STEP_TICKS.toInt(), ArmTimeline.SAMPLE_TICKS)
        assertEquals(ArmTimeline.SAMPLE_TICKS, ArmTimeline.LOOKAHEAD_TICKS)
        assertEquals(ArmTimeline.SAMPLE_TICKS, ArmTimeline.INTERPOLATION_TICKS)
    }

    @Test
    fun `追点阶段才是有目标`() {
        assertTrue(ArmTimeline.hasTarget(ArmCycle.Phase.MOVE_TO_INPUT))
        assertTrue(ArmTimeline.hasTarget(ArmCycle.Phase.MOVE_TO_OUTPUT))
        assertFalse(ArmTimeline.hasTarget(ArmCycle.Phase.SEARCH_INPUTS))
        assertFalse(ArmTimeline.hasTarget(ArmCycle.Phase.SEARCH_OUTPUTS))
    }

    @Test
    fun `进度预测按转速前进一个前视窗口并在 1 处封顶`() {
        val inc = ArmCycle.progressPerTick(256.0) // 0.25/tick
        assertEquals(0.25 * ArmTimeline.LOOKAHEAD_TICKS, ArmTimeline.predictedProgress(0.0, inc), 1e-12)
        assertEquals(1.0, ArmTimeline.predictedProgress(0.9, inc), 1e-12)
        // 停转：进度原地不动（不蠕动）
        assertEquals(0.42, ArmTimeline.predictedProgress(0.42, 0.0), 1e-12)
    }

    // ---------------------------------------------------------------- 问题 1：新段起点

    @Test
    fun `新段从当前连续姿态开始而不是从陈旧起点跳变`() {
        val state = ArmVisualSampler.VisualState()

        // 第一趟：追输入点，已到目标
        val first = state.step(0L, true, inputPoint, 1.0, 10.0)
        assertTrue(first.newSegment)
        val reached = assertNotNull(state.lastSent)

        // 换段（ArmCycle.select 已把 progress 归零）：第一帧必须等于上一帧
        val second = state.step(1L, true, outputPoint, 0.0, 10.0)
        assertTrue(second.newSegment)
        assertTrue(
            ArmTimeline.rotationDegrees(reached, second.pose) < 1e-6,
            "新段第一帧与上一段最后一帧必须重合，否则玩家看到的是从旧目标跳变",
        )
        // 段切换时 progress 重新从 0 起算
        assertEquals(0.0, second.progress, 1e-12)
    }

    // ---------------------------------------------------------------- 问题 2：搜索段

    @Test
    fun `搜索段按进度收回静止姿态而不是瞬移回 REST`() {
        val state = ArmVisualSampler.VisualState()
        state.step(0L, true, inputPoint, 1.0, 10.0)
        val reached = assertNotNull(state.lastSent)

        // 换到搜索段（无目标）：进度 0.25（即「收回一半」）时应当是走到一半，不能已经是 REST
        val half = state.step(1L, false, null, 0.25, 10.0)
        assertFalse(half.hasTarget)
        assertTrue(
            ArmTimeline.rotationDegrees(reached, half.pose) > 1.0,
            "搜索段第一帧不能原地不动（那不是收回，是卡住）",
        )
        assertTrue(
            ArmTimeline.rotationDegrees(half.pose, ArmPoseMath.REST) > 1.0,
            "收回途中不能已经是 REST —— 那就是硬回静止位的瞬移",
        )

        // 进度走完才回到 REST，且底座保持上一趟的朝向（原版 NO_TARGET 语义）。
        // 中间可能被单帧安全角限速，所以按真实节奏连采若干帧再看收敛结果。
        var done = half
        repeat(24) { done = state.step(1L, false, null, 1.0, 10.0) }
        assertTrue(ArmPoseMath.isResting(done.pose, tolerance = 1e-6))
        assertEquals(
            ArmPoseMath.wrap180(state.previous.baseAngle),
            ArmPoseMath.wrap180(done.pose.baseAngle),
            1e-9,
        )

        // 到 REST 后停住：同样输入再采样一次，姿态逐字相同（不动 = 不蠕动）
        val again = state.step(1L, false, null, 1.0, 10.0)
        assertEquals(done.pose, again.pose)
    }

    // ---------------------------------------------------------------- 问题 3：底座半程

    @Test
    fun `底座角用全程进度插值，半程不跳变`() {
        val previous = ArmPoseMath.ArmPose(baseAngle = 0.0, lowerArmAngle = 135.0, upperArmAngle = 45.0, headAngle = 0.0)
        val target = ArmPoseMath.ArmPose(baseAngle = 170.0, lowerArmAngle = 90.0, upperArmAngle = 20.0, headAngle = 40.0)

        val before = ArmTimeline.pose(previous, target, 0.49, hasTarget = true)
        val after = ArmTimeline.pose(previous, target, 0.51, hasTarget = true)
        // 半程前后只差 ±1% × 170° ≈ 3.4°；旧实现会在这里从 0° 直接跳到 170°
        assertEquals(170.0 * 0.49, ArmPoseMath.wrap180(before.baseAngle), 1e-9)
        assertEquals(170.0 * 0.51, ArmPoseMath.wrap180(after.baseAngle), 1e-9)
        assertTrue(ArmPoseMath.wrap180(after.baseAngle - before.baseAngle) < 10.0)
    }

    @Test
    fun `无目标时底座不自行归位`() {
        val previous = ArmPoseMath.ArmPose(baseAngle = 90.0, lowerArmAngle = 100.0, upperArmAngle = 30.0, headAngle = 10.0)
        for (p in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val pose = ArmTimeline.pose(previous, ArmPoseMath.REST, p, hasTarget = false)
            assertEquals(90.0, ArmPoseMath.wrap180(pose.baseAngle), 1e-9, "无目标时 p=$p 的底座角应保持上一趟朝向")
        }
    }

    // ---------------------------------------------------------------- 问题 4：单帧安全角

    @Test
    fun `单帧旋转角超过安全线时少走一步而不是反向或瞬移`() {
        val previous = ArmPoseMath.ArmPose(baseAngle = 0.0, lowerArmAngle = 135.0, upperArmAngle = 45.0, headAngle = 0.0)
        val target = ArmPoseMath.ArmPose(baseAngle = 170.0, lowerArmAngle = 90.0, upperArmAngle = 20.0, headAngle = 40.0)
        val lastSent = ArmTimeline.pose(previous, target, 0.0, hasTarget = true)

        // 前提：不设限时这一帧确实超过安全线（否则本用例没有意义）
        val unclamped = ArmTimeline.rotationDegrees(lastSent, ArmTimeline.pose(previous, target, 1.0, hasTarget = true))
        assertTrue(unclamped > ArmTimeline.MAX_FRAME_ROTATION_DEGREES)

        val used = ArmTimeline.limitProgress(previous, target, true, 0.0, 1.0, lastSent)
        assertTrue(used > 0.0, "必须还在前进，不能因为超限就整帧不动")
        assertTrue(used < 1.0, "超限时必须少走一步（视觉稍慢于逻辑），而不是整段扫过去")
        val delta = ArmTimeline.rotationDegrees(lastSent, ArmTimeline.pose(previous, target, used, hasTarget = true))
        assertTrue(delta <= ArmTimeline.MAX_FRAME_ROTATION_DEGREES + 1e-6, "限速后的单帧旋转角必须不超安全线，实为 $delta")
    }

    @Test
    fun `没有超过安全线时进度原样通过`() {
        val previous = ArmPoseMath.ArmPose(baseAngle = 0.0, lowerArmAngle = 135.0, upperArmAngle = 45.0, headAngle = 0.0)
        val target = ArmPoseMath.ArmPose(baseAngle = 4.0, lowerArmAngle = 133.0, upperArmAngle = 44.0, headAngle = 1.0)
        val lastSent = ArmTimeline.pose(previous, target, 0.0, hasTarget = true)
        assertEquals(1.0, ArmTimeline.limitProgress(previous, target, true, 0.0, 1.0, lastSent), 1e-12)
    }

    @Test
    fun `按真实节奏逐帧推进时每一帧都在安全线内且最终走到目标`() {
        // 用很紧的单帧预算（30°）模拟高速：每一帧都必须不超线、只前进，且有限帧内走到目标。
        val previous = ArmPoseMath.ArmPose(baseAngle = 0.0, lowerArmAngle = 135.0, upperArmAngle = 45.0, headAngle = 0.0)
        val target = ArmPoseMath.ArmPose(baseAngle = 150.0, lowerArmAngle = 80.0, upperArmAngle = 10.0, headAngle = 30.0)
        var p = 0.0
        var lastSent = ArmTimeline.pose(previous, target, 0.0, hasTarget = true)
        repeat(40) {
            val used = ArmTimeline.limitProgress(previous, target, true, p, 1.0, lastSent, maxDegrees = 30.0)
            val pose = ArmTimeline.pose(previous, target, used, hasTarget = true)
            assertTrue(used >= p, "进度不得倒退：p=$p used=$used")
            val delta = ArmTimeline.rotationDegrees(lastSent, pose)
            assertTrue(delta <= 30.0 + 1e-6, "单帧旋转角 ${delta}° 超过安全线")
            p = used
            lastSent = pose
        }
        assertEquals(1.0, p, 1e-9, "有限帧内必须走到目标，否则手臂等于被限速卡死")
    }

    // ---------------------------------------------------------------- 停转 / 齿轮

    @Test
    fun `停转与减速都不倒回已显示的姿态`() {
        val state = ArmVisualSampler.VisualState()
        state.step(0L, true, inputPoint, 0.6, 10.0)
        val shown = assertNotNull(state.lastSent)

        // 该臂报告了比已显示更小的进度（例如逻辑批量边界上的陈旧读数）：不许倒退
        val frozen = state.step(0L, true, inputPoint, 0.2, 10.0)
        assertEquals(0.6, frozen.progress, 1e-12)
        assertTrue(ArmTimeline.rotationDegrees(shown, frozen.pose) < 1e-9, "不得反向跳回")
    }

    @Test
    fun `齿轮停转不累加，转动按转速推进`() {
        val stopped = ArmVisualSampler.VisualState()
        stopped.step(0L, true, inputPoint, 0.1, 0.0)
        assertEquals(0.0, stopped.cogAngle, 1e-12)

        val turning = ArmVisualSampler.VisualState()
        turning.step(0L, true, inputPoint, 0.1, 10.0)
        assertEquals(0.3 * 10.0 * ArmTimeline.SAMPLE_TICKS, turning.cogAngle, 1e-9)
        // 停转后再采样：角度不再增长（画面静止，不蠕动）
        turning.step(0L, true, inputPoint, 0.1, 0.0)
        assertEquals(0.3 * 10.0 * ArmTimeline.SAMPLE_TICKS, turning.cogAngle, 1e-9)
    }

    @Test
    fun `进度单调到顶后姿态固定不再变化`() {
        val state = ArmVisualSampler.VisualState()
        var last = state.step(0L, true, inputPoint, 1.0, 10.0).pose
        repeat(5) {
            val next = state.step(0L, true, inputPoint, 1.0, 10.0).pose
            assertEquals(last, next, "到点后姿态必须完全固定（否则每帧都在发包抖动）")
            last = next
        }
    }

    // ---------------------------------------------------------------- 提交失败（不允许当成功）

    @Test
    fun `发包失败不推进任何水位，下一帧原样重试`() {
        val state = ArmVisualSampler.VisualState()
        state.step(0L, true, inputPoint, 0.4, 10.0)
        val sent = assertNotNull(state.lastSent)
        val sentCog = state.cogAngle
        val sentProgress = state.progress
        assertTrue(sentProgress > 0.0)

        // 这一帧没落地：姿态、进度、齿轮角都必须留在上一已发送值
        val failed = state.step(0L, true, inputPoint, 1.0, 10.0, handled = false)
        assertTrue(ArmTimeline.rotationDegrees(sent, failed.pose) > 0.0, "本帧确实想动，才谈得上失败")
        assertEquals(sent, state.lastSent, "失败不得推进 lastSent")
        assertEquals(sentProgress, state.progress, 1e-12, "失败不得推进进度")
        assertEquals(sentCog, state.cogAngle, 1e-12, "失败不得推进齿轮采样水位")
        assertEquals(1, state.failedAttempts)

        // 重试：纯计算，同一状态重算得到同一帧（幂等，不会因为失败而走更远）
        val retried = state.step(0L, true, inputPoint, 1.0, 10.0, handled = false)
        assertEquals(failed.pose, retried.pose, "重试必须原样重发，不许叠加前进")
        assertEquals(sentProgress, state.progress, 1e-12)
        assertEquals(2, state.failedAttempts)

        // 后端恢复：这一帧落地后水位才推进，且失败计数归零
        val ok = state.step(0L, true, inputPoint, 1.0, 10.0)
        assertEquals(ok.pose, state.lastSent)
        assertEquals(ok.progress, state.progress, 1e-12)
        assertTrue(state.progress >= sentProgress, "恢复后只会前进，不会倒回")
        assertEquals(0, state.failedAttempts)
    }

    @Test
    fun `本来就没有视觉变化时不算失败`() {
        val state = ArmVisualSampler.VisualState()
        // 第一帧：姿态还没落地，所以失败要算数
        state.step(0L, true, inputPoint, 0.0, 0.0, handled = false)
        assertEquals(1, state.failedAttempts)

        // 落地一次后，同一姿态再发（例如静止保持）：没有东西需要发送，不算失败
        val settled = state.step(0L, true, inputPoint, 0.0, 0.0)
        assertEquals(settled.pose, state.lastSent)
        repeat(3) {
            state.step(0L, true, inputPoint, 0.0, 0.0, handled = false)
            assertEquals(0, state.failedAttempts, "静止保持不该被当成发包失败")
        }
    }

    @Test
    fun `失败后段切换仍然只锁存已发送姿态`() {
        val state = ArmVisualSampler.VisualState()
        state.step(0L, true, inputPoint, 1.0, 10.0)
        val sent = assertNotNull(state.lastSent)

        // 新段第一帧失败：起点不得变成「没发出去的那一帧」
        state.step(1L, true, outputPoint, 1.0, 10.0, handled = false)
        assertEquals(sent, state.lastSent)
        assertEquals(1L, state.segmentSeq, "段的身份已切换（后续重试仍属新段）")

        // 重试落地：从已发送姿态起算，仍然不能跳
        val ok = state.step(1L, true, outputPoint, 1.0, 10.0)
        assertTrue(ArmTimeline.rotationDegrees(sent, ok.pose) <= ArmTimeline.MAX_FRAME_ROTATION_DEGREES + 1e-6)
    }
}
