package com.linmumua.mucreate.sail

import com.linmumua.mucreate.gear.GearAxis
import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 帆身份 / 颜色 / 六向 `normal` 的词汇表。
 *
 * ## 这些用例保护什么
 *
 * 帆的颜色与法线是整个领域共用的口径：预览、放置、风车装配、旧家具迁移都从这里取。
 * 之前每条链路各拼一遍字符串，`light_blue_sail` 被 `endsWith` 误判成 `blue`、
 * `normal` 与"板在哪一侧"混用导致整块差半格 —— 这两类错都不会抛异常，
 * 只能靠这些用例在构建期挡住。
 *
 * @author linmumua
 */
class SailStateTest {

    @Test
    fun `六向 normal 与 CE 属性取值名一一对应`() {
        // CE 的 direction 属性取值名就是 Direction 枚举名的小写，写错一个字母
        // 就会让 A5 的 yml 与代码对不上，且只在实机表现为"帆朝向不对"
        val expected = mapOf(
            SailNormal.UP to "up",
            SailNormal.DOWN to "down",
            SailNormal.NORTH to "north",
            SailNormal.SOUTH to "south",
            SailNormal.WEST to "west",
            SailNormal.EAST to "east",
        )
        assertEquals(6, SailNormal.entries.size, "帆只有六向")
        for ((normal, value) in expected) {
            assertEquals(value, normal.ceValue, "$normal 的 CE 取值名")
            assertEquals(normal, SailNormal.fromCeValue(value), "$value 应能反解回 $normal")
        }
        assertNull(SailNormal.fromCeValue("upward"), "不认识的值必须返回 null，不能猜成 UP")
        assertNull(SailNormal.fromCeValue(null))
    }

    @Test
    fun `法线所在轴与平面内四邻`() {
        // 竖向两态在 Y 轴，横向四态在 X / Z 轴；平面内四邻必须排除法线轴，
        // 否则续放会顺着法线把帆摞成一叠（Create 的 orderedByDistanceExceptAxis 同口径）
        assertEquals(GearAxis.Y, SailNormal.UP.axis)
        assertEquals(GearAxis.Y, SailNormal.DOWN.axis)
        assertEquals(GearAxis.X, SailNormal.EAST.axis)
        assertEquals(GearAxis.Z, SailNormal.NORTH.axis)
        assertTrue(SailNormal.UP.isVertical)
        assertTrue(!SailNormal.NORTH.isVertical)

        for (normal in SailNormal.entries) {
            val plane = normal.inPlaneNeighbours
            assertEquals(4, plane.size, "$normal 的平面内邻居应为 4 条")
            assertTrue(normal !in plane, "$normal 自己的方向不能出现在平面内邻居里")
            assertTrue(normal.opposite !in plane, "$normal 的反向（同一根轴）也不能出现")
            assertTrue(plane.none { it.axis == normal.axis }, "$normal 的平面内邻居不能含法线轴")
        }
    }

    @Test
    fun `反法线与步长自洽`() {
        for (normal in SailNormal.entries) {
            assertEquals(normal, normal.opposite.opposite, "$normal 的反向再反向应回到自己")
            assertEquals(-normal.stepX, normal.opposite.stepX)
            assertEquals(-normal.stepY, normal.opposite.stepY)
            assertEquals(-normal.stepZ, normal.opposite.stepZ)
        }
        // 只允许一个分量为 ±1
        for (normal in SailNormal.entries) {
            val nonZero = listOf(normal.stepX, normal.stepY, normal.stepZ).count { it != 0 }
            assertEquals(1, nonZero, "$normal 应恰好沿一个轴")
        }
    }

    @Test
    fun `原版朝向与法线互转`() {
        for (normal in SailNormal.entries) {
            assertEquals(normal, SailNormal.fromBlockFace(normal.blockFace))
        }
        assertNull(SailNormal.fromBlockFace(BlockFace.SELF), "SELF 不是六向，必须 null")
        assertNull(SailNormal.fromBlockFace(null))
    }

    @Test
    fun `十六色身份与 CE id 精确对应`() {
        // 16 色（DyeColor 全量）。颜色即方块身份，id 拼错就等于那一色不存在
        assertEquals(16, SailColor.entries.size)
        assertEquals(16, SailColor.IDS.toSet().size, "颜色 id 不能重复")
        assertEquals("white_sail", SailColor.WHITE.ceId)
        assertEquals("create:light_blue_sail", SailColor.LIGHT_BLUE.itemId)
        assertEquals("light_blue", SailColor.LIGHT_BLUE.id)

        for (color in SailColor.entries) {
            val identity = SailIdentity.fromCeId(color.ceId)
            assertEquals(SailIdentity.Colored(color), identity, "${color.ceId} 应解析成该色")
            assertEquals(SailIdentity.Colored(color), SailIdentity.fromCeId(color.itemId), "带命名空间同判")
        }
    }

    @Test
    fun `light_blue 不会被误判成 blue`() {
        // 这是后缀匹配最典型的坑：两个 id 都以 _sail 结尾
        val lightBlue = SailIdentity.fromCeId("create:light_blue_sail")
        assertEquals(SailIdentity.Colored(SailColor.LIGHT_BLUE), lightBlue)
        assertEquals(SailIdentity.Colored(SailColor.BLUE), SailIdentity.fromCeId("create:blue_sail"))
    }

    @Test
    fun `帆框是独立身份且不与非帆 id 混淆`() {
        assertEquals(SailIdentity.Frame, SailIdentity.fromCeId("create:sail_frame"))
        assertEquals(SailIdentity.Frame, SailIdentity.fromCeId("sail_frame"))
        assertEquals("sail_frame", SailIdentity.Frame.ceId)
        assertEquals("create:sail_frame", SailIdentity.Frame.itemId)

        assertNull(SailIdentity.fromCeId("create:sail"), "裸 sail 不是帆框")
        assertNull(SailIdentity.fromCeId("create:shaft"), "传动杆不是帆")
        assertNull(SailIdentity.fromCeId("create:orange_sail_frame"), "颜色+框的组合不存在")
        assertNull(SailIdentity.fromCeId(null))
    }

    @Test
    fun `记录编码可往返且坏数据不被静默默认`() {
        val state = SailState(10, 64, -3, SailIdentity.Colored(SailColor.CYAN), SailNormal.WEST)
        val text = state.encode()
        assertEquals("cyan_sail|west", text)
        assertEquals(state, SailState.decode(10, 64, -3, text))

        val frame = SailState(0, 0, 0, SailIdentity.Frame, SailNormal.UP)
        assertEquals(frame, SailState.decode(0, 0, 0, frame.encode()))

        // 坏数据一律 null：回退成"白色朝上"会让一格坏数据看起来像正常帆，比报错更难查
        assertNull(SailState.decode(0, 0, 0, null))
        assertNull(SailState.decode(0, 0, 0, "cyan_sail"))
        assertNull(SailState.decode(0, 0, 0, "cyan_sail|sideways"))
        assertNull(SailState.decode(0, 0, 0, "chartreuse_sail|up"))
        assertNull(SailState.decode(0, 0, 0, "cyan_sail|up|extra"))
    }

    @Test
    fun `沿法线偏移用步长而不是固定轴`() {
        val sail = SailState(5, 70, 5, SailIdentity.Colored(SailColor.RED), SailNormal.NORTH)
        assertEquals(SailState(5, 70, 4, sail.identity, SailNormal.NORTH), sail.offset(1))
        assertEquals(SailState(5, 70, 6, sail.identity, SailNormal.NORTH), sail.offset(-1))
    }
}
