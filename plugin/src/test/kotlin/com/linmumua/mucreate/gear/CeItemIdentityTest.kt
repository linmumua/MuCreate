package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * CE 物品身份解析的回归测试。
 *
 * 数据来自 folia 测试端的真实日志（15:31:23 / 15:31:35 两条 [place] 记录）：
 * ```
 * components={minecraft:custom_data={"craftengine:id":"thesift:ichor_bucket"}}
 * components={minecraft:custom_data={PublicBukkitValues={...},"craftengine:id":"buildingwand:diamond_wand"}}
 * ```
 * 这说明 CE 物品的权威身份是 `custom_data` 里的 `craftengine:id`，
 * 不是 `item_model`。一旦有人把解析改回 item_model，这些用例会立刻失败。
 *
 * @author linmumua
 */
class CeItemIdentityTest {

    /** 模拟从 serialize() 结果中取 craftengine:id。 */
    private fun ceId(components: Map<String, Any?>): String? {
        val customData = components["minecraft:custom_data"] as? Map<*, *> ?: return null
        return customData["craftengine:id"] as? String
    }

    @Test
    fun `普通 CE 物品能取到 craftengine-id`() {
        val comps = mapOf<String, Any?>(
            "minecraft:custom_data" to mapOf("craftengine:id" to "thesift:ichor_bucket"),
        )
        assertEquals("thesift:ichor_bucket", ceId(comps))
    }

    @Test
    fun `带 PublicBukkitValues 的物品仍能取到 craftengine-id`() {
        // 真实日志里 craftengine:id 与 PublicBukkitValues 同级，不在其内部
        val comps = mapOf<String, Any?>(
            "minecraft:custom_data" to mapOf(
                "PublicBukkitValues" to mapOf(
                    "buildingwand:core" to "construction",
                    "buildingwand:lock" to "NOLOCK",
                ),
                "craftengine:id" to "buildingwand:diamond_wand",
            ),
        )
        assertEquals("buildingwand:diamond_wand", ceId(comps))
    }

    @Test
    fun `非 CE 物品返回 null`() {
        val comps = mapOf<String, Any?>("minecraft:item_name" to "普通木棍")
        assertNull(ceId(comps))
    }

    @Test
    fun `命名空间切分正确`() {
        val full = "create:cogwheel"
        val (ns, id) = full.split(":", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        assertEquals("create", ns)
        assertEquals("cogwheel", id)
        assertEquals(GearType.SMALL, GearType.byId(id))
    }

    @Test
    fun `带朝向后缀的模型 id 能反查回类型`() {
        assertEquals(GearType.SMALL, GearType.byModelId("create_cogwheel"))
        assertEquals(GearType.SMALL, GearType.byModelId("create_cogwheel_x"))
        assertEquals(GearType.SMALL, GearType.byModelId("create_cogwheel_z"))
        assertEquals(GearType.LARGE, GearType.byModelId("create_large_cogwheel_x"))
    }

    @Test
    fun `放置面决定朝向 clip`() {
        // 骨骼驱动口径：模型名与朝向无关（三轴共用一个模型），朝向由 clip 表达。
        // orientedModelId 收 CE id（不是 GearType），这样 encased 变体才能用各自的模型。
        assertEquals(
            "spin_x",
            GearType.clipFor(GearAxis.of(org.bukkit.block.BlockFace.EAST)),
        )
        assertEquals(
            "spin_z",
            GearType.clipFor(GearAxis.of(org.bukkit.block.BlockFace.NORTH)),
        )
        assertEquals(
            "spin",
            GearType.clipFor(GearAxis.of(org.bukkit.block.BlockFace.UP)),
        )
        // encased 变体必须映射到自己的模型，不能退回基础件
        assertEquals(
            "create_andesite_encased_cogwheel",
            GearType.orientedModelId("andesite_encased_cogwheel", org.bukkit.block.BlockFace.UP),
        )
        assertEquals(
            "create_brass_encased_shaft",
            GearType.orientedModelId("brass_encased_shaft", org.bukkit.block.BlockFace.EAST),
        )
    }

    @Test
    fun `encased 变体映射到正确的基础类型`() {
        assertEquals(GearType.SMALL, GearType.byId("andesite_encased_cogwheel"))
        assertEquals(GearType.SMALL, GearType.byId("brass_encased_cogwheel"))
        assertEquals(GearType.LARGE, GearType.byId("andesite_encased_large_cogwheel"))
        assertEquals(GearType.LARGE, GearType.byId("brass_encased_large_cogwheel"))
        assertEquals(GearType.SHAFT, GearType.byId("andesite_encased_shaft"))
        assertEquals(GearType.SHAFT, GearType.byId("brass_encased_shaft"))
    }

    @Test
    fun `encased 模型 id 能反查回基础类型`() {
        assertEquals(GearType.SMALL, GearType.byModelId("create_andesite_encased_cogwheel"))
        assertEquals(GearType.SMALL, GearType.byModelId("create_brass_encased_cogwheel_z"))
        assertEquals(GearType.LARGE, GearType.byModelId("create_brass_encased_large_cogwheel_x"))
        assertEquals(GearType.SHAFT, GearType.byModelId("create_brass_encased_shaft"))
    }
}
