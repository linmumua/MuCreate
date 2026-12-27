package com.linmumua.mucreate.machine.logistics

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 机械臂关节角度（原版 `ArmAngleTarget` + `ArmRenderer.transform*` 的纯函数化）。
 *
 * ## 口径来源（反编译 create-1.21.1-6.0.10）
 *
 * `ArmAngleTarget(BlockPos armPos, Vec3 pointTarget, Direction clawFacing, boolean ceiling)`：
 * - 手臂原点 `origin = 臂格中心 + (0, ±0.375, 0)`（天花板安装时 -0.375）；
 * - 爪心 `clawTarget = 目标格中心`；解算用的 `target = clawTarget + 爪朝向反方向 × 0.5`；
 * - 水平距离 `horizontalDistance = |diff.xz|`、`baseAngle = deg(atan2(diff.x, diff.z)) + 180`；
 * - 两段连杆长 `a = 0.875`（下臂）、`b = 0.9375`（上臂），余弦定理解 `alpha` / `beta`；
 * - `headAngle = -(alpha + beta + 135 - deg(atan2(headDiff.y, |headDiff.xz|)))`，其中 headDiff
 *   由「先绕 X 转 beta+180 走 b、再绕 X 转 alpha-90 走 a、最后绕 Y 转 baseAngle」算出的爪位反推。
 *
 * `ArmRenderer` 的变换链（按此顺序叠加，每段都在上一段的坐标系里）。
 *
 * **注意**：`renderArm` 收到的 `lowerArmAngle` / `upperArmAngle` 已经是
 * `be.lowerArmAngle - 135` / `be.upperArmAngle - 90`，而 `transformLowerArm` 里又 `+135`、
 * `transformUpperArm` 里又 `-90`，两处抵消后，以 `ArmAngleTarget` 的字段口径（本类的 [ArmPose]）
 * 写出来就是：
 * ```
 * translate(0, 0.25, 0);  rotateY(baseAngle)          // 底座（+ 底座齿轮同轴自转）
 * translate(0, 0.125, 0); rotateX(lowerArmAngle)
 * translate(0, 0, -0.875); rotateX(upperArmAngle - 180)
 * translate(0, 0, -0.9375); rotateX(headAngle - 45)
 * ```
 * [ArmPoseMath.jointChain] 就是这张表的纯函数版本，[ArmAnimator] 直接按它拼四元数。
 *
 * 本对象只做数学，不碰 Bukkit：**关节角度、静止姿态、插值权重**都在这里，
 * 由 [ArmAnimator] 拿去写 ItemDisplay 的 transformation。单测 `ArmPoseMathTest` 钉住数值。
 *
 * @author linmumua
 */
object ArmPoseMath {

    /** 下臂长度（`ArmAngleTarget` 里的 `a`，单位格）。 */
    const val LOWER_ARM = 0.875

    /** 上臂长度（`ArmAngleTarget` 里的 `b`，单位格）。 */
    const val UPPER_ARM = 0.9375

    /** 手臂原点相对方块中心的竖直偏移（地面安装；天花板安装取负）。 */
    const val ORIGIN_Y = 0.375

    /** 爪心相对目标格中心向「爪朝向反方向」回退的距离（原版 `target.add(opposite × 0.5)`）。 */
    const val CLAW_BACKOFF = 0.5

    /** 原版 `ArmAngleTarget.NO_TARGET`：下臂 135°、上臂 45°、头 0°、底座 0°。 */
    val REST = ArmPose(baseAngle = 0.0, lowerArmAngle = 135.0, upperArmAngle = 45.0, headAngle = 0.0)

    /** 一帧的四个关节角（单位度，正负号口径同原版）。 */
    data class ArmPose(
        val baseAngle: Double,
        val lowerArmAngle: Double,
        val upperArmAngle: Double,
        val headAngle: Double,
    )

