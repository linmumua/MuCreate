package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis

/**
 * 风车触发的**纯判定规则**（不依赖 Bukkit，可单测）。
 *
 * 从 [WindmillFeature] 里抽出来的三个判断，都是"写错了不会报错、只会静默算错"的类型：
 *
 * 1. [better] —— 两个候选结构谁更可信。**截断结果永远不能赢**，否则偏少的帆数会写进缓存；
 * 2. [probe] —— "帆变化"要通知哪些轴承：变动格 + 6 邻域。少一个方向就会漏掉
 *    正在扩大的帆面（新加的帆贴着旧结构，一定落在某个邻居位上）；
 * 3. [directions] —— 沿轴向的两侧种子方向。轴向写错就永远找不到帆面。
 *
 * @author linmumua
 */
object WindmillTriggerRules {

    /** 该轴向的两端方向（互为相反数）。 */
    fun directions(axis: GearAxis): List<Triple<Int, Int, Int>> = when (axis) {
        GearAxis.X -> listOf(Triple(1, 0, 0), Triple(-1, 0, 0))
        GearAxis.Y -> listOf(Triple(0, 1, 0), Triple(0, -1, 0))
        GearAxis.Z -> listOf(Triple(0, 0, 1), Triple(0, 0, -1))
    }

    /**
     * "帆在这一格变了" → 需要比对的格集：自身 + 6 邻域（**不含斜角**）。
     *
     * 为什么含自身：拆掉的那片帆本来就在结构里，格集里一定有它。
     * 为什么含邻域：新加的帆贴在既有结构边上，自身还不在格集里。
     */
    fun probe(pos: WindmillStructure.Pos): Set<WindmillStructure.Pos> = buildSet {
        add(pos)
        add(pos.offset(1, 0, 0)); add(pos.offset(-1, 0, 0))
        add(pos.offset(0, 1, 0)); add(pos.offset(0, -1, 0))
        add(pos.offset(0, 0, 1)); add(pos.offset(0, 0, -1))
    }

    /** 这台轴承的结构里是否含有 [probe] 里的任一格（= 这次变动与它有关）。 */
    fun affected(cells: Set<WindmillStructure.Pos>, probe: Set<WindmillStructure.Pos>): Boolean =
        cells.any { it in probe }

    /**
     * 两个候选结果谁更可信：**未截断优先**，其次帆多优先。
     *
     * 截断优先级的理由：截断意味着"还有结构没数到"，它的帆数只会偏少。
     * 拿它跟完整结果比帆数没有意义 —— 完整结果哪怕帆更少也更可信
     * （少帆可能只是另一侧真的没有帆面）。
     */
    fun better(
        a: WindmillStructureCollector.Outcome?,
        b: WindmillStructureCollector.Outcome,
    ): WindmillStructureCollector.Outcome {
        if (a == null) return b
        if (a.truncated != b.truncated) return if (a.truncated) b else a
        return if (b.sails > a.sails) b else a
    }
}
