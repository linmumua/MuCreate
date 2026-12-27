package com.linmumua.mucreate.machine.logistics

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 机械臂动画的数值回归测试（矩阵 → 四元数、齿轮角累加、部件变换、客户端链路）。
 *
 * 锁定的业务结果：
 * - 写进 ItemDisplay 的四元数必须**等价于**关节链给出的旋转矩阵 —— 这里用「把同一向量分别
 *   用矩阵和四元数转一次，结果必须相同」来验，比逐个比对分量更能抓到符号错误
 *   （符号错了手臂会朝镜像方向转，肉眼很难判断是哪一步）；
 * - 底座齿轮停转时不累加、反转取负；
 * - 每个部件的累积变换必须是**逐级右乘**：底座的平移不能被末端关节的旋转带走；
 * - **客户端链路（`-0.5` 居中 + 固定 `R_y(180°)`）算出来的落点 == 原版 `ArmRenderer` 的落点**，
 *   并且相邻杆端闭合。旧版这里有两条互相抵消的错误预言机（预言机里漏了客户端居中，
 *   实现里多减了一次 `R·0.5`），测试绿而画面偏一格，所以现在两条链路各写一遍互相证伪。
 *
 * @author linmumua
 */
class ArmAnimatorMathTest {

    /** 用四元数旋转一个向量（v' = q · v · q⁻¹ 的展开式）。 */
    private fun rotate(q: org.joml.Quaternionf, x: Double, y: Double, z: Double): Triple<Double, Double, Double> {
        val qx = q.x.toDouble(); val qy = q.y.toDouble(); val qz = q.z.toDouble(); val qw = q.w.toDouble()
        // t = 2 · (q_vec × v)
        val tx = 2.0 * (qy * z - qz * y)
        val ty = 2.0 * (qz * x - qx * z)
        val tz = 2.0 * (qx * y - qy * x)
        // v' = v + qw·t + q_vec × t
        return Triple(
            x + qw * tx + (qy * tz - qz * ty),
            y + qw * ty + (qz * tx - qx * tz),
            z + qw * tz + (qx * ty - qy * tx),
        )
    }

    private fun assertSameRotation(t: ArmPoseMath.PartTransform, x: Double, y: Double, z: Double, tag: String) {
        val q = ArmAnimator.quaternionOf(t)
        val (qx, qy, qz) = rotate(q, x, y, z)
        val mx = t.m00 * x + t.m01 * y + t.m02 * z
        val my = t.m10 * x + t.m11 * y + t.m12 * z
        val mz = t.m20 * x + t.m21 * y + t.m22 * z
        assertTrue(abs(qx - mx) < 1e-5 && abs(qy - my) < 1e-5 && abs(qz - mz) < 1e-5, "$tag：四元数与矩阵不一致")
    }

    @Test
    fun `四元数与关节矩阵等价`() {
        // 取几个姿态：静止、指向 +X、指向 -Z、带竖直分量的目标
        val poses = listOf(
            ArmPoseMath.REST,
            ArmPoseMath.solve(0, 64, 0, 3, 64, 0),
            ArmPoseMath.solve(0, 64, 0, 0, 64, -3),
            ArmPoseMath.solve(0, 64, 0, 2, 66, 1),
        )
        for (pose in poses) {
            val parts = ArmPoseMath.partTransforms(pose)
            for ((part, t) in parts) {
                assertSameRotation(t, 1.0, 0.0, 0.0, "${part.name} 的 X 轴")
                assertSameRotation(t, 0.0, 1.0, 0.0, "${part.name} 的 Y 轴")
                assertSameRotation(t, 0.0, 0.0, 1.0, "${part.name} 的 Z 轴")
            }
            assertSameRotation(ArmPoseMath.cogTransform(pose.baseAngle), 1.0, 0.0, 0.0, "齿轮")
        }
    }

    @Test
    fun `静止姿态的底座变换只有上抬没有旋转`() {
        val base = ArmPoseMath.partTransforms(ArmPoseMath.REST).getValue(ArmPoseMath.Part.BASE)
        assertEquals(1.0, base.m00, 1e-9)
        assertEquals(1.0, base.m11, 1e-9)
        assertEquals(1.0, base.m22, 1e-9)
        assertEquals(0.0, base.tx, 1e-9)
        assertEquals(0.25, base.ty, 1e-9)
        assertEquals(0.0, base.tz, 1e-9)
    }

