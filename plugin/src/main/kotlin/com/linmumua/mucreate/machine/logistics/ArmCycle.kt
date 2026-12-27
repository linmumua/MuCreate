package com.linmumua.mucreate.machine.logistics

import kotlin.math.abs

/**
 * 机械臂取放状态机（纯逻辑，泛型 [T] = 物品，便于单测）。
 *
 * 口径取自 Create 6.0.10 `ArmBlockEntity`：
 * - 每 tick `progress += min(256, |rpm|) / 1024`，到 1 即抵达目标；
 * - `SEARCH_INPUTS`：progress 到 1 后按顺序（PREFER_FIRST）找第一个有货的输入点 → `MOVE_TO_INPUT`；
 * - 抵达输入点 `collectItem` → 手里有货转 `SEARCH_OUTPUTS`，没取到回 `SEARCH_INPUTS`；
 * - `SEARCH_OUTPUTS`：progress ≥ 0.5 时找第一个能收下的输出点 → `MOVE_TO_OUTPUT`；
 * - 抵达输出点 `depositItem` → 余量为空回 `SEARCH_INPUTS`，否则继续 `SEARCH_OUTPUTS`。
 *
 * 选点按 [mode]（原版 `SelectionMode`）走 [ArmSelection] 的扫描区间：轮询调度 / 强制轮询调度 / 第一目标优先。
 * 无点唱机跳舞。
 *
 * 每次换目标时 [segmentSeq] +1：这一趟的进度已经归零，视觉层必须靠它判断「是新的一趟」，
 * 并把当前显示的姿态锁存成新起点（否则每段第一帧都会从旧目标跳变）。
 *
 * @author linmumua
 */
class ArmCycle<T : Any>(var mode: ArmMode = ArmMode.DEFAULT) {

    enum class Phase { SEARCH_INPUTS, MOVE_TO_INPUT, SEARCH_OUTPUTS, MOVE_TO_OUTPUT }

    /** 一个取放点的读写口（运行时由方块/容器/传送带实现）。 */
    interface Point<T> {
        /** 不改世界地看一眼能取出什么（null = 没货）。 */
        fun peek(): T?

        /** 实际取出（null = 没取到）。 */
        fun extract(): T?

        /** 能否收下（模拟插入，返回 true 表示至少能收一部分）。 */
        fun canAccept(item: T): Boolean

        /** 实际插入，返回放不下的余量（null = 全部放下）。 */
        fun insert(item: T): T?
    }

    var phase: Phase = Phase.SEARCH_INPUTS
        private set
    var progress: Double = 0.0
        private set
    var held: T? = null
        private set
    /** 当前追逐的点下标（-1 = 无）。 */
    var targetIndex: Int = -1
        private set

    /**
     * **段序号**：每次换目标（[select]）或恢复存档（[restoreHeld]）时 +1。
     *
     * 视觉层（[ArmVisualSampler]）靠它判断「刚才那一趟已经结束、这是新的一趟」。
     * 不能只比较 `(phase, targetIndex)`：一整趟跑完后会回到同样的 `SEARCH_INPUTS / -1`，
     * 且 [progress] 已被重置为 0，于是「新一趟的起点」与「上一趟还没走完」在
     * `(phase, targetIndex, progress)` 上完全同形。
     *
     * 更关键的是**[progress] 在重置的那一刻就已经丢了「上一趟走到了哪里」**：
     * `select` 把 progress 归零，而视觉层只在 tick 结束后才读到状态，
     * 于是新的第一帧只能从一个陈旧的起点插值 —— 玩家看到的是「手臂突然从旧位置跳一下」。
     * 有了段序号，视觉层就知道「重置发生了」，可以在判定新段时把**当前正在显示的姿态**
     * 锁存为新的起点（见 [ArmVisualSampler.VisualState.advance]）。
     */
    var segmentSeq: Long = 0L
        private set

    /** 上一次选中的输入点下标（原版 `lastInputIndex`，-1 = 从头开始）。 */
    var lastInputIndex: Int = -1
        private set

    /** 上一次选中的输出点下标（原版 `lastOutputIndex`，-1 = 从头开始）。 */
    var lastOutputIndex: Int = -1
        private set

    /** 从持久化恢复手里的物品（恢复后直接进入找输出）。 */
    fun restoreHeld(item: T?) {
        held = item
        phase = if (item == null) Phase.SEARCH_INPUTS else Phase.SEARCH_OUTPUTS
        progress = 0.0
        targetIndex = -1
        lastInputIndex = -1
        lastOutputIndex = -1
        // 新的一段：视觉层据此锁存当前姿态作为起点，而不是沿用读档前的陈旧姿态。
        segmentSeq++
    }

