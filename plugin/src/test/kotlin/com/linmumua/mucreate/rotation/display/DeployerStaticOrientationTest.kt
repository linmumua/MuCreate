package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.placement.BlockPlacement
import com.linmumua.mucreate.placement.FurnitureVisuals
import org.bukkit.block.BlockFace
import org.joml.Vector3f
import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 机械手静态层（手 + 杆，Create 原生坐标手朝 +Z）必须与外壳同一世界旋转，且手伸向 FACING（= 接轴端反方向）。
 * 修复前静态层用 baseRotationForClip（+Y → 接轴方向），手恒沿 ±Z 横躺，与机身错位。
 */
class DeployerStaticOrientationTest {
    private val furnitureDir = listOf(File("../craftengine/create/configuration/furniture"), File("craftengine/create/configuration/furniture")).first { it.isDirectory }
    private val elements by lazy {
        val out = HashMap<String, FurnitureVisuals.Element>()
        furnitureDir.listFiles { f -> f.name.endsWith(".yml") }!!.forEach { out.putAll(FurnitureVisuals.parse(it.readText(Charsets.UTF_8))) }
        out
    }
    private val clips = mapOf(
        BlockFace.DOWN to "spin", BlockFace.UP to "spin_up",
        BlockFace.EAST to "spin_x", BlockFace.WEST to "spin_neg_x",
        BlockFace.NORTH to "spin_z", BlockFace.SOUTH to "spin_neg_z",
    )

    @Test
    fun `6 方向下机械手手部伸向接轴端的反方向`() {
        for ((attach, clip) in clips) {
            val (variant, yaw) = BlockPlacement.casingOrientation("deployer", clip, GearAxis.of(attach), null)
            val e = assertNotNull(elements["deployer|$variant"], "deployer/$variant")
            val q = SpinLayerTicker.casingWorldRotation(yaw, e.rx, e.ry, e.rz)
            val hand = q.transform(Vector3f(0f, 0f, 1f))
            val facing = attach.oppositeFace
            val want = Vector3f(facing.modX.toFloat(), facing.modY.toFloat(), facing.modZ.toFloat())
            assertTrue(want.distance(hand) < 1e-4f, "$clip：手应朝 $want 实际 $hand")
        }
    }
}
