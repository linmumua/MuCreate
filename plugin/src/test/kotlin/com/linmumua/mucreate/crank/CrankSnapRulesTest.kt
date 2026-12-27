package com.linmumua.mucreate.crank

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 曲柄轴心吸附判定（[CrankSnapRules]）的回归测试。
 *
 * 锁定的**为什么**：
 * - `NotApplicable` 与 `Reject` 必须严格区分：前者是「普通放置，照常执行」，
 *   后者是「玩家想吸附但不满足条件，必须取消放置」；混淆会让曲柄掉到旁边一格变成一个摆设；
 * - 判定顺序有语义：曲柄优先报「不能装曲柄」，否则装到曲柄上时玩家会看到误导性的轴向提示；
 * - 「同轴」是硬条件：不同轴装上去不建立任何传动边，物理上只是穿模。
 *
 * @author linmumua
 */
class CrankSnapRulesTest {

    @Test
    fun `点击未登记方块时不进入吸附流程`() {
        assertEquals(
            CrankSnapRules.Decision.NotApplicable,
            CrankSnapRules.evaluate(GearAxis.Y, host = null, hasMountedCrank = false),
            "未登记的方块必须交回常规放置，不能吞掉玩家的右键",
        )
    }

    @Test
    fun `轴向一致时吸附到宿主轴心`() {
        val host = placed(GearType.SMALL, GearAxis.Y)

        val decision = CrankSnapRules.evaluate(GearAxis.Y, host, hasMountedCrank = false)

        assertEquals(CrankSnapRules.Decision.Snap(host), decision)
    }

    @Test
    fun `曲柄不能吸附到曲柄上`() {
        val crank = placed(GearType.CRANK, GearAxis.Y)

        val decision = CrankSnapRules.evaluate(GearAxis.Y, crank, hasMountedCrank = false)

        assertTrue(decision is CrankSnapRules.Decision.Reject)
        assertEquals(CrankSnapRules.Reason.HOST_IS_CRANK, decision.reason)
    }

    @Test
    fun `一个转动件只能装一个曲柄`() {
        val host = placed(GearType.GEARBOX, GearAxis.X)

        val decision = CrankSnapRules.evaluate(GearAxis.X, host, hasMountedCrank = true)

        assertTrue(decision is CrankSnapRules.Decision.Reject)
        assertEquals(CrankSnapRules.Reason.ALREADY_MOUNTED, decision.reason)
    }

    @Test
    fun `轴向不一致时拒绝吸附`() {
        val host = placed(GearType.SHAFT, GearAxis.Z)

        val decision = CrankSnapRules.evaluate(GearAxis.Y, host, hasMountedCrank = false)

        assertTrue(decision is CrankSnapRules.Decision.Reject)
        assertEquals(CrankSnapRules.Reason.AXIS_MISMATCH, decision.reason)
    }

    @Test
    fun `宿主是曲柄且已有挂载时 先报不能装曲柄`() {
        // 判定顺序：曲柄的拒绝原因更具体，不能被"已装曲柄"抢先，
        // 否则提示会让玩家以为是"这个曲柄上已经有一把"，而实际上曲柄根本不能当宿主。
        val crank = placed(GearType.CRANK, GearAxis.Y)

        val decision = CrankSnapRules.evaluate(GearAxis.Y, crank, hasMountedCrank = true)

        assertTrue(decision is CrankSnapRules.Decision.Reject)
        assertEquals(CrankSnapRules.Reason.HOST_IS_CRANK, decision.reason)
    }

    @Test
    fun `可点击的面与轴向一一对应`() {
        assertEquals("顶面或底面", CrankSnapRules.snapFaces(GearAxis.Y))
        assertEquals("东面或西面", CrankSnapRules.snapFaces(GearAxis.X))
        assertEquals("南面或北面", CrankSnapRules.snapFaces(GearAxis.Z))
    }

    private fun placed(type: GearType, axis: GearAxis) = PlacementRules.Placed(type, axis)
}
