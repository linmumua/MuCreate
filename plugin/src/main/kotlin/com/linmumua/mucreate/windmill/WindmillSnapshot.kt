package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis

/**
 * 一套**已装配风车**的完整快照（纯数据，不依赖 Bukkit）。
 *
 * ## 为什么必须有快照，而且它必须是权威
 *
 * 装配的动作是「正常载体 ⇄ 运动结构」：世界里的帆格会被**无掉落移除**，视觉改成
 * 一组跟随旋转的包显示。问题在于结构收集是 **BFS 读方块**：
 *
 * ```
 * 装配成功 → 载体没了 → 下一轮 BFS 读到空气 → 帆=0 → 判定「不装配」→ 拆掉渲染
 * → 载体已被移除、快照也丢了 → 玩家那台 21 片帆的风车变成"看不见也转不动的空架子"
 * ```
 *
 * 这不是推测，是"先按方块判结构"这套实现的必然结果。所以**装配成功后，
 * 活动结构的权威从世界方块转移到本快照**：BFS 结果不再能覆盖它，
 * 帆数、格集、轴向、相位都从快照读；只有显式拆卸（[WindmillSnapshot.assembled] 落回
 * `false` 且载体已按格恢复）之后，世界才重新成为权威。
 *
 * ## 什么时候落盘
 *
 * 装配事务的顺序是：
 *
 * 1. **先写快照并同步落盘**（[WindmillSnapshotStore.saveNow]）——此刻世界还没动；
 * 2. 再按区域无掉落移除载体；
 * 3. 再整组提交第一帧包视觉；
 * 4. 任一步失败 → 按快照回滚已移除的格子，并把快照标记为未装配。
 *
 * 只有第 1 步先落盘，第 2、3 步中途崩服才可能靠快照把方块放回去；
 * 反过来（先拆方块再记快照）一旦崩服就是永久丢失。
 *
 * ## 字段的用途
 *
 * @property world 世界名
 * @property x / y / z 轴承方块坐标（结构身份）
 * @property axis 旋转轴（快照权威：锚点表丢了也还能转）
 * @property generation 重建代数（每重建一次 +1，旧代帧被包提交层拒绝）
 * @property sails 帆数（= 结构里帆格数；21 片 ⇒ 2 RPM ⇒ 30 秒一圈）
 * @property phase 上次已知相位（度）。重建/重启后从这里继续转，绝不回 0°
 * @property assembled 是否处于装配态（`true` = 快照权威；`false` = 世界权威）
 * @property cells 完整格记录（身份 + 法线 + 旧家具 UUID），拆卸按它逐格恢复
 *
 * @author linmumua
 */
data class WindmillSnapshot(
    val world: String,
    val x: Int,
    val y: Int,
    val z: Int,
    val axis: GearAxis,
    val generation: Int,
    val sails: Int,
    val phase: Double,
    val assembled: Boolean,
    val cells: List<WindmillSailIdentity>,
) {

    /** 轴承键（与 [WindmillFeature] 的状态键、[WindmillSails] 的缓存键同口径）。 */
    val key: String get() = "$world|$x|$y|$z"

    /** 格集（结构权威判定用）。 */
    val cellSet: Set<WindmillStructure.Pos> get() = cells.mapTo(HashSet(cells.size)) { it.pos }

    /** 装配时**可动**的格（旧 CE 家具不可动，只藏视觉）。 */
    val movableCells: List<WindmillSailIdentity> get() = cells.filter { it.worldMutable }

    /** 换代（重建时 +1）。 */
    fun nextGeneration(): WindmillSnapshot = copy(generation = generation + 1)

    fun withAssembled(flag: Boolean): WindmillSnapshot = copy(assembled = flag)

    /** 落盘用的扁平结构（只允许标量 / 列表，便于 SnakeYAML 直接 dump）。 */
    fun encode(): Map<String, Any> = linkedMapOf(
        "axis" to axis.name,
        "generation" to generation,
        "sails" to sails,
        "phase" to phase,
        "assembled" to assembled,
        "cells" to cells.map { it.encode() },
    )

    companion object {

        /** 从落盘结构还原；任何关键字段坏掉都返回 `null`（**不猜默认值**）。 */
        fun decode(world: String, x: Int, y: Int, z: Int, node: Map<*, *>): WindmillSnapshot? {
            val axis = runCatching { GearAxis.valueOf(node["axis"].toString()) }.getOrNull() ?: return null
            val generation = (node["generation"] as? Number)?.toInt() ?: return null
            val sails = (node["sails"] as? Number)?.toInt() ?: return null
            val phase = (node["phase"] as? Number)?.toDouble() ?: 0.0
            val assembled = (node["assembled"] as? Boolean) ?: false
            val cells = (node["cells"] as? List<*>).orEmpty()
                .mapNotNull { WindmillSailIdentity.decode(it.toString()) }
            // 格记录解析失败不致命：那几格会在拆卸时被记为"无法恢复"并保留快照，
            // 但帆数与格集若整体为空则说明这份记录已经无意义。
            if (cells.isEmpty() && sails > 0) return null
            return WindmillSnapshot(world, x, y, z, axis, generation, sails, phase, assembled, cells)
        }
    }
}
