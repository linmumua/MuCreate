package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.placement.FurniturePlacementPlan.Route
import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 点击家具放置的纯计算部分。
 *
 * 钉住的是玩家可见的结果：点哪一面落在哪一格、用哪个 CE 变体、模型朝哪转、
 * 一次点击走延伸还是按面（两条路径互斥，否则会一次放两个）。
 *
 * @author linmumua
 */
class FurniturePlacementPlanTest {

    // ---------------------------------------------------------------- 落点与变体

    @Test
    fun `点击面外侧一格就是落点`() {
        assertEquals(Triple(3, 6, 5), FurniturePlacementPlan.outside(3, 5, 5, BlockFace.UP))
        assertEquals(Triple(3, 4, 5), FurniturePlacementPlan.outside(3, 5, 5, BlockFace.DOWN))
        assertEquals(Triple(4, 5, 5), FurniturePlacementPlan.outside(3, 5, 5, BlockFace.EAST))
        assertEquals(Triple(3, 5, 4), FurniturePlacementPlan.outside(3, 5, 5, BlockFace.NORTH))
    }

    @Test
    fun `变体与 CE 一致 顶面地面 底面天花板 侧面贴墙`() {
        val all = setOf("ground", "wall", "ceiling")
        assertEquals("ground", FurniturePlacementPlan.chooseVariant(BlockFace.UP, all))
        assertEquals("ceiling", FurniturePlacementPlan.chooseVariant(BlockFace.DOWN, all))
        for (f in listOf(BlockFace.EAST, BlockFace.WEST, BlockFace.NORTH, BlockFace.SOUTH)) {
            assertEquals("wall", FurniturePlacementPlan.chooseVariant(f, all), "$f")
        }
    }

    @Test
    fun `只有 ground 的家具点侧面也正放 什么变体都没有则拒绝`() {
        assertEquals("ground", FurniturePlacementPlan.chooseVariant(BlockFace.EAST, setOf("ground")))
        assertEquals("ground", FurniturePlacementPlan.chooseVariant(BlockFace.DOWN, setOf("ground")))
        assertNull(FurniturePlacementPlan.chooseVariant(BlockFace.UP, emptySet()))
    }

    // ---------------------------------------------------------------- 原点与 yaw

    @Test
    fun `地面原点在格底面中心 天花板在格顶面中心`() {
        val g = FurniturePlacementPlan.pose("ground", 3, 6, 5, BlockFace.UP, 0f)
        assertEquals(Triple(3.5, 6.0, 5.5), Triple(g.x, g.y, g.z))
        val c = FurniturePlacementPlan.pose("ceiling", 3, 4, 5, BlockFace.DOWN, 0f)
        assertEquals(Triple(3.5, 5.0, 5.5), Triple(c.x, c.y, c.z))
    }

    @Test
    fun `贴墙原点在被点格与目标格的共用面上 yaw 朝外`() {
        // 点 (3,5,5) 的东面 → 目标 (4,5,5)，共用面 x = 4
        val e = FurniturePlacementPlan.pose("wall", 4, 5, 5, BlockFace.EAST, 123f)
        assertEquals(Triple(4.0, 5.5, 5.5), Triple(e.x, e.y, e.z))
        assertEquals(270f, e.yaw)
        // 点北面 → 目标 (3,5,4)，共用面 z = 5
        val n = FurniturePlacementPlan.pose("wall", 3, 5, 4, BlockFace.NORTH, 0f)
        assertEquals(Triple(3.5, 5.5, 5.0), Triple(n.x, n.y, n.z))
        assertEquals(180f, n.yaw)
    }

    @Test
    fun `地面 yaw 是玩家 yaw 加 180 再吸附到 90 度 正面朝玩家`() {
        // 玩家朝南（yaw 0）→ 家具朝北（180）
        assertEquals(180f, FurniturePlacementPlan.pose("ground", 0, 0, 0, BlockFace.UP, 10f).yaw)
        // 玩家朝西（yaw 90）→ 家具 270
        assertEquals(270f, FurniturePlacementPlan.pose("ground", 0, 0, 0, BlockFace.UP, 80f).yaw)
        // 负 yaw 也落在 [0, 360)
        assertEquals(90f, FurniturePlacementPlan.pose("ground", 0, 0, 0, BlockFace.UP, -95f).yaw)
    }

    // ---------------------------------------------------------------- 传动件朝向

    @Test
    fun `贯通件按点击面取轴 与常规放置同口径`() {
        val o = FurniturePlacementPlan.orientation(GearType.SMALL, BlockFace.EAST, BlockFace.NORTH)
        assertEquals(GearAxis.X, o.axis)
        assertEquals(GearType.placementClip(GearType.SMALL, BlockFace.EAST).first, o.clip)
        assertEquals(GearAxis.Y, FurniturePlacementPlan.orientation(GearType.SHAFT, BlockFace.UP, BlockFace.NORTH).axis)
    }

