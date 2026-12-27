package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 带内库存与实体运送的回归测试（口径 Create 6.0.10 BeltInventory / BeltMovementHandler）。
 *
 * 锁定的业务结果：物品沿带匀速前进且互不重叠（否则会堆叠穿模、复制）；
 * 到端头才交出且只交一次（否则丢物品或复制）；加工位能把物品锁住并替换成产物（压机接口约定）；
 * 实体运送速度 = 物品速度，潜行玩家不动（原版玩法）。
 *
 * @author linmumua
 */
class BeltInventoryTest {

    @Test
    fun `物品每轮按 delta 前进`() {
        val inv = BeltInventory<String>(5)
        inv.insert("a", 0.5)
        inv.tick(0.25, BeltEnding.EJECT, exit = { it.stack })
        assertEquals(0.75, inv.entries().single().pos, 1e-9)
    }

    @Test
    fun `后面的物品与前面保持至少一格间距`() {
        val inv = BeltInventory<String>(10)
        inv.insert("front", 2.0)
        inv.insert("back", 0.5)
        repeat(20) { inv.tick(0.25, BeltEnding.BLOCKED, exit = { it.stack }) }
        val (a, b) = inv.entries().sortedByDescending { it.pos }
        assertTrue(a.pos - b.pos >= BeltInventory.SPACING - 1e-9, "间距 ${a.pos - b.pos}")
    }

    @Test
    fun `插入点太挤时拒绝插入`() {
        val inv = BeltInventory<String>(5)
        assertNotNull(inv.insert("a", 1.0))
        assertNull(inv.insert("b", 1.2))
        assertNotNull(inv.insert("c", 2.0))
    }

    @Test
    fun `同一格内只能有一个物品堆，第二个落在同格任意位置都被拒绝`() {
        // 用户反馈：传送带一个区域只能一个掉落物堆。旧口径 INSERT_GAP=0.5 时 1.5 与 1.95 能共存于同一格。
        val inv = BeltInventory<String>(5)
        assertNotNull(inv.insert("a", 1.5))
        for (p in listOf(1.5, 1.05, 1.95, 0.6, 2.4)) assertNull(inv.insert("b", p), "pos=$p 与已有物品不足一格，必须拒绝")
        assertEquals(listOf("a"), inv.entries().map { it.stack })
        assertTrue(!inv.canInsert(1.9))
    }

    @Test
    fun `占用位置腾出后可再插入`() {
        val inv = BeltInventory<String>(6)
        inv.insert("a", 0.5)
        assertNull(inv.insert("b", 0.5))
        repeat(4) { inv.tick(0.25, BeltEnding.BLOCKED, exit = { it.stack }) } // a → 1.5
        assertNotNull(inv.insert("b", 0.5), "前一件走开一格后入口应空出")
        assertEquals(2, inv.entries().size)
    }

    @Test
    fun `连续往同一点投放时被拒绝的不入库，带上物品总数守恒且两两间距不小于一格`() {
        val inv = BeltInventory<String>(8)
        var accepted = 0
        var rejected = 0
        val out = ArrayList<String>()
        repeat(60) { i ->
            if (inv.insert("s$i", 0.5) != null) accepted++ else rejected++
            inv.tick(0.25, BeltEnding.EJECT, exit = { out += it.stack; null })
            val ps = inv.entries().map { it.pos }.sortedDescending()
            ps.zipWithNext().forEach { (x, y) -> assertTrue(x - y >= BeltInventory.SPACING - 1e-9, "第 $i 轮重叠: $ps") }
        }
        assertTrue(rejected > 0, "每轮只走 0.25 格，必然有投放被拒")
        assertEquals(accepted, inv.entries().size + out.size, "接收的物品要么在带上要么已交出，不吞不复制")
        assertEquals(60, accepted + rejected)
    }

    @Test
    fun `EJECT 到端头只交出一次并移出库存`() {
        val inv = BeltInventory<String>(2)
        inv.insert("a", 1.5)
        val out = ArrayList<String>()
        repeat(10) { inv.tick(0.25, BeltEnding.EJECT, exit = { out += it.stack; null }) }
        assertEquals(listOf("a"), out)
        assertTrue(inv.isEmpty)
    }

    @Test
    fun `BLOCKED 端头物品停在 margin 处不交出`() {
        val inv = BeltInventory<String>(2)
        inv.insert("a", 1.5)
        var exits = 0
        repeat(10) { inv.tick(0.25, BeltEnding.BLOCKED, exit = { exits++; null }) }
        assertEquals(0, exits)
        assertEquals(2.0 - BeltEnding.BLOCKED.margin, inv.entries().single().pos, 1e-9)
    }

