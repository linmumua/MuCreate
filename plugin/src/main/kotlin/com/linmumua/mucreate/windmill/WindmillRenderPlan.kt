package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import org.joml.Quaternionf
import org.joml.Vector3f

/**
 * 风车帆的**分片渲染方案**（纯逻辑，不依赖 Bukkit）。
 *
 * 数学在 [WindmillRigidBody] 里已经证完；本文件只负责把它翻译成"每个展示实体该怎么摆"，
 * 以及那些**必须一次性决定、不能每帧再想**的参数（实体位置、viewRange、插值时长）。
 *
 * ## 三件不能弄错的事
 *
 * 1. **实体位置 `Eᵢ = C + Bᵢ` 只在生成时算一次，此后永不修改**。
 *    恒等式 `世界点 = (C + Bᵢ) + (R(θ)Bᵢ − Bᵢ) + R(θ)·p` 的全部前提就是 `Eᵢ` 恒定；
 *    一旦为了"跟手"去挪实体位置，等式右边多出一项，整套结构立刻散架。
 *    所以 [Placement] 是不可变的、每片帆生成一次。
 * 2. **插值时长必须是 1 tick**（见 [INTERPOLATION_TICKS] 的理由）。
 * 3. **viewRange 按结构外接球统一给**，不能按单片帆给（见 [viewRangeMultiplier]）。
 * 4. **CE 帆的 variant 基姿态必须烘进旋转副本**：`leftRotation = R(θ)·R_variant`、
 *    `translation = R(θ)Bᵢ − Bᵢ + R(θ)·t_variant`（见 [composeWithVariant]）。
 *    只按"格心 + 单位旋转"摆，wall / ceiling 帆的朝向和偏移都会错。
 *
 * @author linmumua
 */
object WindmillRenderPlan {

    /**
     * 展示实体的插值时长（tick）。**固定 1，不随转速变**。
     *
     * ## 为什么不能用默认的 3
     *
     * 客户端对 `translation` 与 `leftRotation` 是**各自独立线性插值**的。刚体恒等式
     * `translation = R(θ)Bᵢ − Bᵢ` 是非线性的，而两个分量都按同一个 `t ∈ [0,1]` 走直线，
     * 于是插值中途的世界点是
     *
     * ```
     * Eᵢ + lerp(T₀,T₁,t) + lerp(R₀,R₁,t)·p
     * ```
     *
     * 它**不等于** `C + R(θ₀+(θ₁−θ₀)t)(Bᵢ+p)`：平移走的是弦，不是弧。
     * 弦高 `r·(1−cos(Δθ/2))` 与半径 `r = |Bᵢ|` 成正比 —— 于是**离轴心远的帆抄近路抄得更多**，
     * 相邻帆之间会出现随半径变化的错位。这正是"各转各的"那种观感，只是幅度小。
     *
     * ## 为什么 1 tick 就够
     *
     * 1 tick 窗口内 Δθ ≤ 16 RPM 的 1.6°，弦高 ≈ `r·(1−cos 0.8°) ≈ r·9.7e−5`：
     * 半径 8 格时约 0.8 毫米，远小于模型像素。而且所有帆共享同一个 tick 窗口，
     * 插值参数 `t` 对每片帆都是同一个值，误差不会在帆之间累积成可见的缝。
     *
     * 取 0（不插值）虽然更"精确"，但 20 tps 的离散步进在低帧率下肉眼可见地一顿一顿，
     * 所以 1 是"几何足够准 + 观感平滑"的交点。
     */
    const val INTERPOLATION_TICKS: Int = 1

    /** 结构外接球之外再留的余量（格）：给模型自身厚度与边缘留出空间。 */
    const val BOUNDING_MARGIN_BLOCKS: Double = 1.0

    /** 展示实体的基础可见半径（格），与 [com.linmumua.mucreate.rotation.display.MotionDisplay] 同口径。 */
    const val BASE_VIEW_RADIUS_BLOCKS: Double = 32.0

    /** viewRange 倍率的硬上限（原版口径：1.0 = 64 格）。超过就没必要再涨。 */
    const val MAX_VIEW_RANGE_MULTIPLIER: Float = 4.0f

