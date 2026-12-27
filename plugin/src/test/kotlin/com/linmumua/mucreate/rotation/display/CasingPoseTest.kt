package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.placement.FurniturePlacementPlan
import com.linmumua.mucreate.placement.FurnitureVisuals
import org.bukkit.block.BlockFace
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 外壳姿态必须与原 CE 家具的 `item_display` 元素逐项一致。
 *
 * 为什么这件事必须靠测试钉住：外壳和转动件是同格的，外壳错半格或翻 90°，
 * 玩家看到的就是"外壳裂成两半"或"轴从壳里横着长出来"，而这类错误在客户端只表现为
 * 「看着怪」，肉眼无法判断是位移错、旋转错还是 yaw 错。
 *
 * 参照物（都是既有实现，本包只读不改）：
 * - 元素姿态：[FurnitureVisuals] 解析真实的 CE 家具配置；
 * - 世界坐标换算：[FurniturePlacementPlan.pose] + [FurniturePlacementPlan.elementPose]
 *   —— 放置预览用的就是这套，所以"预览 = CE 实际外壳"这条不变式继续成立。
 *
 * @author linmumua
 */
class CasingPoseTest {

    /** 测试的工作目录是 plugin/，CE 配置在其上一级。 */
    private val projectRoot: File = File("").absoluteFile.parentFile
    private val furnitureDir: File = File(projectRoot, "craftengine/create/configuration/furniture")

    /** 三个变体 × 四个 yaw —— CE 的 `rotation: four` 的全部取值。 */
    private val variants = listOf(CasingPose.GROUND, CasingPose.WALL, CasingPose.CEILING)
    private val yaws = listOf(0f, 90f, 180f, 270f)

    /** 带静态外壳、且外壳有明确朝向的传动件（`<id>_casing` 那一层皮）。 */
    private val parts = listOf(
        "andesite_encased_cogwheel",
        "andesite_encased_large_cogwheel",
        "andesite_encased_shaft",
        "brass_encased_cogwheel",
        "brass_encased_shaft",
    )

    private val eps = 1.0e-6

    /** 真实 CE 家具配置里全部 `<id 不含命名空间>|<variant>` → 元素。 */
    private fun loadElements(): Map<String, FurnitureVisuals.Element> {
        assertTrue(furnitureDir.isDirectory, "找不到 CE 家具配置目录：$furnitureDir")
        val out = HashMap<String, FurnitureVisuals.Element>()
        furnitureDir.listFiles { f -> f.isFile && f.name.endsWith(".yml") }?.forEach { f ->
            out.putAll(FurnitureVisuals.parse(f.readText()))
        }
        return out
    }

    /**
     * 参照姿态：CE 家具元素按 `FurniturePlacementPlan` 算出的最终世界坐标 + yaw + 变换。
     * 与放置预览完全同一条路径。
     */
    private fun referencePose(
        variant: String,
        yaw: Float,
        x: Int,
        y: Int,
        z: Int,
        e: FurnitureVisuals.Element,
    ) = run {
        // ground / ceiling 的原点朝向由玩家 yaw 反推（pose 内部做 yaw + 180），
        // wall 的原点只看朝外方向，玩家 yaw 不参与。
        val face = when (variant) {
            CasingPose.WALL -> FurniturePlacementPlan.facingOfYaw(yaw)
            CasingPose.CEILING -> BlockFace.DOWN
            else -> BlockFace.UP
        }
        val cePose = FurniturePlacementPlan.pose(variant, x, y, z, face, yaw - 180f)
        FurniturePlacementPlan.elementPose(cePose, e)
    }

    private fun assertNear(expected: Double, actual: Double, msg: String, tol: Double = eps) {
        assertTrue(abs(expected - actual) <= tol, "$msg：期望 $expected，实际 $actual")
    }

