package com.linmumua.mucreate.machine.heat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 燃烧室加热等级与燃料消耗的单测（口径来自 Create 6.0.10 BlazeBurnerBlockEntity 字节码）。
 *
 * 业务原因：加热等级决定 heated / superheated 配方能不能跑；燃料耗尽不降级，
 * 等于一块煤永久供热。
 *
 * @author linmumua
 */
class BlazeHeatTest {

    @Test
    fun `无燃料为阴燃，不算加热`() {
        assertEquals(HeatLevel.SMOULDERING, BurnerState.EMPTY.heatLevel())
        assertEquals(false, HeatCondition.HEATED.test(BurnerState.EMPTY.heatLevel()))
    }

    @Test
    fun `投煤进入加热，投烈焰蛋糕进入超热`() {
        val (fuel, time) = assertNotNull(BlazeFuels.fuelOf("minecraft:coal"))
        assertEquals(1_600, time)
        assertEquals(HeatLevel.KINDLED, assertNotNull(BurnerState.EMPTY.tryInsert(fuel, time, true)).heatLevel())
        val (cake, cakeTime) = assertNotNull(BlazeFuels.fuelOf("create:blaze_cake"))
        assertEquals(HeatLevel.SEETHING, assertNotNull(BurnerState.EMPTY.tryInsert(cake, cakeTime, true)).heatLevel())
    }

    @Test
    fun `普通燃料耗尽降回阴燃`() {
        val lit = BurnerState(BurnerFuel.NORMAL, 1_600)
        assertEquals(HeatLevel.KINDLED, lit.advance(1_000).heatLevel())
        assertEquals(BurnerState.EMPTY, lit.advance(1_600))
        assertEquals(HeatLevel.SMOULDERING, lit.advance(5_000).heatLevel())
    }

    @Test
    fun `剩余不足 1点25% 进入 FADING，仍算加热`() {
        val s = BurnerState(BurnerFuel.NORMAL, 100)
        assertEquals(HeatLevel.FADING, s.heatLevel())
        assertEquals(true, HeatCondition.HEATED.test(s.heatLevel()))
    }

    @Test
    fun `超热耗尽先降为加热 5000 tick，再熄灭`() {
        val s = BurnerState(BurnerFuel.SPECIAL, 3_200)
        val after = s.advance(3_200)
        assertEquals(BurnerState(BurnerFuel.NORMAL, 5_000), after)
        assertEquals(HeatLevel.KINDLED, after.heatLevel())
        assertEquals(BurnerState.EMPTY, s.advance(3_200 + 5_000))
    }

    @Test
    fun `超热时不接受普通燃料`() {
        assertNull(BurnerState(BurnerFuel.SPECIAL, 3_000).tryInsert(BurnerFuel.NORMAL, 1_600, true))
    }

    @Test
    fun `玩家投料叠加到上限 10000`() {
        val s = BurnerState(BurnerFuel.NORMAL, 9_000)
        assertEquals(10_000, assertNotNull(s.tryInsert(BurnerFuel.NORMAL, 1_600, true)).remaining)
        // 原版字节码：已满 10000 时玩家投料仍被接受，剩余时间保持 10000（不溢出）
        assertEquals(10_000, assertNotNull(BurnerState(BurnerFuel.NORMAL, 10_000).tryInsert(BurnerFuel.NORMAL, 1_600, true)).remaining)
        // 非强制（自动投料）剩余 > 500 时拒收
        assertNull(s.tryInsert(BurnerFuel.NORMAL, 1_600, false))
    }

    @Test
    fun `非燃料与非原版物品不被接受`() {
        assertNull(BlazeFuels.fuelOf("minecraft:stone"))
        assertNull(BlazeFuels.fuelOf("create:cinder_flour"))
        assertEquals(300, BlazeFuels.fuelOf("minecraft:oak_planks")?.second)
    }
}