    @Test
    fun `底座齿轮只有旋转没有平移`() {
        val cog = ArmPoseMath.cogTransform(90.0)
        assertEquals(0.0, cog.tx, 1e-12)
        assertEquals(0.0, cog.ty, 1e-12)
        assertEquals(0.0, cog.tz, 1e-12)
        // 绕 Y 转 90°：+X 轴转到 -Z（右手系：R·(1,0,0) = (cos, 0, -sin) = (0,0,-1)）
        assertEquals(0.0, cog.m00, 1e-9)
        assertEquals(-1.0, cog.m20, 1e-9)
        // 转 180°：+X 轴转到 -X
        val half = ArmPoseMath.cogTransform(180.0)
        assertEquals(-1.0, half.m00, 1e-9)
        assertEquals(0.0, half.m20, 1e-9)
    }

    @Test
    fun `齿轮角累加停转不加 反转取负`() {
        assertEquals(0.0, ArmAnimator.advanceCog(0.0, 0.0, 2))
        assertEquals(100.0, ArmAnimator.advanceCog(100.0, 0.0, 2))
        // 10 RPM：每 tick 3°，两 tick 6°
        assertEquals(6.0, ArmAnimator.advanceCog(0.0, 10.0, 2), 1e-9)
        // 反转
        assertEquals(-6.0, ArmAnimator.advanceCog(0.0, -10.0, 2), 1e-9)
        // 非正 tick 数不推进
        assertEquals(5.0, ArmAnimator.advanceCog(5.0, 10.0, 0))
    }

    @Test
    fun `部件变换是逐级右乘 末端在可达目标附近`() {
        val pose = ArmPoseMath.solve(0, 64, 0, 1, 64, 0)
        val claw = ArmPoseMath.partTransforms(pose).getValue(ArmPoseMath.Part.CLAW)
        val (x, y, z) = ArmPoseMath.endEffector(pose)
        // endEffector 必须与 CLAW 的平移一致（两处不能各算一套）
        assertEquals(claw.tx, x, 1e-12)
        assertEquals(claw.ty, y, 1e-12)
        assertEquals(claw.tz, z, 1e-12)
        val dist = Math.sqrt((x - 1.0) * (x - 1.0) + (y - 0.5) * (y - 0.5) + z * z)
        assertTrue(dist < 0.35, "末端应落在目标附近，实际偏差 $dist")
    }

    @Test
    fun `停转且静止时手臂不再发包`() {
        // 该判定写在 ArmAnimator.update 里：rpm = 0 且姿态已是静止 → 直接返回。
        // 这里钉住它依赖的两个纯函数，改动任一个都会让「停转后每 tick 都重写实体」复活。
        assertTrue(ArmPoseMath.isResting(ArmPoseMath.REST))
        assertEquals(0.0, ArmAnimator.advanceCog(0.0, 0.0, 2))
    }

    /**
     * **客户端真实链路**：把模型像素顶点算成「相对方块中心」的落点。
     *
     * 26.3 的 `DisplayRenderer$ItemDisplayRenderer` 做两件我们管不了的事：
     * 1. `ItemDisplayTransform.NONE` → `ItemTransform.NO_TRANSFORM` 先
     *    `translate(-0.5,-0.5,-0.5)`，所以 0..16 像素映射到**实体位置 ± 0.5 格**
     *    （与 `SpinLayerDisplay` 106-121 行同一口径）；
     * 2. `submitInner` 对**任何** ItemDisplay 物品模型**无条件**
     *    `poseStack.rotate(Axis.YP, (float)Math.PI)`（反编译
     *    `.tmp_variant/dec4/.../DisplayRenderer.java` 288 行）。
     *
     * 于是客户端算的是
     * `entityPos + translation + leftRotation · scale · rightRotation · R_y(180°) · (px/16 − 0.5)`。
     * 这里逐字照抄，**不**假设我们的 `displayTransform` 是对的 ——
     * 它正是被测对象。
     */
    private fun clientPoint(
        t: ArmPoseMath.PartTransform,
        px: Double,
        py: Double,
        pz: Double,
    ): Triple<Double, Double, Double> {
        val d = ArmPoseMath.displayTransform(t)
        // 客户端先居中（0..16 px → ±0.5 格）
        val mx = px / 16.0 - 0.5
        val my = py / 16.0 - 0.5
        val mz = pz / 16.0 - 0.5
        // 再无条件绕 Y 转 180°：x → -x、z → -z
        val fx = -mx
        val fz = -mz
        return Triple(
            d.tx + d.m00 * fx + d.m01 * my + d.m02 * fz,
            d.ty + d.m10 * fx + d.m11 * my + d.m12 * fz,
            d.tz + d.m20 * fx + d.m21 * my + d.m22 * fz,
        )
    }