    /**
     * 解算「底座在 [armX],[armY],[armZ] 的机械臂指向格 [targetX],[targetY],[targetZ] 中心」的关节角。
     *
     * @param ceiling true = 天花板安装（原版 `ArmBlock.CEILING`），此时 y 轴镜像
     * @param clawFacing 爪的朝向（原版 `ArmInteractionPoint.getInteractionDirection()`，默认朝下），
     *   只用到它的水平分量：解算点在目标格中心**再往爪反方向退 [CLAW_BACKOFF]**
     */
    fun solve(
        armX: Int,
        armY: Int,
        armZ: Int,
        targetX: Int,
        targetY: Int,
        targetZ: Int,
        clawFacingDown: Boolean = true,
        ceiling: Boolean = false,
    ): ArmPose {
        // 爪朝向：原版取 `clawFacing.getOpposite().getNormal() × 0.5`。朝下时反方向 = +Y，
        // 竖直分量不影响 baseAngle / horizontalDistance，但会影响 diff.y 与 clawTarget 的差值。
        val clawTargetX = targetX + 0.5
        val clawTargetY = targetY + 0.5
        val clawTargetZ = targetZ + 0.5
        val aimX = clawTargetX
        val aimY = clawTargetY + if (clawFacingDown) CLAW_BACKOFF else -CLAW_BACKOFF
        val aimZ = clawTargetZ

        val originX = armX + 0.5
        val originY = armY + 0.5 + if (ceiling) -ORIGIN_Y else ORIGIN_Y
        val originZ = armZ + 0.5

        var dx = aimX - originX
        var dy = aimY - originY
        var dz = aimZ - originZ

        val horizontalDistance = sqrt(dx * dx + dz * dz)
        var baseAngle = Math.toDegrees(atan2(dx, dz)) + 180.0
        if (ceiling) {
            dy = -dy
            baseAngle = 180.0 - baseAngle
        }

        val alphaOffset = Math.toDegrees(atan2(dy, horizontalDistance))
        val a = LOWER_ARM
        val b = UPPER_ARM
        val rawLength = sqrt(dy * dy + horizontalDistance * horizontalDistance)
        // 原版把可达距离钳在 [0.125, a+b]：太近会 NaN（acos 越界），太远会伸不直
        val diffLength = rawLength.coerceIn(0.125, a + b)

        val alphaRatio = (-(b * b) + a * a + diffLength * diffLength) / (2.0 * a * diffLength)
        var alpha = Math.toDegrees(acos(alphaRatio.coerceIn(-1.0, 1.0))) + alphaOffset
        val betaRatio = (-(diffLength * diffLength) + a * a + b * b) / (2.0 * b * a)
        var beta = Math.toDegrees(acos(betaRatio.coerceIn(-1.0, 1.0)))
        if (alpha.isNaN()) alpha = 0.0
        if (beta.isNaN()) beta = 0.0

        // 原版用 VecHelper.rotate 逐步算出爪的实际落点，再反推 headAngle
        var headX = 0.0
        var headY = b
        var headZ = 0.0
        // rotateX(beta + 180)
        run {
            val ang = Math.toRadians(beta + 180.0)
            val y = headY * cos(ang) - headZ * sin(ang)
            val z = headY * sin(ang) + headZ * cos(ang)
            headY = y
            headZ = z
        }
        headY += a
        // rotateX(alpha - 90)
        run {
            val ang = Math.toRadians(alpha - 90.0)
            val y = headY * cos(ang) - headZ * sin(ang)
            val z = headY * sin(ang) + headZ * cos(ang)
            headY = y
            headZ = z
        }
        // rotateY(baseAngle)
        run {
            val ang = Math.toRadians(baseAngle)
            val x = headX * cos(ang) + headZ * sin(ang)
            val z = -headX * sin(ang) + headZ * cos(ang)
            headX = x
            headZ = z
        }
        if (ceiling) headY = -headY

        val headDiffX = clawTargetX - (headX + originX)
        val headDiffY = clawTargetY - (headY + originY)
        val headDiffZ = clawTargetZ - (headZ + originZ)
        val horizontalHeadDistance = sqrt(headDiffX * headDiffX + headDiffZ * headDiffZ)
        val headAngle = alpha + beta + 135.0 - Math.toDegrees(atan2(headDiffY, horizontalHeadDistance))

        return ArmPose(baseAngle = baseAngle, lowerArmAngle = alpha, upperArmAngle = beta, headAngle = -headAngle)
    }

