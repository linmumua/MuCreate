package com.linmumua.mucreate.hover

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 护目镜门槛相关纯逻辑测试（不依赖 Bukkit 运行期，直接喂字符串 / 布尔）。
 *
 * 覆盖任务要求的三种状态：戴护目镜→显示、不戴→不显示、无参数件→不弹。
 *
 * @author linmumua
 */
class GogglesGateTest {

    // ---------------------------------------------------------------- 物品匹配规则

    @Test
    fun `原版护目镜占位物匹配`() {
        // minecraft:golden_helmet ↔ Material.GOLDEN_HELMET
        assertTrue(GogglesRule.matches(ceId = null, materialName = "GOLDEN_HELMET", targetId = "minecraft:golden_helmet"))
        assertTrue(GogglesRule.matches(ceId = null, materialName = "GOLDEN_HELMET", targetId = "golden_helmet"))
    }

    @Test
    fun `非护目镜物品不匹配`() {
        assertFalse(GogglesRule.matches(ceId = null, materialName = "IRON_HELMET", targetId = "minecraft:golden_helmet"))
        assertFalse(GogglesRule.matches(ceId = null, materialName = null, targetId = "minecraft:golden_helmet"))
        assertFalse(GogglesRule.matches(ceId = null, materialName = "GOLDEN_HELMET", targetId = ""))
    }

    @Test
    fun `CE护目镜物品匹配`() {
        // create:goggles ↔ CeItemId 取到的 path "goggles"
        assertTrue(GogglesRule.matches(ceId = "goggles", materialName = "PAPER", targetId = "create:goggles"))
        assertFalse(GogglesRule.matches(ceId = "cogwheel", materialName = "PAPER", targetId = "create:goggles"))
        assertFalse(GogglesRule.matches(ceId = null, materialName = "PAPER", targetId = "create:goggles"))
    }

    @Test
    fun `默认护目镜id即create-goggles且戴上即命中`() {
        // hover.yml / HoverText.DEFAULTS 现在的目标 id 就是 create:goggles
        val target = HoverText.gogglesItemId()
        assertEquals("create:goggles", target)
        // 戴着 create:goggles 时 CeItemId.of 取到 path "goggles"，应命中（读 CeItemId 的那条链路）
        assertTrue(GogglesRule.matches(ceId = "goggles", materialName = "GOLDEN_HELMET", targetId = target))
        // 戴别的 CE 物品不算护目镜
        assertFalse(GogglesRule.matches(ceId = "cogwheel", materialName = "GOLDEN_HELMET", targetId = target))
    }

    // ---------------------------------------------------------------- 可见性决策

    @Test
    fun `戴护目镜且有内容才显示`() {
        val content = LoreContent(title = "动力学状态", lines = listOf("<gray>x</gray>"))
        assertTrue(HoverGate.visible(worn = true, content = content))
    }

    @Test
    fun `不戴护目镜一律不显示`() {
        val content = LoreContent(title = "动力学状态", lines = listOf("<gray>x</gray>"))
        assertFalse(HoverGate.visible(worn = false, content = content))
        // 连内容为空的情况也一并满足
        assertFalse(HoverGate.visible(worn = false, content = null))
    }

    @Test
    fun `无参数件即使戴护目镜也不弹面板`() {
        assertFalse(HoverGate.visible(worn = true, content = null))
        val empty = LoreContent(title = "", lines = emptyList())
        assertFalse(HoverGate.visible(worn = true, content = empty))
    }
}
