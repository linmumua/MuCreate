package com.linmumua.mucreate.placement

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.listener.AnchorListener
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.TrackerRegistry
import org.bukkit.block.BlockFace
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 回归测试：方块打掉后不得留下"还能放原版、放不了机械动力"的占格残留。
 *
 * 占格判定只看两张内存表（锚点 + 方块登记），原版放置不看它们 —— 所以残留表现为
 * 「原版照放、机械动力判被占」。这里钉住三件事：
 * 1. 家具破坏按**登记口径**反推格子（贴墙 / 挂顶原点在相邻格的面上，旧实现按原点取整删错格）；
 * 2. 破坏后该格对放置助手重新可放；
 * 3. 脏记录（有登记、已无 CE 方块/家具）放置前自愈；实体未加载 / 方块还在时绝不误删。
 *
 * @author linmumua
 */
class StaleCellHealerTest {

    @AfterTest
    fun reset() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    private fun registry(): TrackerRegistry {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        return TrackerRegistry(fakePlugin(), Logger.getLogger("StaleCellHealerTest"))
    }

    @Suppress("UNCHECKED_CAST")
    private fun seed(r: TrackerRegistry, a: AnimationAnchor) {
        val f = TrackerRegistry::class.java.getDeclaredField("anchors")
        f.isAccessible = true
        (f.get(r) as MutableList<AnimationAnchor>).add(a)
    }

    private val cog = AnimationAnchor(
        world = "world", x = 4, y = 64, z = 4, modelId = "create_cogwheel", clip = "spin",
        rate = 1.0, axis = GearAxis.Y,
    )

    /** 与 BlockPlacement.cellAt 同口径的格子查询：锚点 + 方块登记 + 原版可替换（测试里恒为空气）。 */
    private fun cellAt(r: TrackerRegistry, lore: Map<String, String>): (Int, Int, Int) -> PlacementHelper.Cell = { x, y, z ->
        val id = lore["world|$x|$y|$z"]
        val gear = r.gearAt("world", x, y, z)
        PlacementHelper.Cell(ceId = id, gear = gear, replaceable = id == null && gear == null)
    }

    private fun aimAbove(x: Int, y: Int, z: Int) = PlacementHelper.Aim(x, y - 1, z, BlockFace.UP)

    @Test
    fun `家具破坏按登记口径反推格子，贴墙与挂顶不得删错格`() {
        for (face in listOf(BlockFace.EAST, BlockFace.WEST, BlockFace.NORTH, BlockFace.SOUTH)) {
            val pose = FurniturePlacementPlan.pose(FurniturePlacementPlan.WALL, 5, 64, 5, face, 0f)
            assertEquals(Triple(5, 64, 5), AnchorListener.furnitureCell(pose.variant, pose.x, pose.y, pose.z, pose.yaw), "wall/$face")
        }
        val ceiling = FurniturePlacementPlan.pose(FurniturePlacementPlan.CEILING, 5, 64, 5, BlockFace.DOWN, 0f)
        // 挂顶原点 y = 65.0，旧实现 blockY 取 65，删的是上一格
        assertEquals(65, kotlin.math.floor(ceiling.y).toInt())
        assertEquals(Triple(5, 64, 5), AnchorListener.furnitureCell(ceiling.variant, ceiling.x, ceiling.y, ceiling.z, ceiling.yaw))
        val ground = FurniturePlacementPlan.pose(FurniturePlacementPlan.GROUND, 5, 64, 5, BlockFace.UP, 0f)
        assertEquals(Triple(5, 64, 5), AnchorListener.furnitureCell(null, ground.x, ground.y, ground.z, ground.yaw))
    }

    @Test
    fun `破坏后锚点与登记都清掉，该格对放置助手重新可放`() {
        val r = registry()
        seed(r, cog)
        val lore = hashMapOf("world|4|64|4" to "create:cogwheel")
        assertNull(PlacementHelper.resolve("cogwheel", aimAbove(4, 64, 4), BlockFace.NORTH, cellAt(r, lore)), "占用中不能放")

        // 与 BlockPlacement.unregister 同序：登记 + 锚点
        lore.remove("world|4|64|4")
        assertEquals(1, r.removeAt("world", 4, 64, 4))

        assertFalse(r.hasAnchorAt("world", 4, 64, 4))
        val t = assertNotNull(PlacementHelper.resolve("cogwheel", aimAbove(4, 64, 4), BlockFace.NORTH, cellAt(r, lore)))
        assertEquals(Triple(4, 64, 4), Triple(t.x, t.y, t.z))
    }

    @Test
    fun `只删登记不删锚点也算残留，hasAnchorAt 必须看到吸附件槽位`() {
        val r = registry()
        seed(r, cog.copy(modelId = "create_hand_crank", mounted = true))
        // gearAt 只看宿主槽位，看不到吸附曲柄；自愈的"有记录"判据不能漏掉它
        assertNull(r.gearAt("world", 4, 64, 4))
        assertTrue(r.hasAnchorAt("world", 4, 64, 4))
    }

    @Test
    fun `脏锚点自愈：有记录但世界里已无方块和家具时清理后可放`() {
        val r = registry()
        seed(r, cog)
        val lore = hashMapOf("world|4|64|4" to "create:cogwheel")
        val healed = StaleCellHealer.healIfStale(
            probe = { StaleCellHealer.Probe(hasRecord = true, customBlock = false, furniture = false, entitiesLoaded = true) },
            cleanup = {
                lore.remove("world|4|64|4")
                r.removeAt("world", 4, 64, 4)
            },
        )
        assertTrue(healed)
        assertNotNull(PlacementHelper.resolve("cogwheel", aimAbove(4, 64, 4), BlockFace.NORTH, cellAt(r, lore)))
    }

    @Test
    fun `不是脏记录时绝不清理`() {
        val base = StaleCellHealer.Probe(hasRecord = true, customBlock = false, furniture = false, entitiesLoaded = true)
        assertTrue(StaleCellHealer.isStale(base))
        // CE 方块还在：真被占
        assertFalse(StaleCellHealer.isStale(base.copy(customBlock = true)))
        // 家具还在：真被占
        assertFalse(StaleCellHealer.isStale(base.copy(furniture = true)))
        // 实体还没加载完：无法断言"没有家具"，宁可不清
        assertFalse(StaleCellHealer.isStale(base.copy(entitiesLoaded = false)))
        // 根本没有记录：不需要清
        assertFalse(StaleCellHealer.isStale(base.copy(hasRecord = false)))

        var cleaned = false
        assertFalse(StaleCellHealer.healIfStale({ base.copy(customBlock = true) }) { cleaned = true })
        assertFalse(cleaned, "真占用的格不得触发清理")
    }

    private fun fakePlugin(): Plugin = Proxy.newProxyInstance(
        Plugin::class.java.classLoader,
        arrayOf(Plugin::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "toString" -> "FakePlugin"
            "hashCode" -> 1
            "equals" -> false
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Double.TYPE -> 0.0
                java.lang.Float.TYPE -> 0f
                else -> null
            }
        }
    } as Plugin
}
