package com.linmumua.mucreate.machine.world

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 机械手「物品涂抹（item application）」配方匹配的单测。
 *
 * 锁定的**为什么**：机壳是整棵机器合成树的关键一环（机器 = 机箱 + 机壳 + 部件）。
 * 涂抹配方一旦匹配错，表现是"机械手拿着安山合金对着原木转，原木毫无反应"，
 * 而且不会报任何错。这里钉住：去皮原木/木头识别、三种机壳的对应、以及不该命中的必须放行。
 *
 * @author linmumua
 */
class MachineDeployTest {

    @Test
    fun `去皮原木与木头都算底材`() {
        assertTrue(MachineDeploy.isStrippedWood("STRIPPED_OAK_LOG"))
        assertTrue(MachineDeploy.isStrippedWood("STRIPPED_SPRUCE_WOOD"))
        assertTrue(MachineDeploy.isStrippedWood("STRIPPED_CRIMSON_STEM"))
        assertTrue(MachineDeploy.isStrippedWood("STRIPPED_WARPED_HYPHAE"))
        // 未去皮的原木、木板、其它方块都不算
        assertTrue(!MachineDeploy.isStrippedWood("OAK_LOG"))
        assertTrue(!MachineDeploy.isStrippedWood("OAK_PLANKS"))
        assertTrue(!MachineDeploy.isStrippedWood("STONE"))
    }

    @Test
    fun `安山合金涂去皮原木得安山机壳`() {
        assertEquals(
            "andesite_casing",
            MachineDeploy.match("STRIPPED_OAK_LOG", "andesite_alloy", "PAPER"),
        )
    }

    @Test
    fun `铜锭涂去皮木头得铜机壳`() {
        assertEquals(
            "copper_casing",
            MachineDeploy.match("STRIPPED_SPRUCE_WOOD", null, "COPPER_INGOT"),
        )
    }

    @Test
    fun `黄铜锭涂去皮原木得黄铜机壳`() {
        assertEquals(
            "brass_casing",
            MachineDeploy.match("STRIPPED_OAK_LOG", "brass_ingot", "PAPER"),
        )
    }

    @Test
    fun `底材不对或物品不对都不命中`() {
        // 目标不是去皮原木 → 不命中
        assertNull(MachineDeploy.match("OAK_PLANKS", "andesite_alloy", "PAPER"))
        // 物品不是涂抹料（例如石头）→ 不命中
        assertNull(MachineDeploy.match("STRIPPED_OAK_LOG", null, "STONE"))
        // 铁锭不能涂（只有铜/黄铜/安山合金）
        assertNull(MachineDeploy.match("STRIPPED_OAK_LOG", null, "IRON_INGOT"))
    }
}
