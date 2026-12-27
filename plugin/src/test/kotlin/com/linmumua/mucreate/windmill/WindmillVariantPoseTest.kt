package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.placement.FurnitureVisuals
import com.linmumua.mucreate.rotation.display.CasingPose
import com.linmumua.mucreate.windmill.WindmillRigidBody.Vec3
import org.joml.Quaternionf
import org.joml.Vector3f
import org.yaml.snakeyaml.Yaml
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 风车帆的 **variant 基姿态复合**（ground / wall / ceiling 的元素变换烘进旋转副本）。
 *
 * ## 这些用例保护什么
 *
 * 上一轮交付的渲染层用「单位 leftRotation + 零 translation」摆每一片帆，对 ground 帆看起来正常，
 * 但 wall / ceiling 帆的 `rotation` / `position` / `translation` 全被丢掉了 —— 整片帆的
 * 朝向和偏移都是错的，而且服务端不报任何错，只有进服看才发现。
 *
 * 本文件钉四件事：
 * 1. **兜底表必须等于真实 CE 配置**（`generated.yml` 里 16 色帆 × 3 变体 + sail_frame）；
 * 2. **欧拉角顺序必须是 CE 的 `Rz·Ry·Rx`**（不是 JOML `rotationXYZ` 的另一种顺序）；
 * 3. **variant 旋转要左乘在刚体旋转的右边**（`R(θ)·R_v`），反过来写会算出错误朝向；
 * 4. **variant 的 translation 只乘 `R(θ)`、不乘 `R_v`** —— 它是元素自身的位移，
 *    不是左旋转的产物；写错就是整片帆甩出格。
 *
 * @author linmumua
 */
class WindmillVariantPoseTest {

    private val eps = 1.0e-5

    /** 三向 variant × 6 个角度的固定扫描表（0 与 359 覆盖跨零点的插入）。 */
    private val angles = listOf(0.0, 30.0, 90.0, 180.0, 270.0, 359.0)

    private val variants = listOf("ground", "wall", "ceiling")

    private fun assertNear(expected: Double, actual: Double, msg: String, tol: Double = eps) {
        assertTrue(abs(expected - actual) <= tol, "$msg：期望 $expected，实际 $actual")
    }

    private fun assertVec(expected: Vec3, actual: Vec3, msg: String, tol: Double = eps) {
        assertNear(expected.x, actual.x, "$msg x", tol)
        assertNear(expected.y, actual.y, "$msg y", tol)
        assertNear(expected.z, actual.z, "$msg z", tol)
    }

    private fun assertVec(expected: Vector3f, actual: Vector3f, msg: String, tol: Double = eps) {
        assertNear(expected.x.toDouble(), actual.x.toDouble(), "$msg x", tol)
        assertNear(expected.y.toDouble(), actual.y.toDouble(), "$msg y", tol)
        assertNear(expected.z.toDouble(), actual.z.toDouble(), "$msg z", tol)
    }

    /** 四元数相等：比较三个基向量转过去的结果（避免符号/分量顺序歧义）。 */
    private fun assertRotation(expected: Quaternionf, actual: Quaternionf, msg: String, tol: Double = eps) {
        for (v in listOf(Vector3f(1f, 0f, 0f), Vector3f(0f, 1f, 0f), Vector3f(0f, 0f, 1f))) {
            assertVec(Quaternionf(expected).transform(Vector3f(v)), Quaternionf(actual).transform(Vector3f(v)), "$msg $v", tol)
        }
    }

    private fun maxRotationDiff(a: Quaternionf, b: Quaternionf): Double {
        var max = 0.0
        for (v in listOf(Vector3f(1f, 0f, 0f), Vector3f(0f, 1f, 0f), Vector3f(0f, 0f, 1f))) {
            val va = Quaternionf(a).transform(Vector3f(v))
            val vb = Quaternionf(b).transform(Vector3f(v))
            max = maxOf(max, abs(va.x - vb.x).toDouble(), abs(va.y - vb.y).toDouble(), abs(va.z - vb.z).toDouble())
        }
        return max
    }