    /**
     * 角度插值（原版 `AngleHelper.angleLerp`）：沿**最短弧**从 [from] 走到 [to]。
     *
     * 直接线性插值会在 359° → 1° 时倒着转一整圈，玩家看到的是「手臂突然反甩」。
     */
    fun angleLerp(progress: Double, from: Double, to: Double): Double {
        val delta = wrap180(to - from)
        return from + delta * progress.coerceIn(0.0, 1.0)
    }

    /** 普通线性插值（原版对 lowerArm / upperArm 用的就是 `Mth.lerp`，不是角度插值）。 */
    fun lerp(progress: Double, from: Double, to: Double): Double =
        from + (to - from) * progress.coerceIn(0.0, 1.0)

    /** 把角度归一化到 (-180, 180]。 */
    fun wrap180(degrees: Double): Double {
        var d = degrees % 360.0
        if (d <= -180.0) d += 360.0
        if (d > 180.0) d -= 360.0
        return d
    }

    /**
     * 两个姿态之间的插值（原版 `tickMovementProgress` 的两段式）。
     *
     * 原版把一整趟移动分成两段：`progress < 0.5` 时从「上一个姿态」往「无目标（静止姿态）」收，
     * `progress ≥ 0.5` 时从「静止姿态」往「目标姿态」伸。这样换目标时手臂先回到中间姿态再伸出去，
     * 不会从一个点斜着穿过去。
     *
     * ## 底座角为什么用**全程** p
     *
     * 原版 `ArmBlockEntity.tickMovementProgress`（6.0.10 反编译 235-247 行）的语句顺序是：
     * ```
     * baseAngle.setValue(angleLerp(chasedPointProgress, previousBaseAngle,
     *                              target == NO_TARGET ? previousBaseAngle : target.baseAngle));
     * if (chasedPointProgress < 0.5f) { target = NO_TARGET; } else { previousTarget = NO_TARGET; }
     * ```
     * 也就是说「半程换源」发生在**三段角度之后**，底座的起点/终点是
     * `previousBaseAngle → 真实目标 baseAngle`，权重是全程 `chasedPointProgress`。
     *
     * 旧实现却在 `p < 0.5` 时把底座终点也换成 `previous.baseAngle`，
     * 于是底座在半程（`p = 0.5`）从「原地不动」突变成「已经走到目标」——
     * 这就是玩家看到的「走到一半突然跳一下」。底座不参与拆分，不要把它一起改。
     *
     * @param progress 本趟移动进度 0..1（[ArmCycle.progress]）
     * @param hasTarget 本趟是否有真实目标。原版用 `target == ArmAngleTarget.NO_TARGET` 判定，
     *   无目标时**底座角保持 `previous.baseAngle`**（只有三段角度回 [REST]）——
     *   底座不会因为「这一趟没有目标」而自己转回去。默认按「目标姿态是否就是 [REST]」判定，
     *   与现有调用方（无目标时传 [REST]）一致；需要精确区分时显式传。
     */
    fun interpolate(
        previous: ArmPose,
        target: ArmPose,
        progress: Double,
        hasTarget: Boolean = target != REST,
    ): ArmPose {
        val p = progress.coerceIn(0.0, 1.0)
        // 无目标时原版的 `target` 变量本身就是 `NO_TARGET`，所以三段角度的终点必然是 REST ——
        // 这里显式落成 REST，而不是「相信调用方传进来的 target 一定是 REST」。
        // （否则调用方一旦传 `hasTarget = false` + 一个过期目标，三段会朝那个过期目标伸出去。）
        val effective = if (hasTarget) target else REST
        val from = if (p < 0.5) previous else REST
        val to = if (p < 0.5) REST else effective
        // 原版：progress == 1 时直接用 1，否则取 progress % 0.5 × 2
        val t = if (p >= 1.0) 1.0 else (p % 0.5) * 2.0
        // 底座：全程 p、终点是真实目标；只有「本趟没有目标」时才停在 previous。
        val baseTo = if (hasTarget) target.baseAngle else previous.baseAngle
        return ArmPose(
            baseAngle = angleLerp(p, previous.baseAngle, baseTo),
            lowerArmAngle = lerp(t, from.lowerArmAngle, to.lowerArmAngle),
            upperArmAngle = lerp(t, from.upperArmAngle, to.upperArmAngle),
            headAngle = angleLerp(t, from.headAngle % 360.0, to.headAngle % 360.0),
        )
    }