    /**
     * 推进 [ticks] 个游戏 tick（运行时按 5 tick 批量调用；每 tick 单独判定，与原版逐 tick 等价）。
     *
     * @return 本次是否发生了取或放（运行时据此决定是否持久化 / 刷新显示）
     */
    fun tick(rpm: Double, inputs: List<Point<T>>, outputs: List<Point<T>>, ticks: Int = 1): Boolean {
        var changed = false
        repeat(ticks) { if (step(rpm, inputs, outputs)) changed = true }
        return changed
    }

    private fun step(rpm: Double, inputs: List<Point<T>>, outputs: List<Point<T>>): Boolean {
        val inc = progressPerTick(rpm)
        if (inc <= 0.0) return false
        progress = (progress + inc).coerceAtMost(1.0)
        return when (phase) {
            Phase.SEARCH_INPUTS -> {
                if (progress >= 1.0) {
                    val i = scan(mode, lastInputIndex, inputs) { p ->
                        p.peek()?.let { canPlaceAnywhere(it, outputs) } == true
                    }
                    lastInputIndex = ArmSelection.afterSearch(mode, lastInputIndex, i, inputs.size)
                    if (i >= 0) select(Phase.MOVE_TO_INPUT, i)
                }
                false
            }
            Phase.SEARCH_OUTPUTS -> {
                val h = held
                if (h == null) {
                    select(Phase.SEARCH_INPUTS, -1)
                } else if (progress >= 0.5) {
                    val o = scan(mode, lastOutputIndex, outputs) { p -> p.canAccept(h) }
                    lastOutputIndex = ArmSelection.afterSearch(mode, lastOutputIndex, o, outputs.size)
                    if (o >= 0) select(Phase.MOVE_TO_OUTPUT, o)
                }
                false
            }
            Phase.MOVE_TO_INPUT -> {
                if (progress < 1.0) return false
                val got = inputs.getOrNull(targetIndex)?.extract()
                held = got
                select(if (got != null) Phase.SEARCH_OUTPUTS else Phase.SEARCH_INPUTS, -1)
                got != null
            }
            Phase.MOVE_TO_OUTPUT -> {
                if (progress < 1.0) return false
                val h = held ?: run { select(Phase.SEARCH_INPUTS, -1); return false }
                val point = outputs.getOrNull(targetIndex)
                val rest = if (point != null) point.insert(h) else h
                held = rest
                select(if (rest == null) Phase.SEARCH_INPUTS else Phase.SEARCH_OUTPUTS, -1)
                true
            }
        }
    }

    /** 原版 `getDistributableAmount`：输出端一件都收不下就不去取。 */
    private fun canPlaceAnywhere(item: T, outputs: List<Point<T>>) = outputs.any { it.canAccept(item) }

    /**
     * 按 [ArmSelection] 给出的区间扫描可用点，返回下标（-1 = 没有可用的）。
     *
     * `PREFER_FIRST` 扫全表；`ROUND_ROBIN` 从上一个之后扫到表尾；`FORCED_ROUND_ROBIN` 只看下一个。
     */
    private fun scan(mode: ArmMode, lastIndex: Int, points: List<Point<T>>, usable: (Point<T>) -> Boolean): Int {
        val start = ArmSelection.startIndex(mode, lastIndex)
        val end = ArmSelection.scanEnd(mode, lastIndex, points.size)
        for (i in start until end) {
            val point = points.getOrNull(i) ?: continue
            if (usable(point)) return i
        }
        return -1
    }

    /**
     * 进入新的一段（换目标 / 换阶段）。
     *
     * 这里把 [progress] 归零 —— 所以「上一趟走到了哪里」在归零之后就不再可得，
     * 视觉层必须靠 [segmentSeq] 的变化在归零后**立刻**锁存当前姿态（见 [segmentSeq]）。
     */
    private fun select(next: Phase, index: Int) {
        phase = next
        targetIndex = index
        progress = 0.0
        segmentSeq++
    }

    companion object {
        /** 每 tick 的移动进度：`min(256, |rpm|) / 1024`；停转为 0。 */
        fun progressPerTick(rpm: Double): Double = minOf(256.0, abs(rpm)) / 1024.0
    }
}
