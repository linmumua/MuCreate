package com.linmumua.mucreate.machine.processing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * 压机 / 搅拌器取料几何与产物合并。
 *
 * 业务原因：旧实现在机器**自己那一格**找掉落物，而机头朝下、物品躺在下方，
 * 结果压机 / 搅拌器永远找不到原料（用户反馈"用不了"的直接原因之一）。
 * 合并产物时总数必须守恒，否则置物台整组压制会吞物品或复制物品。
 *
 * @author linmumua
 */
class MachineReachTest {

    @Test
    fun `取料格在机器下方且近的优先`() {
        // 机器在 y=64：必须先查 63（紧贴机头），再查 62（Create 机头悬空 2 格的布局）
        assertEquals(listOf(63, 62), MachineReach.workCellYs(64))
    }

    @Test
    fun `取料格不包含机器自身那一格`() {
        // 回归：机器格里不可能有掉落物（被机器方块占着），查它等于永远空转
        assert(64 !in MachineReach.workCellYs(64))
    }

    @Test
    fun `同种产物合并后总数守恒`() {
        val merged = MachineReach.mergeCounts(listOf("iron" to 3, "gold" to 1, "iron" to 2)) { 64 }
        assertEquals(listOf("iron" to 5, "gold" to 1), merged)
    }

    @Test
    fun `超过堆叠上限时拆堆且不丢数量`() {
        // 置物台压 64 个原料、每个出 2 份：128 份必须拆成两堆，不能截断成 64
        val merged = MachineReach.mergeCounts(listOf("plate" to 128, "plate" to 1)) { 64 }
        assertEquals(listOf("plate" to 64, "plate" to 64, "plate" to 1), merged)
        assertEquals(129, merged.sumOf { it.second })
    }

    @Test
    fun `零个数条目被丢弃`() {
        assertEquals(emptyList(), MachineReach.mergeCounts(listOf("x" to 0)) { 64 })
    }

    // ============================================== 石磨多产物进单槽的路由（问题 1）

    @Test
    fun `多产物进空单槽只有第一种进槽其余走外部`() {
        // 业务原因：旧实现用"逐份对空槽 canOffer"预检，面粉+种子两件都对空槽判定通过，
        // 实际只有第一种进槽，第二种被 offerOutput 静默丢弃。这里必须钉死"第二种走外部去向"。
        val routing = MachineReach.routeIntoMailSlot(
            products = listOf("flour" to 1, "seeds" to 1),
            occupant = null,
            occupantAmount = 0,
            capacity = 64,
            sameItem = { a, b -> a == b },
        )
        assertEquals(listOf(true, false), routing)
    }

    @Test
    fun `产物槽被异种占满时新产物全部走外部`() {
        val routing = MachineReach.routeIntoMailSlot(
            products = listOf("seeds" to 1),
            occupant = "flour",
            occupantAmount = 64,
            capacity = 64,
            sameItem = { a, b -> a == b },
        )
        assertEquals(listOf(false), routing)
    }

    @Test
    fun `同种产物在容量内可合并全部进槽`() {
        val routing = MachineReach.routeIntoMailSlot(
            products = listOf("flour" to 1, "flour" to 2),
            occupant = null,
            occupantAmount = 0,
            capacity = 64,
            sameItem = { a, b -> a == b },
        )
        assertEquals(listOf(true, true), routing)
    }

    @Test
    fun `同种产物超出剩余容量时走外部`() {
        // 槽里已有 30 个、上限 64，再放 40 个放不下 → 走外部，不能截断/丢弃
        val routing = MachineReach.routeIntoMailSlot(
            products = listOf("flour" to 40),
            occupant = "flour",
            occupantAmount = 30,
            capacity = 64,
            sameItem = { a, b -> a == b },
        )
        assertEquals(listOf(false), routing)
    }

    // ============================================== 地面多输入扣料计划（问题 2）

    @Test
    fun `原料齐备时给出每堆扣减表`() {
        val takes = MachineReach.planGroundDeduction(
            stacks = listOf(Triple("iron", 2, true), Triple("copper", 1, true)),
            need = mapOf("iron" to 2, "copper" to 1),
        )
        assertEquals(listOf(2, 1), takes)
    }

    @Test
    fun `同一掉落物重复出现不会重复扣`() {
        // 业务原因：下方 y-1、y-2 两格搜索框重叠会返回同一实体两次；
        // 若不按需扣、重复计入，就会"少扣多产"从而复制物品。这里钉死第二份不扣。
        val takes = MachineReach.planGroundDeduction(
            stacks = listOf(
                Triple("iron", 1, true),
                Triple("iron", 1, true), // 同一实体的重复快照
                Triple("copper", 1, true),
            ),
            need = mapOf("iron" to 1, "copper" to 1),
        )
        assertEquals(listOf(1, 0, 1), takes)
    }

    @Test
    fun `存在失效实体导致原料不齐时返回 null`() {
        // 业务原因：扣料前必须确认实体有效。失效实体不参与扣料，
        // 于是原料凑不齐 → 返回 null，调用方据此"回滚不产出"，避免料没扣齐却产了东西。
        val takes = MachineReach.planGroundDeduction(
            stacks = listOf(Triple("iron", 5, false), Triple("copper", 1, true)),
            need = mapOf("iron" to 1, "copper" to 1),
        )
        assertNull(takes)
    }

    @Test
    fun `数量不足时返回 null`() {
        val takes = MachineReach.planGroundDeduction(
            stacks = listOf(Triple("iron", 1, true)),
            need = mapOf("iron" to 2),
        )
        assertNull(takes)
    }
}
