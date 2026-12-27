package com.linmumua.mucreate.machine.logistics

import kotlin.math.acos
import kotlin.math.max

/**
 * 机械臂**视觉时间线**的纯函数与唯一常量源：采样周期、前视（lookahead）、插值长度三者同源。
 *
 * ## 为什么单独一个「时间线」对象
 *
 * 逻辑搬运吞吐与视觉平滑是两件事：
 * - 逻辑（[ArmCycle]）保持原节拍：`progress += min(256, |rpm|) / 1024` 每 tick，批量推进；
 * - 视觉每 [SAMPLE_TICKS] tick 出一帧，并且**要提前一个前视量**采样 —— 否则客户端插值
 *   总是慢一帧，玩家看到的是一条「跟在真实位置后面的手臂」。
 *
 * 这三条量（采样间隔、前视量、实体 `interpolationDuration`）必须来自同一个数：
 * 采样间隔 ≠ 插值长度时，客户端会在两帧之间补完然后停住（台阶），或者永远追不上（拖影）。
 * 所以这里全部取 [ArmAnimator.STEP_TICKS]：A8 的 `ArmAnimator` 写进实体的
 * `interpolationDuration` 也是它（见 `ArmAnimator.step` 里的 `STEP_TICKS.toInt()`）。
 * 客户端 `interpolationDuration` 的单位是 **tick**（`VirtualDisplay.interpolationDuration`
 * 直接写进 `DATA_TRANSFORMATION_INTERPOLATION_DURATION_ID`，与真实实体的
 * `setInterpolationDuration` 同义），所以三者都以 tick 计，不需要任何换算。
 *
 * **若要改采样周期，必须由 A8 改 `ArmAnimator.STEP_TICKS`**（它同时决定写入实体的插值长度）；
 * 本对象跟随它，不另立第二份常量。
 *
 * ## 前视为什么要「分段限速」
 *
 * 前视 = 「把这个 tick 之后一段时间的姿态现在就发出去」。转速很高时，一段前视里关节可能
 * 扫过一个大角度：客户端的四元数 slerp 会走**最短弧**，一旦单帧角度增量超过 180°，
 * 补间方向就会反过来（玩家看到手臂猛地倒转，也就是「反向跳」）。所以
 * [limitProgress] 把单帧的**实际旋转角**钳在 [MAX_FRAME_ROTATION_DEGREES] 以内：
 * 超出就退一步少走一点（沿进度轴二分），永远只前进、不后退。
 *
 * 纯数学，不含 Bukkit 调用，可直接单测（`ArmTimelineTest`）。
 *
 * @author linmumua
 */
object ArmTimeline {

    /**
     * 视觉采样间隔（tick）。**唯一来源是 [ArmAnimator.STEP_TICKS]**：
     * A8 用它写实体的 `interpolationDuration`，本对象用它决定多久采一帧。
     */
    val SAMPLE_TICKS: Int = ArmAnimator.STEP_TICKS.toInt()

    /**
     * 前视量（tick）：这一帧发出去的是「[LOOKAHEAD_TICKS] tick 之后」的姿态。
     *
     * 取一个完整的插值窗口：客户端收到帧后会用 [INTERPOLATION_TICKS] 从上一帧补到本帧，
     * 补完的时刻正好等于「本帧所描述的时刻」，于是画面与真实位置同时到达。
     */
    val LOOKAHEAD_TICKS: Int = SAMPLE_TICKS

    /**
     * 客户端插值时长（tick）。
     *
     * **实际写入实体的是 [ArmAnimator] 自己的 `STEP_TICKS`**（A8 持有该 setter），
     * 这里只是把同一份数值暴露给时间线/测试，保证「采样周期 = 前视 = 插值长度」不会被三处写歪。
     * 时间线**不得**自己去写 `VirtualDisplay.interpolationDuration` / `interpolationDelay`
     * —— 那会和 [ArmAnimator] 的整组帧提交打架（它的 setter 还有「值没变就不发包」的去重）。
     */
    val INTERPOLATION_TICKS: Int = ArmAnimator.STEP_TICKS.toInt()