    @Test
    fun `水平轴件看玩家朝向而不是点击面`() {
        val o = FurniturePlacementPlan.orientation(GearType.MECHANICAL_PRESS, BlockFace.UP, BlockFace.EAST)
        assertEquals(GearAxis.X, o.axis)
        assertEquals(GearType.horizontalClipFor(BlockFace.EAST), o.clip to o.axis)
    }

    // ---------------------------------------------------------------- 点击路由

    @Test
    fun `同一个件且有空位走延伸 换成别的件走按面`() {
        assertEquals(Route.EXTEND, FurniturePlacementPlan.route("cogwheel", true, "cogwheel", true))
        assertEquals(Route.FACE, FurniturePlacementPlan.route("shaft", true, "cogwheel", true))
        // 同一个件但轴向两侧都被占：没有箭头，退回按面
        assertEquals(Route.FACE, FurniturePlacementPlan.route("cogwheel", true, "cogwheel", false))
    }

    @Test
    fun `非家具物品与曲柄不接管 交回 CE 和曲柄吸附`() {
        assertEquals(Route.IGNORE, FurniturePlacementPlan.route(null, false, "cogwheel", true))
        // 扳手之类 create:* 物品：不是家具，右键齿轮不能被当成放置吃掉
        assertEquals(Route.IGNORE, FurniturePlacementPlan.route("wrench", false, "cogwheel", true))
        assertEquals(Route.IGNORE, FurniturePlacementPlan.route(GearType.CRANK.id, true, "cogwheel", true))
    }

    @Test
    fun `装饰家具点齿轮按面放 点座椅也按面放`() {
        assertEquals(Route.FACE, FurniturePlacementPlan.route("white_seat", true, "cogwheel", true))
        assertEquals(Route.FACE, FurniturePlacementPlan.route("cogwheel", true, "white_seat", false))
    }

    // ---------------------------------------------------------------- 延伸等效点击面

    @Test
    fun `延伸方向当点击面 水平延伸的玩家朝向取延伸方向`() {
        val up = FurniturePlacementPlan.extendFace(0, 0, 0, 0, 1, 0)
        assertEquals(BlockFace.UP, up)
        assertEquals(BlockFace.WEST, FurniturePlacementPlan.extendFacing(up, BlockFace.WEST))
        val east = FurniturePlacementPlan.extendFace(0, 0, 0, 1, 0, 0)
        assertEquals(BlockFace.EAST, east)
        assertEquals(BlockFace.EAST, FurniturePlacementPlan.extendFacing(east, BlockFace.NORTH))
    }

    @Test
    fun `沿 X 延伸齿轮 新件仍是 X 轴 用贴墙变体`() {
        // 旧实现延伸恒用 ground 变体，水平轴齿轮的壳体会立着放，与旋转模型错开
        val face = FurniturePlacementPlan.extendFace(0, 0, 0, 1, 0, 0)
        val o = FurniturePlacementPlan.orientation(GearType.SMALL, face, FurniturePlacementPlan.extendFacing(face, BlockFace.SOUTH))
        assertEquals(GearAxis.X, o.axis)
        assertEquals("wall", FurniturePlacementPlan.chooseVariant(face, setOf("ground", "wall", "ceiling")))
    }

    @Test
    fun `沿 X 延伸压机 轴仍是 X 不随玩家朝向变成 Z`() {
        val face = FurniturePlacementPlan.extendFace(0, 0, 0, -1, 0, 0)
        val o = FurniturePlacementPlan.orientation(
            GearType.MECHANICAL_PRESS, face, FurniturePlacementPlan.extendFacing(face, BlockFace.NORTH),
        )
        assertEquals(GearAxis.X, o.axis)
    }

    // ---------------------------------------------------------------- 齿轮箱家族

    @Test
    fun `普通齿轮箱贴在任意面都恒为水平十字 Y 轴`() {
        // 回归位（A11 复审 P2）：`gearbox` 与 `vertical_gearbox` 是同一个 CE 方块，
        // 区别只存在于物品身份里。普通齿轮箱若落到"按点击面取轴"的通用分支，
        // 贴东/西墙会得到 X、贴南/北墙会得到 Z —— 而 X/Z 正是**竖型**齿轮箱的形状，
        // 于是"把普通齿轮箱放在墙上"会被按竖型处理（clip 也换成竖的），预览与实放一起错。
        for (face in listOf(
            BlockFace.UP, BlockFace.DOWN,
            BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST,
        )) {
            val o = FurniturePlacementPlan.orientation(GearType.GEARBOX, face, BlockFace.NORTH)
            assertEquals(GearAxis.Y, o.axis, "面 $face 上的普通齿轮箱必须是水平十字")
            assertEquals(GearType.clipFor(GearAxis.Y), o.clip, "面 $face 上必须用 Y 轴 clip")
        }
    }

