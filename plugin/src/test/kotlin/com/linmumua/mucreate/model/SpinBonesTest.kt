package com.linmumua.mucreate.model

import com.linmumua.mucreate.gear.GearAxis
import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spin 骨骼解析与齿轮箱符号。
 *
 * 齿轮箱若四根同号，垂直的两对半轴会"同向"转，锥齿轮咬合看起来打滑；
 * 若找不到骨骼，齿轮箱整个不转（模型删掉单根 `_spin` 后就出过这个问题）。
 */
class SpinBonesTest {

    private fun present(vararg names: String): (String) -> Boolean = { it in names.toSet() }

    @Test
    fun `普通件解析成一根 _spin 骨骼，符号 +1`() {
        val r = SpinBones.resolve("create_cogwheel", present("create_cogwheel_spin"))
        assertEquals(mapOf("create_cogwheel_spin" to 1.0), r)
    }

    @Test
    fun `齿轮箱没有单根 _spin 时解析出四根外向骨骼`() {
        val all = SpinBones.faces("create_gearbox").keys.toTypedArray()
        val r = SpinBones.resolve("create_gearbox", present(*all))
        assertEquals(
            setOf("create_gearbox_spin_east", "create_gearbox_spin_west", "create_gearbox_spin_south", "create_gearbox_spin_north"),
            r.keys,
        )
    }

    @Test
    fun `齿轮箱 同轴的一对同号，垂直的两对反号（Create GearboxRenderer 口径）`() {
        // 来源面未知时按 GearDirection.baseSourceFace 渲染；AXIS = Y 的基准面是 EAST，
        // 因此得到的就是历史上写死的那张表：E/W 同号、S/N 同号、两轴之间反号。
        val r = SpinBones.faces("create_gearbox")
        assertEquals(r.getValue("create_gearbox_spin_east"), r.getValue("create_gearbox_spin_west"))
        assertEquals(r.getValue("create_gearbox_spin_south"), r.getValue("create_gearbox_spin_north"))
        assertEquals(-r.getValue("create_gearbox_spin_east"), r.getValue("create_gearbox_spin_south"))
        // 两套键不是同一个命名空间，不能直接对等比较：
        // [SpinBones.GEARBOX_FACES] 是**模型无关**的后缀表（east/west/…），
        // [SpinBones.faces] 交出的是**骨骼全名**（`<model>_spin_<后缀>`）。
        // 这里要钉的是"符号逐面一致"，所以先按 [SpinBones.single] + 后缀拼回全名再整体比对，
        // 顺带仍然要求键集合完全相等（不多一根、也不少一根半轴）。
        val expected = SpinBones.GEARBOX_FACES.mapKeys { (suffix, _) ->
            "${SpinBones.single("create_gearbox")}_$suffix"
        }
        assertEquals(expected, r, "基准表必须与历史写死的表逐面一致")
    }

    @Test
    fun `齿轮箱 来源面换成 WEST 时整张表取反`() {
        // 权威公式（Create getAxisModifier / GearboxVisual.getSpeed）下，来源面属于
        // {WEST, SOUTH} 时四根半轴的符号整体取反。旧实现把符号写死成 EAST 那一档，
        // 于是动力从 WEST/SOUTH 进来时四根半轴相对输入轴全部反转。
        val east = SpinBones.gearboxFaces("create_gearbox", GearAxis.Y, BlockFace.EAST)
        val west = SpinBones.gearboxFaces("create_gearbox", GearAxis.Y, BlockFace.WEST)
        for (key in east.keys) {
            assertEquals(-east.getValue(key), west.getValue(key), "$key 在来源面换成 WEST 后必须取反")
        }
        // SOUTH 与 WEST 同属取反类，NORTH 与 EAST 同属基准类
        assertEquals(west, SpinBones.gearboxFaces("create_gearbox", GearAxis.Y, BlockFace.SOUTH))
        assertEquals(east, SpinBones.gearboxFaces("create_gearbox", GearAxis.Y, BlockFace.NORTH))
    }

    @Test
    fun `单根 _spin 优先：旧模型不会被当成齿轮箱`() {
        val r = SpinBones.resolve("create_gearbox", present("create_gearbox_spin", "create_gearbox_spin_east"))
        assertEquals(mapOf("create_gearbox_spin" to 1.0), r)
    }

    @Test
    fun `一根都没有时为空，调用方据此报警`() {
        assertTrue(SpinBones.resolve("create_gearbox", present()).isEmpty())
    }
}
