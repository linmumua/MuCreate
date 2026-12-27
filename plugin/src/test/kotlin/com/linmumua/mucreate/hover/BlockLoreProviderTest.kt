package com.linmumua.mucreate.hover

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 悬停面板内容来源（[BlockLoreProvider]）的测试。
 *
 * 业务口径：面板只显示该方块真正具有的参数（Create 护目镜规则）；
 * 装饰件不弹面板，纯传动件显示转速，需目标件无数据时弹「没有目标」替代块。
 *
 * @author linmumua
 */
class BlockLoreProviderTest {

    private fun providerWith(rpm: Double?, stress: Double?) = BlockLoreProvider(
        nameOf = { "部件" },
        rpmOf = { _, _, _, _ -> rpm },
        stressOf = { _, _, _, _ -> stress },
    )

    private fun lookup(id: String, rpm: Double?, stress: Double? = null): LoreContent? {
        val p = providerWith(rpm, stress)
        p.register("world", 0, 0, 0, id)
        return p.lookup("world", 0, 0, 0)
    }

    @Test
    fun `未登记坐标返回null`() {
        assertNull(providerWith(null, null).lookup("world", 9, 9, 9))
    }

    @Test
    fun `安山机壳等非传动件不弹面板`() {
        // 机壳 / 装饰家具没有转速、应力参数，即使周围网络在转也不应显示任何面板
        assertNull(lookup("create:andesite_casing", 64.0, 128.0))
        assertNull(lookup("create:some_furniture", 64.0, 128.0))
    }

    @Test
    fun `纯传动件只显示转速不显示应力`() {
        // 轴 / 齿轮不产生也不消耗应力，按护目镜口径只显示转速；网络应力即使有值也不显示
        val lore = lookup("create:large_cogwheel", 64.0, 256.0)!!
        assertEquals("动力学状态", lore.title)
        assertEquals(1, lore.lines.size, lore.lines.toString())
        assertTrue(lore.lines[0].contains("64") && lore.lines[0].contains("RPM"), lore.lines[0])
        assertFalse(lore.placeholder)
    }

    @Test
    fun `纯传动件无求解转速时整面板不显示`() {
        // 没有求解记录就没有任何可显示参数，不能画只有标题的空面板或编造 0 RPM
        assertNull(lookup("create:shaft", null, 256.0))
        assertNull(lookup("create:andesite_encased_shaft", null))
    }

    @Test
    fun `消耗件显示应力影响等于系数乘转速绝对值`() {
        // 鼓风机 demandSU=2，反转 -32 RPM → 消耗 64 SU（与求解器负载口径一致，不能带负号）
        val lore = lookup("create:encased_fan", -32.0)!!
        assertEquals(2, lore.lines.size, lore.lines.toString())
        assertTrue(lore.lines[1].contains("应力影响") && lore.lines[1].contains("64") && lore.lines[1].contains("SU"), lore.lines[1])
        assertFalse(lore.lines[1].contains("-"), "消耗不应带负号: ${lore.lines[1]}")
    }

    @Test
    fun `消耗件无转速时不显示`() {
        assertNull(lookup("create:encased_fan", null))
    }

    @Test
    fun `动力源显示容量`() {
        // 手摇曲柄固定容量 256 SU；无转速记录也应显示容量（容量是部件固有参数）
        val lore = lookup("create:hand_crank", null)!!
        assertEquals(1, lore.lines.size, lore.lines.toString())
        assertTrue(lore.lines[0].contains("容量") && lore.lines[0].contains("256"), lore.lines[0])
    }

    @Test
    fun `仪表沿用网络应力显示`() {
        val lore = lookup("create:stressometer", 16.0, 48.0)!!
        assertEquals(2, lore.lines.size, lore.lines.toString())
        assertTrue(lore.lines[1].contains("48") && lore.lines[1].contains("SU"), lore.lines[1])
        // 无网络应力数据时只剩转速行
        assertEquals(1, lookup("create:speedometer", 16.0, null)!!.lines.size)
    }

    @Test
    fun `机械手无数据时弹没有目标替代块`() {
        // 机械手「需要目标但没有目标」→ 橙色标题 + 灰色说明，而不是像装饰件那样不弹
        val lore = lookup("create:deployer", null)!!
        assertTrue(lore.placeholder, lore.toString())
        assertTrue(lore.lines.any { it.contains("没有目标") }, lore.lines.toString())
        assertTrue(lore.lines.any { it.contains("部件") }, lore.lines.toString())
    }

    @Test
    fun `机械手默认名称取中文名`() {
        // 默认 nameOf 为空 → 用 DrivetrainText 的中文名「机械手」生成占位说明
        val p = BlockLoreProvider() // 单测无插件 → rpmOf 返回 null
        p.register("world", 1, 2, 3, "create:deployer")
        val lore = p.lookup("world", 1, 2, 3)!!
        assertTrue(lore.placeholder)
        assertTrue(lore.lines.any { it.contains("机械手") }, lore.lines.toString())
    }

    @Test
    fun `机械手有转速时显示正常数据而非占位`() {
        val lore = lookup("create:deployer", 32.0)!!
        assertFalse(lore.placeholder)
        assertEquals(2, lore.lines.size, lore.lines.toString())
        assertTrue(lore.lines[0].contains("32") && lore.lines[0].contains("RPM"), lore.lines[0])
        assertTrue(lore.lines[1].contains("应力影响"), lore.lines[1])
    }

    @Test
    fun `默认构造在无插件时无求解数据不显示面板`() {
        // 默认 rpmOf 读 TrackerRegistry，单测里取不到 → 纯传动件无参数可显示
        val p = BlockLoreProvider()
        p.register("world", 5, 5, 5, "create:large_cogwheel")
        assertNull(p.lookup("world", 5, 5, 5))
    }
}