    @Test
    fun `交出失败的余量留在带上`() {
        val inv = BeltInventory<String>(2)
        inv.insert("a", 1.5)
        repeat(10) { inv.tick(0.25, BeltEnding.INSERT, exit = { "rest" }) }
        assertEquals("rest", inv.entries().single().stack)
    }

    @Test
    fun `反向转动时朝 start 走并从 start 端交出`() {
        val inv = BeltInventory<String>(3)
        inv.insert("a", 1.5)
        val out = ArrayList<String>()
        repeat(20) { inv.tick(-0.25, BeltEnding.EJECT, exit = { out += it.stack; null }) }
        assertEquals(listOf("a"), out)
    }

    @Test
    fun `加工位 Hold 把物品锁在格中心，Replace 换成产物后继续走`() {
        val inv = BeltInventory<String>(4)
        inv.insert("ore", 0.3)
        var ticksAtCenter = 0
        val process: (Int, BeltEntry<String>) -> BeltStep<String> = { seg, e ->
            if (seg == 1 && e.stack == "ore") {
                if (++ticksAtCenter < 3) BeltStep.Hold else BeltStep.Replace(listOf("plate"))
            } else BeltStep.Pass
        }
        // 0.3 → 第 5 步越过 1.5 被锁（Hold #1），第 6 步 Hold #2，第 7 步 Replace
        repeat(5) { inv.tick(0.25, BeltEnding.BLOCKED, process, exit = { it.stack }) }
        assertEquals("ore", inv.entries().single().stack, "加工未完成前原料不能被替换")
        assertTrue(inv.entries().single().locked, "到加工位应被锁住")
        repeat(2) { inv.tick(0.25, BeltEnding.BLOCKED, process, exit = { it.stack }) }
        val e = inv.entries().single()
        assertEquals("plate", e.stack)
        repeat(4) { inv.tick(0.25, BeltEnding.BLOCKED, process, exit = { it.stack }) }
        assertTrue(inv.entries().single().pos > 1.6, "产物应解锁后继续前进")
    }

    @Test
    fun `Replace 空表 = 物品被消耗`() {
        val inv = BeltInventory<String>(3)
        inv.insert("x", 0.3)
        inv.tick(0.5, BeltEnding.BLOCKED, process = { _, _ -> BeltStep.Replace(emptyList()) }, exit = { it.stack })
        assertTrue(inv.isEmpty)
    }

    @Test
    fun `takeNear 只取该格附近的物品`() {
        val inv = BeltInventory<String>(5)
        inv.insert("a", 0.5); inv.insert("b", 2.5)
        assertEquals(listOf("b"), inv.takeNear(2.5, 0.5).map { it.stack })
        assertEquals(listOf("a"), inv.entries().map { it.stack })
    }

    // ---------------------------------------------------------------- 坐标换算

    @Test
    fun `世界坐标与带上位置互逆`() {
        val line = BeltLine(LPos(10, 64, 0), LPos(5, 64, 0)) // 沿 -X
        val pos = BeltCoords.posOf(line, 8.5, 0.5)
        assertEquals(2.5, pos, 1e-9)
        val (dx, _) = BeltCoords.offsetOf(line, pos, 0.0)
        assertEquals(8.5, line.start.x + 0.5 + dx, 1e-9)
    }

    // ---------------------------------------------------------------- 实体运送

    @Test
    fun `站在带面上的实体按物品速度沿带移动`() {
        val m = BeltEntityMotion.movement(GearAxis.Z, 48.0, BeltMath.SURFACE_Y, 0.0, false, false)
        assertNotNull(m)
        assertEquals(0.0, m.first, 1e-9)
        assertEquals(BeltMath.movementSign(GearAxis.Z, 48.0) * 0.1, m.second, 1e-9)
    }

    @Test
    fun `潜行玩家、停转、跳起或偏离中线时不运送`() {
        assertNull(BeltEntityMotion.movement(GearAxis.X, 64.0, BeltMath.SURFACE_Y, 0.0, true, false))
        assertNull(BeltEntityMotion.movement(GearAxis.X, 0.5, BeltMath.SURFACE_Y, 0.0, false, false))
        assertNull(BeltEntityMotion.movement(GearAxis.X, 64.0, 1.5, 0.0, false, false))
        assertNull(BeltEntityMotion.movement(GearAxis.X, 64.0, BeltMath.SURFACE_Y, 0.9, false, false))
    }