    /**
     * 一片帆的固定摆位。
     *
     * @property cell 帆的方块坐标（原世界坐标，用于查 CE 家具实体、以及隐藏静态帆）
     * @property position 展示实体的**固定**世界位置 `Eᵢ = C + Bᵢ`（实体中心；有 variant 时
     *        为「格中心 + 元素实体偏移」，与静态 CE 家具逐像素重合）
     * @property base 相对轴心的偏移 `Bᵢ = position − C`
     */
    data class Placement(
        val cell: WindmillStructure.Pos,
        val position: WindmillRigidBody.Vec3,
        val base: WindmillRigidBody.Vec3,
    )

    /**
     * 把结构里的帆格换算成固定摆位。
     *
     * 方块中心取 `+0.5`（与 `MotionDisplay.spawn` 的"实体中心世界坐标"口径一致）。
     * 轴心 [center] 同样是世界坐标；它不必落在某格中心 —— 原版轴承轴心在方块中心，
     * 但这里不做假设，传什么就用什么。
     *
     * @param center 轴承轴心 `C`（世界坐标）
     * @param cells 结构里属于帆的格子
     */
    fun placements(center: WindmillRigidBody.Vec3, cells: List<WindmillStructure.Pos>): List<Placement> =
        cells.map { p ->
            val position = WindmillRigidBody.Vec3(p.x + 0.5, p.y + 0.5, p.z + 0.5)
            Placement(cell = p, position = position, base = position - center)
        }

    /** 每片帆的 `Bᵢ`，喂给 [WindmillRigidBody.poses]。 */
    fun basesOf(placements: List<Placement>): List<WindmillRigidBody.Vec3> = placements.map { it.base }

    // ------------------------------------------------------------------ variant 基姿态
    //
    // CE 帆是家具，同一个 id 有 ground / wall / ceiling 三个变体，每个变体的 item_display
    // 元素带自己的 position / rotation / translation。旋转副本若只按"格心 + 单位旋转"摆，
    // wall/ceiling 帆的**朝向和偏移都会错**（见 WindmillVariantPoseTest 的几何用例）。
    //
    // ## CE 元素变换的净公式（已按 CE 26.8.2 字节码 + 原版 DisplayRenderer 核对）
    //
    // CE `ItemDisplayFurnitureElementConfig.getPos()`：
    //     E = furniture.position() + CE.Furniture.getRelativePosition(furniture.position(), element.position)
    //     （`getRelativePosition` 的 x 是镜像的，见 [elementEntityPosition]）
    // 客户端 `DisplayRenderer.submit` 的渲染顺序：
    //     poseStack.rotate(entityYaw/Pitch)   ← 先，**在外面**
    //     poseStack.mulPose(Transformation)   ← 后：translation → leftRotation → scale → rightRotation
    // 于是模型点 p（模型像素 `(px-8)/16`，以实体原点为中心）的净世界位置：
    //
    //     world = E + Ry(−yaw)·Rx(pitch)·( translation + R_variant · Ry(180°) · p )
    //
    // 其中 `Ry(180°)` 是 `ItemDisplayRenderer.submitInner` 对物品模型的固定翻转；帆模型
    // 在 x/z 上都是 0..16 满格对称，这个翻转对帆的几何无影响，故实现里不出现。
    //
    // 关键结论：`translation` 在 `Ry(−yaw)` **里面** —— 它是元素自身的局部偏移，
    // 必须随帆一起绕轴心转，**不能被丢掉、也不能只按 R_variant 转**。见 [composeWithVariant]。

    /**
     * 一个 CE 帆变体的元素默认变换（`craftengine/create/configuration/furniture/generated.yml`）。
     *
     * 为什么要有这张兜底表：CE 运行期的 [net.momirealms.craftengine.core.entity.furniture.FurnitureVariant]
     * 只暴露 `elementConfigs()`，具体 `ItemDisplayFurnitureElement` 的 `config` / `position`
     * 是实现包里的 public 字段，跨 CE 版本可能变动。运行期优先读它们（[WindmillFurniture]），
     * 读不到时按变体名回退到这张表。
     *
     * 16 色帆的三个变体完全一致；`sail_frame` 只有 ground 变体。真实配置由
     * `WindmillVariantPoseTest` 逐项锁住 —— 改 CE 配置而忘了改这张表，测试会红。
     */
    data class VariantDefaults(
        /** 元素 `position`：家具局部坐标里的偏移（CE 会按 yaw 旋转并镜像 x）。 */
        val position: WindmillRigidBody.Vec3,
        /** 元素 `translation`：展示实体自身变换里的平移。 */
        val translation: WindmillRigidBody.Vec3,
        /** 元素 `rotation`：展示实体自身变换里的左旋转，单位度，CE 口径 `Rz·Ry·Rx`。 */
        val rotationDegrees: WindmillRigidBody.Vec3,
    )

