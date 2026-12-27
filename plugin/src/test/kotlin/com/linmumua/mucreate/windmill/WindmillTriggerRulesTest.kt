package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.windmill.WindmillStructure.Pos
import com.linmumua.mucreate.windmill.WindmillStructureCollector.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 风车触发规则的单测。
 *
 * ## 业务原因
 *
 * 这三条规则错了都**不会报错**，只会让转速悄悄不对：
 *
 * 1. [WindmillTriggerRules.better]：若让截断结果胜出，偏少的帆数会被写进缓存，
 *    玩家看到"32 片帆只有 1 RPM"且永远不自愈；
 * 2. [WindmillTriggerRules.probe]：漏一个方向，玩家加完帆不涨速（要等 5 秒兜底）；
 * 3. [WindmillTriggerRules.directions]：轴向错就永远找不到帆面，帆数恒为 0。
 *
 * @author linmumua
 */
class WindmillTriggerRulesTest {

    private fun outcome(sails: Int, truncated: Boolean = false, cells: Int = sails) =
        Outcome(sails = sails, cells = cells, truncated = truncated, waves = 1)

    // ------------------------------------------------------------------ better

    @Test
    fun `未截断的完整结果胜过帆更多的截断结果`() {
        val truncated = outcome(sails = 40, truncated = true)
        val complete = outcome(sails = 12)
        // 关键：截断结果帆数更高（40 > 12），但仍必须输 —— 它可能还少数了一部分，
        // 拿它当结论就是"把不完整的数当成定论"。
        assertEquals(complete, WindmillTriggerRules.better(truncated, complete))
        assertEquals(complete, WindmillTriggerRules.better(complete, truncated))
    }

    @Test
    fun `两个都完整时取帆多的`() {
        val small = outcome(sails = 8)
        val big = outcome(sails = 16)
        assertEquals(big, WindmillTriggerRules.better(small, big))
        assertEquals(big, WindmillTriggerRules.better(big, small))
    }

    @Test
    fun `两个都截断时也按帆多取`() {
        val a = outcome(sails = 3, truncated = true)
        val b = outcome(sails = 5, truncated = true)
        assertEquals(b, WindmillTriggerRules.better(a, b))
    }

    @Test
    fun `没有先前结果时直接用新结果`() {
        val fresh = outcome(sails = 9)
        assertEquals(fresh, WindmillTriggerRules.better(null, fresh))
    }

    @Test
    fun `帆数相同时保留先到的`() {
        val first = outcome(sails = 8, cells = 8)
        val second = outcome(sails = 8, cells = 99)
        assertEquals(first, WindmillTriggerRules.better(first, second), "帆数一样时不该被后到的格数改写")
    }

    // ------------------------------------------------------------------ probe

    @Test
    fun `变动格自身与六邻域都要比对`() {
        val center = Pos(10, 64, -3)
        val probe = WindmillTriggerRules.probe(center)
        assertEquals(7, probe.size, "自身 + 6 邻域")
        assertTrue(center in probe)
        for ((dx, dy, dz) in listOf(
            Triple(1, 0, 0), Triple(-1, 0, 0),
            Triple(0, 1, 0), Triple(0, -1, 0),
            Triple(0, 0, 1), Triple(0, 0, -1),
        )) {
            assertTrue(center.offset(dx, dy, dz) in probe, "方向 $dx,$dy,$dz 必须被覆盖")
        }
    }

    @Test
    fun `斜角不在比对范围内`() {
        val center = Pos(0, 0, 0)
        val probe = WindmillTriggerRules.probe(center)
        // Create 的结构搜索是正交 6 向，斜角相邻不算贴着结构
        assertFalse(Pos(1, 1, 0) in probe)
        assertFalse(Pos(1, 0, 1) in probe)
        assertFalse(Pos(0, 1, 1) in probe)
    }

    @Test
    fun `结构里有变动格或它的邻居就算相关`() {
        val cells = setOf(Pos(0, 0, 0), Pos(0, 0, 1))
        assertTrue(WindmillTriggerRules.affected(cells, WindmillTriggerRules.probe(Pos(0, 0, 2))), "贴着结构加帆要命中")
        assertTrue(WindmillTriggerRules.affected(cells, WindmillTriggerRules.probe(Pos(0, 0, 1))), "拆掉结构里的帆要命中")
        assertFalse(WindmillTriggerRules.affected(cells, WindmillTriggerRules.probe(Pos(9, 9, 9))), "远处变动不该惊动这台")
    }

    @Test
    fun `空结构不与任何变动相关`() {
        assertFalse(WindmillTriggerRules.affected(emptySet(), WindmillTriggerRules.probe(Pos(0, 0, 0))))
    }

    // ------------------------------------------------------------------ directions

    @Test
    fun `每个轴向给出互反的两端`() {
        for (axis in GearAxis.entries) {
            val dirs = WindmillTriggerRules.directions(axis)
            assertEquals(2, dirs.size, "$axis 应有两个方向")
            val (a, b) = dirs
            assertEquals(-a.first, b.first)
            assertEquals(-a.second, b.second)
            assertEquals(-a.third, b.third)
        }
    }

    @Test
    fun `轴向与坐标轴一一对应`() {
        assertEquals(listOf(Triple(1, 0, 0), Triple(-1, 0, 0)), WindmillTriggerRules.directions(GearAxis.X))
        assertEquals(listOf(Triple(0, 1, 0), Triple(0, -1, 0)), WindmillTriggerRules.directions(GearAxis.Y))
        assertEquals(listOf(Triple(0, 0, 1), Triple(0, 0, -1)), WindmillTriggerRules.directions(GearAxis.Z))
    }
}
