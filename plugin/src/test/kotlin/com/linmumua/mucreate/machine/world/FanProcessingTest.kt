package com.linmumua.mucreate.machine.world

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 鼓风机风流加工的纯逻辑回归测试。
 *
 * 锁定的是玩家可见的结果：吹过水要洗出燧石/黏土而不是熔炼、吹过灵魂火要缠魂、
 * 吹过营火只烟熏食物、吹过岩浆才熔炼矿石；不认识的方块/物品一律不动（绝不吞物品）。
 *
 * @author linmumua
 */
class FanProcessingTest {

    // ---------------------------------------------------------------- 介质 → 加工类型

    @Test
    fun `岩浆与火是熔炼介质`() {
        assertEquals(FanProcessing.Kind.SMELTING, FanProcessing.kindOfMedium("LAVA"))
        assertEquals(FanProcessing.Kind.SMELTING, FanProcessing.kindOfMedium("FIRE"))
    }

    @Test
    fun `水是洗涤介质`() {
        assertEquals(FanProcessing.Kind.WASHING, FanProcessing.kindOfMedium("WATER"))
    }

    @Test
    fun `灵魂火与灵魂营火是缠魂介质，普通营火是烟熏`() {
        assertEquals(FanProcessing.Kind.HAUNTING, FanProcessing.kindOfMedium("SOUL_FIRE"))
        assertEquals(FanProcessing.Kind.HAUNTING, FanProcessing.kindOfMedium("SOUL_CAMPFIRE"))
        // 关键：SOUL_CAMPFIRE 不能被当成普通 CAMPFIRE
        assertEquals(FanProcessing.Kind.SMOKING, FanProcessing.kindOfMedium("CAMPFIRE"))
    }

    @Test
    fun `空气等非介质不触发加工`() {
        assertNull(FanProcessing.kindOfMedium("AIR"))
        assertNull(FanProcessing.kindOfMedium("STONE"))
        assertNull(FanProcessing.kindOfMedium("WATER_CAULDRON"))
    }

    // ---------------------------------------------------------------- 加工产物

    @Test
    fun `洗涤把砾石洗成燧石、沙子洗成黏土球`() {
        assertEquals("FLINT", FanProcessing.transform(FanProcessing.Kind.WASHING, "GRAVEL"))
        assertEquals("CLAY_BALL", FanProcessing.transform(FanProcessing.Kind.WASHING, "SAND"))
        // 洗涤不处理矿石（那是熔炼的事）
        assertNull(FanProcessing.transform(FanProcessing.Kind.WASHING, "IRON_ORE"))
    }

    @Test
    fun `缠魂把沙子变灵魂沙、砾石变灵魂土`() {
        assertEquals("SOUL_SAND", FanProcessing.transform(FanProcessing.Kind.HAUNTING, "SAND"))
        assertEquals("SOUL_SOIL", FanProcessing.transform(FanProcessing.Kind.HAUNTING, "GRAVEL"))
        assertNull(FanProcessing.transform(FanProcessing.Kind.HAUNTING, "STONE"))
    }

    @Test
    fun `烟熏只处理生食，不处理矿石`() {
        assertEquals("COOKED_BEEF", FanProcessing.transform(FanProcessing.Kind.SMOKING, "BEEF"))
        assertEquals("BAKED_POTATO", FanProcessing.transform(FanProcessing.Kind.SMOKING, "POTATO"))
        assertNull(FanProcessing.transform(FanProcessing.Kind.SMOKING, "IRON_ORE"))
    }

    @Test
    fun `熔炼委托给既有熔炼表，矿石与生食都能处理`() {
        assertEquals("IRON_INGOT", FanProcessing.transform(FanProcessing.Kind.SMELTING, "RAW_IRON"))
        assertEquals("GLASS", FanProcessing.transform(FanProcessing.Kind.SMELTING, "SAND"))
        assertEquals("COOKED_BEEF", FanProcessing.transform(FanProcessing.Kind.SMELTING, "BEEF"))
        // 无配方物品返回 null（调用方保留原物）
        assertNull(FanProcessing.transform(FanProcessing.Kind.SMELTING, "DIAMOND"))
    }