    @Test
    fun `三种变体四个 yaw 的世界坐标与 yaw 都和原 CE 元素一致`() {
        val elements = loadElements()
        val x = 12
        val y = 64
        val z = -7
        for (ceId in parts) {
            for (variant in variants) {
                val e = elements["$ceId|$variant"] ?: continue
                for (yaw in yaws) {
                    val pose = CasingPose.of(x, y, z, variant, yaw, ceId, e)
                    val ref = referencePose(variant, yaw, x, y, z, e)
                    val at = "$ceId/$variant/yaw=$yaw"
                    assertNear(ref.x, pose.x, "$at 世界 X")
                    assertNear(ref.y, pose.y, "$at 世界 Y")
                    assertNear(ref.z, pose.z, "$at 世界 Z")
                    assertNear(ref.yaw.toDouble(), pose.yaw.toDouble(), "$at 实体 yaw")
                    assertNear(ref.tx.toDouble(), pose.tx.toDouble(), "$at 变换平移 X")
                    assertNear(ref.ty.toDouble(), pose.ty.toDouble(), "$at 变换平移 Y")
                    assertNear(ref.tz.toDouble(), pose.tz.toDouble(), "$at 变换平移 Z")
                    assertNear(ref.rx.toDouble(), pose.rx.toDouble(), "$at 变换旋转 X")
                    assertNear(ref.ry.toDouble(), pose.ry.toDouble(), "$at 变换旋转 Y")
                    assertNear(ref.rz.toDouble(), pose.rz.toDouble(), "$at 变换旋转 Z")
                }
            }
        }
    }

    @Test
    fun `姿态矩阵与原元素姿态一致`() {
        val elements = loadElements()
        val x = 3
        val y = 70
        val z = 5
        var checked = 0
        for (ceId in parts) {
            for (variant in variants) {
                val e = elements["$ceId|$variant"] ?: continue
                for (yaw in yaws) {
                    val ref = referencePose(variant, yaw, x, y, z, e)
                    // 预览实体用的就是这条式子（scale = 1、右旋转为单位）
                    val expected = Matrix4f().translationRotateScale(
                        Vector3f(ref.tx, ref.ty, ref.tz),
                        Quaternionf().rotationXYZ(
                            Math.toRadians(ref.rx.toDouble()).toFloat(),
                            Math.toRadians(ref.ry.toDouble()).toFloat(),
                            Math.toRadians(ref.rz.toDouble()).toFloat(),
                        ),
                        Vector3f(1f, 1f, 1f),
                    )
                    val got = FloatArray(16).also { expected.get(it) }
                    val pose = CasingPose.of(x, y, z, variant, yaw, ceId, e)
                    val mine = pose.matrix()
                    for (i in 0 until 16) {
                        assertNear(got[i].toDouble(), mine[i].toDouble(), "$ceId/$variant/yaw=$yaw 矩阵第 $i 项", 1.0e-5)
                    }
                    checked++
                }
            }
        }
        assertTrue(checked > 0, "一个用例都没跑到：CE 家具配置里找不到外壳元素")
    }

    @Test
    fun `encased cogwheel 外壳在四个 yaw 下水平方向都正好落在方块中心`() {
        // 这是外壳与转动件不错位的关键：wall 变体的原点被 CE 顶到了共用面上，
        // 元素自己的 position 又推回半格，两者必须精确相消（四个 yaw 都要相消干净）。
        //
        // Y 方向按变体各自的原点口径：
        //   ground  原点在格底面 → y，模型由 translation 0,0.5,0 抬到格心
        //   ceiling 原点在格顶面 → y+1，元素 position 0,-0.5,0 拉回格心
        //   wall    原点在格心高度 → y+0.5，元素 position 沿墙面推回格心
        val expectedY = mapOf(
            CasingPose.GROUND to 65.0,
            CasingPose.WALL to 65.5,
            CasingPose.CEILING to 65.5,
        )
        val elements = loadElements()
        val ceId = "andesite_encased_cogwheel"
        for (variant in variants) {
            val e = elements["$ceId|$variant"] ?: continue
            for (yaw in yaws) {
                val pose = CasingPose.of(8, 65, -2, variant, yaw, ceId, e)
                assertNear(8.5, pose.x, "$variant/yaw=$yaw 中心 X")
                assertNear(expectedY.getValue(variant), pose.y, "$variant/yaw=$yaw 原点 Y")
                assertNear(-1.5, pose.z, "$variant/yaw=$yaw 中心 Z")
            }
        }
    }

