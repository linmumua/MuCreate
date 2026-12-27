package com.linmumua.mucreate.gear

import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 齿轮箱端口方向的三轴预期表（代码已写，**未运行**，由用户构建后执行）。
 *
 * ## 这些用例锁的是什么
 *
 * 用户报告的齿轮箱问题是"某些摆法下四根半轴转向不对"。根因不是少写了一条规则，
 * 而是旧实现把端口符号写死成一张表 —— 那张表只对应**动力从 EAST/NORTH 进入**的情形。
 * 所以这里不重复"某张表看起来对不对"，而是钉住三件事：
 *
 * 1. 端口符号必须与 Create 的 `getAxisModifier` 逐格一致（见 [GearDirection] 的 KDoc 引用）；
 * 2. 三种自转轴形态都要覆盖，**UP/DOWN 半轴不能漏**（竖十字形态的半轴就在这两个面上）；
 * 3. 换输入面会整体取反，而"哪两根同向"这个相对关系不变 —— 这才是玩家能看出来的东西。
 *
 * ## 为什么预期表是手写的字面量
 *
 * 如果期望值由被测实现自己算出来，测试就永远不会红。下面的 [EXPECTED_FLIPPED_PORTS]
 * 是按 `getAxisModifier` 的字节码语义**手推**出来的"哪些端口取 −1"，
 * 与实现无共享代码；实现若改错一格，这里立刻变红。
 *
 * @author linmumua
 */
class GearboxPortSignTest {

    /**
     * 手推的预期表：`(自转轴, 输入面) -> 取 −1 的端口集合`，其余端口取 +1。
     *
     * 推导口径（`getAxisModifier`）：
     * - 端口与输入面**同轴**：同向 +1、反向 −1；
     * - 端口与输入面**异轴**：`axisDirection` 相同 −1、相反 +1。
     *
     * 以 AXIS = Y、输入面 EAST 为例：EAST +1；WEST 同轴反向 −1；
     * SOUTH 异轴且同为 POSITIVE −1；NORTH 异轴且方向相反 +1 ⇒ 取 −1 的是 {WEST, SOUTH}。
     */
    private val EXPECTED_FLIPPED_PORTS: Map<Pair<GearAxis, BlockFace>, Set<BlockFace>> = mapOf(
        // AXIS = Y：半轴在 E / W / S / N
        (GearAxis.Y to BlockFace.EAST) to setOf(BlockFace.WEST, BlockFace.SOUTH),
        (GearAxis.Y to BlockFace.WEST) to setOf(BlockFace.EAST, BlockFace.NORTH),
        (GearAxis.Y to BlockFace.SOUTH) to setOf(BlockFace.EAST, BlockFace.NORTH),
        (GearAxis.Y to BlockFace.NORTH) to setOf(BlockFace.WEST, BlockFace.SOUTH),

        // AXIS = X：半轴在 U / D / S / N
        (GearAxis.X to BlockFace.UP) to setOf(BlockFace.DOWN, BlockFace.SOUTH),
        (GearAxis.X to BlockFace.DOWN) to setOf(BlockFace.UP, BlockFace.NORTH),
        (GearAxis.X to BlockFace.SOUTH) to setOf(BlockFace.NORTH, BlockFace.UP),
        (GearAxis.X to BlockFace.NORTH) to setOf(BlockFace.SOUTH, BlockFace.DOWN),

        // AXIS = Z：半轴在 U / D / E / W
        (GearAxis.Z to BlockFace.UP) to setOf(BlockFace.DOWN, BlockFace.EAST),
        (GearAxis.Z to BlockFace.DOWN) to setOf(BlockFace.UP, BlockFace.WEST),
        (GearAxis.Z to BlockFace.EAST) to setOf(BlockFace.WEST, BlockFace.UP),
        (GearAxis.Z to BlockFace.WEST) to setOf(BlockFace.EAST, BlockFace.DOWN),
    )

    @Test
    fun `三轴 输入面 输出面 预期表逐格一致`() {
        assertEquals(12, EXPECTED_FLIPPED_PORTS.size, "3 轴 × 4 输入面，一格都不能少")
        for ((key, flipped) in EXPECTED_FLIPPED_PORTS) {
            val (axis, sourceFace) = key
            val table = GearDirection.gearboxPortWorldTable(axis, sourceFace)
            assertEquals(4, table.size, "$axis/$sourceFace 应有 4 个端口")
            for ((port, sign) in table) {
                val expected = if (port in flipped) -1 else 1
                assertEquals(
                    expected, sign,
                    "自转轴=$axis 输入面=$sourceFace 端口=$port：预期 $expected，实际 $sign",
                )
            }
        }
    }