    @Test
    fun `同一物品在不同介质下得到不同产物，介质决定加工`() {
        // 沙子：熔炼→玻璃，洗涤→黏土球，缠魂→灵魂沙
        assertEquals("GLASS", FanProcessing.transform(FanProcessing.Kind.SMELTING, "SAND"))
        assertEquals("CLAY_BALL", FanProcessing.transform(FanProcessing.Kind.WASHING, "SAND"))
        assertEquals("SOUL_SAND", FanProcessing.transform(FanProcessing.Kind.HAUNTING, "SAND"))
    }

    // ---------------------------------------------------------------- 风柱介质区间（推风 / 拉风）

    /**
     * 用「距离 → 介质」表建一根风柱：距离 1 起算，表里没列的格子当空气。
     *
     * 推风/拉风的扫描方向、类型携带方向、区间边界全部由 [FanProcessing.segments] 负责，
     * 这里只描述场景。
     */
    private fun fanSegments(reach: Int, pushing: Boolean, vararg mediums: Pair<Int, FanProcessing.Kind>) =
        mediums.toMap().let { byDistance ->
            FanProcessing.segments(reach, pushing) { byDistance[it] }
        }

    @Test
    fun `推风时介质属性向远端携带，介质之前不加工`() {
        // 风机 → 第 2 格水 → 第 5 格岩浆 → 远端第 8 格
        val seg = fanSegments(8, pushing = true, 2 to FanProcessing.Kind.WASHING, 5 to FanProcessing.Kind.SMELTING)

        // 区间边界：第 1 格是"还没穿过介质"的空段，第 2 格起是水
        assertEquals(
            listOf(
                FanProcessing.Segment(0, 1, null),
                FanProcessing.Segment(1, 4, FanProcessing.Kind.WASHING),
                FanProcessing.Segment(4, 8, FanProcessing.Kind.SMELTING),
            ),
            seg,
        )
        // 风机与第一处介质之间不加工
        assertNull(FanProcessing.kindAt(seg, true, 0.5, 8.0))
        // 进了水就是洗涤，一直到岩浆前
        assertEquals(FanProcessing.Kind.WASHING, FanProcessing.kindAt(seg, true, 2.0, 8.0))
        assertEquals(FanProcessing.Kind.WASHING, FanProcessing.kindAt(seg, true, 4.0, 8.0))
        // 进了岩浆换成熔炼，并带到远端
        assertEquals(FanProcessing.Kind.SMELTING, FanProcessing.kindAt(seg, true, 4.5, 8.0))
        assertEquals(FanProcessing.Kind.SMELTING, FanProcessing.kindAt(seg, true, 8.0, 8.0))
    }

    @Test
    fun `拉风时介质属性向近端携带，远端之外不加工`() {
        // 同一场景反过来吸：气流从第 8 格往风机走，先过岩浆再过水
        val seg = fanSegments(8, pushing = false, 2 to FanProcessing.Kind.WASHING, 5 to FanProcessing.Kind.SMELTING)

        // 比最后一处介质更远的空气还没带上任何属性
        assertNull(FanProcessing.kindAt(seg, false, 6.0, 8.0))
        assertNull(FanProcessing.kindAt(seg, false, 8.0, 8.0))
        // 过了岩浆、还没到水：熔炼
        assertEquals(FanProcessing.Kind.SMELTING, FanProcessing.kindAt(seg, false, 4.0, 8.0))
        // 从水到风机这一段是洗涤
        assertEquals(FanProcessing.Kind.WASHING, FanProcessing.kindAt(seg, false, 1.0, 8.0))
    }

