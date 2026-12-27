package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.placement.BlockPlacement
import com.linmumua.mucreate.placement.FurnitureVisuals
import org.bukkit.block.BlockFace
import org.joml.Quaternionf
import org.joml.Vector3f
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 外壳与旋转层必须由**同一个朝向来源（锚点 clip）**摆放。
 *
 * 为什么要钉住：外壳以前按点击面 / 玩家朝向取变体，重启或区块重载后（[BlockPlacement.metaFromAnchor]）
 * 一律落回地面变体，而旋转层始终按 clip 朝向 —— 贴墙 / 挂顶的钻头、置物机、锯、鼓风机、马达、轴承
 * 重载后就变成「轴朝墙、壳躺地」。本测试对 6 个接轴方向逐一验证：
 * 外壳的世界旋转（实体 yaw × CE 元素 rotation）把外壳的接轴端送到的方向，
 * 与旋转层 `baseRotationForClip(clip)` 把模型 -Y（轴端）送到的方向完全相同，且都等于 clip 声明的接轴方向。
 *
 * 外壳模型自身的接轴端方向由「地面变体必须朝下」反推（地面放置 = 接轴端朝下，是放置语义的定义），
 * 所以本测试不依赖每个外壳模型的手写原生朝向，改了 CE 配置的 wall / ceiling rotation 也会被抓到。
 */
class CasingClipOrientationTest {

    private val furnitureDir = listOf(
        File("../craftengine/create/configuration/furniture"),
        File("craftengine/create/configuration/furniture"),
    ).first { it.isDirectory }

    private val elements: Map<String, FurnitureVisuals.Element> by lazy {
        val out = HashMap<String, FurnitureVisuals.Element>()
        furnitureDir.listFiles { f -> f.name.endsWith(".yml") }!!.forEach { out.putAll(FurnitureVisuals.parse(it.readText(Charsets.UTF_8))) }
        out
    }

    /** 有 ground / wall / ceiling 三变体的单向件（置物机、钻头、锯、鼓风机、马达、三轴承）。 */
    private val directional = listOf(
        "deployer", "mechanical_drill", "mechanical_saw", "encased_fan", "creative_motor",
        "mechanical_bearing", "clockwork_bearing", "windmill_bearing",
    )

    private val clips = mapOf(
        BlockFace.DOWN to "spin", BlockFace.UP to "spin_up",
        BlockFace.EAST to "spin_x", BlockFace.WEST to "spin_neg_x",
        BlockFace.NORTH to "spin_z", BlockFace.SOUTH to "spin_neg_z",
    )

    /** Display 实体的世界旋转：实体 yaw（`rotationY(-yaw)`）× 变换左旋转。 */
    private fun casingWorldRotation(pose: CasingPose): Quaternionf =
        Quaternionf().rotationY(Math.toRadians(-pose.yaw.toDouble()).toFloat()).mul(pose.rotationQuaternion())

    private fun dir(face: BlockFace) = Vector3f(face.modX.toFloat(), face.modY.toFloat(), face.modZ.toFloat())

    private fun assertSameDir(expected: Vector3f, actual: Vector3f, msg: String) {
        assertTrue(expected.distance(actual) < 1e-4f, "$msg：期望 $expected 实际 $actual")
    }

    @Test
    fun `6 方向下单向件外壳接轴端与旋转层轴端一致`() {
        for (ceId in directional) {
            val type = assertNotNull(GearType.byId(ceId), ceId)
            val ground = assertNotNull(elements["$ceId|ground"], "$ceId 缺 ground 变体")
            val groundPose = CasingPose.of(0, 64, 0, CasingPose.GROUND, 0f, ceId, ground)
            // 外壳模型的接轴端（模型局部）：地面变体必须把它送到正下方
            val nativeShaft = casingWorldRotation(groundPose).conjugate(Quaternionf()).transform(Vector3f(0f, -1f, 0f))
            for ((attach, clip) in clips) {
                val axis = GearAxis.of(attach)
                val (variant, yaw) = BlockPlacement.casingOrientation(ceId, clip, axis, null)
                val e = assertNotNull(elements["$ceId|$variant"], "$ceId/$clip 推出变体 $variant，但家具里没有")
                val pose = CasingPose.of(0, 64, 0, variant, yaw, ceId, e)
                val casingShaft = casingWorldRotation(pose).transform(Vector3f(nativeShaft))
                val spinShaft = SpinLayerDisplay.baseRotationForClip(clip, axis.toSpin()).transform(Vector3f(0f, -1f, 0f))
                assertSameDir(dir(attach), spinShaft, "$ceId/$clip 旋转层轴端")
                assertSameDir(spinShaft, casingShaft, "$ceId/$clip 外壳与旋转层轴端")
                // 接轴方向与 clip 声明互逆（放置口径与旋转层口径同源）
                assertEquals(type.shaftEnds, GearType.ShaftEnds.BACK)
                val declared = GearType.shaftDirOfClip(clip)!!
                assertEquals(Triple(attach.modX, attach.modY, attach.modZ), declared, "$ceId/$clip")
            }
        }
    }