    /** 帆的三个变体默认值（与 `generated.yml` 逐项一致，见类注释的取证口径）。 */
    val SAIL_VARIANT_DEFAULTS: Map<String, VariantDefaults> = mapOf(
        "ground" to VariantDefaults(
            position = WindmillRigidBody.Vec3(0.0, 0.0, 0.0),
            translation = WindmillRigidBody.Vec3(0.0, 0.1875, 0.0),
            rotationDegrees = WindmillRigidBody.Vec3(0.0, 0.0, 0.0),
        ),
        "wall" to VariantDefaults(
            position = WindmillRigidBody.Vec3(0.0, 0.0, 0.5),
            translation = WindmillRigidBody.Vec3(0.0, 0.0, -0.3125),
            rotationDegrees = WindmillRigidBody.Vec3(90.0, 0.0, 0.0),
        ),
        "ceiling" to VariantDefaults(
            position = WindmillRigidBody.Vec3(0.0, -0.5, 0.0),
            translation = WindmillRigidBody.Vec3(0.0, 0.3125, 0.0),
            rotationDegrees = WindmillRigidBody.Vec3(180.0, 0.0, 0.0),
        ),
    )

    /**
     * 一个 CE 元素（某变体某 yaw）的完整静态姿态输入。
     *
     * @property variant ground / wall / ceiling（诊断 + 默认表回退用）
     * @property position 元素 `position`
     * @property translation 元素 `translation`
     * @property rotation 元素 `rotation`（已转成四元数；CE 的欧拉口径见 [eulerQuaternion]）
     * @property yawDegrees 元素实体的 yaw（`ItemDisplayFurnitureElement.position.yRot`）
     * @property pitchDegrees 元素实体的 pitch（`position.xRot`，帆恒为 0）
     */
    data class ElementTransform(
        val variant: String,
        val position: WindmillRigidBody.Vec3,
        val translation: WindmillRigidBody.Vec3,
        val rotation: Quaternionf,
        val yawDegrees: Float,
        val pitchDegrees: Float = 0f,
    )

    /**
     * 一片帆在"静态那份"里的基姿态，已经折算到**零 yaw 的展示实体**坐标系。
     *
     * @property variant 变体名（诊断用）
     * @property offset 元素实体相对**格中心**的偏移（`Eᵢ − 格中心`）
     * @property rotation 基左旋转 `Ry(−yaw)·Rx(pitch)·R_variant`
     * @property translation 基平移 `Ry(−yaw)·Rx(pitch)·translation`
     */
    data class VariantPose(
        val variant: String,
        val offset: WindmillRigidBody.Vec3,
        val rotation: Quaternionf,
        val translation: Vector3f,
    )

    /**
     * CE 的欧拉角 → 四元数，**逐字复刻** `QuaternionUtils.toQuaternionf(rad(rz), rad(ry), rad(rx))`。
     *
     * CE `ConfigValue.getAsQuaternion()` 对 `rotation: rx,ry,rz` 的调用是
     * `toQuaternionf(radians(rz), radians(ry), radians(rx))`；该函数的半角公式等价于
     * `Rz(rz) · Ry(ry) · Rx(rx)`（先绕 X、再绕 Y、最后绕 Z，已用数值矩阵对照验证）。
     * 注意 JOML 的 `Quaternionf().rotationXYZ(...)` 是**另一种**复合顺序，不能直接替换。
     */
    fun eulerQuaternion(rxDegrees: Double, ryDegrees: Double, rzDegrees: Double): Quaternionf {
        val a = Math.toRadians(rzDegrees)   // yaw
        val b = Math.toRadians(ryDegrees)   // pitch
        val c = Math.toRadians(rxDegrees)   // roll
        val cy = kotlin.math.cos(a * 0.5)
        val sy = kotlin.math.sin(a * 0.5)
        val cp = kotlin.math.cos(b * 0.5)
        val sp = kotlin.math.sin(b * 0.5)
        val cr = kotlin.math.cos(c * 0.5)
        val sr = kotlin.math.sin(c * 0.5)
        return Quaternionf(
            (sr * cp * cy - cr * sp * sy).toFloat(),
            (cr * sp * cy + sr * cp * sy).toFloat(),
            (cr * cp * sy - sr * sp * cy).toFloat(),
            (cr * cp * cy + sr * sp * sy).toFloat(),
        )
    }