    @Test
    fun `手持普通齿轮箱物品时仍是水平十字`() {
        // 手持 `create:gearbox` 时也传了 heldCeId，必须走不到竖型分支。
        val o = FurniturePlacementPlan.orientation(
            GearType.GEARBOX, BlockFace.EAST, BlockFace.NORTH, heldCeId = "gearbox",
        )
        assertEquals(GearAxis.Y, o.axis)
        assertEquals(GearType.clipFor(GearAxis.Y), o.clip)
    }

    @Test
    fun `手持竖型齿轮箱物品时按邻居轴取水平轴 而不是点击面`() {
        // 贴东墙（点击面 EAST → 通用分支会给 X），但手里是 vertical_gearbox：
        // 邻居里已有一根轴沿 Z 的传动件 ⇒ 竖十字应垂直于它 ⇒ 轴 X。
        // 若错写成"按点击面"，这里同样是 X，所以下面还要测一个点击面与邻居矛盾的组合。
        val o = FurniturePlacementPlan.orientation(
            GearType.GEARBOX, BlockFace.EAST, BlockFace.NORTH,
            heldCeId = "vertical_gearbox",
            neighbourAxes = listOf(GearAxis.Z),
        )
        assertEquals(GearAxis.X, o.axis)
        assertEquals(GearType.clipFor(GearAxis.X), o.clip)
        // 与真实放置同源：直接比对 GearType.verticalGearboxPlacement 的 (clip, 轴) 输出
        val (clip, axis) = GearType.verticalGearboxPlacement(BlockFace.NORTH, listOf(GearAxis.Z))
        assertEquals(clip, o.clip)
        assertEquals(axis, o.axis)
    }

    @Test
    fun `竖型齿轮箱的轴跟随邻居而不是点击面`() {
        // 关键区分：点击面 WEST 的通用轴是 X，但邻居轴沿 X ⇒ 竖十字轴应为 Z。
        // 只有真的调用了 verticalGearboxPlacement 才能得到 Z；"按点击面"会给 X。
        val o = FurniturePlacementPlan.orientation(
            GearType.GEARBOX, BlockFace.WEST, BlockFace.NORTH,
            heldCeId = "vertical_gearbox",
            neighbourAxes = listOf(GearAxis.X),
        )
        assertEquals(GearAxis.Z, o.axis, "轴必须来自邻居，不能来自点击面")
        assertEquals(GearType.placementClip(GearType.GEARBOX, BlockFace.WEST).second, GearAxis.X, "前提：按面会给 X")
    }

    @Test
    fun `无邻居时竖型齿轮箱取玩家朝向的垂直轴`() {
        // 原版兜底：`player.getDirection().getClockWise().getAxis()`。
        // 朝南/朝北 → 轴 X；朝东/朝西 → 轴 Z。
        assertEquals(
            GearAxis.X,
            FurniturePlacementPlan.orientation(
                GearType.GEARBOX, BlockFace.UP, BlockFace.NORTH,
                heldCeId = "vertical_gearbox", neighbourAxes = emptyList(),
            ).axis,
        )
        assertEquals(
            GearAxis.Z,
            FurniturePlacementPlan.orientation(
                GearType.GEARBOX, BlockFace.UP, BlockFace.EAST,
                heldCeId = "vertical_gearbox", neighbourAxes = emptyList(),
            ).axis,
        )
    }

    @Test
    fun `竖直轴邻居不参与竖型齿轮箱的轴判定`() {
        // 水平四邻里若有轴沿 Y 的传动件（例如一根竖轴），它既不是 X 也不是 Z，
        // 必须被 verticalGearboxPlacement 过滤掉，退回"玩家朝向的垂直轴"。
        val horizontal = FurniturePlacementPlan.orientation(
            GearType.GEARBOX, BlockFace.UP, BlockFace.NORTH,
            heldCeId = "vertical_gearbox", neighbourAxes = listOf(GearAxis.Y),
        )
        val none = FurniturePlacementPlan.orientation(
            GearType.GEARBOX, BlockFace.UP, BlockFace.NORTH,
            heldCeId = "vertical_gearbox", neighbourAxes = emptyList(),
        )
        assertEquals(none.axis, horizontal.axis, "Y 轴邻居应被忽略")
    }

    @Test
    fun `竖型判定只看物品身份 不误认齿轮箱的方块 id`() {
        assertTrue(FurniturePlacementPlan.isVerticalGearboxItem("vertical_gearbox"))
        // 方块 id 也是 `gearbox`，不能因为"在齿轮箱家族里"就判成竖型
        assertFalse(FurniturePlacementPlan.isVerticalGearboxItem("gearbox"))
        assertFalse(FurniturePlacementPlan.isVerticalGearboxItem(null))
        assertFalse(FurniturePlacementPlan.isVerticalGearboxItem("shaft"))
    }
}
