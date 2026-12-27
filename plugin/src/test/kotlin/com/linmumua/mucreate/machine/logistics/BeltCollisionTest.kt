package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 传送带真实碰撞（[BeltCollision]）与带体纯包视觉（[BeltVisuals]）的契约测试。
 *
 * 这里只钉**不需要世界**的部分：判定表、物品 id 映射、退款闸门、站立面高度窗口。
 * 世界读写（放/拆载体、原子互换）只能在实服上验收，验收步骤见交付报告。
 *
 * 每条断言都对应一个具体故障，而不是「跑一下不炸」：
 * - 判定表错了 → 要么覆盖掉传动杆（整条带失去驱动轴），要么给已有轴的格子重复放载体；
 * - 物品 id 映射错了 → 视觉静默变成空物（客户端渲染一张纸 / 什么都不显示）；
 * - 退款闸门坏了 → 拆一条带掉好几个连接器（复制物品）；
 * - 高度窗口沿用旧的 13/16 上界 → 站在整格碰撞顶部的人**站着却不再被运送**。
 *
 * @author linmumua
 */
class BeltCollisionTest {

    // ---------------------------------------------------------------- 判定表

    /**
     * 有传动杆的格子必须判成「跳过」：端点是真实驱动轴、中段是插进去的轴，
     * 两者本身就提供整格碰撞；再放一次载体就把轴覆盖掉了。
     */
    @Test
    fun `有传动杆的格子跳过载体放置`() {
        assertEquals(
            BeltCollision.CarrierAction.SKIP_COLLIDES,
            BeltCollision.carrierAction(hasCarrier = false, hasShaft = true, replaceable = false),
        )
        // 同一格既报了载体又报了轴（脏状态）时，轴优先：绝不覆盖传动杆
        assertEquals(
            BeltCollision.CarrierAction.SKIP_COLLIDES,
            BeltCollision.carrierAction(hasCarrier = true, hasShaft = true, replaceable = true),
        )
    }

    @Test
    fun `已有载体的格子保持不动`() {
        assertEquals(
            BeltCollision.CarrierAction.KEEP,
            BeltCollision.carrierAction(hasCarrier = true, hasShaft = false, replaceable = false),
        )
    }

    @Test
    fun `空格放载体被占格拒绝`() {
        assertEquals(
            BeltCollision.CarrierAction.PLACE,
            BeltCollision.carrierAction(hasCarrier = false, hasShaft = false, replaceable = true),
        )
        assertEquals(
            BeltCollision.CarrierAction.REJECT_BLOCKED,
            BeltCollision.carrierAction(hasCarrier = false, hasShaft = false, replaceable = false),
        )
    }

    /**
     * 插轴的选择：载体格与空气格都能直接原子替换；别的方块占着时拒绝，
     * 而且拒绝必须是「可区分」的 —— 上层据此**不扣**玩家手里的轴。
     */
    @Test
    fun `插轴判定区分已插轴 可替换 与拒绝`() {
        assertEquals(
            BeltCollision.ShaftSwapAction.ALREADY_SHAFT,
            BeltCollision.shaftSwapAction(hasShaft = true, hasCarrier = false, replaceable = false),
        )
        assertEquals(
            BeltCollision.ShaftSwapAction.REPLACE_CARRIER,
            BeltCollision.shaftSwapAction(hasShaft = false, hasCarrier = true, replaceable = false),
        )
        assertEquals(
            BeltCollision.ShaftSwapAction.REPLACE_CARRIER,
            BeltCollision.shaftSwapAction(hasShaft = false, hasCarrier = false, replaceable = true),
        )
        assertEquals(
            BeltCollision.ShaftSwapAction.REFUSED,
            BeltCollision.shaftSwapAction(hasShaft = false, hasCarrier = false, replaceable = false),
        )
    }

    /** 端点格恒有驱动轴，任何情况下都不该被载体覆盖。 */
    @Test
    fun `端点格永远不判成需要载体`() {
        val line = BeltLine(LPos(0, 64, 0), LPos(4, 64, 0))
        assertTrue(BeltMath.collisionFromShaft("start", hasShaftBlock = false))
        assertTrue(BeltMath.collisionFromShaft("end", hasShaftBlock = false))
        assertFalse(BeltMath.collisionFromShaft("middle", hasShaftBlock = false))
        assertTrue(BeltMath.collisionFromShaft("middle", hasShaftBlock = true))
        // 部位判定本身的复核：start/end 不受 shaftAt 影响
        assertEquals("start", line.partOf(LPos(0, 64, 0)))
        assertEquals("end", line.partOf(LPos(4, 64, 0)))
        assertEquals("middle", line.partOf(LPos(2, 64, 0)))
    }

    // ---------------------------------------------------------------- 退款闸门