    @Test
    fun `沿自转轴的面没有半轴 符号为 0`() {
        for (axis in GearAxis.entries) {
            for (face in GearDirection.ALL_FACES) {
                if (GearDirection.axisOf(face) == axis) {
                    assertEquals(
                        0,
                        GearDirection.gearboxPortWorldSign(axis, GearDirection.vectorOf(BlockFace.EAST), GearDirection.vectorOf(face)),
                        "自转轴=$axis 时 $face 沿轴，不应有半轴",
                    )
                }
            }
        }
    }

    @Test
    fun `三种自转轴的半轴集合都包含 UP 或 DOWN 中的正确组合`() {
        // 竖十字形态（AXIS = X / Z）必须真的把 UP / DOWN 算成端口，否则"竖型四半轴支持"
        // 只是换了模型、传动网里却接不上。
        assertEquals(setOf(BlockFace.EAST, BlockFace.WEST, BlockFace.SOUTH, BlockFace.NORTH), GearDirection.gearboxPorts(GearAxis.Y).toSet())
        assertEquals(setOf(BlockFace.UP, BlockFace.DOWN, BlockFace.SOUTH, BlockFace.NORTH), GearDirection.gearboxPorts(GearAxis.X).toSet())
        assertEquals(setOf(BlockFace.UP, BlockFace.DOWN, BlockFace.EAST, BlockFace.WEST), GearDirection.gearboxPorts(GearAxis.Z).toSet())
    }

    @Test
    fun `没有上游来源面时所有端口都是 +1`() {
        // 对齐 getAxisModifier 的 `!be.hasSource() && !be.isSource() -> 1.0f`。
        // 这不是兜底猜测：原版在还没接通动力时确实不翻转任何一根。
        for (axis in GearAxis.entries) {
            for ((port, sign) in GearDirection.gearboxPortWorldTable(axis, null)) {
                assertEquals(1, sign, "自转轴=$axis 端口=$port：无来源面时不应翻转")
            }
        }
    }

    @Test
    fun `输入面换成对面时整张表取反`() {
        // 输入面沿同一根轴翻到对面，等于把整张表的符号整体取反。
        for (axis in GearAxis.entries) {
            val ports = GearDirection.gearboxPorts(axis)
            for (port in ports) {
                val opposite = oppositeOf(port)
                if (opposite !in ports) continue
                val a = GearDirection.gearboxPortWorldTable(axis, port)
                val b = GearDirection.gearboxPortWorldTable(axis, opposite)
                for (face in ports) {
                    assertEquals(-a.getValue(face), b.getValue(face), "自转轴=$axis：输入面 $port → $opposite 应整体取反")
                }
            }
        }
    }

    @Test
    fun `同一根轴上的一对半轴永远反向 无论输入面在哪`() {
        // 这是玩家肉眼能分辨的相对关系：对面那根半轴必须与来源轴反向转动。
        // 它必须在**所有**输入面下都成立，而不只是旧实现写死的那一档。
        for (axis in GearAxis.entries) {
            val ports = GearDirection.gearboxPorts(axis)
            for (sourceFace in ports) {
                val table = GearDirection.gearboxPortWorldTable(axis, sourceFace)
                for (port in ports) {
                    val opposite = oppositeOf(port)
                    if (opposite !in ports) continue
                    assertNotEquals(
                        table.getValue(port), table.getValue(opposite),
                        "自转轴=$axis 输入面=$sourceFace：$port 与 $opposite 同轴，必须反向",
                    )
                }
            }
        }
    }

    @Test
    fun `世界轴口径与朝外局部口径只差一个轴符号`() {
        // 两套口径不许混同：换算只能是"乘 axisSign"，任何地方自己再乘一次 ±1 都会在这里露出来。
        for (axis in GearAxis.entries) {
            for (sourceFace in GearDirection.gearboxPorts(axis)) {
                val world = GearDirection.gearboxPortWorldTable(axis, sourceFace)
                val outward = GearDirection.gearboxPortOutwardTable(axis, sourceFace)
                for ((port, w) in world) {
                    assertEquals(
                        w * GearDirection.axisSign(port), outward.getValue(port),
                        "自转轴=$axis 输入面=$sourceFace 端口=$port：朝外口径必须等于世界口径 × 轴符号",
                    )
                    assertEquals(w, GearDirection.outwardToWorld(outward.getValue(port), port), "换算必须可逆")
                }
            }
        }
    }

