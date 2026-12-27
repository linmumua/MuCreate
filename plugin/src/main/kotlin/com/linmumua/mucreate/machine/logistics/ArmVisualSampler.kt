package com.linmumua.mucreate.machine.logistics

import org.bukkit.World
import org.bukkit.plugin.Plugin
import java.util.concurrent.ConcurrentHashMap

/**
 * 机械臂**视觉采样**：把 [ArmCycle] 的「在追哪个点 + 走到哪」翻译成**每帧一个自洽姿态**，
 * 每 [ArmTimeline.SAMPLE_TICKS] tick 交给 [ArmAnimator.update] 提交一次。
 *
 * 原实现把这件事写在 `LogisticsModule.driveArmAnimation` 里，四处会产生玩家可见的跳变：
 *
 * | 现象 | 根因 |
 * |---|---|
 * | 每段第一帧从旧位置「跳一下」 | `ArmCycle.select` 先把 `progress` 归零；视觉层读到状态时已无从得知上一趟走到哪里，只能拿陈旧起点插值 |
 * | 走到一半突然跳一下 | 底座角在 `ArmPoseMath.interpolate` 里半程换了目标（A8 已修；本层只保证把 `hasTarget` 显式传对） |
 * | 搜索阶段硬回静止位 | 原来 `chasing == null → pose = REST`，从任意姿态瞬移到 [ArmPoseMath.REST] |
 * | 台阶式卡顿 | 只写变换不重开插值窗口（A8 已在整组帧提交里用 `forceInterpolationRestart` 处理，本层不碰插值字段） |
 *
 * ## 一帧的生命周期：先算、再发、最后结算
 *
 * 一帧分成三步，顺序不能颠倒：
 * 1. [VisualState.plan] —— 纯计算，**不动任何水位**（不推进 `lastSent` / 进度 / 齿轮角）；
 * 2. [ArmAnimator.update] —— 整组提交，返回**本帧是否真的生效**；
 * 3. [VisualState.settle] —— 只有真生效（或本来无需发包的静止保持）才推进水位。
 *
 * 为什么必须分开：提交可能失败（成员预检不过、后端不可用、缺件、代数/序号被拒）。
 * 若像原来那样"算完就当已发送"，服务端的视觉水位会跑到客户端前面 —— 下一帧从
 * 一个客户端从没收到的姿态继续插值，表现就是越走越偏、最后猛地追上或者卡住。
 * 失败时**保留上一已发送姿态并原样重试**（`plan` 对同一状态输出同一结果，重试是幂等的），
 * 不用单帧限速去掩盖失败。
 *
 * ## 本层的三条职责
 *
 * 1. **段切换时锁存当前姿态**：[VisualState.plan] 发现段序号变了，就把「上一帧真正发出去的姿态」
 *    当成新段起点。新段的第一帧因此等于上一段的最后一帧（旋转差 0），不会跳；
 * 2. **搜索段不回 REST，而是「按进度收回」**：目标为 `null` 时以 [ArmPoseMath.REST] 为终点、
 *    `hasTarget = false` 走插值 —— 底座保持上一趟的朝向不动、三段角度平滑收回，
 *    进度到 1 后停住（不再发包）；
 * 3. **停转不蠕动、不反向**：进度只增不减（见 [VisualState.plan] 里的 `maxOf`），
 *    停转时 [ArmTimeline.predictedProgress] 返回原值，手臂停在已显示的位置。
 *
 * ## 与 A8 的边界
 *
 * 本层**只**调用 [ArmAnimator.update] 一次，传入一个自洽的 `pose` + `cogAngle`：
 * 五件整组一帧由 [ArmAnimator] 内部完成。这里不写 `interpolationDuration` /
 * `interpolationDelay`，也不按部件分别调用（那会变成多帧 / 与帧提交打架）。
 *
 * @author linmumua
 */
object ArmVisualSampler {

    /** 「没有取放点」这条视觉段的段序号：真实 [ArmCycle.segmentSeq] 从 0 起递增，不会与之相同。 */
    private const val IDLE_SEGMENT = -1L

    /** 一台机械臂的视觉采样状态（纯计算，不含 Bukkit 调用，可单测）。 */
    class VisualState {

        /** 当前这一趟的段序号（对应 [ArmCycle.segmentSeq]；没有目标时为 [IDLE_SEGMENT]）。 */
        var segmentSeq: Long = Long.MIN_VALUE
            private set