    @Test
    fun `三种变体的旋转与原配置逐项一致`() {
        // golden 值取自 CE 配置本体（generated.yml 的 andesite_encased_cogwheel）：
        //   ground : translation 0,0.5,0，无 position / rotation
        //   wall   : position 0,0,0.5 + rotation 90,0,0，translation 0
        //   ceiling: position 0,-0.5,0 + rotation 180,0,0，translation 0
        val elements = loadElements()
        val e = elements["andesite_encased_cogwheel|ground"]
        assertTrue(e != null, "配置里找不到 andesite_encased_cogwheel 的地面变体")

        val ground = CasingPose.of(0, 0, 0, CasingPose.GROUND, 0f, "andesite_encased_cogwheel", e)
        assertNear(0.0, ground.rx.toDouble(), "ground 不该有旋转 X")
        assertNear(0.5, ground.ty.toDouble(), "ground 靠 translation 抬到格心")

        val wall = CasingPose.of(
            0, 0, 0, CasingPose.WALL, 0f, "andesite_encased_cogwheel",
            elements["andesite_encased_cogwheel|wall"]!!,
        )
        assertNear(90.0, wall.rx.toDouble(), "wall 绕 X 转 90°（把原生 Y 轴放倒成墙面法线）")
        assertNear(0.0, wall.ty.toDouble(), "wall 的平移为 0（位移全在 position 里）")
        assertNear(0.5, wall.z, "wall 的实体仍落在格心 Z")

        val ceiling = CasingPose.of(
            0, 0, 0, CasingPose.CEILING, 0f, "andesite_encased_cogwheel",
            elements["andesite_encased_cogwheel|ceiling"]!!,
        )
        assertNear(180.0, ceiling.rx.toDouble(), "ceiling 绕 X 转 180°")
        assertNear(0.5, ceiling.y, "ceiling 的实体落在格心 Y")
    }

    @Test
    fun `矩阵把模型自身 Y 轴转到各变体应有的世界轴`() {
        // 外壳模型的原生轴是 Y（与齿轮相同）。矩阵不含实体 yaw，所以这里只看元素自身旋转：
        // ground 不动 → Y；wall 绕 X 90° → +Z；ceiling 绕 X 180° → -Y。
        val elements = loadElements()
        val expect = mapOf(
            CasingPose.GROUND to doubleArrayOf(0.0, 1.0, 0.0),
            CasingPose.WALL to doubleArrayOf(0.0, 0.0, 1.0),
            CasingPose.CEILING to doubleArrayOf(0.0, -1.0, 0.0),
        )
        for ((variant, axis) in expect) {
            val e = elements["andesite_encased_cogwheel|$variant"] ?: continue
            for (yaw in yaws) {
                val m = CasingPose.of(0, 0, 0, variant, yaw, "andesite_encased_cogwheel", e).matrix()
                // 列主序：第二列是模型 +Y 的去向
                assertNear(axis[0], m[4].toDouble(), "$variant/yaw=$yaw 轴 X", 1.0e-5)
                assertNear(axis[1], m[5].toDouble(), "$variant/yaw=$yaw 轴 Y", 1.0e-5)
                assertNear(axis[2], m[6].toDouble(), "$variant/yaw=$yaw 轴 Z", 1.0e-5)
            }
        }
    }

    @Test
    fun `元素偏移换算与 FurniturePlacementPlan 的原写法逐项相同`() {
        // 本包把 CE 的「x 镜像 + 平面内旋转」整理成了 elementOffset 的等价写法，
        // 这里用既有实现对每个 90° 倍数与几个非整偏移做交叉验证。
        val samples = listOf(
            Triple(0.0, 0.0, 0.0),
            Triple(0.0, 0.5, 0.0),
            Triple(0.0, 0.0, 0.5),
            Triple(0.25, -0.5, 0.75),
            Triple(-0.5, 0.0, 0.125),
        )
        for (yaw in yaws) {
            for ((px, py, pz) in samples) {
                val mine = CasingPose.elementOffset(yaw, px, py, pz)
                val ref = FurniturePlacementPlan.elementOffset(yaw, px, py, pz)
                val at = "yaw=$yaw p=($px,$py,$pz)"
                assertNear(ref.first, mine.first, "$at X")
                assertNear(ref.second, mine.second, "$at Y")
                assertNear(ref.third, mine.third, "$at Z")
            }
        }
    }

    @Test
    fun `yaw 归一与吸附和既有实现一致`() {
        for (raw in listOf(-450f, -90f, -45f, 0f, 44f, 45f, 89f, 90f, 359f, 360f, 721f)) {
            assertNear(
                FurniturePlacementPlan.snapYaw(raw).toDouble(),
                CasingPose.snapYaw(raw).toDouble(),
                "snapYaw($raw)",
            )
        }
        assertEquals(CasingPose.GROUND, CasingPose.normalizeVariant(null))
        assertEquals(CasingPose.GROUND, CasingPose.normalizeVariant("GROUND"))
        assertEquals(CasingPose.WALL, CasingPose.normalizeVariant("wall"))
        assertEquals(CasingPose.CEILING, CasingPose.normalizeVariant("Ceiling"))
    }
}