    /**
     * 拆一条带只能退一个连接器：多个拆除入口（拆轴 / 拆格 / 拆端点）都走同一个闸门时，
     * 只有第一次放行。重建后重新放行 —— 否则第二次拆同一位置的带就再也退不出东西。
     */
    @Test
    fun `连接器只退一次且重建后可再退`() {
        val id = "unit-test-belt-refund"
        BeltCollision.onBeltCreated(id)
        assertTrue(BeltCollision.claimConnectorRefund(id), "第一次拆除应退连接器")
        assertFalse(BeltCollision.claimConnectorRefund(id), "同一条带不能退第二次")
        assertFalse(BeltCollision.claimConnectorRefund(id), "重复入口同样不放行")
        BeltCollision.onBeltCreated(id)
        assertTrue(BeltCollision.claimConnectorRefund(id), "重建后再拆应能再退")
        // 收尾：不要让这个用例影响别的用例
        BeltCollision.onBeltCreated(id)
        assertTrue(BeltCollision.claimConnectorRefund(id))
        assertFalse(BeltCollision.claimConnectorRefund(id))
    }

    // ---------------------------------------------------------------- 视觉物品映射

    /**
     * 部位 + 档位 → 分段物品 id。
     *
     * `still` 不带后缀这条与资源包一致（`create:belt_segment_middle`）；
     * 写成 `middle_still` 就会指向一个不存在的物品，客户端渲染成空。
     */
    @Test
    fun `部位与档位映射到已存在的分段物品 id`() {
        assertEquals("belt_segment_middle", BeltMath.segmentItemId("middle", "still"))
        assertEquals("belt_segment_middle_shaft_p1x8", BeltMath.segmentItemId("middle_shaft", "p1x8"))
        assertEquals("belt_segment_start_n4", BeltMath.segmentItemId("start", "n4"))
        // 变体名与物品 id 是同源关系，不允许两套拼法
        for (part in listOf("start", "middle", "middle_shaft", "end")) {
            for (state in listOf("still", "p1", "n1x32")) {
                assertEquals(
                    BeltMath.segmentItemId(part, state),
                    BeltMath.segmentItemIdOfVariant(BeltMath.variantOf(part, state)),
                )
            }
        }
    }

    /**
     * 资源包必须真的存在全部「部位 × 档位」物品。
     *
     * 为什么必须测：视觉改为按档位换**物品**之后，玩家看到的带面就是这些物品的模型；
     * 少一个 id 不会报错，只会静默变成空纸（CE `byId` 返回 null → 该格没有视觉）。
     * 只有 p 方向覆盖不够 —— 反向（n）用另一套贴图，也必须是独立物品。
     */
    @Test
    fun `每个部位每个档位都有对应的分段物品`() {
        val yml = itemsYml()
        val parts = listOf("start", "middle", "middle_shaft", "end")
        val missing = mutableListOf<String>()
        for (part in parts) {
            if (!yml.contains("  create:${BeltMath.segmentItemId(part, "still")}:")) {
                missing += BeltMath.segmentItemId(part, "still")
            }
            for (rung in BeltMath.SCROLL_RUNGS) {
                for (dir in listOf("p", "n")) {
                    val id = BeltMath.segmentItemId(part, "$dir${rung.suffix}")
                    if (!yml.contains("  create:$id:")) missing += id
                }
            }
        }
        assertEquals(emptyList(), missing, "belt_segments.yml 缺少展示物品（先跑 python tools/gen_belt_scroll.py）")
    }

    /**
     * 插轴只改部位，不改滚动档位。
     *
     * 用户验收要求「插拆轴不改动画档位」：同一转速下，中段插轴前后的档位必须完全一致，
     * 变的只有部位（`middle` → `middle_shaft`，模型多一圈包环）。
     */
    @Test
    fun `插轴只改部位不改滚动档位`() {
        val line = BeltLine(LPos(0, 64, 0), LPos(5, 64, 0))
        for (rpm in listOf(0.0, 1.0, 8.0, 32.0, 128.0, 256.0, -64.0)) {
            val state = BeltMath.scrollState(line, rpm)
            val without = BeltMath.variantOf("middle", state)
            val withShaft = BeltMath.variantOf("middle_shaft", state)
            assertEquals(
                without.removePrefix("middle"),
                withShaft.removePrefix("middle_shaft"),
                "rpm=$rpm 插轴后档位后缀变了（state=$state）",
            )
        }
    }

    /** 同一条带的结构 id 稳定、不同带/反向带必须不同（整组提交靠它区分代数）。 */
    @Test
    fun `结构 id 按带身份唯一`() {
        val a = Belt("world", BeltLine(LPos(0, 64, 0), LPos(6, 64, 0)))
        val b = Belt("world", BeltLine(LPos(0, 64, 0), LPos(6, 64, 0)))
        val c = Belt("world", BeltLine(LPos(6, 64, 0), LPos(0, 64, 0)))
        val d = Belt("nether", BeltLine(LPos(0, 64, 0), LPos(6, 64, 0)))
        assertEquals(BeltMath.structureId(a), BeltMath.structureId(b))
        assertTrue(BeltMath.structureId(a) != BeltMath.structureId(c))
        assertTrue(BeltMath.structureId(a) != BeltMath.structureId(d))
        assertTrue(BeltMath.structureId(a).startsWith("belt@"))
    }

