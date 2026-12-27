package com.linmumua.mucreate.machine.logistics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 带内条目**数量堆叠**与「不丢不复制」的守恒测试。
 *
 * 为什么必须测：用户要求「一个位置放一个物品堆（数量可 >1，最多 64）」。条目不叠
 * （[BeltInventory.INSERT_GAP] = 一格一个条目）但条目内数量可堆，于是每条入口
 * （掉落物吸入 / 漏斗 / 溜槽 / 机械臂）都要算一次「能进多少、剩下多少」。
 * 这类算术一旦写错：
 * - 少算容量 → 物品凭空消失（玩家丢 64 个只上去 32 个）；
 * - 多算容量 → 物品凭空复制（堆叠是复制 bug 最常见的来源，会直接毁掉存档经济）。
 * 两种都不会抛异常、也不会打日志，只能靠断言 `放入总量 = 进带量 + 余量` 抓出来。
 *
 * @author linmumua
 */
class BeltStackingTest {

    @Test
    fun `可堆叠物品上限 64，不可堆叠物品上限 1`() {
        assertEquals(64, BeltStacking.capOf(64))
        assertEquals(1, BeltStacking.capOf(1), "工具/盔甲 maxStackSize=1，堆不起来")
        assertEquals(16, BeltStacking.capOf(16), "末影珍珠等 16 上限物品按自身上限")
        assertEquals(64, BeltStacking.capOf(0), "未知上限按常规 64")
        assertEquals(64, BeltStacking.capOf(-5), "非法值不能变成负数容量")
    }

    @Test
    fun `合并进未满条目时余量为零`() {
        val (merged, rest) = BeltStacking.merge(current = 10, incoming = 20, cap = 64)
        assertEquals(30, merged)
        assertEquals(0, rest)
    }

    @Test
    fun `合并超过上限时多出来的算余量`() {
        val (merged, rest) = BeltStacking.merge(current = 60, incoming = 10, cap = 64)
        assertEquals(64, merged)
        assertEquals(6, rest, "60 已有 + 10 进来，只能再吃 4，剩 6")
    }

    @Test
    fun `已满条目一点也进不去`() {
        val (merged, rest) = BeltStacking.merge(current = 64, incoming = 5, cap = 64)
        assertEquals(64, merged)
        assertEquals(5, rest)
        assertEquals(0, BeltStacking.roomOf(64, 64))
    }

    @Test
    fun `任何组合下都不丢不复制`() {
        // 穷举常见上限与已有/进入数量：进带量 + 余量 必须恰好等于进入量，且不超过上限。
        for (cap in listOf(1, 16, 64)) {
            for (current in 0..cap) {
                for (incoming in listOf(0, 1, 2, 7, 16, 63, 64, 65)) {
                    val (merged, rest) = BeltStacking.merge(current, incoming, cap)
                    assertEquals(
                        current + incoming, merged + rest,
                        "cap=$cap current=$current incoming=$incoming：合并后总数必须守恒",
                    )
                    assertTrue(merged <= cap, "cap=$cap：合并后不得超过上限，实际 $merged")
                    assertTrue(merged >= current, "已有物品不能被合并吃掉")
                    assertTrue(rest >= 0, "余量不能为负")
                }
            }
        }
    }

    // ---------------------------------------------------------------- 带内条目：一格一条目，条目内可堆

    /** 用简单类型跑同一套 [BeltInventory.insertMerged]，避免单测依赖 Bukkit。 */
    private class Stack(val kind: String, var amount: Int)

    private fun merged(
        inv: BeltInventory<Stack>, kind: String, amount: Int, pos: Double, cap: Int = 64,
    ): Int = inv.insertMerged(
        Stack(kind, amount), amount, pos, cap = cap,
        amountOf = { it.amount },
        setAmount = { s, n -> s.amount = n },
        sameKind = { a, b -> a.kind == b.kind },
    )

    @Test
    fun `同一格同种物品合并进同一个条目`() {
        val inv = BeltInventory<Stack>(5)
        assertEquals(20, merged(inv, "iron", 20, 0.5))
        assertEquals(10, merged(inv, "iron", 10, 0.6), "同格同种应并进已有条目")
        assertEquals(1, inv.entries().size, "条目不叠：同格仍然只有一个条目")
        assertEquals(30, inv.entries().single().stack.amount, "条目内数量应堆到 30")
    }

    @Test
    fun `同格不同种不合并，第二条目被一格一条目的规则拒绝`() {
        val inv = BeltInventory<Stack>(5)
        assertEquals(20, merged(inv, "iron", 20, 0.5))
        assertEquals(0, merged(inv, "gold", 20, 0.6), "不同种不能合并，且同格不允许第二条目")
        assertEquals(1, inv.entries().size)
        assertEquals("iron", inv.entries().single().stack.kind)
    }

    @Test
    fun `条目堆满后余下的数量不进带`() {
        val inv = BeltInventory<Stack>(5)
        assertEquals(60, merged(inv, "iron", 60, 0.5))
        assertEquals(4, merged(inv, "iron", 10, 0.6), "只吃得下 4 个")
        assertEquals(64, inv.entries().single().stack.amount)
    }

    @Test
    fun `整堆吸入时一个掉落物的全部数量进入同一条目`() {
        val inv = BeltInventory<Stack>(6)
        val whole = 37
        assertEquals(whole, merged(inv, "iron", whole, 2.5), "掉落物整堆进同一个条目")
        assertEquals(1, inv.entries().size)
        assertEquals(whole, inv.entries().single().stack.amount)
    }

    @Test
    fun `连续吸入多堆同种物品时总数守恒且始终只有一条`() {
        val inv = BeltInventory<Stack>(8)
        var accepted = 0
        var rejected = 0
        repeat(10) {
            val moved = merged(inv, "iron", 9, 2.5)
            accepted += moved
            rejected += 9 - moved
        }
        // 10 堆 × 9 = 90 个进料，上限 64：前 7 堆共 63 个全进，第 8 堆只进 1 个把条目补满到 64，
        // 之后两堆一点也进不去。所以「进带总量 = 上限 64」，余下 26 个留在来源侧（不丢也不复制）。
        assertEquals(64, accepted, "进带总量必须恰好等于上限 64（第 8 堆只进 1 个，不是整堆被拒）")
        assertEquals(90, accepted + rejected, "进带量 + 余量必须等于进料总量（90），不许丢物品")
        assertEquals(26, rejected, "上限外多出来的 26 个应作为余量退回来源")
        val e = inv.entries().single()
        assertEquals(64, e.stack.amount, "条目内数量堆到上限 64")
    }

    @Test
    fun `堆叠不影响一格一条目的间距约束`() {
        // 用户明确：条目不叠。堆叠只发生在条目内部，不同位置仍然是不同条目。
        val inv = BeltInventory<Stack>(10)
        merged(inv, "iron", 5, 0.5)
        merged(inv, "iron", 5, 3.5)
        assertEquals(2, inv.entries().size)
        val ps = inv.entries().map { it.pos }.sorted()
        assertTrue(ps[1] - ps[0] >= BeltInventory.SPACING - 1e-9, "两个条目间距 $ps")
    }
}