    /**
     * 单帧允许的最大旋转角（度）。
     *
     * 取 90° 的余量理由：客户端 slerp 走最短弧，安全线是 180°；但五个部件是**同帧**提交，
     * 底座 / 下臂 / 上臂 / 爪的角速度不同，留一半余量后任何一件都不会逼近 180°，
     * 高速时也不会出现「某一件反向转」。
     */
    const val MAX_FRAME_ROTATION_DEGREES: Double = 90.0

    /** 本阶段是否在「追一个真实目标」（原版 `Phase.MOVE_TO_INPUT` / `MOVE_TO_OUTPUT`）。 */
    fun hasTarget(phase: ArmCycle.Phase): Boolean =
        phase == ArmCycle.Phase.MOVE_TO_INPUT || phase == ArmCycle.Phase.MOVE_TO_OUTPUT

    /**
     * 预测 [ticksAhead] tick 之后的进度。
     *
     * 之所以要预测：逻辑按批推进（[LogisticsModule.PERIOD] tick 一次），视觉帧要比它早一个
     * 插值窗口，这样客户端补间结束时手臂恰好落在逻辑所在的位置。
     *
     * 停转（`rpm = 0`）时 `progressPerTick = 0`，返回值就等于 [progress] ——
     * 手臂原地不动，不会「蠕动」。
     */
    fun predictedProgress(
        progress: Double,
        progressPerTick: Double,
        ticksAhead: Int = LOOKAHEAD_TICKS,
    ): Double {
        if (progressPerTick <= 0.0 || ticksAhead <= 0) return progress.coerceIn(0.0, 1.0)
        return (progress + progressPerTick * ticksAhead).coerceIn(0.0, 1.0)
    }

    /**
     * 两个姿态之间的插值（转调 [ArmPoseMath.interpolate]，只补上 `hasTarget` 的显式口径）。
     *
     * `hasTarget` 必须显式传：默认值按「target 是否等于 [ArmPoseMath.REST]」推断，
     * 而「真实目标点恰好解算成 REST 角」时会把有目标误判成无目标（底座就不走了）。
     */
    fun pose(previous: ArmPoseMath.ArmPose, target: ArmPoseMath.ArmPose, progress: Double, hasTarget: Boolean): ArmPoseMath.ArmPose =
        ArmPoseMath.interpolate(previous, target, progress, hasTarget)

    /**
     * 两个姿态之间的**最大部件旋转角**（度）：取五个部件里四元数夹角最大的那一个。
     *
     * 用旋转矩阵的迹直接算（`angle = acos((tr(R_to · R_fromᵀ) − 1) / 2)`），不经过欧拉角 ——
     * 欧拉角在 ±90° 附近会有歧义，而这个值只用来判断「客户端 slerp 会不会绕远路」。
     *
     * 齿轮（[ArmPoseMath.Part.COG]）不参与：它是持续自转，本来就每帧一个大角度，
     * 那是采样混叠（高速时齿轮看着倒转）而不是补间方向问题。
     */
    fun rotationDegrees(from: ArmPoseMath.ArmPose, to: ArmPoseMath.ArmPose): Double {
        val a = ArmPoseMath.partTransforms(from)
        val b = ArmPoseMath.partTransforms(to)
        var worst = 0.0
        for (part in JOINT_PARTS) {
            val fa = a[part] ?: continue
            val fb = b[part] ?: continue
            worst = max(worst, rotationAngle(fa, fb))
        }
        return worst
    }

    /** 参与「安全角」判定的四个关节部件（齿轮除外，见 [rotationDegrees]）。 */
    private val JOINT_PARTS = listOf(
        ArmPoseMath.Part.BASE,
        ArmPoseMath.Part.LOWER,
        ArmPoseMath.Part.UPPER,
        ArmPoseMath.Part.CLAW,
    )

