package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.model.AnimationAnchor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 第 3 步 A「同轴连续堆叠合并」的纯函数回归。
 *
 * 覆盖任务点名的场景：相邻合并、缺一格断开、不同相位不合并、不同朝向不合并、跨分段断开、
 * 拆中间一件后重分组、20 件切成 8+8+4；以及 8/4/2/1 贪心切段与整段中心计算。
 */
class SpinMergePlannerTest {

    private fun anchor(
        x: Int, y: Int, z: Int,
        modelId: String = "create_large_water_wheel",
        axis: GearAxis = GearAxis.Y,
        clip: String = "spin",
        yOffset: Double = 0.0,
        mounted: Boolean = false,
    ) = AnimationAnchor(
        world = "world", x = x, y = y, z = z,
        modelId = modelId, clip = clip, rate = 1.0, axis = axis, yOffset = yOffset, mounted = mounted,
    )

    private fun sig(
        clock: Long? = 1L,
        ratio: Double = 1.0,
        phase: Double = 0.0,
        offset: Double = 0.0,
        multiplier: Float = 128.0f / 30.0f,
    ) = SpinMergePlanner.AngleSignature(clock, ratio, phase, offset, multiplier)

    private fun cand(
        x: Int, y: Int, z: Int,
        ceId: String = "large_water_wheel",
        axis: GearAxis = GearAxis.Y,
        clip: String = "spin",
        yOffset: Double = 0.0,
        section: Pair<Int, Int> = 0 to 0,
        signature: SpinMergePlanner.AngleSignature = sig(),
        mounted: Boolean = false,
    ) = SpinMergePlanner.MergeCandidate(
        anchor = anchor(x, y, z, modelId = "create_$ceId", axis = axis, clip = clip, yOffset = yOffset, mounted = mounted),
        ceId = ceId,
        section = SpinLayerTicker.SectionKey("world", section.first, section.second),
        signature = signature,
    )

    @Test
    fun `相邻两件合并为一段`() {
        val chunks = SpinMergePlanner.plan(listOf(cand(0, 64, 0), cand(0, 65, 0)))
        assertEquals(1, chunks.size)
        assertEquals(listOf(2), chunks.map { it.size })
    }

    @Test
    fun `缺一格就断开`() {
        // y=64 与 y=66 之间缺 y=65 → 两段各自只剩 1，无法合并。
        val chunks = SpinMergePlanner.plan(listOf(cand(0, 64, 0), cand(0, 66, 0)))
        assertEquals(listOf(1, 1), chunks.map { it.size })
    }

    @Test
    fun `不同相位补偿不合并`() {
        val a = cand(0, 64, 0, signature = sig(offset = 0.0))
        val b = cand(0, 65, 0, signature = sig(offset = 11.25))
        val chunks = SpinMergePlanner.plan(listOf(a, b))
        assertEquals(listOf(1, 1), chunks.map { it.size }, "相位/补偿不同不能合并（同网不同件可能不同相位）")
    }

    @Test
    fun `不同转向不合并`() {
        val a = cand(0, 64, 0, signature = sig(multiplier = 128.0f / 30.0f))
        val b = cand(0, 65, 0, signature = sig(multiplier = -128.0f / 30.0f))
        assertEquals(listOf(1, 1), SpinMergePlanner.plan(listOf(a, b)).map { it.size })
    }

    @Test
    fun `不同朝向 clip 不合并`() {
        val a = cand(0, 64, 0, clip = "spin")
        val b = cand(0, 65, 0, clip = "spin_up")
        assertEquals(listOf(1, 1), SpinMergePlanner.plan(listOf(a, b)).map { it.size })
    }

    @Test
    fun `不同轴不合并`() {
        val a = cand(0, 64, 0, axis = GearAxis.Y)
        val b = cand(0, 65, 0, axis = GearAxis.X)
        assertEquals(listOf(1, 1), SpinMergePlanner.plan(listOf(a, b)).map { it.size })
    }

    @Test
    fun `不同时钟代际不合并`() {
        val a = cand(0, 64, 0, signature = sig(clock = 1L))
        val b = cand(0, 65, 0, signature = sig(clock = 2L))
        assertEquals(listOf(1, 1), SpinMergePlanner.plan(listOf(a, b)).map { it.size })
    }

    @Test
    fun `跨 LOD 边界仍合并（LOD 不进签名，段 LOD 按段中心算）`() {
        // 曾经的 bug：LOD 进了签名，一柱水车跨越 16/32 格 LOD 边界时相邻两件签名不同 → 断段。
        // 现在签名不含 LOD，两件只要角度函数相同就合并成一段。
        val a = cand(0, 64, 0)
        val b = cand(0, 65, 0)
        val chunks = SpinMergePlanner.plan(listOf(a, b))
        assertEquals(1, chunks.size, "跨 LOD 边界相邻两件必须合并为一段")
        assertEquals(listOf(2), chunks.map { it.size })
    }

    @Test
    fun `跨分段在边界断开`() {
        // 同一柱，但两件落在不同 Folia 分段 → 不跨区合并。
        val a = cand(0, 64, 0, section = 0 to 0)
        val b = cand(0, 65, 0, section = 1 to 0)
        assertEquals(listOf(1, 1), SpinMergePlanner.plan(listOf(a, b)).map { it.size })
    }

