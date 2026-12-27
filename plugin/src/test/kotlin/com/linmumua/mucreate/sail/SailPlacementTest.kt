package com.linmumua.mucreate.sail

import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 「这一下右键把帆放到哪一格、朝哪一面」的解析。
 *
 * ## 这些用例保护什么
 *
 * 预览（A7）与实际放置共用这一份结果。它错在哪，玩家就会看到"预览摆正了、落下去翻了面"。
 * 三条硬要求：
 *
 * 1. 点在已有帆上 → 只在**同一平面**里找四邻格，新帆**继承**被点帆的法线；
 * 2. 四邻格全占 → 失败，**不回退**成按点击面放（那会让帆翻面）；
 * 3. 点在别的方块上 → 沿点击面外移一格，法线 = 点击面方向。
 *
 * @author linmumua
 */
class SailPlacementTest {

    private val cell = SailPlacement.Cell(0, 64, 0)

    @Test
    fun `点在帆上时只在同一平面找四邻格`() {
        // 命中点偏东：第一个候选应是东侧格，且新帆继承被点帆的 normal（UP）
        val click = SailPlacement.Click(cell, BlockFace.UP, hitX = 0.95, hitY = 0.5, hitZ = 0.55)
        val plan = SailPlacement.resolve(click) { x, y, z ->
            if (x == 0 && y == 64 && z == 0) SailPlacement.CellView.Sail(SailNormal.UP) else SailPlacement.CellView.Free
        }
        assertEquals(SailPlacement.Plan.Place(SailPlacement.Cell(1, 64, 0), SailNormal.UP), plan)
    }

    @Test
    fun `续放不顺着法线摞叠`() {
        // normal=UP 时，正上方(0,65,0)与正下方(0,63,0)都不是候选：它们在同一根轴上
        val click = SailPlacement.Click(cell, BlockFace.UP, hitX = 0.5, hitY = 0.5, hitZ = 0.5)
        val visited = ArrayList<SailPlacement.Cell>()
        SailPlacement.resolve(click) { x, y, z ->
            visited += SailPlacement.Cell(x, y, z)
            if (x == 0 && y == 64 && z == 0) SailPlacement.CellView.Sail(SailNormal.UP) else SailPlacement.CellView.Free
        }
        assertTrue(SailPlacement.Cell(0, 65, 0) !in visited, "不能顺着法线往上摞")
        assertTrue(SailPlacement.Cell(0, 63, 0) !in visited, "不能顺着法线往下摞")
    }

    @Test
    fun `四邻格全占时不回退成按面放`() {
        // 这是"翻面"最典型的退化路径：找不到平面内的空位就退回按点击面放，
        // 结果新帆的法线变成了某个侧面。必须直接失败。
        val click = SailPlacement.Click(cell, BlockFace.UP, hitX = 0.5, hitY = 0.5, hitZ = 0.5)
        val plan = SailPlacement.resolve(click) { x, y, z ->
            if (x == 0 && y == 64 && z == 0) {
                SailPlacement.CellView.Sail(SailNormal.UP)
            } else {
                SailPlacement.CellView.Blocked
            }
        }
        assertEquals(SailPlacement.Plan.NoRoom, plan)
    }

    @Test
    fun `被点帆的四个水平邻居按命中点排序`() {
        val click = SailPlacement.Click(cell, BlockFace.UP, hitX = 0.5, hitY = 0.5, hitZ = 0.05)
        val ordered = SailPlacement.orderByHitDistance(click, SailNormal.UP)
        assertEquals(SailPlacement.Cell(0, 64, -1), ordered.first(), "命中点偏北，第一个候选应是北侧格")
        assertEquals(4, ordered.size)
        assertEquals(4, ordered.toSet().size, "四个候选不能重复")
    }

    @Test
    fun `点在普通方块上沿点击面外移且法线取点击面`() {
        // 点地面方块的顶面：帆放在上方一格，帆布朝上（背对支撑方块）
        // 支撑方块实心 ⇒ 被点格 Blocked；落点格是空气 ⇒ Free。
        // 两边都给 Blocked 会让"目标格被占"成立，resolve 正确地返回 Occupied
        // （那条契约由下面的 `目标格被占时不覆盖` 单独锁），本用例就测不到偏移与法线了。
        val click = SailPlacement.Click(cell, BlockFace.UP, hitX = 0.5, hitY = 1.0, hitZ = 0.5)
        val plan = SailPlacement.resolve(click) { x, y, z ->
            if (x == 0 && y == 65 && z == 0) SailPlacement.CellView.Free else SailPlacement.CellView.Blocked
        }
        assertEquals(SailPlacement.Plan.Place(SailPlacement.Cell(0, 65, 0), SailNormal.UP), plan)

        // 点墙面：法线 = 点击面（帆布朝外）
        val wallClick = SailPlacement.Click(cell, BlockFace.NORTH, hitX = 0.5, hitY = 0.5, hitZ = 0.0)
        val wallPlan = SailPlacement.resolve(wallClick) { x, y, z ->
            if (x == 0 && y == 64 && z == -1) SailPlacement.CellView.Free else SailPlacement.CellView.Blocked
        }
        assertEquals(SailPlacement.Plan.Place(SailPlacement.Cell(0, 64, -1), SailNormal.NORTH), wallPlan)
    }

    @Test
    fun `目标格被占时不覆盖`() {
        val click = SailPlacement.Click(cell, BlockFace.UP, hitX = 0.5, hitY = 1.0, hitZ = 0.5)
        val plan = SailPlacement.resolve(click) { _, _, _ -> SailPlacement.CellView.Blocked }
        assertEquals(SailPlacement.Plan.Occupied, plan)
    }

    @Test
    fun `非六向点击面不猜方向`() {
        val click = SailPlacement.Click(cell, BlockFace.SELF, hitX = 0.5, hitY = 0.5, hitZ = 0.5)
        assertEquals(SailPlacement.Plan.Occupied, SailPlacement.resolve(click) { _, _, _ -> SailPlacement.CellView.Free })
    }

    @Test
    fun `同一输入永远同一结果`() {
        // 纯函数：排序里距离相同时必须靠固定顺序兜底，否则同一位置两次点击可能放到不同格
        val click = SailPlacement.Click(cell, BlockFace.UP, hitX = 0.5, hitY = 0.5, hitZ = 0.5)
        val first = SailPlacement.orderByHitDistance(click, SailNormal.UP)
        repeat(5) {
            assertEquals(first, SailPlacement.orderByHitDistance(click, SailNormal.UP))
        }
    }

    @Test
    fun `横向帆的平面内四邻不含法线轴`() {
        // normal=NORTH（Z 轴）时，候选是 UP/DOWN/EAST/WEST
        val click = SailPlacement.Click(cell, BlockFace.NORTH, hitX = 0.5, hitY = 0.5, hitZ = 0.5)
        val ordered = SailPlacement.orderByHitDistance(click, SailNormal.NORTH)
        assertTrue(ordered.none { it.z != 0 }, "法线轴（Z）上的邻居不能成为候选")
        assertEquals(4, ordered.size)
    }
}