        /** 新段的起点姿态：段切换时锁存为「上一帧已发送姿态」。 */
        var previous: ArmPoseMath.ArmPose = ArmPoseMath.REST
            private set

        /** 上一帧**真正落地**的姿态（`null` = 还没有一帧成功过）。 */
        var lastSent: ArmPoseMath.ArmPose? = null
            private set

        /** 本段已落地的进度：只增不减（减速 / 停转都不倒回）。 */
        var progress: Double = 0.0
            private set

        /** 底座齿轮**已落地**的累计角（度），停转不累加。 */
        var cogAngle: Double = 0.0
            private set

        /**
         * **连续**未落地的帧数（诊断用；成功或静止保持即归零）。
         *
         * 这个计数是区分两类故障的唯一手段（A8 的 `update` 只返回布尔）：
         * - **持续增长**：环境问题 —— 发包后端不可用（ProtocolLib/NMS 缺失）、该臂所在区域不归本线程、
         *   或 CE 部件物品缺失。这类情况下 [ArmAnimator] 内部的静止快路径也永远不成立，
         *   于是每 tick 都返回 `false`，计数一直涨；
         * - **涨一下就归零**：间歇丢帧（区块刚卸载、成员被摘掉、代数/序号被拒），
         *   下一 tick 就自愈，属正常抖动。
         *
         * 两种情况下本层都**不推进**视觉水位，所以画面只会「停住」，不会走偏或瞬移。
         */
        var failedAttempts: Int = 0
            private set

        /**
         * **算出**本帧该显示什么。不修改任何水位 —— 必须等 [settle] 确认落地后才推进。
         *
         * @param arm 机械臂所在格（解算目标姿态用）
         * @param segmentSeq 本帧所属的视觉段（[ArmCycle.segmentSeq]，或 [IDLE_SEGMENT]）
         * @param targetPhase 本阶段是否「在追一个目标」（[ArmTimeline.hasTarget]）
         * @param point 正在追的点；`null` = 无目标（搜索阶段 / 目标表为空）
         * @param wantProgress 本帧期望进度，已含前视（[ArmTimeline.predictedProgress]）
         * @param rpm 转速（停转 = 0）：决定是否继续推进齿轮
         */
        fun plan(
            arm: BPos,
            segmentSeq: Long,
            targetPhase: Boolean,
            point: BPos?,
            wantProgress: Double,
            rpm: Double,
        ): Sample {
            val target = point?.let { p -> ArmPoseMath.solve(arm.x, arm.y, arm.z, p.x, p.y, p.z) } ?: ArmPoseMath.REST
            val hasTarget = targetPhase && point != null

            // ---- 段切换：把「现在屏幕上那个姿态」锁存成新段起点（问题 1 的唯一修法）。
            // 只改段的身份，不算「已发送」：本段第一帧仍要等 settle 成功。
            val newSegment = segmentSeq != this.segmentSeq
            if (newSegment) {
                this.segmentSeq = segmentSeq
                previous = lastSent ?: ArmPoseMath.REST
                progress = 0.0
            }

            // ---- 只前进：停转 / 减速时不许倒回已显示的姿态（否则玩家看到「反向跳回」）
            val want = maxOf(wantProgress.coerceIn(0.0, 1.0), progress)
            // ---- 单帧旋转角有界：保证客户端 slerp 走最短弧（高速也不反向转）。与失败重试无关。
            val used = ArmTimeline.limitProgress(previous, target, hasTarget, progress, want, lastSent)
            val pose = ArmTimeline.pose(previous, target, used, hasTarget)

            val nextCog = if (rpm == 0.0) cogAngle else cogAngle + ArmPoseMath.cogDegreesPerTick(rpm) * ArmTimeline.SAMPLE_TICKS
            return Sample(pose = pose, cogAngle = nextCog, progress = used, newSegment = newSegment, hasTarget = hasTarget)
        }

