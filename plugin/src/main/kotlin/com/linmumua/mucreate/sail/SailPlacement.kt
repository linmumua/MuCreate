package com.linmumua.mucreate.sail

import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import kotlin.math.sqrt

/**
 * 「这一下右键应该把帆放到哪一格、朝哪一面」的**纯计算**部分。
 *
 * 预览（A7）与实际放置共用这一份结果，所以"预览摆哪、落下去就在哪"不是靠两边各写一遍
 * 相同逻辑，而是根本没有第二份逻辑。
 *
 * ## 两条规则（与 Create `SailBlock.PlacementHelper` 同口径）
 *
 * 1. **点在已有帆上**：取被点帆的 `normal`，**排除法线轴**，只在同一平面的四邻格里找
 *    第一个空格；新帆继承被点帆的 `normal`。四格全占 → [Plan.NoRoom]。
 *    绝不回退成"按点击面放"——那会让帆翻面（法线从平面法线变成某个侧面）。
 * 2. **点在其他方块上**：目标格 = 被点格沿点击面外移一格，`normal` = 点击面方向
 *    （帆布朝外，背对支撑方块）。
 *
 * ## 为什么排序要按命中点
 *
 * 玩家总是往自己瞄的那一角续放。按"命中点到候选格中心的距离"排序，得到的顺序与
 * Create 的 `orderedByDistanceExceptAxis` 一致；距离相同再按固定顺序兜底，
 * 保证纯函数可测（同一输入永远同一结果）。
 *
 * @author linmumua
 */
object SailPlacement {

    /** 一个方块格坐标。 */
    data class Cell(val x: Int, val y: Int, val z: Int) {

        /** 沿某法线方向偏移一格。 */
        fun offset(normal: SailNormal): Cell =
            Cell(x + normal.stepX, y + normal.stepY, z + normal.stepZ)
    }

    /** 候选格此刻的状态（由调用方查询给出）。 */
    sealed interface CellView {
        /** 可以放（空气 / 可替换方块）。 */
        data object Free : CellView

        /** 已经是一片帆（记下它的法线，续放要继承）。 */
        data class Sail(val normal: SailNormal) : CellView

        /** 被别的方块占着（含非帆的 CE 方块）。 */
        data object Blocked : CellView
    }

    /**
     * 一次右键的输入。
     *
     * @param cell 被点的方块格
     * @param face 点击面（从被点格指向外侧）
     * @param hitX / hitY / hitZ 命中点世界坐标（用于四邻格排序）
     */
    data class Click(
        val cell: Cell,
        val face: BlockFace,
        val hitX: Double,
        val hitY: Double,
        val hitZ: Double,
    )

    /** 解析结果。 */
    sealed interface Plan {
        /** 放到 [cell]，法线为 [normal]。 */
        data class Place(val cell: Cell, val normal: SailNormal) : Plan

        /** 被点帆所在的平面里四邻格全占：这次不放（**不**回退成按面放）。 */
        data object NoRoom : Plan

        /** 目标格被占：这次不放（不覆盖原方块）。 */
        data object Occupied : Plan
    }

    /**
     * 解析一次点击。
     *
     * @param view 候选格查询（纯函数形式，便于单测；世界实现在 [viewOf]）
     */
    fun resolve(click: Click, view: (Int, Int, Int) -> CellView): Plan {
        val clicked = view(click.cell.x, click.cell.y, click.cell.z)
        if (clicked is CellView.Sail) {
            val normal = clicked.normal
            val ordered = orderByHitDistance(click, normal)
            for (candidate in ordered) {
                if (view(candidate.x, candidate.y, candidate.z) == CellView.Free) {
                    return Plan.Place(candidate, normal)
                }
            }
            return Plan.NoRoom
        }
        val normal = SailNormal.fromBlockFace(click.face) ?: return Plan.Occupied
        val target = click.cell.offset(normal)
        return if (view(target.x, target.y, target.z) == CellView.Free) {
            Plan.Place(target, normal)
        } else {
            Plan.Occupied
        }
    }

    /**
     * 同一平面内的四邻格，按「命中点到格中心」的距离升序。
     *
     * 距离相同（例如正对格心命中）时按 [SailNormal.inPlaneNeighbours] 的固定顺序，
     * 保证结果可复现。
     */
    fun orderByHitDistance(click: Click, normal: SailNormal): List<Cell> {
        val candidates = normal.inPlaneNeighbours.map { dir ->
            val cell = click.cell.offset(dir)
            dir to distanceToCenter(click, cell)
        }
        return candidates
            .sortedWith(compareBy({ it.second }, { normal.inPlaneNeighbours.indexOf(it.first) }))
            .map { click.cell.offset(it.first) }
    }

    private fun distanceToCenter(click: Click, cell: Cell): Double {
        val dx = click.hitX - (cell.x + 0.5)
        val dy = click.hitY - (cell.y + 0.5)
        val dz = click.hitZ - (cell.z + 0.5)
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    // ---------------------------------------------------------------- 世界适配

    /**
     * 世界侧只读查询：该格能不能放帆。
     *
     * 判据顺序刻意是「先认帆，再看可替换」：
     * - 已经是帆 → [CellView.Sail]（续放要继承它的法线，不是"占用"）；
     * - 可替换（空气 / 水 / 草）→ [CellView.Free]；
     * - 其余 → [CellView.Blocked]（含非帆的 CE 方块：它们的载体/家具方块不可替换）。
     *
     * 只读，不写世界，任意区域线程可调。
     */
    fun viewOf(block: Block): CellView {
        SailCarrier.probe(block)?.let { return CellView.Sail(it.normal) }
        return if (runCatching { block.isReplaceable }.getOrDefault(false)) CellView.Free else CellView.Blocked
    }
}
