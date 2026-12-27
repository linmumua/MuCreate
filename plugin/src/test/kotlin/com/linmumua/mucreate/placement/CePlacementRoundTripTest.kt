package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.CeItemId
import org.bukkit.block.BlockFace
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * CE 实际放置结果 ↔ 锚点 / 预览 的往返一致性，以及 CE 物品身份解析。
 *
 * 钉住的是本轮实测故障的根因：
 * - Paper 26.3 的 `ItemStack.serialize()` 组件值是 SNBT 字符串，按 Map 解析恒为 null，
 *   放置 / 预览 / 曲柄吸附全部失效；
 * - 锚点必须由 CE 放出的家具（变体 + 原点 + yaw）反推，与 [FurniturePlacementPlan.pose] 互逆，
 *   否则手放的齿轮与 CE 外壳错格。
 *
 * @author linmumua
 */
class CePlacementRoundTripTest {

    // ---------------------------------------------------------------- 物品身份

    @Test
    fun `Paper 26_3 的 SNBT 字符串能取到 create id`() {
        assertEquals("cogwheel", CeItemId.parseSnbt("""{"craftengine:id":"create:cogwheel"}"""))
        assertEquals("hand_crank", CeItemId.parseSnbt("""{PublicBukkitValues:{"a:b":"c"},"craftengine:id":"create:hand_crank"}"""))
        assertEquals("shaft", CeItemId.parseSnbt("{'craftengine:id':'create:shaft'}"))
        // 旧版 Map.toString 口径
        assertEquals("gearbox", CeItemId.parseSnbt("{craftengine:id=create:gearbox}"))
    }

    @Test
    fun `其它命名空间与非 CE 物品返回 null`() {
        assertNull(CeItemId.parseSnbt("""{"craftengine:id":"thesift:ichor_bucket"}"""))
        assertNull(CeItemId.parseSnbt("""{"foo":"bar"}"""))
    }

    // ---------------------------------------------------------------- 反推锚点

    private val yaws = listOf(0f, 37f, 90f, 181f, -90f, 300f)

    @Test
    fun `地面放置 反推的格子就是目标格`() {
        for (yaw in yaws) {
            val p = FurniturePlacementPlan.pose("ground", 3, 6, -5, BlockFace.UP, yaw)
            val back = FurniturePlacementPlan.placedFrom("ground", p.x, p.y, p.z, p.yaw)
            assertEquals(Triple(3, 6, -5), Triple(back.cellX, back.cellY, back.cellZ), "yaw=$yaw")
            assertEquals(BlockFace.UP, back.face)
            assertEquals(0.0, back.yOffset, 1e-9)
            // 等效玩家朝向再算一次 yaw，必须回到同一个外壳朝向
            assertEquals(p.yaw, FurniturePlacementPlan.snapYaw(FurniturePlacementPlan.yawOfFacing(back.playerFacing) + 180f), "yaw=$yaw")
        }
    }

    @Test
    fun `台阶顶面放置 锚点在台阶上方一格 模型下沉半格贴合 CE 外壳`() {
        // 台阶在 y=4，顶面 y=4.5；CE 原点 y 取命中点
        val p = FurniturePlacementPlan.pose("ground", 0, 5, 0, BlockFace.UP, 0f, groundY = 4.5)
        val back = FurniturePlacementPlan.placedFrom("ground", p.x, p.y, p.z, p.yaw)
        assertEquals(5, back.cellY)
        assertEquals(-0.5, back.yOffset, 1e-9)
    }

    @Test
    fun `天花板与四面贴墙 反推的格子与朝外面正确`() {
        val c = FurniturePlacementPlan.pose("ceiling", 2, 3, 4, BlockFace.DOWN, 10f)
        val cb = FurniturePlacementPlan.placedFrom("ceiling", c.x, c.y, c.z, c.yaw)
        assertEquals(Triple(2, 3, 4), Triple(cb.cellX, cb.cellY, cb.cellZ))
        assertEquals(BlockFace.DOWN, cb.face)

        for (face in listOf(BlockFace.EAST, BlockFace.WEST, BlockFace.NORTH, BlockFace.SOUTH)) {
            val tx = 10 + face.modX
            val tz = 10 + face.modZ
            val w = FurniturePlacementPlan.pose("wall", tx, 7, tz, face, 0f)
            val wb = FurniturePlacementPlan.placedFrom("wall", w.x, w.y, w.z, w.yaw)
            assertEquals(Triple(tx, 7, tz), Triple(wb.cellX, wb.cellY, wb.cellZ), "$face")
            assertEquals(face, wb.face, "$face")
            assertEquals(0.0, wb.yOffset, 1e-9, "$face")
        }
    }

    // ---------------------------------------------------------------- 预览元素姿态

    @Test
    fun `贴墙齿轮的展示元素落在目标格中心 与 CE 同口径`() {
        // components.yml：cogwheel wall 元素 position 0,0,0.5、rotation 90,0,0
        val element = FurnitureVisuals.Element(0.0, 0.0, 0.5, 0f, 0f, 0f, 90f, 0f, 0f)
        for (face in listOf(BlockFace.EAST, BlockFace.WEST, BlockFace.NORTH, BlockFace.SOUTH)) {
            val tx = face.modX
            val tz = face.modZ
            val pose = FurniturePlacementPlan.pose("wall", tx, 0, tz, face, 0f)
            val e = FurniturePlacementPlan.elementPose(pose, element)
            assertEquals(tx + 0.5, e.x, 1e-9, "$face x")
            assertEquals(0.5, e.y, 1e-9, "$face y")
            assertEquals(tz + 0.5, e.z, 1e-9, "$face z")
            assertEquals(pose.yaw, e.yaw)
            assertEquals(90f, e.rx)
        }
    }

    @Test
    fun `CE 家具配置里齿轮没有展示元素 预览改用回退姿态`() {
        // 齿轮整颗都在转，CE 家具不再放 item_display（与 模型 重影），parse 读不到它；
        // 原先断言在 CE 元素上的姿态由 FurnitureVisuals.rotorElement 承担，数值逐项不变。
        val file = listOf(
            File("../craftengine/create/configuration/furniture/components.yml"),
            File("craftengine/create/configuration/furniture/components.yml"),
        ).firstOrNull { it.isFile }
        assertNotNull(file, "找不到 components.yml")
        val parsed = FurnitureVisuals.parse(file.readText(Charsets.UTF_8))
        assertNull(parsed["cogwheel|ground"], "齿轮家具不能再有 item_display")
        // 齿轮箱显示的是静态外壳，仍有元素：确认 parse 本身没坏
        assertNotNull(parsed["gearbox|wall"])

        val ground = assertNotNull(FurnitureVisuals.rotorElement("cogwheel", "ground"))
        assertEquals(0.5f, ground.ty)
        val wall = assertNotNull(FurnitureVisuals.rotorElement("cogwheel", "wall"))
        assertEquals(0.5, wall.pz, 1e-9)
        assertEquals(90f, wall.rx)
        val ceiling = assertNotNull(FurnitureVisuals.rotorElement("cogwheel", "ceiling"))
        assertEquals(-0.5, ceiling.py, 1e-9)
    }
}
