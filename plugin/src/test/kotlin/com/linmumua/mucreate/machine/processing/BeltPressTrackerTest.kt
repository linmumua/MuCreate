package com.linmumua.mucreate.machine.processing

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 传送带压制行程的单测（对应 Create 6.0.10 `BeltPressingCallbacks`）。
 *
 * 业务原因：传送带物品已改为带内库存，压机只能通过加工回调接入。
 * 回调答错一步，玩家看到的就是"物品直接穿过压机"（该 Hold 却 Pass）、
 * "一整组被一次压完"（多消耗）或"物品永远卡在压头下"（不触底）。
 *
 * @author linmumua
 */
class BeltPressTrackerTest {

    private val rpm = 32.0
    private val toPress = PressRules.ticksToPress(rpm)!!
    private val cycle = PressRules.ticksPerCycle(rpm)!!

    @Test
    fun `无配方物品直接放行、不占用压机`() {
        val t = BeltPressTracker<String>()
        assertEquals(BeltPressTracker.Action.PASS, t.step("p", 0, rpm, hasRecipe = false))
        // 无配方物品没有启动行程：随后来的有配方物品从 0 开始计时，而不是被它拖延
        assertEquals(BeltPressTracker.Action.HOLD, t.step("p", 5, rpm, hasRecipe = true))
        assertEquals(BeltPressTracker.Action.HOLD, t.step("p", 5 + toPress - 1L, rpm, hasRecipe = true))
        assertEquals(BeltPressTracker.Action.PRESS, t.step("p", 5 + toPress.toLong(), rpm, hasRecipe = true))
    }

    @Test
    fun `停转时放行，物品不会被锁死在不动的压机下`() {
        val t = BeltPressTracker<String>()
        assertEquals(BeltPressTracker.Action.PASS, t.step("p", 0, 0.0, hasRecipe = true))
    }

    @Test
    fun `行程未触底时按住、触底那一刻只压一次`() {
        val t = BeltPressTracker<String>()
        assertEquals(BeltPressTracker.Action.HOLD, t.step("p", 100, rpm, true))
        assertEquals(BeltPressTracker.Action.HOLD, t.step("p", 100 + toPress - 1L, rpm, true))
        assertEquals(BeltPressTracker.Action.PRESS, t.step("p", 100 + toPress.toLong(), rpm, true))
        // 同一轮内剩余堆叠继续被按住，不会在同一次下压里再压一个
        assertEquals(BeltPressTracker.Action.HOLD, t.step("p", 100 + toPress + 1L, rpm, true))
        // 本轮走完后才开始下一轮
        assertEquals(BeltPressTracker.Action.HOLD, t.step("p", 100L + cycle, rpm, true))
        assertEquals(BeltPressTracker.Action.PRESS, t.step("p", 100L + cycle + toPress, rpm, true))
    }

    @Test
    fun `不同压机的行程互不影响`() {
        val t = BeltPressTracker<String>()
        t.step("a", 0, rpm, true)
        assertEquals(BeltPressTracker.Action.HOLD, t.step("b", toPress.toLong(), rpm, true))
        assertEquals(BeltPressTracker.Action.PRESS, t.step("a", toPress.toLong(), rpm, true))
    }

    @Test
    fun `触底替换只消耗一个原料、剩余堆叠留在带上`() {
        // 原版 bulkPressing 默认关：一堆 16 个铁锭每次下压只变 1 张铁板，剩 15 个继续等
        assertEquals("iron_ingot x15", BeltPressTracker.heldAfterPress(16) { n -> "iron_ingot x$n" })
        // 只有 1 个时全部变成产物，不留空堆（held = null → 压机放行）
        assertEquals(null, BeltPressTracker.heldAfterPress(1) { n -> "iron_ingot x$n" })
    }
}