    @Test
    fun `同一介质布局下正反风的介质优先级相反`() {
        // 回归锁：以前两个方向都只认"离风机最近的介质"（水），反转时这一格应该被岩浆带上
        val push = fanSegments(8, pushing = true, 2 to FanProcessing.Kind.WASHING, 5 to FanProcessing.Kind.SMELTING)
        val pull = fanSegments(8, pushing = false, 2 to FanProcessing.Kind.WASHING, 5 to FanProcessing.Kind.SMELTING)

        assertEquals(FanProcessing.Kind.WASHING, FanProcessing.kindAt(push, true, 3.0, 8.0))
        assertEquals(FanProcessing.Kind.SMELTING, FanProcessing.kindAt(pull, false, 3.0, 8.0))
    }

    @Test
    fun `风柱里没有任何介质时哪个偏移都不加工`() {
        for (pushing in listOf(true, false)) {
            val seg = fanSegments(10, pushing)
            for (offset in listOf(0.0, 0.5, 3.0, 9.5, 10.0)) {
                assertNull(FanProcessing.kindAt(seg, pushing, offset, 10.0))
            }
        }
    }

    @Test
    fun `紧贴风机的介质从第 0 格就开始生效`() {
        val push = fanSegments(6, pushing = true, 1 to FanProcessing.Kind.SMELTING)
        assertEquals(FanProcessing.Kind.SMELTING, FanProcessing.kindAt(push, true, 0.0, 6.0))
        assertEquals(FanProcessing.Kind.SMELTING, FanProcessing.kindAt(push, true, 5.5, 6.0))
    }

    @Test
    fun `实心方块截断风程，墙后的介质不参与`() {
        // 第 4 格是实心方块：风只到第 3 格，墙后的岩浆（第 5 格）带不上属性
        val reach = WorldMachineMath.fanReach(10) { i -> i <= 3 }
        assertEquals(3, reach)
        val seg = FanProcessing.segments(reach, pushing = true) { i ->
            if (i == 2) FanProcessing.Kind.WASHING else null
        }

        assertEquals(FanProcessing.Kind.WASHING, FanProcessing.kindAt(seg, true, 2.5, reach.toDouble()))
        // 超出实际风程：即使外面还有岩浆也不加工
        assertNull(FanProcessing.kindAt(seg, true, 3.5, reach.toDouble()))
    }

    // ---------------------------------------------------------------- 加工进度（跨介质不继承）

    @Test
    fun `同介质同物品才继续累计，换介质或换物品都清零`() {
        val first = FanProcessing.advance(null, FanProcessing.Kind.WASHING, "SAND", 2)
        assertEquals(2, first.ticks)
        val second = FanProcessing.advance(first, FanProcessing.Kind.WASHING, "SAND", 2)
        assertEquals(4, second.ticks)

        // 同一根风柱里被推进岩浆段：换介质，不继承水洗的进度
        assertEquals(2, FanProcessing.advance(second, FanProcessing.Kind.SMELTING, "SAND", 2).ticks)
        // 物品被换成另一种：同样清零
        assertEquals(2, FanProcessing.advance(second, FanProcessing.Kind.WASHING, "GRAVEL", 2).ticks)
    }

    @Test
    fun `跨介质后必须在新介质里重新吹满时长`() {
        var p: FanProcessing.Progress? = null
        repeat(74) { p = FanProcessing.advance(p, FanProcessing.Kind.WASHING, "SAND", 2) }
        // 148 tick：只差最后一下就能洗成黏土球
        assertEquals(WorldMachineMath.FAN_SMELT_TICKS - 2, p!!.ticks)

        // 这一段被吹进岩浆：进度作废，必须重新吹满，不能靠水洗的时长直接出锅
        p = FanProcessing.advance(p, FanProcessing.Kind.SMELTING, "SAND", 2)
        assertEquals(2, p!!.ticks)
        assertTrue(p!!.ticks < WorldMachineMath.FAN_SMELT_TICKS)
    }
}