    private fun defaults(variant: String) = WindmillRenderPlan.SAIL_VARIANT_DEFAULTS.getValue(variant)

    private fun variantRotation(variant: String): Quaternionf {
        val d = defaults(variant)
        return WindmillRenderPlan.eulerQuaternion(d.rotationDegrees.x, d.rotationDegrees.y, d.rotationDegrees.z)
    }

    private fun variantTranslation(variant: String): Vector3f {
        val d = defaults(variant)
        return Vector3f(d.translation.x.toFloat(), d.translation.y.toFloat(), d.translation.z.toFloat())
    }

    // ------------------------------------------------------------------ 兜底表 vs 真实配置

    /**
     * 兜底表与真实 CE 配置的一致性：**只要配置里还有帆家具，就必须逐项相等**。
     *
     * 注意本轮的事实变化：A5 已把帆改成**方块六态载体**（`blocks/carriers.yml`），
     * 家具形态的帆在 `generated.yml` 里已经不再定义（见 `WindmillSixStateTest` 的新合同用例）。
     * 但迁移期仍可能读到旧世界里的旧家具，所以这张兜底表**不能删**，
     * 一旦配置里又出现帆家具（回滚 / 兼容包），它必须仍然逐项对得上。
     *
     * 因此这里不再断言"恰好 49 项"（那是旧合同的数字，会随 A5 的配置调整而变成假失败），
     * 而是断言：**凡出现的帆变体必须与表一致，且表本身必须覆盖 ground / wall / ceiling 三行**
     * —— 后者是旧家具迁移能正确渲染的前提。
     */
    @Test
    fun `variant defaults match generated yml`() {
        // 表本身必须覆盖三个变体：旧家具（ground/wall/ceiling）迁移时全靠它兜底
        assertEquals(
            setOf("ground", "wall", "ceiling"),
            WindmillRenderPlan.SAIL_VARIANT_DEFAULTS.keys,
            "兜底表必须覆盖 ground/wall/ceiling 三个变体",
        )

        val projectRoot = File("").absoluteFile.parentFile
        val yml = File(projectRoot, "craftengine/create/configuration/furniture/generated.yml")
        assertTrue(yml.isFile, "找不到 CE 家具配置：$yml")
        @Suppress("UNCHECKED_CAST")
        val doc = Yaml().load<Map<String, Any?>>(yml.readText(Charsets.UTF_8))
        @Suppress("UNCHECKED_CAST")
        val furniture = doc["furniture"] as? Map<String, Any?> ?: error("generated.yml 缺少 furniture 根")

        var checked = 0
        for ((rawId, def) in furniture) {
            val id = rawId.substringAfter(':')
            if (!WindmillStructure.isSailId(id)) continue
            val variantsNode = (def as? Map<*, *>)?.get("variants") as? Map<*, *> ?: continue
            for ((rawVariant, v) in variantsNode) {
                val variant = rawVariant as? String ?: continue
                val d = WindmillRenderPlan.SAIL_VARIANT_DEFAULTS[variant] ?: continue
                val elements = (v as? Map<*, *>)?.get("elements") as? List<*> ?: continue
                val element = elements.mapNotNull { it as? Map<*, *> }
                    .firstOrNull { it["type"] == "item_display" } ?: continue

                fun vec(key: String): Vec3 {
                    val raw = element[key] ?: return Vec3(0.0, 0.0, 0.0)
                    val parts = raw.toString().split(',').map { it.trim().toDouble() }
                    return if (parts.size == 1) Vec3(parts[0], parts[0], parts[0]) else Vec3(parts[0], parts[1], parts[2])
                }

                assertVec(d.position, vec("position"), "$id/$variant position", 1e-9)
                assertVec(d.translation, vec("translation"), "$id/$variant translation", 1e-9)
                assertVec(d.rotationDegrees, vec("rotation"), "$id/$variant rotation", 1e-9)
                checked++
            }
        }
        // 家具形态的帆已经被 A5 换成方块载体：这里允许 0 项，但**出现就必须逐项相等**。
        // 所以再确认新合同的配置确实存在 —— 否则"帆到底算哪种方块"就既没有家具定义、
        // 也没有方块定义，风车必然数不到帆（这是本条用例能失败的地方）。
        val carriers = File(projectRoot, "craftengine/create/configuration/blocks/carriers.yml")
        assertTrue(carriers.isFile, "帆已改为方块六态载体，但找不到 $carriers（帆将无法被识别）")
    }