    /**
     * 两点姿态间的旋转角（度）：`R = R_to · R_fromᵀ` 的转轴角。
     *
     * 两个矩阵都必须是纯旋转（本项目的 [ArmPoseMath.PartTransform] 恒为旋转 + 平移）。
     */
    private fun rotationAngle(from: ArmPoseMath.PartTransform, to: ArmPoseMath.PartTransform): Double {
        // R_to · R_fromᵀ：R_fromᵀ 的第 i 列 = R_from 的第 i 行
        val r00 = to.m00 * from.m00 + to.m01 * from.m01 + to.m02 * from.m02
        val r11 = to.m10 * from.m10 + to.m11 * from.m11 + to.m12 * from.m12
        val r22 = to.m20 * from.m20 + to.m21 * from.m21 + to.m22 * from.m22
        val trace = r00 + r11 + r22
        val cos = ((trace - 1.0) / 2.0).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cos))
    }

    /**
     * 本帧实际可用的进度：从 [fromProgress] 往 [wantProgress] 走，但**单帧旋转角不超过 [maxDegrees]**。
     *
     * 语义（三条硬约束，`ArmTimelineTest` 逐条钉住）：
     * 1. **只前进**：返回值 ≥ [fromProgress]，永远不会退回上一帧的姿态（不反向跳回）；
     * 2. **有界**：`rotationDegrees(lastSent, pose(返回值)) ≤ maxDegrees`，客户端 slerp 因此始终走最短弧；
     * 3. **不静止**：只要还能往前走一点就至少走一点 —— 高速时是「视觉稍慢于逻辑」，
     *    而不是「停下来等」，所以不会出现一帧不动、下一帧猛跳。
     *
     * 实现用沿进度轴的二分：本帧姿态是从 [previous] 到 [target] 的一条连续路径，
     * 沿它前进时与上一帧姿态的夹角是单调增的，二分因此能取到边界附近的可用值。
     *
     * ## 调用方必须遵守的不变量
     *
     * `lastSent` 必须**就是** `pose([fromProgress])` —— [ArmVisualSampler.VisualState] 保证了这一点
     * （每帧都按其实际使用的进度记录 `lastSent`）。有了它，「本帧不动」永远是安全的兜底，
     * 而且路径上的夹角判定确实单调。
     *
     * 二分结束后还会**显式校验**一次结果：若路径在中途折返（例如来回于同一个取放点）
     * 导致假设不成立，就退回 [fromProgress]（本帧不动），绝不发出一帧超过安全线的姿态 ——
     * 宁可在下一帧继续，也不要让客户端 slerp 绕远路把手臂拧回去。
     *
     * @param lastSent 上一帧真正发出去的姿态；`null` = 还没发过帧（第一帧，不设限）
     */
    fun limitProgress(
        previous: ArmPoseMath.ArmPose,
        target: ArmPoseMath.ArmPose,
        hasTarget: Boolean,
        fromProgress: Double,
        wantProgress: Double,
        lastSent: ArmPoseMath.ArmPose?,
        maxDegrees: Double = MAX_FRAME_ROTATION_DEGREES,
    ): Double {
        val from = fromProgress.coerceIn(0.0, 1.0)
        val want = wantProgress.coerceIn(0.0, 1.0)
        if (lastSent == null) return want
        if (want <= from) return from
        if (rotationDegrees(lastSent, pose(previous, target, want, hasTarget)) <= maxDegrees) return want
        var lo = from
        var hi = want
        repeat(BISECTION_STEPS) {
            val mid = (lo + hi) / 2.0
            if (rotationDegrees(lastSent, pose(previous, target, mid, hasTarget)) <= maxDegrees) lo = mid else hi = mid
        }
        // 至少走一点：二分永远返回 ≥ from 的值，所以「不静止」由区间下界保证；
        // 但结果必须自证不超线，否则退回不动（下一帧再走）。
        if (rotationDegrees(lastSent, pose(previous, target, lo, hasTarget)) > maxDegrees) return from
        return lo.coerceIn(from, want)
    }

    /** 二分步数：12 次把 [0,1] 的进度区间切到 ~2.4e-4，远小于一帧的进度增量。 */
    private const val BISECTION_STEPS = 12
}
