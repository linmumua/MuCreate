package com.linmumua.mucreate.machine.logistics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 机械臂状态机回归测试。
 *
 * 锁定的业务结果：机械臂必须"先取后放"、取放顺序按输入/输出列表、输出满时不去取
 * （否则物品被拿起后无处可放，永远卡在手里），且节奏与转速成正比、停转不动。
 *
 * @author linmumua
 */
class ArmCycleTest {

    /** 简单的槽：最多 [cap] 件，物品用字符串代表。 */
    private class Slot(val items: ArrayDeque<String> = ArrayDeque(), val cap: Int = 64) : ArmCycle.Point<String> {
        val log = mutableListOf<String>()
        override fun peek(): String? = items.firstOrNull()
        override fun extract(): String? = items.removeFirstOrNull()?.also { log += "out:$it" }
        override fun canAccept(item: String) = items.size < cap
        override fun insert(item: String): String? {
            if (items.size >= cap) return item
            items.addLast(item); log += "in:$item"; return null
        }
    }

    private fun runUntil(arm: ArmCycle<String>, rpm: Double, ins: List<Slot>, outs: List<Slot>, maxTicks: Int, stop: () -> Boolean): Int {
        var t = 0
        while (t < maxTicks && !stop()) { arm.tick(rpm, ins, outs); t++ }
        return t
    }

    @Test
    fun `先从输入取再投到输出，完成后回到找输入`() {
        val input = Slot(ArrayDeque(listOf("iron")))
        val output = Slot()
        val arm = ArmCycle<String>()
        runUntil(arm, 256.0, listOf(input), listOf(output), 200) { output.items.isNotEmpty() }
        assertEquals(listOf("out:iron"), input.log)
        assertEquals(listOf("in:iron"), output.log)
        assertNull(arm.held)
        assertEquals(ArmCycle.Phase.SEARCH_INPUTS, arm.phase)
    }

    @Test
    fun `阶段顺序是找输入→去输入→找输出→去输出`() {
        val input = Slot(ArrayDeque(listOf("a")))
        val output = Slot()
        val arm = ArmCycle<String>()
        val seen = mutableListOf(arm.phase)
        repeat(200) {
            arm.tick(256.0, listOf(input), listOf(output))
            if (seen.last() != arm.phase) seen += arm.phase
        }
        assertEquals(
            listOf(
                ArmCycle.Phase.SEARCH_INPUTS, ArmCycle.Phase.MOVE_TO_INPUT, ArmCycle.Phase.SEARCH_OUTPUTS,
                ArmCycle.Phase.MOVE_TO_OUTPUT, ArmCycle.Phase.SEARCH_INPUTS,
            ),
            seen,
        )
    }

    @Test
    fun `多个输入按列表顺序优先第一个有货的`() {
        val empty = Slot()
        val second = Slot(ArrayDeque(listOf("b")))
        val third = Slot(ArrayDeque(listOf("c")))
        val output = Slot()
        val arm = ArmCycle<String>()
        runUntil(arm, 256.0, listOf(empty, second, third), listOf(output), 400) { output.items.size >= 2 }
        assertEquals(listOf("b", "c"), output.items.toList())
    }

    @Test
    fun `输出全满时不去取，物品不会被拿起卡在手里`() {
        val input = Slot(ArrayDeque(listOf("x")))
        val full = Slot(ArrayDeque(listOf("y")), cap = 1)
        val arm = ArmCycle<String>()
        repeat(500) { arm.tick(256.0, listOf(input), listOf(full)) }
        assertNull(arm.held)
        assertEquals(listOf("x"), input.items.toList())
    }

    @Test
    fun `停转时一步不动`() {
        val input = Slot(ArrayDeque(listOf("x")))
        val output = Slot()
        val arm = ArmCycle<String>()
        repeat(1000) { arm.tick(0.0, listOf(input), listOf(output)) }
        assertEquals(0.0, arm.progress)
        assertEquals(ArmCycle.Phase.SEARCH_INPUTS, arm.phase)
        assertTrue(output.items.isEmpty())
    }

    @Test
    fun `完成一轮取放的时间与转速成反比，256以上封顶`() {
        fun cycleTicks(rpm: Double): Int {
            val input = Slot(ArrayDeque(listOf("x")))
            val output = Slot()
            return runUntil(ArmCycle(), rpm, listOf(input), listOf(output), 100_000) { output.items.isNotEmpty() }
        }
        val t64 = cycleTicks(64.0)
        val t128 = cycleTicks(128.0)
        // 原版每 tick 进度 min(256,|rpm|)/1024：转速翻倍，耗时减半（允许逐 tick 取整误差）
        assertTrue(kotlin.math.abs(t64 - 2 * t128) <= 4, "t64=$t64 t128=$t128")
        assertEquals(cycleTicks(256.0), cycleTicks(512.0))
        assertEquals(64.0 / 1024.0, ArmCycle.progressPerTick(-64.0))
    }