    /**
     * **原版 `ArmRenderer` 的变换链**（6.0.10 反编译 171-189 行），逐步作用到顶点上。
     *
     * 刻意不复用 [ArmPoseMath.partTransforms] 的「前向累积 `T += R·t`」写法：
     * 这里按 PoseStack 的语义**从该部件自己的关节往外逐级应用**（`v ← R_i·v + t_i`），
     * 两种实现互相独立，才能互相证伪 —— 否则同一个符号/顺序错误会在两边一起出现，测试永远绿。
     */
    private fun vanillaPoint(
        pose: ArmPoseMath.ArmPose,
        part: ArmPoseMath.Part,
        px: Double,
        py: Double,
        pz: Double,
    ): Triple<Double, Double, Double> {
        // 每段 = (平移, 旋转角)，调用顺序与 `translate` 然后 `rotate` 一致（矩阵是 T·R）
        val chain = listOf(
            // transformBase：translate(0, 0.25, 0) + rotateY(baseAngle)
            Triple(0.0, 0.25, 0.0) to pose.baseAngle,
            // transformLowerArm：translate(0, 0.125, 0) + rotateX(lowerArmAngle + 135)
            // renderSafe 传进来的是 be.lowerArmAngle − 135，抵消后即 pose.lowerArmAngle
            Triple(0.0, 0.125, 0.0) to pose.lowerArmAngle,
            // transformUpperArm：translate(0, 0, −0.875) + rotateX(upperArmAngle − 90)
            // 传进来是 be.upperArmAngle − 90，再 −90 ⇒ 以 ArmAngleTarget 口径是 −180
            Triple(0.0, 0.0, -ArmPoseMath.LOWER_ARM) to (pose.upperArmAngle - 180.0),
            // transformHead：translate(0, 0, −0.9375) + rotateX(headAngle − 45)
            Triple(0.0, 0.0, -ArmPoseMath.UPPER_ARM) to (pose.headAngle - 45.0),
        )
        val index = when (part) {
            ArmPoseMath.Part.BASE -> 0
            ArmPoseMath.Part.LOWER -> 1
            ArmPoseMath.Part.UPPER -> 2
            ArmPoseMath.Part.CLAW, ArmPoseMath.Part.COG -> 3
        }
        // 模型像素 0..16 → 以方块中心为原点、单位格
        var x = (px - 8.0) / 16.0
        var y = (py - 8.0) / 16.0
        var z = (pz - 8.0) / 16.0
        // PoseStack 语义：该部件的矩阵是 S0·S1·…·S_i，作用到顶点时**内侧先算**，
        // 每一段的动作是 `v ← R_i·v + t_i`（先转，再叠加平移 → 对应矩阵 T·R）。
        for (i in index downTo 0) {
            val (t, deg) = chain[i]
            val a = Math.toRadians(deg)
            val c = kotlin.math.cos(a)
            val s = kotlin.math.sin(a)
            if (i == 0) {
                val nx = x * c + z * s
                val nz = -x * s + z * c
                x = nx
                z = nz
            } else {
                val ny = y * c - z * s
                val nz = y * s + z * c
                y = ny
                z = nz
            }
            x += t.first
            y += t.second
            z += t.third
        }
        return Triple(x, y, z)
    }

    /** 原版底座齿轮：`getRotatedModel` 只在方块空间里绕方块中心竖轴自转，没有平移。 */
    private fun vanillaCogPoint(
        angleDegrees: Double,
        px: Double,
        py: Double,
        pz: Double,
    ): Triple<Double, Double, Double> {
        val a = Math.toRadians(angleDegrees)
        val c = kotlin.math.cos(a)
        val s = kotlin.math.sin(a)
        val x = (px - 8.0) / 16.0
        val y = (py - 8.0) / 16.0
        val z = (pz - 8.0) / 16.0
        return Triple(x * c + z * s, y, -x * s + z * c)
    }