    @Test
    fun `吸附件不参与合并`() {
        // 中间一件是吸附曲柄（mounted）→ 被排除，且它把两端断开（a=64 与 c=66 差 2）。
        val a = cand(0, 64, 0)
        val b = cand(0, 65, 0, mounted = true)
        val c = cand(0, 66, 0)
        assertEquals(listOf(1, 1), SpinMergePlanner.plan(listOf(a, b, c)).map { it.size })
    }

    @Test
    fun `非白名单件不合并`() {
        // shaft 在白名单、cogwheel 不在：即使彼此相邻也不合并（cogwheel 单独成段）。
        val a = cand(0, 64, 0, ceId = "shaft")
        val b = cand(0, 65, 0, ceId = "cogwheel")
        val sizes = SpinMergePlanner.plan(listOf(a, b)).map { it.size }
        // cogwheel 被过滤，只剩 shaft 一段 size1。
        assertEquals(listOf(1), sizes)
    }

    @Test
    fun `20 件切成 8+8+4`() {
        val cs = (0 until 20).map { cand(0, 64 + it, 0) }
        val chunks = SpinMergePlanner.plan(cs)
        assertEquals(listOf(8, 8, 4), chunks.map { it.size })
        // 顺序沿轴：第一段 y=64..71，第二段 72..79，第三段 80..83。
        assertEquals(64, chunks[0].first.anchor.y)
        assertEquals(71, chunks[0].last.anchor.y)
        assertEquals(72, chunks[1].first.anchor.y)
        assertEquals(80, chunks[2].first.anchor.y)
        assertEquals(83, chunks[2].last.anchor.y)
    }

    @Test
    fun `拆中间一件后重分组`() {
        // 5 件连续（8 件里取 5）→ 一次 4+1。
        val five = (0 until 5).map { cand(0, 64 + it, 0) }
        assertEquals(listOf(4, 1), SpinMergePlanner.plan(five).map { it.size })
        // 拆掉中间 y=66 一件 → 断成 [64,65] 与 [67,68] 两段，各自合并。
        val broken = five.filter { it.anchor.y != 66 }
        val chunks = SpinMergePlanner.plan(broken)
        assertEquals(listOf(2, 2), chunks.map { it.size })
        assertEquals(listOf(64, 65), chunks[0].members.map { it.anchor.y })
        assertEquals(listOf(67, 68), chunks[1].members.map { it.anchor.y })
    }

    @Test
    fun `贪心切段 8_4_2_1`() {
        assertEquals(listOf<Int>(), SpinMergePlanner.chunkSizes(0))
        assertEquals(listOf(1), SpinMergePlanner.chunkSizes(1))
        assertEquals(listOf(2), SpinMergePlanner.chunkSizes(2))
        assertEquals(listOf(2, 1), SpinMergePlanner.chunkSizes(3))
        assertEquals(listOf(4), SpinMergePlanner.chunkSizes(4))
        assertEquals(listOf(4, 1), SpinMergePlanner.chunkSizes(5))
        assertEquals(listOf(4, 2), SpinMergePlanner.chunkSizes(6))
        assertEquals(listOf(4, 2, 1), SpinMergePlanner.chunkSizes(7))
        assertEquals(listOf(8), SpinMergePlanner.chunkSizes(8))
        assertEquals(listOf(8, 8, 4), SpinMergePlanner.chunkSizes(20))
        assertEquals(listOf(8, 8, 8, 8), SpinMergePlanner.chunkSizes(32))
    }

    @Test
    fun `整段中心按首件轴向坐标加半段`() {
        // 轴 Y，8 件从 y=64 起 → 中心 Y = 64 + 8/2 = 68，X/Z = +0.5。
        val cs = (0 until 8).map { cand(3, 64 + it, -7) }
        val chunk = SpinMergePlanner.plan(cs).single()
        val (cx, cy, cz) = SpinMergePlanner.segmentCenter(chunk)
        assertEquals(3.5, cx, 0.0)
        assertEquals(68.0, cy, 1e-9)
        assertEquals(-6.5, cz, 0.0)
    }

    @Test
    fun `X 轴合并中心落在 X 方向`() {
        // 轴 X，4 件从 x=10 起，y=64,z=5 → 中心 X = 10 + 4/2 = 12。
        val cs = (0 until 4).map { cand(10 + it, 64, 5, axis = GearAxis.X, clip = "spin_x") }
        val chunk = SpinMergePlanner.plan(cs).single()
        val (cx, cy, cz) = SpinMergePlanner.segmentCenter(chunk)
        assertEquals(12.0, cx, 1e-9)
        assertEquals(64.5, cy, 0.0)
        assertEquals(5.5, cz, 0.0)
    }

    @Test
    fun `多行并排互不干扰`() {
        // 两行（x=0 与 x=2）各 3 件，轴 Y。行内相邻，但两行垂直轴坐标不同 → 各自独立成段。
        val rowA = (0 until 3).map { cand(0, 64 + it, 0) }
        val rowB = (0 until 3).map { cand(2, 64 + it, 0) }
        val chunks = SpinMergePlanner.plan(rowA + rowB)
        // 每行 3 件 → [2,1]，两行共 4 块。
        assertEquals(4, chunks.size)
        assertEquals(listOf(2, 1, 2, 1), chunks.map { it.size })
        // 每块成员都在同一行（同一 X）。
        assertTrue(chunks.all { c -> c.members.map { it.anchor.x }.toSet().size == 1 })
    }
}
