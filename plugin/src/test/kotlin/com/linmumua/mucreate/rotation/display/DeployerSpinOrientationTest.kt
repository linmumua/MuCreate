package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.placement.BlockPlacement
import com.linmumua.mucreate.placement.FurnitureVisuals
import org.bukkit.block.BlockFace
import org.joml.Vector3f
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 机械手旋转层（Axis 沿模型局部 +Y）：Create `DirectionalAxisKineticBlock` 的转轴垂直于 FACING。
 * 修复前走 baseRotationForClip（+Y → 接轴端），轴沿 FACING 竖着插进手里。
 */
class DeployerSpinOrientationTest {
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

    private fun isAxisAligned(v: Vector3f): Boolean {
        val c = listOf(abs(v.x), abs(v.y), abs(v.z)).sorted()
        return c[0] < 1e-4f && c[1] < 1e-4f && abs(c[2] - 1f) < 1e-4f
    }

    @Test
    fun `6 个 FACING 下旋转轴都垂直于 FACING 且与外壳原生 X 轴孔对齐`() {
        for (yaw in listOf(0f, 90f, 180f, 270f)) for ((attach, clip) in clips) {
            val (variant, y) = BlockPlacement.casingOrientation("deployer", clip, GearAxis.of(attach), null, yaw)
            val e = assertNotNull(elements["deployer|$variant"], "deployer/$variant")
            val casing = SpinLayerTicker.casingWorldRotation(y, e.rx, e.ry, e.rz)
            val axis = SpinLayerTicker.deployerSpinFromCasing(casing).transform(Vector3f(0f, 1f, 0f))
            val facing = attach.oppositeFace
            val f = Vector3f(facing.modX.toFloat(), facing.modY.toFloat(), facing.modZ.toFloat())
            assertTrue(isAxisAligned(axis), "$clip/yaw$yaw：轴应为世界坐标轴，实际 $axis")
            assertTrue(abs(axis.dot(f)) < 1e-4f, "$clip/yaw$yaw：轴 $axis 不能沿 FACING $f（会竖着插进手）")
            // 与外壳 deployer/horizontal（facing=south, axis_along_first=true → 转轴 X）的轴孔一致
            val casingHole = casing.transform(Vector3f(1f, 0f, 0f))
            assertTrue(abs(abs(axis.dot(casingHole)) - 1f) < 1e-4f, "$clip/yaw$yaw：轴 $axis 未对准外壳轴孔 $casingHole")
        }
    }
}