    private fun assertClose(
        actual: Triple<Double, Double, Double>,
        expected: Triple<Double, Double, Double>,
        tag: String,
        eps: Double = 1e-6,
    ) {
        assertTrue(
            abs(actual.first - expected.first) < eps &&
                abs(actual.second - expected.second) < eps &&
                abs(actual.third - expected.third) < eps,
            "$tag：期望 ($expected)，实际 ($actual)",
        )
    }

    /** 各部件模型 json 的真实端点（`craftengine/.../models/block/mechanical_arm` 下的各 `.json`）。 */
    private val modelEndpoints = listOf(
        // base_part.json：Joint 1 的 [3,6,3]..[13,10,13]、铜板 [5,10,4]..[11,13,12]
        Triple(3.0, 6.0, 3.0) to Triple(13.0, 10.0, 13.0),
        Triple(5.0, 10.0, 4.0) to Triple(11.0, 13.0, 12.0),
        // lower_body_part.json：Arm 1 的 [6.5,5.5,−7]..[9.5,10.5,9]（Z 全在负半边 → 非对称端点）
        Triple(6.5, 5.5, -7.0) to Triple(9.5, 10.5, 9.0),
        // upper_body_part.json：长杆 [4.5,6,−7]..[11.5,10,8]
        Triple(4.5, 6.0, -7.0) to Triple(11.5, 10.0, 8.0),
        // claw_base_part.json：夹爪 [7,3.5,2]..[9,12.5,4]
        Triple(7.0, 3.5, 2.0) to Triple(9.0, 12.5, 4.0),
    )

    /**
     * 业务结果：**客户端按我们的 Transformation 算出来的落点，必须等于原版 `ArmRenderer` 的落点**。
     *
     * 这是整组几何修正的总闸门 —— 它同时钉住三件事：
     * - 平移就是关节 T（没有重复减半格 ⇒ 不会整台臂偏一格）；
     * - 客户端固定的 `R_y(180°)` 被**右乘**补偿掉（左乘会把上下臂的 X 转角镜像成 −θ）；
     * - 关节链本身没被改坏。
     *
     * 用模型自身的真实端点（Z 只朝负方向、非对称）取样，所以任何一次「镜像」都藏不住。
     */
    @Test
    fun `客户端链路与原版 ArmRenderer 逐点一致`() {
        val poses = listOf(
            ArmPoseMath.REST,
            ArmPoseMath.solve(0, 64, 0, 3, 64, 0),
            ArmPoseMath.solve(0, 64, 0, 0, 64, -3),
            ArmPoseMath.solve(0, 64, 0, 2, 66, 1),
        )
        for (pose in poses) {
            val transforms = ArmPoseMath.partTransforms(pose)
            for (part in listOf(ArmPoseMath.Part.BASE, ArmPoseMath.Part.LOWER, ArmPoseMath.Part.UPPER, ArmPoseMath.Part.CLAW)) {
                val t = transforms.getValue(part)
                for ((from, to) in modelEndpoints) {
                    for (point in listOf(from, to)) {
                        assertClose(
                            clientPoint(t, point.first, point.second, point.third),
                            vanillaPoint(pose, part, point.first, point.second, point.third),
                            "${part.name} 顶点 $point",
                        )
                    }
                }
            }
            // 底座齿轮：几何中心 (8,8,8)，绕方块中心竖轴自转
            val cog = ArmPoseMath.cogTransform(pose.baseAngle)
            for (point in modelEndpoints.flatMap { listOf(it.first, it.second) }) {
                assertClose(
                    clientPoint(cog, point.first, point.second, point.third),
                    vanillaCogPoint(pose.baseAngle, point.first, point.second, point.third),
                    "COG 顶点 $point",
                )
            }
        }
    }