    // ------------------------------------------------------------------ 欧拉角

    /**
     * CE `rotation: rx,ry,rz` 的复合顺序是 `Rz(rz)·Ry(ry)·Rx(rx)`。
     *
     * CE 字节码：`ConfigValue.getAsQuaternion` → `QuaternionUtils.toQuaternionf(rad(rz), rad(ry), rad(rx))`。
     * JOML 的 `Quaternionf().rotationXYZ(...)` 是另一种顺序，绝不能直接拿来用。
     */
    @Test
    fun `euler quaternion uses CE Rz Ry Rx order`() {
        // 单轴：90° 绕 X：+Y → +Z
        val qx = WindmillRenderPlan.eulerQuaternion(90.0, 0.0, 0.0)
        assertVec(Vector3f(0f, 0f, 1f), Vector3f(0f, 1f, 0f).rotate(qx), "Rx(90): +Y → +Z")

        // 组合：Rz(50)·Ry(40)·Rx(30)·v（先转 X、再 Y、最后 Z）
        val q = WindmillRenderPlan.eulerQuaternion(30.0, 40.0, 50.0)
        val v = Vector3f(0.3f, -0.7f, 1.1f)
        val expected = Vector3f(v)
            .rotate(Quaternionf().rotationX(Math.toRadians(30.0).toFloat()))
            .rotate(Quaternionf().rotationY(Math.toRadians(40.0).toFloat()))
            .rotate(Quaternionf().rotationZ(Math.toRadians(50.0).toFloat()))
        assertVec(expected, Vector3f(v).rotate(q), "Rz·Ry·Rx 组合")
    }

    // ------------------------------------------------------------------ composeWithVariant

    /** 三向 variant × 6 个角度：`leftRotation = R(θ)·R_v`，`translation = R(θ)B−B + R(θ)t_v`。 */
    @Test
    fun `composeWithVariant composes variant rotation on the right`() {
        val base = Vec3(2.5, -1.0, 0.75)
        for (variant in variants) {
            val vRot = variantRotation(variant)
            val vTrans = variantTranslation(variant)
            for (degrees in angles) {
                val rigid = WindmillRigidBody.leftRotation(GearAxis.Z, degrees)
                val rigidTrans = WindmillRigidBody.translation(base, GearAxis.Z, degrees)
                val pose = WindmillRenderPlan.composeWithVariant(rigid, rigidTrans, vRot, vTrans)

                // leftRotation 必须是 R(θ) 左乘 R_v（先摆 variant，再整体转）
                assertRotation(
                    Quaternionf(rigid).mul(vRot),
                    pose.leftRotation,
                    "$variant θ=$degrees leftRotation",
                )
                // translation 必须是 R(θ)B−B + R(θ)·t_v —— t_v 不被 R_v 转
                val expectedT = Vector3f(rigidTrans).add(Quaternionf(rigid).transform(Vector3f(vTrans)))
                assertVec(expectedT, pose.translation, "$variant θ=$degrees translation")
            }
        }
    }