    /**
     * 关节变换链里的一步：在**当前**坐标系里先平移再绕 X/Y 转。
     *
     * 之所以不直接返回四元数，是因为客户端 ItemDisplay 的 `Transformation` 是
     * `T · leftRotation · S · rightRotation`（左乘），而骨骼链是逐级右乘。
     * 这里保留「平移 + 单轴旋转」的原始形状，让 [ArmAnimator] 按需拼成
     * 「把某个部件的局部坐标搬到世界」的矩阵，纯数学部分因此可以在单测里验。
     */
    data class JointStep(val tx: Double, val ty: Double, val tz: Double, val rotateX: Double = 0.0, val rotateY: Double = 0.0)

    /** 底座：抬到方块中心上方 0.25 格，绕 Y 转 [ArmPose.baseAngle]。 */
    fun baseStep(pose: ArmPose) = JointStep(0.0, 0.25, 0.0, rotateY = pose.baseAngle)

    /** 下臂关节：上抬 0.125 格，绕 X 转 [ArmPose.lowerArmAngle]。 */
    fun lowerStep(pose: ArmPose) = JointStep(0.0, 0.125, 0.0, rotateX = pose.lowerArmAngle)

    /** 上臂关节：沿 -Z 走 0.875 格（下臂长），绕 X 转 `upperArmAngle - 180`。 */
    fun upperStep(pose: ArmPose) = JointStep(0.0, 0.0, -LOWER_ARM, rotateX = pose.upperArmAngle - 180.0)

    /** 末端关节：沿 -Z 走 0.9375 格（上臂长），绕 X 转 `headAngle - 45`。 */
    fun headStep(pose: ArmPose) = JointStep(0.0, 0.0, -UPPER_ARM, rotateX = pose.headAngle - 45.0)

    /** 完整链（底座 → 下臂 → 上臂 → 末端），顺序即原版叠加顺序。 */
    fun jointChain(pose: ArmPose): List<JointStep> = listOf(baseStep(pose), lowerStep(pose), upperStep(pose), headStep(pose))

    /**
     * 按 [jointChain] 把「末端（爪心）在方块坐标系里的落点」算出来（纯数学，供单测与调试）。
     *
     * 坐标口径与模型一致：原点 = 方块中心（模型 8px），x/y/z 单位格，y 向上。
     *
     * 合成方式必须是**逐级右乘**（`M ← M · T · R`），也就是每一段的平移都发生在
     * **上一段旋转之后**的坐标系里。把「已累积的位置向量」拿去旋转是错的：
     * 那等于让后面的关节去转前面已经摆好的部件，末端会跑到完全不相干的位置
     * （这正是单测里 `可达目标时末端落点落在目标附近` 抓到的问题）。
     *
     * @return 末端（爪心）相对方块中心的 (x, y, z)
     */
    fun endEffector(pose: ArmPose): Triple<Double, Double, Double> {
        val claw = partTransforms(pose).getValue(Part.CLAW)
        return Triple(claw.tx, claw.ty, claw.tz)
    }