    /** 原版 `DisplayRenderer.calculateOrientation` 的 FIXED 分支：`Ry(−yaw) · Rx(pitch)`。 */
    fun yawPitchRotation(yawDegrees: Float, pitchDegrees: Float): Quaternionf =
        Quaternionf().rotationY(Math.toRadians(-yawDegrees.toDouble()).toFloat())
            .mul(Quaternionf().rotationX(Math.toRadians(pitchDegrees.toDouble()).toFloat()))

    /** 变体名归一：大小写/未知值落到 `ground`（CE 缺省也是地面）。 */
    fun normalizeVariant(variant: String?): String = when (variant?.lowercase()) {
        "wall" -> "wall"
        "ceiling" -> "ceiling"
        else -> "ground"
    }

    /** yaw 吸附到最近的 90°，结果落在 `[0, 360)`。 */
    fun snapYaw(yawDegrees: Float): Float {
        val snapped = kotlin.math.round(yawDegrees / 90f).toInt() * 90
        return (((snapped % 360) + 360) % 360).toFloat()
    }

    /**
     * 家具原点（世界坐标，**未加元素 position**）。与 CE 家具锚点同口径：
     * - `ground`：格底面中心 `(x+0.5, y, z+0.5)`；
     * - `ceiling`：格顶面中心 `(x+0.5, y+1, z+0.5)`；
     * - `wall`：格心高度、朝外方向**背面**的表面中心（`position` 会把它推回格心）。
     */
    fun furnitureOrigin(cell: WindmillStructure.Pos, variant: String, yawDegrees: Float): WindmillRigidBody.Vec3 =
        when (normalizeVariant(variant)) {
            "wall" -> {
                val (ox, oz) = outward(yawDegrees)
                WindmillRigidBody.Vec3(cell.x + 0.5 - ox * 0.5, cell.y + 0.5, cell.z + 0.5 - oz * 0.5)
            }
            "ceiling" -> WindmillRigidBody.Vec3(cell.x + 0.5, cell.y + 1.0, cell.z + 0.5)
            else -> WindmillRigidBody.Vec3(cell.x + 0.5, cell.y.toDouble(), cell.z + 0.5)
        }

    /** 贴墙件「朝外」的水平单位方向：南 +Z（yaw 0）、西 -X（90）、北 -Z（180）、东 +X（270）。 */
    private fun outward(yawDegrees: Float): Pair<Double, Double> = when (snapYaw(yawDegrees).toInt()) {
        0 -> 0.0 to 1.0
        90 -> -1.0 to 0.0
        180 -> 0.0 to -1.0
        else -> 1.0 to 0.0
    }

    /**
     * CE `Furniture.getRelativePosition` 的等价实现：`position` 先做 x 镜像再按 yaw 转到世界。
     *
     * 字节码（26.8.2）：
     * ```
     * q = toQuaternionf(0, radians(180−yRot), 0).conjugate()
     * offset = q · position
     * return (loc.x + offset.x, loc.y + offset.y, loc.z − offset.z)
     * ```
     * 展开后就是 0°→`(−x,y,z)`、90°→`(−z,y,−x)`、180°→`(x,y,−z)`、270°→`(z,y,x)`。
     */
    fun relativeElementPosition(yawDegrees: Float, position: WindmillRigidBody.Vec3): WindmillRigidBody.Vec3 {
        val (dx, dz) = when (snapYaw(yawDegrees).toInt()) {
            0 -> -position.x to position.z
            90 -> -position.z to -position.x
            180 -> position.x to -position.z
            else -> position.z to position.x
        }
        return WindmillRigidBody.Vec3(dx, position.y, dz)
    }

    /** 元素实体的世界坐标（= 家具原点 + 旋转后的元素 `position`）。 */
    fun elementEntityPosition(
        cell: WindmillStructure.Pos,
        variant: String,
        yawDegrees: Float,
        position: WindmillRigidBody.Vec3,
    ): WindmillRigidBody.Vec3 = furnitureOrigin(cell, variant, yawDegrees) + relativeElementPosition(yawDegrees, position)