    /**
     * 反向验证（一）：`R_v·R(θ)` 与 `R(θ)·R_v` 必须可区分。
     *
     * wall / ceiling 的 R_v 是 90°/180° 绕 X，θ=90°/270° 绕 X 时两者恰好**不**交换；
     * 若实现把顺序写反，上面那条用例会立刻红。这里额外钉住"为什么它能抓住"。
     */
    @Test
    fun `reversed composition order is detectably different`() {
        for (variant in listOf("wall", "ceiling")) {
            val vRot = variantRotation(variant)
            for (degrees in listOf(90.0, 270.0)) {
                // 刚体轴取 Z：与 wall/ceiling 的 R_v（绕 X）不同轴，才能验证左右顺序
                val rigid = WindmillRigidBody.leftRotation(GearAxis.Z, degrees)
                val correct = Quaternionf(rigid).mul(vRot)
                val reversed = Quaternionf(vRot).mul(rigid)
                assertTrue(
                    maxRotationDiff(correct, reversed) > 0.1,
                    "$variant θ=$degrees：R(θ)·R_v 与 R_v·R(θ) 应当明显不同",
                )
            }
        }
    }

    /**
     * 反向验证（二）：variant translation 的"三层写法"必须能区分。
     *
     * - 正确：`R(θ)·t_v`（t_v 是元素自身位移，跟着刚体转）
     * - 错误 A：`t_v` 原样保留（忘了转）→ wall 帆转动时会偏离自己的锚点
     * - 错误 B：`R(θ)·R_v·t_v`（被左旋转二次旋转）→ 帆会甩出格
     */
    @Test
    fun `variant translation rides rigid rotation only`() {
        val d = defaults("wall")
        val vRot = variantRotation("wall")
        val vTrans = Vector3f(d.translation.x.toFloat(), d.translation.y.toFloat(), d.translation.z.toFloat())
        val base = Vec3(3.0, 0.0, 0.0)
        val degrees = 90.0
        val rigid = WindmillRigidBody.leftRotation(GearAxis.X, degrees)
        val rigidTrans = WindmillRigidBody.translation(base, GearAxis.X, degrees)
        val pose = WindmillRenderPlan.composeWithVariant(rigid, rigidTrans, vRot, vTrans)

        val correct = Vector3f(rigidTrans).add(Quaternionf(rigid).transform(Vector3f(vTrans)))
        val forgotRotate = Vector3f(rigidTrans).add(Vector3f(vTrans))
        val doubleRotated = Vector3f(rigidTrans).add(
            Quaternionf(rigid).transform(Quaternionf(vRot).transform(Vector3f(vTrans))),
        )
        assertVec(correct, pose.translation, "wall θ=90 正确平移")
        assertTrue(correct.distance(forgotRotate) > 0.1, "忘了乘 R(θ) 的写法应当可区分")
        assertTrue(correct.distance(doubleRotated) > 0.1, "多乘了 R_v 的写法应当可区分")
    }

    // ------------------------------------------------------------------ 端到端几何