    /**
     * 一个部件在方块坐标系里的累积变换（**数学层口径**）：`point_world = R · (point_model/16 - 0.5) + T`，
     * 也就是原版 `ArmRenderer` 逐级 `translate`/`rotate` 之后的落点。
     *
     * 这里给的是「原版怎么算」，**不是**「ItemDisplay 该怎么写」：
     * 要写成实体属性必须再过一次 [displayTransform]（它负责补偿客户端固定的 `R_y(180°)`）。
     * 直接把 `R`/`T` 塞进 `leftRotation`/`translation` 会让每个部件多转 180°——
     * 这是「长杆穿出底座、关节错位」的直接成因，也是最容易再犯的一处。
     */
    data class PartTransform(
        val m00: Double, val m01: Double, val m02: Double,
        val m10: Double, val m11: Double, val m12: Double,
        val m20: Double, val m21: Double, val m22: Double,
        val tx: Double, val ty: Double, val tz: Double,
    )

    /** 机械臂的五个可视部件（与原版 `AllPartialModels` 一一对应）。 */
    enum class Part {
        /** `ARM_BASE`：底座 + 关节 1，随 baseAngle 绕 Y 转。 */
        BASE,

        /** `ARM_LOWER_BODY`：下臂。 */
        LOWER,

        /** `ARM_UPPER_BODY`：上臂 + 关节 2。 */
        UPPER,

        /** `ARM_CLAW_BASE`：末端爪。 */
        CLAW,

        /** `ARM_COG`：底座底下那颗齿轮，绕 Y 自转。 */
        COG,
    }

    /**
     * 逐级累积 [jointChain]，返回每个部件的变换（顺序：BASE / LOWER / UPPER / CLAW）。
     *
     * 累积规则是**右乘**：`M ← M · T · R`，也就是每一段的平移都发生在上一段旋转之后的坐标系里。
     * （把「已累积的位置向量」拿去旋转是错的，那等于让后面的关节去转前面已经摆好的部件。）
     */
    fun partTransforms(pose: ArmPose): Map<Part, PartTransform> {
        var rot = Rotation3.identity()
        var tx = 0.0
        var ty = 0.0
        var tz = 0.0
        val out = LinkedHashMap<Part, PartTransform>(4)
        val steps = listOf(Part.BASE to baseStep(pose), Part.LOWER to lowerStep(pose), Part.UPPER to upperStep(pose), Part.CLAW to headStep(pose))
        for ((part, step) in steps) {
            // 平移：用当前旋转把该段的局部平移搬到世界，再累加
            tx += rot.m00 * step.tx + rot.m01 * step.ty + rot.m02 * step.tz
            ty += rot.m10 * step.tx + rot.m11 * step.ty + rot.m12 * step.tz
            tz += rot.m20 * step.tx + rot.m21 * step.ty + rot.m22 * step.tz
            // 旋转：M ← M · R
            rot = rot.times(rotationOf(step))
            out[part] = PartTransform(
                rot.m00, rot.m01, rot.m02,
                rot.m10, rot.m11, rot.m12,
                rot.m20, rot.m21, rot.m22,
                tx, ty, tz,
            )
        }
        return out
    }

    /**
     * 底座齿轮的变换：不参与关节链，只绕 Y 自转 [angleDegrees]。
     *
     * 原版 `ArmRenderer.getRotatedModel` 返回 `ARM_COG`，交给
     * `KineticBlockEntityRenderer` 按方块空间旋转 —— 齿轮几何已经是 0..16 方块空间
     * （见 `tools/gen_arm_parts.py`），所以这里只有旋转、没有平移。
     */
    fun cogTransform(angleDegrees: Double): PartTransform {
        val r = Rotation3.rotateY(angleDegrees)
        return PartTransform(r.m00, r.m01, r.m02, r.m10, r.m11, r.m12, r.m20, r.m21, r.m22, 0.0, 0.0, 0.0)
    }