    // ---------------------------------------------------------------- 交互路由

    /**
     * 右键传送带的业务路由必须与旧 `FurnitureInteractEvent` 那条链逐条一致，
     * 否则换载体后会出现「拿着传动杆右键变成把物品取走」这类静默错业务。
     * 优先级：机械臂 > 传动杆 > 空手取物。
     */
    @Test
    fun `右键路由与旧家具链路一致`() {
        assertEquals(
            BeltVisuals.Interaction.SELECT_ARM_POINT,
            BeltVisuals.routeRightClick(emptyHand = false, holdingShaft = false, holdingArm = true, hasItems = true),
            "手持机械臂时优先选点，不能被取物抢走",
        )
        assertEquals(
            BeltVisuals.Interaction.INSERT_SHAFT,
            BeltVisuals.routeRightClick(emptyHand = false, holdingShaft = true, holdingArm = false, hasItems = true),
            "手持传动杆时插轴优先于取物",
        )
        assertEquals(
            BeltVisuals.Interaction.TAKE_ITEMS,
            BeltVisuals.routeRightClick(emptyHand = true, holdingShaft = false, holdingArm = false, hasItems = true),
        )
        assertEquals(
            BeltVisuals.Interaction.NONE,
            BeltVisuals.routeRightClick(emptyHand = true, holdingShaft = false, holdingArm = false, hasItems = false),
            "空手且带上没东西时不接管，交还其它监听器",
        )
        assertEquals(
            BeltVisuals.Interaction.NONE,
            BeltVisuals.routeRightClick(emptyHand = false, holdingShaft = false, holdingArm = false, hasItems = true),
            "手持普通方块时属于放置，不该被取物抢走",
        )
    }

    // ---------------------------------------------------------------- 站立面高度

    /**
     * 站在**整格碰撞顶面**（[BeltMath.CARRIER_TOP_Y] = 1.0）时必须仍被运送。
     *
     * 这条专抓「碰撞改成整格后忘了改高度窗口」：旧上界是 `SURFACE_Y + 0.25 = 1.0625`，
     * 站在 1.0 只差 1/16 就会掉出窗口 —— 表现是「人站在带上，带却不动他」。
     */
    @Test
    fun `站在整格碰撞顶面仍被运送`() {
        val top = BeltMath.CARRIER_TOP_Y
        assertEquals(1.0, top, 1e-12)
        assertNotNull(
            BeltEntityMotion.movement(GearAxis.X, 64.0, top, 0.0, false, false),
            "站在格顶($top)必须被运送",
        )
        // 再高一点（跳起/飞行）就该放手
        assertNull(BeltEntityMotion.movement(GearAxis.X, 64.0, top + BeltEntityMotion.MAX_ABOVE_SURFACE + 0.05, 0.0, false, false))
        // 落到格底以下（掉到带下面的地面）不算站上去
        assertNull(BeltEntityMotion.movement(GearAxis.X, 64.0, BeltEntityMotion.MIN_HEIGHT - 0.01, 0.0, false, false))
        // 带面模型高度（旧口径）依然在被运送窗口内，迁移期的旧带不会突然不运送人
        assertNotNull(BeltEntityMotion.movement(GearAxis.X, 64.0, BeltMath.SURFACE_Y, 0.0, false, false))
    }

    /**
     * 玩家走的是另一套运动（[BeltPlayerMotion]，只叠沿轴冲量、不居中），
     * 但**站立面窗口必须和物品/生物同一份**：玩家和生物站在同一条带上，
     * 若各写一套高度常量，改一处就会让「人还站着、带却不搬了」只在一边复现。
     */
    @Test
    fun `玩家运送窗口与物品生物复用同一组常量`() {
        val top = BeltMath.CARRIER_TOP_Y
        assertTrue(BeltPlayerMotion.appliesTo(top, 0.0, sneaking = false, grounded = true), "站在格顶必须被搬")
        assertFalse(BeltPlayerMotion.appliesTo(top, 0.0, sneaking = false, grounded = false), "滞空不搬")
        assertFalse(BeltPlayerMotion.appliesTo(top, 0.0, sneaking = true, grounded = true), "潜行不搬")
        assertFalse(
            BeltPlayerMotion.appliesTo(top + BeltEntityMotion.MAX_ABOVE_SURFACE + 0.05, 0.0, false, true),
            "跳起后与生物同一上界",
        )
        assertFalse(
            BeltPlayerMotion.appliesTo(BeltEntityMotion.MIN_HEIGHT - 0.01, 0.0, false, true),
            "掉到带格底以下与生物同一下界",
        )
        // 带面模型高度（迁移期旧带）也仍在窗口内，与 BeltEntityMotion 的断言同口径
        assertTrue(BeltPlayerMotion.appliesTo(BeltMath.SURFACE_Y, 0.0, false, true))
    }

    private fun itemsYml(): String {
        val root = listOf(File(".."), File(".")).first { File(it, "craftengine").isDirectory }
        return File(root, "craftengine/create/configuration/items/belt_segments.yml").readText(Charsets.UTF_8)
    }
}