    /**
     * 端到端几何：wall 帆的一个模型点，手工算出它绕轴承轴旋转后的世界位置，
     * 与 `placements + poses + worldPointOf` 的结果比对。
     *
     * 场景：轴承轴 X、轴心 `C=(0.5,64.5,0.5)`；帆格 `(2,64,0)`、wall 变体、yaw=90
     * （帆面朝 −X，即朝向轴承）。该格静态元素的 `position=(0,0,0.5)` 与墙锚点相消，
     * 实体落在格心；`translation=(0,0,-0.3125)` 经 yaw 烘焙后在 +X 方向，
     * 几何恰好贴住方块 +X 面（x=3）。
     *
     * 手工公式：`static = E + t_base + R_base·p`；`expected = C + R(θ)(static − C)`。
     */
    @Test
    fun `wall sail model point follows rigid rotation about center`() {
        val center = Vec3(0.5, 64.5, 0.5)
        val cell = WindmillStructure.Pos(2, 64, 0)
        val element = WindmillRenderPlan.defaultElementTransform("wall", yawDegrees = 90f)
        val variant = WindmillRenderPlan.basePose(cell, element)

        // wall 的元素实体在四个 yaw 下都落在格心
        assertVec(Vec3(0.0, 0.0, 0.0), variant.offset, "wall/yaw90 元素实体偏移")
        // yaw=90 时 raw translation (0,0,-0.3125) 应转到 +X：0.3125 格，朝 +X 墙面
        assertNear(0.3125, variant.translation.x.toDouble(), "wall/yaw90 translation.x", 1e-6)
        assertNear(0.0, variant.translation.z.toDouble(), "wall/yaw90 translation.z", 1e-6)

        val placements = WindmillRenderPlan.placements(center, listOf(cell)) { variant }
        assertEquals(1, placements.size)
        assertVec(Vec3(2.0, 0.0, 0.0), placements[0].base, "wall/yaw90 Bᵢ")
        val entity = placements[0].position

        // 模型点用像素坐标（与 CE 模型同一空间；模型以 8px 为实体原点）
        val modelPoints = listOf(
            Triple(0, 5, 0), Triple(16, 5, 16),
            Triple(0, 10, 0), Triple(16, 10, 16),
            Triple(8, 5, 8), Triple(8, 10, 8),
        )
        for (degrees in angles) {
            val pose = WindmillRenderPlan.poses(placements, listOf(variant), GearAxis.X, degrees)[0]
            for ((px, py, pz) in modelPoints) {
                val local = Vec3((px - 8) / 16.0, (py - 8) / 16.0, (pz - 8) / 16.0)
                // 手工算"静态世界点"：实体位置 + 基平移 + 基旋转·局部点
                val rotated = variant.rotation.transform(
                    Vector3f(local.x.toFloat(), local.y.toFloat(), local.z.toFloat()),
                )
                val staticWorld = entity + Vec3(
                    variant.translation.x.toDouble() + rotated.x.toDouble(),
                    variant.translation.y.toDouble() + rotated.y.toDouble(),
                    variant.translation.z.toDouble() + rotated.z.toDouble(),
                )
                // 手工算"绕 C 刚体旋转后的世界点"
                val expected = center + WindmillRigidBody.rotate(staticWorld - center, GearAxis.X, degrees)
                val actual = WindmillRigidBody.worldPointOf(entity, pose, local)
                assertVec(expected, actual, "wall/yaw90 θ=$degrees p=($px,$py,$pz)", 1e-4)
            }
        }
    }

    /**
     * ground / ceiling 同样要按各自 variant 的 translation 偏移正确复合。
     *
     * ground 的元素实体在**格底面**（offset y=−0.5，position=0）；
     * ceiling 的 `position=−0.5` 把家具原点从格顶面拉回格心（offset y=0）。
     * 这是 CE 家具锚点口径，不是简单的"一律格心"；写错会让整圈帆上下错半格。
     */
    @Test
    fun `ground and ceiling sail model points follow rigid rotation`() {
        val center = Vec3(0.5, 64.5, 0.5)
        val cell = WindmillStructure.Pos(0, 64, 2)
        for (variantName in listOf("ground", "ceiling")) {
            val element = WindmillRenderPlan.defaultElementTransform(variantName, yawDegrees = 0f)
            val variant = WindmillRenderPlan.basePose(cell, element)
            // ground：家具原点在格底面（y），position=0 → 元素实体在格底，偏移 −0.5；
            // ceiling：家具原点在格顶面（y+1），position=−0.5 → 元素实体回到格心，偏移 0。
            val expectedOffsetY = if (variantName == "ground") -0.5 else 0.0
            assertNear(expectedOffsetY, variant.offset.y, "$variantName 元素实体偏移 y", 1e-9)

            val placements = WindmillRenderPlan.placements(center, listOf(cell)) { variant }
            val entity = placements[0].position
            assertNear(cell.y + 0.5 + expectedOffsetY, entity.y, "$variantName 展示实体 y", 1e-9)
            for (degrees in angles) {
                val pose = WindmillRenderPlan.poses(placements, listOf(variant), GearAxis.Z, degrees)[0]
                for ((px, py, pz) in listOf(Triple(0, 5, 0), Triple(16, 10, 16), Triple(8, 8, 8))) {
                    val local = Vec3((px - 8) / 16.0, (py - 8) / 16.0, (pz - 8) / 16.0)
                    val rotated = variant.rotation.transform(
                        Vector3f(local.x.toFloat(), local.y.toFloat(), local.z.toFloat()),
                    )
                    val staticWorld = entity + Vec3(
                        variant.translation.x.toDouble() + rotated.x.toDouble(),
                        variant.translation.y.toDouble() + rotated.y.toDouble(),
                        variant.translation.z.toDouble() + rotated.z.toDouble(),
                    )
                    val expected = center + WindmillRigidBody.rotate(staticWorld - center, GearAxis.Z, degrees)
                    val actual = WindmillRigidBody.worldPointOf(entity, pose, local)
                    assertVec(expected, actual, "$variantName θ=$degrees p=($px,$py,$pz)", 1e-4)
                }
            }
        }
    }