    /**
     * 由元素配置算基姿态。
     *
     * @param entityPosition 若调用方已经从 CE 运行期拿到**精确的**元素实体世界坐标，就传它；
     *        否则传 null，按 [elementEntityPosition] 从变体 + yaw + position 推导（兜底路径）。
     */
    fun basePose(
        cell: WindmillStructure.Pos,
        element: ElementTransform,
        entityPosition: WindmillRigidBody.Vec3? = null,
    ): VariantPose {
        val yawPitch = yawPitchRotation(element.yawDegrees, element.pitchDegrees)
        val rotation = yawPitch.mul(element.rotation, Quaternionf())
        val translation = yawPitch.transform(
            Vector3f(
                element.translation.x.toFloat(),
                element.translation.y.toFloat(),
                element.translation.z.toFloat(),
            ),
        )
        val entity = entityPosition ?: elementEntityPosition(cell, element.variant, element.yawDegrees, element.position)
        val cellCenter = WindmillRigidBody.Vec3(cell.x + 0.5, cell.y + 0.5, cell.z + 0.5)
        return VariantPose(
            variant = normalizeVariant(element.variant),
            offset = entity - cellCenter,
            rotation = rotation,
            translation = translation,
        )
    }

    /** 用兜底表构造一个 [ElementTransform]（yaw/pitch 从运行期拿不到时用默认 0）。 */
    fun defaultElementTransform(variant: String, yawDegrees: Float = 0f, pitchDegrees: Float = 0f): ElementTransform {
        val v = normalizeVariant(variant)
        val d = SAIL_VARIANT_DEFAULTS.getValue(v)
        return ElementTransform(
            variant = v,
            position = d.position,
            translation = d.translation,
            rotation = eulerQuaternion(d.rotationDegrees.x, d.rotationDegrees.y, d.rotationDegrees.z),
            yawDegrees = yawDegrees,
            pitchDegrees = pitchDegrees,
        )
    }

    /**
     * 把**刚体姿态**与**variant 基姿态**复合。
     *
     * 展示实体的世界点恒等式是 `world = E + translation + leftRotation · p`
     * （`translation` **不被** `leftRotation` 旋转）。设刚体部分为 `R(θ)`、`T_rigid = R(θ)B − B`，
     * variant 基姿态为 `R_v`、`t_v`，则
     *
     * ```
     * leftRotation = R(θ) · R_v
     * translation  = T_rigid + R(θ) · t_v
     * ```
     *
     * 于是 `world = C + R(θ)·(B + t_v + R_v·p)` —— 正是把**静态那整片帆**（含 t_v）
     * 绕 C 刚体旋转。`t_v` 只乘 `R(θ)`、不乘 `R_v`：它是元素自身的局部位移，
     * 不是左旋转产生的偏移。反过来写 `R(θ)·R_v·t_v` 会让 wall 帆整片甩出去。
     */
    fun composeWithVariant(
        rigidRotation: Quaternionf,
        rigidTranslation: Vector3f,
        variantRotation: Quaternionf,
        variantTranslation: Vector3f,
    ): WindmillRigidBody.Pose {
        val leftRotation = Quaternionf(rigidRotation).mul(variantRotation)
        val translation = Vector3f(rigidTranslation).add(
            Quaternionf(rigidRotation).transform(Vector3f(variantTranslation)),
        )
        return WindmillRigidBody.Pose(leftRotation, translation)
    }

    /**
     * 带 variant 偏移的摆位：`position = 格中心 + variant.offset`，`base = position − C`。
     *
     * `variantPoseOf` 返回 null 的格子退回格心（与旧行为一致）。
     */
    fun placements(
        center: WindmillRigidBody.Vec3,
        cells: List<WindmillStructure.Pos>,
        variantPoseOf: (WindmillStructure.Pos) -> VariantPose?,
    ): List<Placement> = cells.map { cell ->
        val cellCenter = WindmillRigidBody.Vec3(cell.x + 0.5, cell.y + 0.5, cell.z + 0.5)
        val position = variantPoseOf(cell)?.let { cellCenter + it.offset } ?: cellCenter
        Placement(cell = cell, position = position, base = position - center)
    }

