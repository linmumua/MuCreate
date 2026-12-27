package com.linmumua.mucreate.hover

import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.placement.AimQuadrant.Corner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [ScreenPointerTicker] 的**开销闸门**测试：节拍判定、像素量化、齿轮区块索引。
 *
 * 这三件事就是"指向箭头从 20 Hz/玩家 降到几乎零开销"的全部机制，而且都是纯逻辑
 * （不碰 Bukkit、不需要服务端），所以可以逐条钉住。
 *
 * | 测试 | 改坏哪一行会变红 |
 * |---|---|
 * | [未播种时必须先派发一次] | `shouldScan` 里 `if (!seeded) return true` 被删 → 新玩家永远看不到箭头 |
 * | [不在齿轮附近且没有箭头时不派发] | 末尾 `return nearGear && dirty` 改成 `true` → 退回"每玩家每 tick 一条射线" |
 * | [节拍未到不判定] | `tick % PERIOD_TICKS != 0L` 改成 `== 0L`（或删掉）→ 又变成每 tick 判定 |
 * | [有箭头时必须继续跟进] | `if (showing) return true` 被删 → 箭头不再换角、保活也停了 |
 * | [静止且无箭头时靠兜底复核] | `ticksSinceEval >= FORCED_RECHECK_TICKS` 被删 → 别人拆/放方块永远看不见 |
 * | [像素量化到 4 的倍数] | `quantizePixels` 直接 `return pixels` → 量化失效 |
 * | [视角微动不再产生新内容] | `stabilize` 不再改 `pixels` → 鼠标一动就重发一包 |
 * | [stabilize 不动离散字段] | 把 `world`/`gearX` 等从 `Hud` 的比较里去掉 → 换齿轮不重发 |
 * | [区块邻域命中] | `GearChunks.NEIGHBOURHOOD` 改成 0 → 站在区块边界上就漏判 |
 *
 * @author linmumua
 */
class PointerThrottleTest {

    // ---------------------------------------------------------------- 节拍判定

    /** 还没有可信位置（刚上线 / 刚换世界）：必须无条件派发一次，去区域线程把快照补上。 */
    @Test
    fun `未播种时必须先派发一次`() {
        assertTrue(
            PointerGate.shouldScan(
                seeded = false, nearGear = false, showing = false, dirty = false,
                ticksSinceEval = 0, tick = 1,
            )
        )
    }

    /** 不在齿轮附近、屏幕上也没有箭头 → 一次都不派发（这是省掉绝大部分开销的主判据）。 */
    @Test
    fun `不在齿轮附近且没有箭头时不派发`() {
        for (tick in 2L..20L) {
            assertFalse(
                PointerGate.shouldScan(
                    seeded = true, nearGear = false, showing = false, dirty = true,
                    ticksSinceEval = 2, tick = tick,
                ),
                "tick=$tick：附近没有齿轮时不该再算射线",
            )
        }
    }

    /** 节拍：只有偶数 tick 才判定（全局任务本身也按这个周期跑）。 */
    @Test
    fun `节拍未到不判定`() {
        assertFalse(
            PointerGate.shouldScan(
                seeded = true, nearGear = true, showing = true, dirty = true,
                ticksSinceEval = 2, tick = 3,
            )
        )
        assertTrue(
            PointerGate.shouldScan(
                seeded = true, nearGear = true, showing = true, dirty = true,
                ticksSinceEval = 2, tick = 4,
            )
        )
    }

    /** 附近有齿轮且玩家刚动过 → 立刻判定（观感上的"实时"就靠这一条）。 */
    @Test
    fun `附近有齿轮且刚动过就判定`() {
        assertTrue(
            PointerGate.shouldScan(
                seeded = true, nearGear = true, showing = false, dirty = true,
                ticksSinceEval = 2, tick = 10,
            )
        )
        // 反过来：附近有齿轮，但玩家既没动也没转、屏幕上也没东西 → 结论不可能变，跳过
        assertFalse(
            PointerGate.shouldScan(
                seeded = true, nearGear = true, showing = false, dirty = false,
                ticksSinceEval = 2, tick = 10,
            )
        )
    }

    /** 屏幕上已经有箭头：必须按节拍继续跟进（换角、斜位被占、保活都靠这一趟）。 */
    @Test
    fun `有箭头时必须继续跟进`() {
        assertTrue(
            PointerGate.shouldScan(
                seeded = true, nearGear = false, showing = true, dirty = false,
                ticksSinceEval = 2, tick = 10,
            ),
            "哪怕玩家走远了也要继续判，否则箭头清不掉",
        )
    }

    /** 静止且无箭头：靠兜底复核发现"别人在旁边拆/放了方块"。 */
    @Test
    fun `静止且无箭头时靠兜底复核`() {
        assertFalse(
            PointerGate.shouldScan(
                seeded = true, nearGear = false, showing = false, dirty = false,
                ticksSinceEval = PointerGate.FORCED_RECHECK_TICKS - 1, tick = 10,
            )
        )
        assertTrue(
            PointerGate.shouldScan(
                seeded = true, nearGear = false, showing = false, dirty = false,
                ticksSinceEval = PointerGate.FORCED_RECHECK_TICKS, tick = 10,
            )
        )
    }

    // ---------------------------------------------------------------- 像素量化

