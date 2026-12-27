package com.linmumua.mucreate.preview

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.placement.PlacementHelper
import com.linmumua.mucreate.sail.SailColor
import com.linmumua.mucreate.sail.SailIdentity
import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [PreviewEligibility] 的业务意图：
 * 1. 预览只服务于"把传动链接起来"：水车、机器、仪表、外壳、家具手持时不能出现预览；
 * 2. 预览亮着就必须能放下：落点被占或摆放规则拒绝时，预览必须隐藏，
 *    否则玩家会看到一个右键必被拒绝的幽灵模型。
 *
 * @author linmumua
 */
class PreviewEligibilityTest {

    private fun target(axis: GearAxis = GearAxis.Y) = PlacementHelper.PlacementTarget(
        x = 0, y = 64, z = 0, axis = axis, clip = "y", face = BlockFace.UP, rule = PlacementHelper.Rule.FACE,
    )

    private val empty: (Int, Int, Int) -> PlacementHelper.Cell = { _, _, _ -> PlacementHelper.Cell(null, null, true) }
    private val noGear: (Int, Int, Int) -> PlacementRules.Placed? = { _, _, _ -> null }

    @Test
    fun `传动元件全部在白名单内且都是 GearType 认得的件`() {
        // 白名单里出现 GearType 不认识的 id，canPlace 会恒为 false，该件永远没有预览
        for (id in PreviewEligibility.TRANSMISSION_IDS) {
            assertTrue(PreviewEligibility.isTransmission(id), id)
            assertNotNull(GearType.byId(id), "白名单 $id 必须能被 GearType 识别")
        }
    }

    @Test
    fun `水车 飞轮 机器 仪表 外壳与家具不显示预览`() {
        val excluded = listOf(
            "water_wheel", "large_water_wheel", "flywheel", "crushing_wheel", "millstone",
            "mechanical_drill", "mechanical_press", "encased_fan", "creative_motor",
            "speedometer", "stressometer", "andesite_casing", "brass_casing", "seat", "chest",
        )
        for (id in excluded) assertFalse(PreviewEligibility.isTransmission(id), id)
        assertFalse(PreviewEligibility.isTransmission(null))
    }

    @Test
    fun `空格且无冲突邻居时可放`() {
        assertTrue(PreviewEligibility.canPlace("cogwheel", target(), empty, noGear))
    }

    @Test
    fun `落点格不可替换时不可放`() {
        // 真实放置在已占格上会被 CE canPlace 拒绝，预览不能指向它
        val occupied: (Int, Int, Int) -> PlacementHelper.Cell = { _, _, _ -> PlacementHelper.Cell(null, null, false) }
        assertFalse(PreviewEligibility.canPlace("cogwheel", target(), occupied, noGear))
    }

    @Test
    fun `正交贴大齿轮时与真实放置一样被摆放规则拒绝`() {
        // 小齿轮轴 Y，东侧 (+1,0,0) 是轴 Y 的大齿轮：PlacementRules 第 3 条拒绝
        val largeEast: (Int, Int, Int) -> PlacementRules.Placed? = { x, y, z ->
            if (x == 1 && y == 64 && z == 0) PlacementRules.Placed(GearType.LARGE, GearAxis.Y) else null
        }
        val expected = PlacementRules.validate(GearType.SMALL, GearAxis.Y) { dx, dy, dz -> largeEast(dx, 64 + dy, dz) }
        assertFalse(expected.allowed, "前提：真实规则确实拒绝")
        assertFalse(PreviewEligibility.canPlace("cogwheel", target(), empty, largeEast))
    }

    @Test
    fun `非 GearType 件不可放`() {
        assertFalse(PreviewEligibility.canPlace("andesite_casing", target(), empty, noGear))
    }

    // ---------------------------------------------------------------- 帆

    @Test
    fun `16 色帆与帆框都进帆预览`() {
        // 风车要 21 片帆，少认一色就会有"这一色放下去没有预览"的玩家投诉。
        for (color in SailColor.entries) {
            assertTrue(PreviewEligibility.isSail(color.ceId), color.ceId)
            assertTrue(PreviewEligibility.isSail(color.itemId), color.itemId)
        }
        assertTrue(PreviewEligibility.isSail("sail_frame"))
        assertTrue(PreviewEligibility.isSail("create:sail_frame"))
    }

    @Test
    fun `帆的长色名不会被短色名截走`() {
        // `light_blue_sail` 与 `blue_sail` 都以 `_sail` 结尾：先剥后缀再查颜色表才不会错。
        // 认错的后果是预览拿着 wrong 颜色的物品模型，而放置写的是另一个 id。
        assertEquals(
            SailIdentity.Colored(SailColor.LIGHT_BLUE),
            SailIdentity.fromCeId("light_blue_sail"),
        )
        assertEquals(
            SailIdentity.Colored(SailColor.LIGHT_GRAY),
            SailIdentity.fromCeId("create:light_gray_sail"),
        )
    }

    @Test
    fun `不是帆的 create 物品不进帆预览`() {
        // `create:sail`（Create 里的另一个东西）、传动件、外壳都不是帆。
        for (id in listOf("sail", "shaft", "cogwheel", "andesite_casing", "sail_frame_item")) {
            assertFalse(PreviewEligibility.isSail(id), id)
        }
        assertFalse(PreviewEligibility.isSail(null))
    }

    @Test
    fun `帆与传动件是两条互不重叠的准入`() {
        // 帆不能被 canPlace 那条（GearType + PlacementRules）判成"可放"：
        // 两条链路各走各的解算器，混用会让帆拿到齿轮的轴/clip 口径。
        for (color in SailColor.entries) {
            assertFalse(PreviewEligibility.isTransmission(color.ceId), color.ceId)
        }
        assertFalse(PreviewEligibility.isTransmission("sail_frame"))
    }
}