    /** 平移就是关节 T：**不再额外减 R·0.5**（重复居中会让整台臂沿底座朝向偏一格）。 */
    @Test
    fun `平移就是关节 T 不再重复减半格`() {
        val base = ArmPoseMath.partTransforms(ArmPoseMath.REST).getValue(ArmPoseMath.Part.BASE)
        val d = ArmPoseMath.displayTransform(base)
        assertEquals(base.tx, d.tx, 1e-12)
        assertEquals(base.ty, d.ty, 1e-12)
        assertEquals(base.tz, d.tz, 1e-12)
        // REST 时 baseAngle = 0（底座旋转是单位阵），补偿只在旋转上：绕 Y 转 180° 把第 0、2 列取反
        assertEquals(-1.0, d.m00, 1e-12)
        assertEquals(0.0, d.m01, 1e-12)
        assertEquals(0.0, d.m02, 1e-12)
        assertEquals(1.0, d.m11, 1e-12)
        assertEquals(-1.0, d.m22, 1e-12)
        // 齿轮：平移恒为 0（模型本来就在方块空间），旋转同样补偿翻转
        val cog = ArmPoseMath.displayTransform(ArmPoseMath.cogTransform(0.0))
        assertEquals(0.0, cog.tx, 1e-12)
        assertEquals(0.0, cog.ty, 1e-12)
        assertEquals(0.0, cog.tz, 1e-12)
        assertEquals(-1.0, cog.m00, 1e-12)
        assertEquals(-1.0, cog.m22, 1e-12)
    }

    /** 模型的方块中心 (8,8,8) 必须落在关节链给出的平移 T 上（客户端链路下）。 */
    @Test
    fun `模型方块中心必须落在关节链给出的平移上`() {
        val poses = listOf(
            ArmPoseMath.REST,
            ArmPoseMath.solve(0, 64, 0, 3, 64, 2),
            ArmPoseMath.solve(0, 64, 0, -2, 65, 0),
        )
        for (pose in poses) {
            val transforms = ArmPoseMath.partTransforms(pose)
            for ((part, t) in transforms) {
                assertClose(
                    clientPoint(t, 8.0, 8.0, 8.0),
                    Triple(t.tx, t.ty, t.tz),
                    "$part 的模型中心",
                )
            }
            // 齿轮几何中心就在 (8,8,8) → 落在方块中心
            assertClose(
                clientPoint(ArmPoseMath.cogTransform(pose.baseAngle), 8.0, 8.0, 8.0),
                Triple(0.0, 0.0, 0.0),
                "齿轮中心",
            )
        }
    }

    /**
     * 业务结果：**相邻杆端必须闭合** —— 上一段的杆梢与下一段的关节落在同一点。
     *
     * 三条接缝都按**模型 json 的真实像素**取样，而且走完整客户端链路：
     * - `base` 顶面中心 (8,10,8) ↔ 下臂关节（`translate(0,0.125,0)`）；
     * - `lower_body` 肘部 (8,8,−6)（−0.875 格） ↔ 上臂关节；
     * - `upper_body` 腕部 (8,8,−7)（−0.9375 格） ↔ 末端爪关节。
     *
     * 只要「客户端固定 Y 翻转」被漏补或被左乘，长杆就会朝 +Z 伸出去（截图里的穿插），
     * 这三条断言会立刻失败。
     */
    @Test
    fun `相邻杆端闭合`() {
        val poses = listOf(
            ArmPoseMath.REST,
            ArmPoseMath.solve(0, 64, 0, 3, 64, 1),
            ArmPoseMath.solve(0, 64, 0, -2, 63, 2),
        )
        for (pose in poses) {
            val t = ArmPoseMath.partTransforms(pose)
            val base = t.getValue(ArmPoseMath.Part.BASE)
            val lower = t.getValue(ArmPoseMath.Part.LOWER)
            val upper = t.getValue(ArmPoseMath.Part.UPPER)
            val claw = t.getValue(ArmPoseMath.Part.CLAW)

            assertClose(clientPoint(base, 8.0, 10.0, 8.0), Triple(lower.tx, lower.ty, lower.tz), "底座顶面 ↔ 下臂关节")
            assertClose(clientPoint(lower, 8.0, 8.0, -6.0), Triple(upper.tx, upper.ty, upper.tz), "下臂肘部 ↔ 上臂关节")
            assertClose(clientPoint(upper, 8.0, 8.0, -7.0), Triple(claw.tx, claw.ty, claw.tz), "上臂腕部 ↔ 末端爪关节")
        }
    }
}