    /**
     * ItemDisplay 的**平移量**：就是关节的 [PartTransform.tx] / [PartTransform.ty] / [PartTransform.tz]，一格都不减。
     *
     * ## 为什么不再减 `R · (0.5, 0.5, 0.5)`
     *
     * 旧实现认为「模型是 0..16 像素、实体渲染从实体位置起算，所以要减半格」。这条推导漏掉了
     * 客户端自己已经做过的那一次居中：
     *
     * - 本类把五个部件统一用 `ItemDisplayTransform.NONE` 渲染（见 `ArmAnimator` 的 `DisplayLook`）；
     * - `NONE` 走 `ItemTransform.NO_TRANSFORM`，渲染前会 `PoseStack.translate(-0.5, -0.5, -0.5)`，
     *   于是模型 0..16 像素正好映射到**实体位置 ± 0.5 格**、模型像素 8 = 实体位置。
     *   同一个口径在本项目里已经用了很久并单测钉住：见 `SpinLayerDisplay` 的
     *   「几何口径」注释（`rotation/display/SpinLayerDisplay.kt` 106-121 行）与
     *   `SpinLayerDisplay.entityCenter/modelPixelToBlockOffset`，那里 0..16 模型的
     *   `renderTranslation` 明确是 `(0,0,0)`、实体放在方块中心。
     * - 而 `tools/gen_arm_parts.py`（20-23 行）正是**为了对齐这次客户端居中**才把原版 partial
     *   整体 +8 像素换到 0..16 空间。
     *
     * 所以「模型 +8 像素」与「客户端 -0.5 格」是同一件事的两半，已经互相抵消；
     * 再减一次 `R · 0.5` 就是**重复居中**，玩家看到的是整台臂沿底座当前朝向偏一格
     * （减两次半格），并且偏移随 `baseAngle` 一起转 —— 也就是「手臂绕着方块角打转、齿轮压进底座」。
     *
     * @see displayTransform
     */
    fun displayTranslation(t: PartTransform): Triple<Double, Double, Double> = Triple(t.tx, t.ty, t.tz)

    /**
     * 数学层的 [PartTransform] → **实体层能直接写进 `Transformation.leftRotation` / `translation`** 的变换。
     *
     * ## 两处必须做的换算（缺一个都会看到手臂错位/穿插）
     *
     * 1. **平移就是关节 T**（见 [displayTranslation]，不再减半格）。
     * 2. **补偿客户端对物品模型无条件做的固定 Y 轴翻转**：26.3 的
     *    `DisplayRenderer$ItemDisplayRenderer.submitInner`（反编译
     *    `.tmp_variant/dec4/.../DisplayRenderer.java` 288 行）在提交物品模型前，
     *    对**任何** ItemDisplay 都执行 `poseStack.rotate(Axis.YP, (float)Math.PI)`。
     *
     * 客户端的完整式子是（公告板 FIXED、实体 yaw/pitch = 0 时朝向为单位阵）：
     * ```
     * point = entityPos + translation + leftRotation · scale · rightRotation · R_y(180°) · (px/16 − 0.5)
     * ```
     * 我们想要的（原版 `ArmRenderer` 的结果）是：
     * ```
     * point = entityPos + T + R_arm · (px/16 − 0.5)
     * ```
     * 于是令 `leftRotation = R_arm · R_y(180°)`（`scale = 1`、`rightRotation` 为单位四元数），
     * 中间那一项 `R_y(180°) · R_y(180°)` 抵消，逐字得到原版结果。
     *
     * ## 乘法顺序（不是 `R_y(180°) · R_arm`）
     *
     * 翻转发生在**模型自己的坐标系**里（它是最靠近顶点的那一次旋转），所以只能**右乘**。
     * 左乘等于「先在世界里把整台臂转 180°、再按关节角弯」，X 轴的两个关节（下臂 135°、上臂 −180°）
     * 会被一起镜像成 −θ。用模型自身的非对称端点可以钉死这一点 ——
     * 五个部件的 X 跨度都以 8 像素为中心对称，但 Z 跨度**只朝负方向**：
     *
     * | 部件 | 模型 json 的 Z 跨度（0..16 像素） | 相对中心 |
     * |---|---|---|
     * | `lower_body_part` | −7 .. +9 | −15 .. +1 像素 |
     * | `upper_body_part`（长杆） | −7 .. +8 | −15 .. 0 像素 |
     * | `claw_base_part` | +2 .. +5 | −6 .. −3 像素 |
     *
     * 右乘 `R_y(180°)` 把 `z → −z` 抵掉后，杆身仍指向关节链前进的 −Z（下一关节在 `translate(0,0,−0.875)`），
     * 杆端才会与下一个关节闭合；左乘则会得到「杆身朝 +Z、关节朝 −Z」的自相矛盾结果，
     * 正是截图里长杆穿出底座、关节错位的样子。单测 `ArmAnimatorMathTest` 用
     * 「相邻杆端闭合」把这条顺序钉住。
     *
     * `R_y(180°) = diag(−1, 1, −1)`，所以右乘它等价于**把旋转矩阵的第 0、2 列取反**（下面的实现）。
     */
    fun displayTransform(t: PartTransform): PartTransform = PartTransform(
        -t.m00, t.m01, -t.m02,
        -t.m10, t.m11, -t.m12,
        -t.m20, t.m21, -t.m22,
        t.tx, t.ty, t.tz,
    )