    @Test
    fun `无移动输入时向中线修正，有输入时不修正`() {
        val idle = BeltEntityMotion.movement(GearAxis.X, 48.0, BeltMath.SURFACE_Y, 0.4, false, false)!!
        assertEquals(0.4 * 0.1 * 4.0, idle.second, 1e-9)
        val moving = BeltEntityMotion.movement(GearAxis.X, 48.0, BeltMath.SURFACE_Y, 0.4, false, true)!!
        assertEquals(0.0, moving.second, 1e-9)
    }

    /**
     * 玩家被搬的速度必须与**物品**同速，而不是另一套拍脑袋的系数。
     *
     * 玩家走 [BeltPlayerMotion]（只叠沿轴冲量），物品走 [BeltEntityMotion]（位移口径）；
     * 两条路径的中间量不同，但最终平均位移必须相等 —— 否则站在带上的人
     * 会以和带上货物不同的速度前进，实机上表现为「人追着货物跑 / 货物从人身上穿过去」。
     */
    @Test
    fun `玩家带贡献的稳态平均位移等于物品速度`() {
        for (rpm in listOf(8.0, 48.0, 64.0, 128.0)) {
            for (axis in listOf(GearAxis.X, GearAxis.Z)) {
                val item = BeltEntityMotion.movement(axis, rpm, BeltMath.SURFACE_Y, 0.0, false, false)!!
                val itemAlong = if (axis == GearAxis.X) item.first else item.second
                val impulse = BeltPlayerMotion.impulsePerCycle(rpm, axis, 2)
                assertEquals(itemAlong, BeltPlayerMotion.steadyAverageSpeed(impulse, 2), 1e-12)
            }
        }
    }

    // ---------------------------------------------------------------- 压机：convertToAndLeaveHeld

    @Test
    fun `ReplaceAndHold 一堆 N 个原料逐个压成产物，剩余原料始终锁在格中心`() {
        // 原版 BeltPressingCallbacks 触底只压 1 个：产物放行、剩余原料留在压头下等下一轮。
        // 若剩余原料被放走，一堆铁锭只会压出 1 张铁板。
        val n = 3
        val inv = BeltInventory<Pair<String, Int>>(20)
        inv.insert("ore" to n, 0.3)
        var calls = 0
        val process: (Int, BeltEntry<Pair<String, Int>>) -> BeltStep<Pair<String, Int>> = { seg, e ->
            if (seg == 1 && e.stack.first == "ore") {
                // 每 6 次询问触底一次（6 × 0.25 = 1.5 格，产物之间间距 > 1，不会重叠）
                if (++calls % 6 != 0) BeltStep.Hold
                else {
                    val left = e.stack.second - 1
                    BeltStep.ReplaceAndHold(listOf("plate" to 1), if (left > 0) "ore" to left else null)
                }
            } else BeltStep.Pass
        }
        val center = 1.5 + BeltInventory.LOCK_NUDGE
        var captured = false
        repeat(60) {
            inv.tick(0.25, BeltEnding.BLOCKED, process, exit = { it.stack })
            val ore = inv.entries().filter { it.stack.first == "ore" }
            assertTrue(ore.size <= 1, "剩余原料只能有一条")
            // 到达格中心被压机捕获之前原料正常前进；捕获后直到压完都不许离开格中心
            if (ore.firstOrNull()?.locked == true) captured = true
            if (captured) ore.firstOrNull()?.let {
                assertTrue(it.locked, "剩余原料必须保持锁定")
                assertEquals(center, it.pos, 1e-9, "剩余原料不能前移")
            }
        }
        val all = inv.entries()
        assertEquals(List(n) { "plate" to 1 }, all.map { it.stack }, "N 个原料应全部变成 N 个产物")
        val ps = all.map { it.pos }.sortedDescending()
        assertTrue(ps.first() > 2.0, "产物应离开加工位前进")
        ps.zipWithNext().forEach { (a, b) -> assertTrue(a - b >= BeltInventory.SPACING - 1e-9, "产物顺序前进且不重叠: $ps") }
    }

    @Test
    fun `ReplaceAndHold 的 held 为 null 时等同 Replace`() {
        val inv = BeltInventory<String>(4)
        inv.insert("ore", 1.4)
        inv.tick(0.25, BeltEnding.BLOCKED, process = { seg, e ->
            if (seg == 1 && e.stack == "ore") BeltStep.ReplaceAndHold(listOf("plate"), null) else BeltStep.Pass
        }, exit = { it.stack })
        val e = inv.entries().single()
        assertEquals("plate", e.stack)
        assertTrue(!e.locked)
    }
}