    /** 量化到 4 的倍数，正负对称（就近取整）。 */
    @Test
    fun `像素量化到 4 的倍数`() {
        assertEquals(0, PointerVisual.quantizePixels(0))
        assertEquals(0, PointerVisual.quantizePixels(1))
        assertEquals(0, PointerVisual.quantizePixels(-1))
        assertEquals(4, PointerVisual.quantizePixels(2))
        assertEquals(4, PointerVisual.quantizePixels(3))
        assertEquals(-4, PointerVisual.quantizePixels(-2))
        assertEquals(-4, PointerVisual.quantizePixels(-3))
        assertEquals(-24, PointerVisual.quantizePixels(-23))
        assertEquals(32, PointerVisual.quantizePixels(ScreenPointer.MAX_SHIFT_PIXELS))
    }

    /** 已经对齐的内容必须原对象返回：省掉一次 `Hud.copy` 分配，也让测试能看出"没动"。 */
    @Test
    fun `已对齐的内容零分配`() {
        val aligned = hud(pixels = 8)
        assertSame(aligned, PointerVisual.stabilize(aligned))
        assertNull(PointerVisual.stabilize(null))
    }

    /**
     * 真实症状的等价断言：玩家瞄着齿轮轻微移动鼠标（yaw 0° → 6°）。
     *
     * 未量化时 `pixels` 会从 −23 漂到 −25（`Hud` 是 data class，差 1 就判"内容变了"），
     * 这正是"鼠标一动就每 tick 发一个 ActionBar 包"的根因。
     * 量化后这 13 个采样点必须落在**同一条**内容上 —— 也就是一个包都不发。
     */
    @Test
    fun `视角微动不再产生新内容`() {
        val huds = (0..12).map { step ->
            ScreenPointer.hud(
                world = "world", x = 10, y = 64, z = -20,
                corner = Corner.NORTH_EAST,
                offset = Triple(1, 0, 1),
                yaw = step * 0.5f,
                pitch = 0f,
            )
        }
        val raw = huds.map { it.pixels }.distinct()
        val stabilized = huds.map { PointerVisual.stabilize(it) }.distinct()

        assertTrue(raw.size >= 2, "前提：6° 的视角变化确实让 pixels 变了（否则这条测不到东西）")
        assertEquals(1, stabilized.size, "量化后必须收敛成同一份内容，否则又会每 tick 发包")
    }

    /** `stabilize` 只许动 `pixels`：其余字段必须原样参与比较，否则"换了齿轮却不重发"。 */
    @Test
    fun `stabilize 不动离散字段`() {
        val raw = hud(pixels = -23)
        val out = PointerVisual.stabilize(raw)!!
        assertEquals(raw.world, out.world)
        assertEquals(raw.gearX, out.gearX)
        assertEquals(raw.gearY, out.gearY)
        assertEquals(raw.gearZ, out.gearZ)
        assertEquals(raw.corner, out.corner)
        assertEquals(raw.arrow, out.arrow)
        assertEquals(-24, out.pixels)
    }

    // ---------------------------------------------------------------- 区块索引

    /** 3×3 区块邻域命中；两个区块外不命中；世界名必须一致。 */
    @Test
    fun `区块邻域命中`() {
        // 锚点 (100, 64, 200) → 区块 (6, 12)
        val index = GearChunks.of(listOf(anchor(100, 64, 200)))

        assertTrue(index.hasNear("world", 6, 12), "自身区块")
        assertTrue(index.hasNear("world", 5, 11), "斜向邻居")
        assertTrue(index.hasNear("world", 7, 13))
        assertTrue(index.hasNear("world", 6, 13))
        assertFalse(index.hasNear("world", 8, 12), "隔一个区块就超出 12 格射线")
        assertFalse(index.hasNear("world", 6, 10))
        assertFalse(index.hasNear("nether", 6, 12), "世界名不匹配")
    }

    /** 负坐标同样成立（`shr 4` 与区块坐标的负数语义一致）。 */
    @Test
    fun `负区块坐标同样命中`() {
        val index = GearChunks.of(listOf(anchor(-20, 64, -20)))
        // -20 shr 4 = -2
        assertTrue(index.hasNear("world", -2, -2))
        assertTrue(index.hasNear("world", -1, -1))
        assertTrue(index.hasNear("world", -3, -3))
        assertFalse(index.hasNear("world", -4, -2))
    }

    /** 空索引对任何位置都不命中 —— 预筛会把所有玩家挡在外面（世界确实没有齿轮）。 */
    @Test
    fun `空索引谁都不命中`() {
        val index = GearChunks.of(emptyList())
        assertFalse(index.hasNear("world", 0, 0))
        assertFalse(index.hasNear("world", 6, 12))
    }

    // ---------------------------------------------------------------- 工具

    private fun anchor(x: Int, y: Int, z: Int): AnimationAnchor =
        AnimationAnchor(world = "world", x = x, y = y, z = z, modelId = "create_cogwheel", clip = "spin")

    private fun hud(pixels: Int): ScreenPointer.Hud = ScreenPointer.Hud(
        world = "world",
        gearX = 10, gearY = 64, gearZ = -20,
        corner = Corner.NORTH_EAST,
        arrow = ScreenPointer.Arrow.UP_RIGHT,
        pixels = pixels,
    )
}