    // ------------------------------------------------------------------ 与既有已核实实现对照

    /**
     * 元素实体偏移必须与 [CasingPose]（按 CE 26.10 行为核对过的既有实现）逐项一致。
     *
     * 本类不直接调用它（`WindmillRenderPlan` 保持不依赖 Bukkit），但两者算的是同一件事：
     * 变体锚点 + `position` 的 x 镜像 + yaw 旋转。任何一边改错都会在这里露馅。
     */
    @Test
    fun `element entity offset matches verified CasingPose`() {
        val cell = WindmillStructure.Pos(12, 64, -7)
        for (variantName in variants) {
            val d = defaults(variantName)
            for (yaw in listOf(0f, 90f, 180f, 270f)) {
                val e = FurnitureVisuals.Element(
                    d.position.x, d.position.y, d.position.z,
                    d.translation.x.toFloat(), d.translation.y.toFloat(), d.translation.z.toFloat(),
                    d.rotationDegrees.x.toFloat(), d.rotationDegrees.y.toFloat(), d.rotationDegrees.z.toFloat(),
                )
                val ref = CasingPose.of(cell.x, cell.y, cell.z, variantName, yaw, "sail", e)
                val actual = WindmillRenderPlan.elementEntityPosition(cell, variantName, yaw, d.position)
                assertNear(ref.x, actual.x, "$variantName/yaw=$yaw 元素实体 X", 1e-9)
                assertNear(ref.y, actual.y, "$variantName/yaw=$yaw 元素实体 Y", 1e-9)
                assertNear(ref.z, actual.z, "$variantName/yaw=$yaw 元素实体 Z", 1e-9)
            }
        }
    }

    /** 没有 variant 信息时退回旧口径：实体位置=格心、姿态=单位，行为不变。 */
    @Test
    fun `missing variant keeps legacy cell center placement`() {
        val center = Vec3(0.5, 64.5, 0.5)
        val cells = listOf(WindmillStructure.Pos(3, 64, 0), WindmillStructure.Pos(0, 64, 3))
        val placements = WindmillRenderPlan.placements(center, cells) { null }
        for (p in placements) {
            assertNear(p.cell.x + 0.5, p.position.x, "legacy X", 1e-9)
            assertNear(p.cell.y + 0.5, p.position.y, "legacy Y", 1e-9)
            assertNear(p.cell.z + 0.5, p.position.z, "legacy Z", 1e-9)
        }
        val poses = WindmillRenderPlan.poses(placements, listOf(null, null), GearAxis.Y, 37.0)
        val legacy = WindmillRenderPlan.poses(placements, GearAxis.Y, 37.0)
        for (i in poses.indices) {
            assertVec(
                Vec3(legacy[i].translation.x.toDouble(), legacy[i].translation.y.toDouble(), legacy[i].translation.z.toDouble()),
                Vec3(poses[i].translation.x.toDouble(), poses[i].translation.y.toDouble(), poses[i].translation.z.toDouble()),
                "legacy translation $i",
                1e-6,
            )
            assertRotation(legacy[i].leftRotation, poses[i].leftRotation, "legacy rotation $i")
        }
    }
}