    @Test
    fun `恢复手里物品后直接去找输出`() {
        val arm = ArmCycle<String>()
        arm.restoreHeld("gold")
        assertEquals(ArmCycle.Phase.SEARCH_OUTPUTS, arm.phase)
        val output = Slot()
        runUntil(arm, 256.0, emptyList(), listOf(output), 100) { output.items.isNotEmpty() }
        assertEquals(listOf("gold"), output.items.toList())
    }

    // ---------------------------------------------------------------- 段序号（视觉层依赖）

    @Test
    fun `每次换目标段序号加一，且只增不减`() {
        val input = Slot(ArrayDeque(listOf("a")))
        val output = Slot()
        val arm = ArmCycle<String>()
        var last = arm.segmentSeq
        var transitions = 0
        repeat(400) {
            arm.tick(256.0, listOf(input), listOf(output))
            if (arm.segmentSeq != last) {
                assertTrue(arm.segmentSeq > last, "段序号只能递增：last=$last now=${arm.segmentSeq}")
                last = arm.segmentSeq
                transitions++
            }
        }
        // 一趟完整的取放至少经历「去输入 → 找输出 → 去输出 → 找输入」四次换段
        assertTrue(transitions >= 4, "transitions=$transitions")
    }

    @Test
    fun `换段的那一刻进度已经归零，视觉层只能靠段序号发现`() {
        val input = Slot(ArrayDeque(listOf("a")))
        val output = Slot()
        val arm = ArmCycle<String>()
        var seq = arm.segmentSeq
        var sawReset = false
        repeat(400) {
            arm.tick(256.0, listOf(input), listOf(output))
            if (arm.segmentSeq != seq) {
                seq = arm.segmentSeq
                // 这就是「上一趟走到哪里」丢失的现场：进度已归零，段序号是唯一线索
                assertEquals(0.0, arm.progress)
                sawReset = true
            }
        }
        assertTrue(sawReset)
    }

    @Test
    fun `恢复手里物品算新的一段`() {
        val arm = ArmCycle<String>()
        val before = arm.segmentSeq
        arm.restoreHeld("gold")
        assertTrue(arm.segmentSeq > before, "读档后视觉层必须锁存新起点，不能沿用读档前的陈旧姿态")
    }

    // ---------------------------------------------------------------- 分配方法

    private fun feed(arm: ArmCycle<String>, count: Int, outs: List<Gate>, ticks: Int) {
        val input = Slot(ArrayDeque(List(count) { "i$it" }))
        val points = outs.map { it as ArmCycle.Point<String> }
        arm.tick(256.0, listOf(input), points, ticks)
    }

    @Test
    fun `轮询调度把三个输出端轮流用上`() {
        val arm = ArmCycle<String>(ArmMode.ROUND_ROBIN)
        val outs = listOf(Gate(true), Gate(true), Gate(true))
        feed(arm, 4, outs, 400)
        // 三个都有货：轮询调度必须雨露均沾，否则分流的第二个输出端永远空着
        assertTrue(outs.all { it.items.size >= 1 }, outs.map { it.items.size }.toString())
    }

    @Test
    fun `第一目标优先永远只塞第一个输出端`() {
        val arm = ArmCycle<String>(ArmMode.PREFER_FIRST)
        val outs = listOf(Gate(true), Gate(true), Gate(true))
        feed(arm, 3, outs, 400)
        assertTrue(outs[0].items.size >= 3, outs.map { it.items.size }.toString())
        assertEquals(0, outs[1].items.size)
        assertEquals(0, outs[2].items.size)
    }

    @Test
    fun `强制轮询调度只看下一个输出端，那一个收不下就一直等`() {
        val arm = ArmCycle<String>(ArmMode.FORCED_ROUND_ROBIN)
        val first = Gate(false)
        val second = Gate(true)
        feed(arm, 1, listOf(first, second), 200)
        // 只认下一个点：第一个收不下就不许跳去第二个
        assertEquals(0, second.items.size)
        assertEquals("i0", arm.held)
        // 把第一个放开，物品应该落进第一个（它在等的那一个）
        first.accept = true
        feed(arm, 0, listOf(first, second), 200)
        assertEquals(listOf("i0").size, first.items.size)
        assertEquals(0, second.items.size)
    }

    @Test
    fun `切换分配方法后立刻按新规则选点`() {
        val outs = listOf(Gate(true), Gate(true))
        val prefer = ArmCycle<String>(ArmMode.PREFER_FIRST)
        feed(prefer, 2, outs, 400)
        assertEquals(2, outs[0].items.size)
        val round = ArmCycle<String>(ArmMode.ROUND_ROBIN)
        val outs2 = listOf(Gate(true), Gate(true))
        feed(round, 2, outs2, 400)
        assertEquals(1, outs2[0].items.size)
        assertEquals(1, outs2[1].items.size)
    }
}

/** 可开关的输出端：`accept=false` 时一律收不下（用来验证「强制轮询会等」）。 */
private class Gate(var accept: Boolean) : ArmCycle.Point<String> {
    val items = mutableListOf<String>()
    override fun peek(): String? = null
    override fun extract(): String? = null
    override fun canAccept(item: String) = accept
    override fun insert(item: String): String? {
        if (!accept) return item
        items += item
        return null
    }
}