    @Test
    fun `外壳实体落在方块格心（含 translation 与 position）`() {
        for (ceId in directional) for ((attach, clip) in clips) {
            val axis = GearAxis.of(attach)
            val (variant, yaw) = BlockPlacement.casingOrientation(ceId, clip, axis, null)
            val pose = CasingPose.of(10, 64, -3, variant, yaw, ceId, elements["$ceId|$variant"]!!)
            val t = Quaternionf().rotationY(Math.toRadians(-pose.yaw.toDouble()).toFloat())
                .transform(Vector3f(pose.tx, pose.ty, pose.tz))
            val center = Vector3f((pose.x + t.x).toFloat(), (pose.y + t.y).toFloat(), (pose.z + t.z).toFloat())
            assertSameDir(Vector3f(10.5f, 64.5f, -2.5f), center, "$ceId/$clip 外壳中心")
        }
    }

    @Test
    fun `重建与放置得到同一外壳朝向（重启后不再躺回地面）`() {
        for (ceId in directional) for ((attach, clip) in clips) {
            val axis = GearAxis.of(attach)
            val anchor = AnimationAnchor("w", 0, 0, 0, "create_$ceId", clip, axis = axis)
            val (_, variant, yaw) = assertNotNull(BlockPlacement.metaFromAnchor(anchor))
            val placed = BlockPlacement.casingOrientation(ceId, clip, axis, null)
            assertEquals(placed, variant to yaw, "$ceId/$clip")
            if (attach.modY == 0) assertEquals(CasingPose.WALL, variant, "$ceId/$clip 水平接轴应为贴墙变体")
        }
    }

    @Test
    fun `只有地面变体的件在任意 clip 下都取地面变体（不再因 wall 变体缺失而外壳消失）`() {
        for (ceId in listOf("mechanical_mixer", "millstone", "weighted_ejector", "mechanical_press", "mechanical_crafter", "mechanical_roller")) {
            for ((attach, clip) in clips) {
                val (variant, _) = BlockPlacement.casingOrientation(ceId, clip, GearAxis.of(attach), BlockFace.NORTH)
                assertEquals(CasingPose.GROUND, variant, "$ceId/$clip")
                assertNotNull(elements["$ceId|$variant"], "$ceId 缺 ground 变体")
            }
        }
    }

    @Test
    fun `动力合成器 外壳 yaw 由 clip 接轴方向推出 与放置时玩家朝向一致`() {
        for (facing in listOf(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST)) {
            val (clip, axis) = GearType.facingBackClipFor(facing)
            val fromPlayer = BlockPlacement.casingOrientation("mechanical_crafter", clip, axis, facing)
            val fromAnchor = BlockPlacement.casingOrientation("mechanical_crafter", clip, axis, null)
            assertEquals(fromPlayer, fromAnchor, "facing=$facing")
        }
    }

    private fun GearAxis.toSpin(): SpinAxis = when (this) {
        GearAxis.X -> SpinAxis.X
        GearAxis.Y -> SpinAxis.Y
        GearAxis.Z -> SpinAxis.Z
    }

    /** backByFacing 件只支持水平接轴四向（不挂顶 / 不朝地）。 */
    private val horizontalClips = mapOf(
        BlockFace.EAST to "spin_x", BlockFace.WEST to "spin_neg_x",
        BlockFace.NORTH to "spin_z", BlockFace.SOUTH to "spin_neg_z",
    )