    /**
     * 带 variant 基姿态的整套姿态：先按 [WindmillRigidBody.poses] 算刚体部分，
     * 再逐片与对应的 [VariantPose] 复合（null 表示该片没有 variant 信息，保持旧口径）。
     */
    fun poses(
        placements: List<Placement>,
        variantPoses: List<VariantPose?>,
        axis: GearAxis,
        degrees: Double,
    ): List<WindmillRigidBody.Pose> {
        require(placements.size == variantPoses.size) {
            "placements(${placements.size}) 与 variantPoses(${variantPoses.size}) 必须一一对应"
        }
        val rigid = WindmillRigidBody.poses(basesOf(placements), axis, degrees)
        return rigid.mapIndexed { i, pose ->
            val v = variantPoses[i] ?: return@mapIndexed pose
            composeWithVariant(pose.leftRotation, pose.translation, v.rotation, v.translation)
        }
    }

    /**
     * 结构外接球半径：最远一片帆到轴心的距离 + [BOUNDING_MARGIN_BLOCKS]。
     *
     * 空结构返回 0（调用方据此判断"没有帆，不用渲染"）。
     */
    fun boundingRadius(bases: List<WindmillRigidBody.Vec3>): Double {
        if (bases.isEmpty()) return 0.0
        return bases.maxOf { it.length() } + BOUNDING_MARGIN_BLOCKS
    }

    /**
     * 按结构外接球给出的统一 viewRange 倍率。
     *
     * ## 为什么必须统一
     *
     * `Display.viewRange` 是**按实体自身位置**判定的：原版口径 `1.0 = 64 格`。
     * 若每片帆都用自己的默认值，离轴心远的帆一过 32 格就先消失，
     * 远处看这台风车会缺掉外圈 —— 而玩家的心理预期是"整台机器一起在视野里"。
     *
     * 所以按**外接球**给：保证站在离最远那片帆 [BASE_VIEW_RADIUS_BLOCKS] 处仍能看见它，
     * 也就必然看得见近处的帆。
     *
     * @param maxRadius 结构外接球半径（格），见 [boundingRadius]
     */
    fun viewRangeMultiplier(maxRadius: Double): Float {
        val wanted = (BASE_VIEW_RADIUS_BLOCKS + maxRadius.coerceAtLeast(0.0)) / 64.0
        return wanted.coerceIn(0.0, MAX_VIEW_RANGE_MULTIPLIER.toDouble()).toFloat()
    }

    /**
     * RPM → 每 tick 转过的角度（度）。
     *
     * `1 RPM = 360°/分 = 6°/秒 = 0.3°/tick`（20 tps）。风车是**绕轴承轴**转，
     * 不是绕模型 +Y 自转，所以这个角度直接喂 [WindmillRigidBody.poses] 的 `degrees`。
     */
    fun degreesPerTick(rpm: Double): Double = rpm * 0.3

    /**
     * 帆数 → 这台风车此刻的角速度（度/tick）。**读不到帆数一律 0**。
     *
     * 为什么 `null` 必须是 0 而不是"给个 1 RPM 兜底"：`null` 的语义是
     * "这台轴承的结构还没被收集过"（见 [WindmillSails.sailCount]），
     * **未知不等于有转速**。兜底会让一台结构未知的风车凭空转起来，
     * 玩家看到的是"我还没搭好帆它就自己转"。
     *
     * @param sails 帆数；`null` = 还没收集过
     */
    fun sailRatePerTick(sails: Int?): Double {
        if (sails == null || !WindmillSpeed.isAssembled(sails)) return 0.0
        return degreesPerTick(WindmillSpeed.rpmOf(sails).toDouble())
    }

    /**
     * 某时刻的共享角度 θ（度，连续、不取模）。
     *
     * 直接取 [com.linmumua.mucreate.model.RotationDrive.Drive.rawAngleAt]：
     * 与齿轮/传动杆同一套墙钟纯函数，因此**同一传动网里的风车与齿轮逐帧同步**，
     * 不会因为各自记 tick 而漂移。
     */
    fun degreesAt(drive: com.linmumua.mucreate.model.RotationDrive.Drive, tick: Double): Double =
        drive.rawAngleAt(tick)

