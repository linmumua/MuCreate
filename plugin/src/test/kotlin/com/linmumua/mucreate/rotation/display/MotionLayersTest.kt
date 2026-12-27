package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.model.TrackerRegistry
import org.bukkit.block.BlockFace
import org.joml.Vector3f
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 运动层（8 个非纯自转件）的契约测试：
 * - 8 件纳入 [MotionLayerTicker.SUPPORTED_MOTION_CE_IDS]，且**不再**属于旋转层接管集合（互不重叠）；
 * - gearbox 4 根半轴的基座旋转把 +Z 半轴正确摆到四个水平方向；
 * - 平移方向符号、指针角度与 [MotionLayerTicker] 的纯函数一致。
 */
class MotionLayersTest {

    private val expected = setOf(
        "gearbox",
        "mechanical_piston",
        "sticky_mechanical_piston",
        "rope_pulley",
        "hose_pulley",
        "elevator_pulley",
        "speedometer",
        "stressometer",
    )

    @Test
    fun `supported set is exactly the 8 machines`() {
        assertEquals(expected, MotionLayerTicker.SUPPORTED_MOTION_CE_IDS.toSet())
        assertEquals(8, MotionLayerTicker.SUPPORTED_MOTION_CE_IDS.size)
    }

    @Test
    fun `none of the 8 are spin-layer takeover`() {
        for (id in expected) {
            assertTrue(!TrackerRegistry.isTakeoverCeId(id), "$id 不应在 TAKEOVER_CE_IDS（应由运动层接管）")
        }
    }

    @Test
    fun `motion kind mapping`() {
        assertEquals(MotionLayerTicker.MotionKind.MULTI_AXIS, MotionLayerTicker.kindOf("gearbox"))
        assertEquals(MotionLayerTicker.MotionKind.TRANSLATION, MotionLayerTicker.kindOf("mechanical_piston"))
        assertEquals(MotionLayerTicker.MotionKind.TRANSLATION, MotionLayerTicker.kindOf("sticky_mechanical_piston"))
        assertEquals(MotionLayerTicker.MotionKind.TRANSLATION, MotionLayerTicker.kindOf("rope_pulley"))
        assertEquals(MotionLayerTicker.MotionKind.TRANSLATION, MotionLayerTicker.kindOf("hose_pulley"))
        assertEquals(MotionLayerTicker.MotionKind.TRANSLATION, MotionLayerTicker.kindOf("elevator_pulley"))
        assertEquals(MotionLayerTicker.MotionKind.NUMERIC_ROTATION, MotionLayerTicker.kindOf("speedometer"))
        assertEquals(MotionLayerTicker.MotionKind.NUMERIC_ROTATION, MotionLayerTicker.kindOf("stressometer"))
        assertEquals(null, MotionLayerTicker.kindOf("cogwheel"))
    }

    @Test
    fun `gearbox four half shafts point to four horizontal directions`() {
        val expectedDir = mapOf(
            BlockFace.SOUTH to Vector3f(0f, 0f, 1f),
            BlockFace.NORTH to Vector3f(0f, 0f, -1f),
            BlockFace.EAST to Vector3f(1f, 0f, 0f),
            BlockFace.WEST to Vector3f(-1f, 0f, 0f),
        )
        assertEquals(4, MotionLayerTicker.gearboxPortFaces(GearAxis.Y).size)
        for ((face, dir) in expectedDir) {
            val v = MotionLayerTicker.gearboxBaseRotation(face).transform(Vector3f(0f, 0f, 1f))
            assertTrue(
                abs(v.x - dir.x) < 1e-4 && abs(v.y - dir.y) < 1e-4 && abs(v.z - dir.z) < 1e-4,
                "$face 的 +Z 半轴应指向 $dir，实际 $v",
            )
        }
    }

    @Test
    fun `vertical gearbox half shafts include up and down`() {
        // 竖十字形态 = 同一个 gearbox 方块的 AXIS = X / Z 摆放（见 GearType.GEARBOX）：
        // 半轴落在垂直于自转轴的四个面上，因此必然包含 UP / DOWN。
        for (axis in listOf(GearAxis.X, GearAxis.Z)) {
            val ports = MotionLayerTicker.gearboxPortFaces(axis)
            assertEquals(4, ports.size, "$axis 形态应有四根半轴")
            assertTrue(BlockFace.UP in ports, "$axis 形态的半轴必须包含 UP")
            assertTrue(BlockFace.DOWN in ports, "$axis 形态的半轴必须包含 DOWN")
            assertTrue(ports.none { GearAxis.of(it) == axis }, "$axis 形态不应有沿自转轴的半轴")
            for (face in ports) {
                val outward = Vector3f(
                    face.modX.toFloat(),
                    face.modY.toFloat(),
                    face.modZ.toFloat(),
                )
                val v = MotionLayerTicker.gearboxBaseRotation(face).transform(Vector3f(0f, 0f, 1f))
                assertTrue(
                    abs(v.x - outward.x) < 1e-4 && abs(v.y - outward.y) < 1e-4 && abs(v.z - outward.z) < 1e-4,
                    "$axis/$face 的 +Z 半轴应指向朝外 $outward，实际 $v",
                )
            }
        }
    }

    @Test
    fun `translation sign - rope down piston up`() {
        assertEquals(0.0, MotionLayerTicker.translationLocalY("rope_pulley", 0), 1e-9)
        assertTrue(MotionLayerTicker.translationLocalY("rope_pulley", 5) < 0, "绳应向下（负）")
        assertTrue(MotionLayerTicker.translationLocalY("hose_pulley", 5) < 0)
        assertTrue(MotionLayerTicker.translationLocalY("elevator_pulley", 5) < 0)
        assertEquals(0.0, MotionLayerTicker.translationLocalY("mechanical_piston", 0), 1e-9)
        assertTrue(MotionLayerTicker.translationLocalY("mechanical_piston", 4) > 0, "活塞应向上（正）")
    }

    @Test
    fun `needle angle follows GaugeDial`() {
        assertEquals(0.0, MotionLayerTicker.needleAngleDeg(0), 1e-9)
        assertEquals(-101.25, MotionLayerTicker.needleAngleDeg(18), 1e-6)
    }
}