    /** 单步的旋转矩阵（行主序 3×3；先绕 X 再绕 Y，与 [JointStep] 的字段顺序一致）。 */
    private fun rotationOf(step: JointStep): Rotation3 {
        var m = Rotation3.identity()
        if (step.rotateX != 0.0) m = m.times(Rotation3.rotateX(step.rotateX))
        if (step.rotateY != 0.0) m = m.times(Rotation3.rotateY(step.rotateY))
        return m
    }

    /** 行主序 3×3 旋转矩阵（只在本对象内部用于合成关节链）。 */
    private data class Rotation3(
        val m00: Double, val m01: Double, val m02: Double,
        val m10: Double, val m11: Double, val m12: Double,
        val m20: Double, val m21: Double, val m22: Double,
    ) {
        operator fun times(o: Rotation3) = Rotation3(
            m00 * o.m00 + m01 * o.m10 + m02 * o.m20,
            m00 * o.m01 + m01 * o.m11 + m02 * o.m21,
            m00 * o.m02 + m01 * o.m12 + m02 * o.m22,
            m10 * o.m00 + m11 * o.m10 + m12 * o.m20,
            m10 * o.m01 + m11 * o.m11 + m12 * o.m21,
            m10 * o.m02 + m11 * o.m12 + m12 * o.m22,
            m20 * o.m00 + m21 * o.m10 + m22 * o.m20,
            m20 * o.m01 + m21 * o.m11 + m22 * o.m21,
            m20 * o.m02 + m21 * o.m12 + m22 * o.m22,
        )

        /** 解构由 data class 自动生成的 component1..component9 提供（顺序 = 构造参数顺序）。 */

        companion object {
            fun identity() = Rotation3(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

            fun rotateX(degrees: Double): Rotation3 {
                val a = Math.toRadians(degrees)
                val c = cos(a)
                val s = sin(a)
                return Rotation3(1.0, 0.0, 0.0, 0.0, c, -s, 0.0, s, c)
            }

            fun rotateY(degrees: Double): Rotation3 {
                val a = Math.toRadians(degrees)
                val c = cos(a)
                val s = sin(a)
                return Rotation3(c, 0.0, s, 0.0, 1.0, 0.0, -s, 0.0, c)
            }
        }
    }

    /**
     * 转速 → 本 tick 的底座齿轮角增量（度）。
     *
     * Create 的 1 RPM = 每秒 1 圈 → 每 tick 6° × rpm / 20 = 0.3 × rpm（与
     * `SpinLayerDisplay.DEGREES_PER_TICK_PER_RPM` 同口径）。
     */
    fun cogDegreesPerTick(rpm: Double): Double = 0.3 * rpm

    /** 静止时是否该收回到 [REST]（停转 / 无目标）。 */
    fun isResting(pose: ArmPose, tolerance: Double = 0.5): Boolean =
        abs(wrap180(pose.lowerArmAngle - REST.lowerArmAngle)) <= tolerance &&
            abs(wrap180(pose.upperArmAngle - REST.upperArmAngle)) <= tolerance &&
            abs(wrap180(pose.headAngle - REST.headAngle)) <= tolerance
}