    /**
     * 6 方向几何比较（backByFacing 件：mechanical_crafter / mechanical_roller）。
     *
     * 这两件是 `backByFacing`（轴恒为水平四向、只有 ground 变体），与 test #1 里那些能朝上下 / 贴墙的
     * 单向件不同：它们的地面变体接轴端是**水平**的（配置注释：原生 -Z 正面朝玩家、背面接轴 → 模型局部 +Z，
     * 经 ground 元素 180° 旋转后在世界里指向 -Z）。所以这里用模型局部 +Z 求 nativeShaft，
     * 再对四个水平接轴方向逐一验证：外壳接轴端 == 旋转层轴端 == clip 声明方向。
     */
    @Test
    fun `6 方向几何比较：backByFacing 件 mechanical_crafter 与 mechanical_roller 外壳接轴端与旋转层一致`() {
        for (ceId in listOf("mechanical_crafter", "mechanical_roller")) {
            val type = assertNotNull(GearType.byId(ceId), ceId)
            assertEquals(GearType.ShaftEnds.BACK, type.shaftEnds, "$ceId 必须是单向件")
            val ground = assertNotNull(elements["$ceId|ground"], "$ceId 缺 ground 变体")
            // 由地面变体（yaw 0）反推模型局部接轴向量：配置里 ground 元素 rotation 0,180,0，
            // 模型局部 +Z（背面接轴）经 180° 旋转到世界 -Z（北）。
            val groundPose = CasingPose.of(0, 64, 0, CasingPose.GROUND, 0f, ceId, ground)
            val nativeShaft = casingWorldRotation(groundPose).conjugate(Quaternionf()).transform(Vector3f(0f, 0f, -1f))
            for ((attach, clip) in horizontalClips) {
                val axis = GearAxis.of(attach)
                val (variant, yaw) = BlockPlacement.casingOrientation(ceId, clip, axis, null)
                val e = assertNotNull(elements["$ceId|$variant"], "$ceId/$clip 推出变体 $variant，但家具里没有")
                val pose = CasingPose.of(0, 64, 0, variant, yaw, ceId, e)
                val casingShaft = casingWorldRotation(pose).transform(Vector3f(nativeShaft))
                val spinShaft = SpinLayerDisplay.baseRotationForClip(clip, axis.toSpin()).transform(Vector3f(0f, -1f, 0f))
                assertSameDir(dir(attach), spinShaft, "$ceId/$clip 旋转层轴端")
                assertSameDir(spinShaft, casingShaft, "$ceId/$clip 外壳与旋转层轴端")
            }
        }
    }

    /**
     * 重启还原：外壳信息只能从持久化的锚点推。地面 / 挂顶的绕竖轴 yaw 来自玩家朝向、clip 表达不了，
     * 必须存进 [com.linmumua.mucreate.model.AnimationAnchor.casingYaw]，否则重启后外壳转回 yaw 0
     * （fix-persist 报告的"重启后朝向丢失"）。
     */
    @Test
    fun `重启后按持久化锚点完整还原变体与 yaw`() {
        val cases = listOf(
            Triple("mechanical_drill", "spin", BlockFace.EAST),     // 地面，玩家朝东
            Triple("deployer", "spin_up", BlockFace.NORTH),         // 挂顶
            Triple("encased_fan", "spin_x", BlockFace.SOUTH),       // 贴墙
            Triple("mechanical_mixer", "spin_up", BlockFace.WEST),  // 轴固定件
            Triple("mechanical_crafter", "spin_z", BlockFace.NORTH),
        )
        for ((ceId, clip, facing) in cases) {
            val axis = GearAxis.of(com.linmumua.mucreate.gear.GearType.faceOf(
                com.linmumua.mucreate.gear.GearType.shaftDirOfClip(clip)!!,
            )).let { if (ceId == "mechanical_mixer") GearAxis.Y else it }
            val placed = BlockPlacement.casingOrientation(ceId, clip, axis, facing)
            val anchor = com.linmumua.mucreate.model.AnimationAnchor(
                "w", 0, 0, 0, "create_$ceId", clip, axis = axis, casingYaw = placed.second,
            )
            val restored = BlockPlacement.metaFromAnchor(anchor)!!
            assertEquals(placed.first, restored.second, "$ceId/$clip 重启后变体丢失")
            assertEquals(placed.second, restored.third, "$ceId/$clip 重启后 yaw 丢失")
        }
    }

    @Test
    fun `旧锚点没有 casingYaw 时仍按 clip 推出变体`() {
        val a = com.linmumua.mucreate.model.AnimationAnchor("w", 0, 0, 0, "create_deployer", "spin_up", axis = GearAxis.Y)
        assertEquals(CasingPose.CEILING, BlockPlacement.metaFromAnchor(a)!!.second)
        val wall = com.linmumua.mucreate.model.AnimationAnchor("w", 0, 0, 0, "create_mechanical_saw", "spin_neg_x", axis = GearAxis.X)
        val (_, v, yaw) = BlockPlacement.metaFromAnchor(wall)!!
        assertEquals(CasingPose.WALL, v)
        // 接轴朝西 → 外壳朝外 = 东 = yaw 270
        assertEquals(270f, yaw)
    }
}