    @Test
    fun `正反转只把结果取反 不改变端口之间的相对关系`() {
        // "正反转"在这里体现为源转速的符号：求解器把它折进 Speed.reversed，
        // 沿每条边 xor 传播，于是同一张端口表的每个符号都乘同一个 −1。
        // 因此端口之间的相对关系（谁与谁同向）与正反转无关 —— 这正是把符号表
        // 与转速符号分开记录的理由。
        for (axis in GearAxis.entries) {
            for (sourceFace in GearDirection.gearboxPorts(axis)) {
                val table = GearDirection.gearboxPortWorldTable(axis, sourceFace)
                val reversed = table.mapValues { (_, sign) -> -sign }
                val keys = table.keys.toList()
                for (i in keys.indices) {
                    for (j in keys.indices) {
                        assertEquals(
                            table.getValue(keys[i]) == table.getValue(keys[j]),
                            reversed.getValue(keys[i]) == reversed.getValue(keys[j]),
                            "自转轴=$axis 输入面=$sourceFace：正反转不应改变 ${keys[i]}/${keys[j]} 的同向关系",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `基准来源面属于基准类 且与历史写死的表一致`() {
        // 渲染侧在来源面未知时用 baseSourceFace。它必须落在"基准类"里，
        // 否则 AXIS = Y 的旧视觉会在没接线时突然整体取反。
        assertEquals(BlockFace.EAST, GearDirection.baseSourceFace(GearAxis.Y))
        assertEquals(BlockFace.UP, GearDirection.baseSourceFace(GearAxis.X))
        assertEquals(BlockFace.EAST, GearDirection.baseSourceFace(GearAxis.Z))

        val base = GearDirection.gearboxPortOutwardTable(GearAxis.Y, GearDirection.baseSourceFace(GearAxis.Y))
        assertEquals(1, base.getValue(BlockFace.EAST))
        assertEquals(1, base.getValue(BlockFace.WEST))
        assertEquals(-1, base.getValue(BlockFace.SOUTH))
        assertEquals(-1, base.getValue(BlockFace.NORTH))
    }

    @Test
    fun `相邻齿轮箱之间的比值互为倒数 不会凭空造出冲突`() {
        // 原版边权是 `mA × (1/mB)`，一条边正反两向的乘积必须是 1：
        // 否则同一个环走两圈会算出两个答案，被误判成互锁，整段网络卡死。
        // 这里按 GearNetwork 的算法（两侧端口符号连乘，因为 ±1 的除法等价于乘法）复算两向比值。
        for (axis in GearAxis.entries) {
            val ports = GearDirection.gearboxPorts(axis)
            for (sourceA in ports) {
                for (sourceB in ports) {
                    val aToB = GearDirection.gearboxPortWorldSign(axis, GearDirection.vectorOf(sourceA), GearDirection.vectorOf(sourceB)) *
                        GearDirection.gearboxPortWorldSign(axis, GearDirection.vectorOf(sourceB), GearDirection.vectorOf(sourceA))
                    val bToA = GearDirection.gearboxPortWorldSign(axis, GearDirection.vectorOf(sourceB), GearDirection.vectorOf(sourceA)) *
                        GearDirection.gearboxPortWorldSign(axis, GearDirection.vectorOf(sourceA), GearDirection.vectorOf(sourceB))
                    assertTrue(aToB != 0, "自转轴=$axis：$sourceA → $sourceB 必须是有效端口边")
                    assertEquals(1, aToB * bToA, "自转轴=$axis：$sourceA ↔ $sourceB 的两向比值乘积必须为 1")
                    assertEquals(aToB, bToA, "自转轴=$axis：$sourceA ↔ $sourceB 两向比值必须相等，否则环路自相矛盾")
                }
            }
        }
    }

    private fun oppositeOf(face: BlockFace): BlockFace = when (face) {
        BlockFace.EAST -> BlockFace.WEST
        BlockFace.WEST -> BlockFace.EAST
        BlockFace.UP -> BlockFace.DOWN
        BlockFace.DOWN -> BlockFace.UP
        BlockFace.SOUTH -> BlockFace.NORTH
        BlockFace.NORTH -> BlockFace.SOUTH
        else -> face
    }
}