        /**
         * **结算**一帧：只有真的生效才推进水位。
         *
         * @param sample [plan] 的输出
         * @param handled [ArmAnimator.update] 的返回值：`true` = 本帧姿态/齿轮角确实生效
         *   （含「本来就无需发包」的静止保持），`false` = 没有落地
         * @return 是否推进了水位
         *
         * 失败时保留 [lastSent] / [progress] / [cogAngle] 原值，下一 tick 用同一状态重算
         * —— `plan` 是纯函数，重试得到同一帧，既不会走更远也不会倒回。
         * 唯一例外是「本帧本来就没有任何视觉变化」（姿态与齿轮角都和已落地值逐字相同）：
         * 这时没有东西需要发送，不存在"没落地"，照常结算。
         */
        fun settle(sample: Sample, handled: Boolean): Boolean {
            val unchanged = sample.pose == lastSent && sample.cogAngle == cogAngle
            if (!handled && !unchanged) {
                failedAttempts++
                return false
            }
            progress = sample.progress
            lastSent = sample.pose
            cogAngle = sample.cogAngle
            failedAttempts = 0
            return true
        }
    }

    /** 一帧的产物：一个自洽姿态 + 齿轮角。 */
    class Sample(
        val pose: ArmPoseMath.ArmPose,
        val cogAngle: Double,
        val progress: Double,
        val newSegment: Boolean,
        val hasTarget: Boolean,
    )

    private val states = ConcurrentHashMap<BPos, VisualState>()

    /**
     * 有取放点的机械臂：每轮 tick 调用一次（已在拥有该格的区域线程上）。
     *
     * 调用方**不要**自己算姿态、也不要一个 tick 调多次：本方法内部已经算好
     * 「一个自洽的 pose + cogAngle」，交给 [ArmAnimator.update] 整组提交一帧。
     *
     * @param inputs 该臂的输入点（`MOVE_TO_INPUT` 时按下标取）
     * @param outputs 该臂的输出点（`MOVE_TO_OUTPUT` 时按下标取）
     */
    fun update(
        plugin: Plugin,
        world: World,
        pos: BPos,
        cycle: ArmCycle<*>,
        inputs: List<BPos>,
        outputs: List<BPos>,
        rpm: Double,
    ) {
        val point = when (cycle.phase) {
            ArmCycle.Phase.MOVE_TO_INPUT -> inputs.getOrNull(cycle.targetIndex)
            ArmCycle.Phase.MOVE_TO_OUTPUT -> outputs.getOrNull(cycle.targetIndex)
            else -> null
        }
        val state = states.getOrPut(pos) { VisualState() }
        val want = ArmTimeline.predictedProgress(cycle.progress, ArmCycle.progressPerTick(rpm))
        val sample = state.plan(pos, cycle.segmentSeq, ArmTimeline.hasTarget(cycle.phase), point, want, rpm)
        val handled = ArmAnimator.update(plugin, world, pos, sample.pose, sample.cogAngle, rpm)
        state.settle(sample, handled)
    }

    /**
     * 没有取放点的机械臂：手臂按转速平滑收回到静止姿态，**齿轮照转**。
     *
     * 与 [update] 分开是因为它不进 [ArmCycle]（没有输入/输出表）；但进度仍按转速自己推进，
     * 所以收回过程是连续的，走完就停（`rpm = 0` 时一包不发）。
     */
    fun updateIdle(plugin: Plugin, world: World, pos: BPos, rpm: Double) {
        val state = states.getOrPut(pos) { VisualState() }
        val want = ArmTimeline.predictedProgress(state.progress, ArmCycle.progressPerTick(rpm))
        val sample = state.plan(pos, IDLE_SEGMENT, false, null, want, rpm)
        val handled = ArmAnimator.update(plugin, world, pos, sample.pose, sample.cogAngle, rpm)
        state.settle(sample, handled)
    }

    /**
     * 机械臂被拆：丢掉该台的采样状态（下次装配是全新的一趟）。
     *
     * 必须与 [ArmAnimator.remove] 在同一处调用：本层状态若残留，
     * 重建后的第一帧会把「上一台臂的最后一个姿态」当作新段起点。
     */
    fun remove(pos: BPos) {
        states.remove(pos)
    }

    /** 插件停用 / reload：清空全部采样状态（与 [ArmAnimator.clear] 成对）。 */
    fun clear() {
        states.clear()
    }

    /** 当前有多少台机械臂在采样（诊断用）。 */
    fun size(): Int = states.size

    /** 该臂连续有多少帧没落地（诊断用；0 = 正常）。未登记的臂返回 0。 */
    fun failedAttempts(pos: BPos): Int = states[pos]?.failedAttempts ?: 0
}