    /**
     * 一台风车的**角度推进器**：自己的参考时钟 + 把转速喂进时钟的那一步。
     *
     * ## 为什么必须有这一层（真实 bug 的教训）
     *
     * [com.linmumua.mucreate.model.RotationDrive.Clock] 构造出来的首段角速度是 **0**
     * （`Segment(startTick, angle, 0.0)`），它只记"参考角"，**转速必须靠 `retime` 喂进去**。
     * 曾经的写法是新建一个 `Clock(0.0, now)` 后直接
     * `Drive(clock, ratio = degreesPerTick(rpm))` 去读角度 —— 时钟斜率恒为 0，
     * 于是 `ratio × clock.angleAt(t)` **恒等于 0**：帆数算得出来、转速打得出来，
     * 但 θ 永远不动，风车一动不动。
     *
     * 同时 `ratio` 的语义也错了：它是**相对参考时钟的无量纲倍率**，不是"度/tick"。
     * 把"度/tick"塞进 ratio，即使时钟有斜率也会转错速度。
     *
     * ## 口径
     *
     * - 时钟斜率 = 这台风车自己的角速度（[degreesPerTick]），`ratio` 固定 1.0；
     * - 转速变化时 `retime` **承前角续走**，所以加帆 / 减帆不会让帆瞬移回 0°；
     * - 转速变 0（帆被拆 / 读不到帆数）时把时钟冻在当前角，恢复时从那一点接着转。
     *
     * ## 重建时为什么要给 [startDegrees]
     *
     * 结构重建（换轴 / 换色 / 换法线 / 帆增减）会新造一套展示实体。若新时钟从 0° 起算，
     * 玩家会看到整圈帆**瞬移回原点**再继续转 —— 所以重建入口必须把**当前相位**带过来，
     * 新一套从那一刻的角度继续。
     *
     * 纯逻辑（不依赖 Bukkit），因此可以单测 —— 见 `WindmillRenderPlanTest` / `WindmillSpinTest`。
     *
     * @param startTick 时钟起点（与喂给 [degreesAt] 的 tick 同一时间轴）
     * @param startDegrees 起始相位（度）。重建时传旧的一套当前角度，默认 0
     */
    class Spin(startTick: Double, startDegrees: Double = 0.0) {

        /** 这台风车的参考时钟（斜率由 [degreesAt] 按当帧转速喂入）。 */
        val clock: com.linmumua.mucreate.model.RotationDrive.Clock =
            com.linmumua.mucreate.model.RotationDrive.Clock(startDegrees, startTick)

        /** 上次喂给时钟的角速度（度/tick）。`NaN` = 还没喂过，第一帧必喂。 */
        private var rate: Double = Double.NaN

        /** 最近一次算出的角度（度）。重建时用它续相位。 */
        @Volatile
        private var lastDegrees: Double = startDegrees

        /**
         * 把 [ratePerTick] 喂进时钟，返回 [nowTick] 时刻的共享角度 θ（度，连续、不取模）。
         *
         * 只有转速**变了**才 `retime`：每 tick 都调会在时钟里堆一串同斜率的段
         * （虽然被 `takeLast(16)` 兜住，但纯属浪费）。
         */
        fun degreesAt(nowTick: Double, ratePerTick: Double): Double {
            if (ratePerTick != rate) {
                clock.retime(ratePerTick, nowTick)
                rate = ratePerTick
            }
            // ratio 固定 1.0 / phase 0 / offset 0 ⇒ `Drive.rawAngleAt(t)` 就等于
            // `clock.angleAt(t)`；这里直接用后者，省掉每帧一个 Drive 对象。
            val degrees = clock.angleAt(nowTick)
            lastDegrees = degrees
            return degrees
        }

        /**
         * 当前相位（度）。**重建续相位**与**快照持久化**都用它。
         *
         * 没调用过 [degreesAt] 时返回 [startDegrees] —— 刚装配、第一帧还没算的那一段。
         */
        fun currentDegrees(): Double = lastDegrees
    }

    /**
     * 整套帆在 θ 时刻的姿态：共享一个 `leftRotation`，每片一个 `translation`。
     *
     * 顺序与 [placements] 一致，调用方可以按下标对回自己的展示实体。
     */
    fun poses(
        placements: List<Placement>,
        axis: GearAxis,
        degrees: Double,
    ): List<WindmillRigidBody.Pose> =
        WindmillRigidBody.poses(basesOf(placements), axis, degrees)
}
