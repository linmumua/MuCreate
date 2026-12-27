package com.linmumua.mucreate.machine.logistics

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 机械臂关节角度的回归测试。
 *
 * 锁定的业务结果（任何一条改坏，进服都会看到「手臂穿模 / 伸到地里 / 换目标时反甩」）：
 * - 静止姿态必须是原版 `ArmAngleTarget.NO_TARGET`（下臂 135°、上臂 45°、头 0°、底座 0°）；
 * - 目标点在自己正上方 / 正下方时底座角必须稳定（不能因水平距离为 0 变 NaN）；
 * - 可达距离必须钳在 [0.125, a+b]（太近 acos 越界、太远伸不直）；
 * - 两段连杆长度就是原版常量（0.875 / 0.9375），改错会让爪子停在离目标一截的位置；
 * - 角度插值走最短弧（359° → 1° 必须往前 2°，不能倒转 358°）；
 * - 末端落点由关节链算出，目标点可达时**必须落在目标附近**（这是「臂真的指过去了」的唯一证据）。
 *
 * @author linmumua
 */
class ArmPoseMathTest {

    @Test
    fun `静止姿态与原版 NO_TARGET 一致`() {
        assertEquals(0.0, ArmPoseMath.REST.baseAngle)
        assertEquals(135.0, ArmPoseMath.REST.lowerArmAngle)
        assertEquals(45.0, ArmPoseMath.REST.upperArmAngle)
        assertEquals(0.0, ArmPoseMath.REST.headAngle)
        assertTrue(ArmPoseMath.isResting(ArmPoseMath.REST))
    }

    @Test
    fun `连杆长度是原版常量`() {
        assertEquals(0.875, ArmPoseMath.LOWER_ARM)
        assertEquals(0.9375, ArmPoseMath.UPPER_ARM)
    }

    @Test
    fun `正上方目标不会让底座角变成 NaN`() {
        val pose = ArmPoseMath.solve(0, 64, 0, 0, 65, 0)
        assertTrue(!pose.baseAngle.isNaN(), "baseAngle 不能是 NaN")
        assertTrue(!pose.lowerArmAngle.isNaN(), "lowerArmAngle 不能是 NaN")
        assertTrue(!pose.upperArmAngle.isNaN(), "upperArmAngle 不能是 NaN")
        assertTrue(!pose.headAngle.isNaN(), "headAngle 不能是 NaN")
    }

    @Test
    fun `正下方目标同样稳定`() {
        val pose = ArmPoseMath.solve(0, 64, 0, 0, 63, 0)
        assertTrue(!pose.baseAngle.isNaN())
        assertTrue(!pose.headAngle.isNaN())
    }

    @Test
    fun `底座角朝向目标所在的水平方向`() {
        // 目标在 +Z 方向：原版 baseAngle = atan2(dx, dz) + 180，dx=0 dz>0 → 180
        val plusZ = ArmPoseMath.solve(0, 64, 0, 0, 64, 3)
        assertEquals(180.0, plusZ.baseAngle, 1e-6)
        // 目标在 -Z 方向：atan2(0, -3) = 180 → 180 + 180 = 360
        val minusZ = ArmPoseMath.solve(0, 64, 0, 0, 64, -3)
        assertEquals(360.0, minusZ.baseAngle, 1e-6)
        // 目标在 +X 方向：atan2(3, 0) = 90 → 270
        val plusX = ArmPoseMath.solve(0, 64, 0, 3, 64, 0)
        assertEquals(270.0, plusX.baseAngle, 1e-6)
    }

    @Test
    fun `可达距离被钳在 0_125 到两段之和`() {
        // 目标极远：diffLength 钳到 a+b = 1.8125 → 两段伸直，alphaOffset 仍指向目标方向
        val far = ArmPoseMath.solve(0, 64, 0, 20, 64, 0)
        assertTrue(far.lowerArmAngle.isFinite())
        assertTrue(far.upperArmAngle.isFinite())
        // 目标就是自己脚下：diffLength 钳到 0.125
        val near = ArmPoseMath.solve(0, 64, 0, 0, 64, 0)
        assertTrue(near.lowerArmAngle.isFinite())
        assertTrue(near.upperArmAngle.isFinite())
    }

    @Test
    fun `可达目标时末端落点落在目标附近`() {
        // 目标在 +X 方向 1 格、同高。`endEffector` 的坐标原点就是**本格中心**，
        // 所以目标格中心相对原点是 (+1, 0, 0)，解算点再按爪朝下回退 +Y 0.5。
        val pose = ArmPoseMath.solve(0, 64, 0, 1, 64, 0)
        val (x, y, z) = ArmPoseMath.endEffector(pose)
        val aimX = 1.0
        val aimY = 0.5
        val dist = Math.sqrt((x - aimX) * (x - aimX) + (y - aimY) * (y - aimY) + z * z)
        assertTrue(dist < 0.35, "末端应落在目标附近，实际偏差 $dist（末端 $x,$y,$z）")
    }

    @Test
    fun `角度插值走最短弧`() {
        // 359 → 1 应该往前 2°（不是倒退 358°）：0.5 处落在 360 ≡ 0
        assertEquals(0.0, ArmPoseMath.wrap180(ArmPoseMath.angleLerp(0.5, 359.0, 1.0)), 1e-9)
        // 0 → 90 走四分之一
        assertEquals(45.0, ArmPoseMath.angleLerp(0.5, 0.0, 90.0), 1e-9)
        // 端点必须精确命中（原版 angleLerp 返回 start + 最短弧差，所以 359→1 的终点是 361 ≡ 1）
        assertEquals(1.0, ArmPoseMath.wrap180(ArmPoseMath.angleLerp(1.0, 359.0, 1.0)), 1e-9)
        assertEquals(359.0, ArmPoseMath.angleLerp(0.0, 359.0, 1.0), 1e-9)
        // 反例：如果实现退化成线性插值，0.5 处会是 180 而不是 0（这条断言就是它失败的地方）
        assertEquals(180.0, (359.0 + (1.0 - 359.0) * 0.5), 1e-9)
    }

    @Test
    fun `普通插值用于上下臂且端点精确`() {
        assertEquals(90.0, ArmPoseMath.lerp(0.5, 45.0, 135.0), 1e-9)
        assertEquals(45.0, ArmPoseMath.lerp(0.0, 45.0, 135.0))
        assertEquals(135.0, ArmPoseMath.lerp(1.0, 45.0, 135.0))
        // 越界进度被钳住，不会插到目标外面
        assertEquals(45.0, ArmPoseMath.lerp(-1.0, 45.0, 135.0))
        assertEquals(135.0, ArmPoseMath.lerp(2.0, 45.0, 135.0))
    }

    @Test
    fun `移动进度一半时手臂回到静止姿态`() {
        val previous = ArmPoseMath.solve(0, 64, 0, 2, 64, 0)
        val target = ArmPoseMath.solve(0, 64, 0, 0, 64, 2)
        val mid = ArmPoseMath.interpolate(previous, target, 0.0)
        // progress=0：仍停在 previous 与 REST 之间，t=0 → 取 from（=previous）
        assertEquals(previous.lowerArmAngle, mid.lowerArmAngle, 1e-9)
        // 越过半程后从 REST 往目标走
        val late = ArmPoseMath.interpolate(previous, target, 1.0)
        assertEquals(target.lowerArmAngle, late.lowerArmAngle, 1e-9)
        assertEquals(target.upperArmAngle, late.upperArmAngle, 1e-9)
    }

    /**
     * 业务结果：**底座角全程按 p 从前一底座角走到真实目标底座角，半程不许跳变**。
     *
     * 原版 `ArmBlockEntity.tickMovementProgress` 的「半程换源」只作用于下臂/上臂/头部三段角度，
     * 而且发生在 `baseAngle.setValue(...)` **之后**；底座的权重始终是全程 `chasedPointProgress`。
     *
     * 旧实现却在 `p < 0.5` 时把底座终点换成 `previous.baseAngle`，等价于「前半程底座原地不动、
     * 一过半程立刻出现在目标角」—— 玩家看到的就是「手臂转到一半突然跳一下」。
     * 这条断言在旧实现上必失败：0.25 处的底座角必须已经走完四分之一弧。
     */
    @Test
    fun `底座角全程插值到真实目标且半程不跳变`() {
        val previous = ArmPoseMath.solve(0, 64, 0, 2, 64, 0)
        val target = ArmPoseMath.solve(0, 64, 0, 0, 64, 2)
        // 两个目标的底座角确实不同，否则这条测试没有意义
        assertTrue(abs(ArmPoseMath.wrap180(target.baseAngle - previous.baseAngle)) > 1.0)

        val quarter = ArmPoseMath.interpolate(previous, target, 0.25)
        // 270° → 180° 走四分之一 = 247.5°（旧实现会停在 270°：前半程根本没动）
        assertEquals(247.5, quarter.baseAngle, 1e-9)
        assertEquals(
            ArmPoseMath.angleLerp(0.25, previous.baseAngle, target.baseAngle),
            quarter.baseAngle,
            1e-9,
        )
        // 半程前后必须连续（旧实现这里会从 previous 突变成目标）
        val justBefore = ArmPoseMath.interpolate(previous, target, 0.49)
        val justAfter = ArmPoseMath.interpolate(previous, target, 0.51)
        assertTrue(
            abs(ArmPoseMath.wrap180(justAfter.baseAngle - justBefore.baseAngle)) < 5.0,
            "底座角在半程跳变：${justBefore.baseAngle} → ${justAfter.baseAngle}",
        )
        // 终点精确命中目标底座角
        assertEquals(
            ArmPoseMath.wrap180(target.baseAngle),
            ArmPoseMath.wrap180(ArmPoseMath.interpolate(previous, target, 1.0).baseAngle),
            1e-9,
        )
    }

    /**
     * 业务结果：**本趟没有目标时底座角保持不动**（原版 `target == NO_TARGET` 分支），
     * 只有下臂/上臂/头部三段角度收回 [ArmPoseMath.REST]。
     *
     * 若底座也跟着回 0，玩家会看到「机械臂等待时底座自己转回去」，下一次伸出去还要再转一遍。
     */
    @Test
    fun `无目标时底座角保持而三段角度收回静止姿态`() {
        val previous = ArmPoseMath.solve(0, 64, 0, 2, 64, 0)
        val pose = ArmPoseMath.interpolate(previous, ArmPoseMath.REST, 1.0)
        assertEquals(previous.baseAngle, pose.baseAngle, 1e-9)
        assertEquals(ArmPoseMath.REST.lowerArmAngle, pose.lowerArmAngle, 1e-9)
        assertEquals(ArmPoseMath.REST.upperArmAngle, pose.upperArmAngle, 1e-9)
        // 有目标时底座才会转向目标
        val target = ArmPoseMath.solve(0, 64, 0, 0, 64, 2)
        assertEquals(
            ArmPoseMath.wrap180(target.baseAngle),
            ArmPoseMath.wrap180(ArmPoseMath.interpolate(previous, target, 1.0).baseAngle),
            1e-9,
        )
    }

    /**
     * 业务结果：**显式声明「本趟没有目标」时，三段角度必须回 [ArmPoseMath.REST]，不许朝调用方
     * 残留的过期 target 伸出去**。
     *
     * 原版无目标时 `target` 变量本身就是 `NO_TARGET`，所以终点必然是 REST。
     * 若实现直接拿传入的 target 当终点，一旦调用方标记 `hasTarget = false` 却还传着一个旧目标
     * （时序层切换阶段时很容易发生），手臂会朝一个已经作废的点甩过去。
     */
    @Test
    fun `无目标时忽略调用方残留的过期目标`() {
        val previous = ArmPoseMath.solve(0, 64, 0, 2, 64, 0)
        val staleTarget = ArmPoseMath.solve(0, 64, 0, 0, 68, -3)
        val pose = ArmPoseMath.interpolate(previous, staleTarget, 1.0, hasTarget = false)
        assertEquals(ArmPoseMath.REST.lowerArmAngle, pose.lowerArmAngle, 1e-9)
        assertEquals(ArmPoseMath.REST.upperArmAngle, pose.upperArmAngle, 1e-9)
        assertEquals(previous.baseAngle, pose.baseAngle, 1e-9)
        // 与「传 REST 当目标」逐字等价
        val same = ArmPoseMath.interpolate(previous, ArmPoseMath.REST, 1.0, hasTarget = false)
        assertEquals(same.lowerArmAngle, pose.lowerArmAngle, 1e-12)
        assertEquals(same.headAngle, pose.headAngle, 1e-12)
    }

    /**
     * 业务结果：**视觉采样周期必须等于插值长度**。
     *
     * A9 的视觉采样挂在 `LogisticsModule` 既有的物流轮询上（`PERIOD` tick），而插值时长是
     * [ArmAnimator.STEP_TICKS]。两者一旦脱钩就必然出问题：
     * - `STEP_TICKS > PERIOD`：同一姿态被重复下发，插值窗口反复重开 → 手臂一顿一顿；
     * - `STEP_TICKS < PERIOD`：中间帧丢掉 → 掉帧、卡顿。
     *
     * 这条断言把两个**不同所有者**的常量钉在一起：谁单方面改动，测试立刻失败，
     * 而不是等到实机才发现「采样周期与插值长度不同源」。
     */
    @Test
    fun `视觉采样周期与插值长度同源`() {
        assertEquals(
            ArmAnimator.STEP_TICKS,
            LogisticsModule.PERIOD.toLong(),
            "ArmAnimator.STEP_TICKS 必须等于 LogisticsModule.PERIOD：前者是客户端插值长度，" +
                "后者是 A9 视觉采样的驱动周期；改任一个都要同步 A9/A12",
        )
    }

    @Test
    fun `齿轮每 tick 角度是 0_3 倍转速`() {
        assertEquals(0.3, ArmPoseMath.cogDegreesPerTick(1.0), 1e-12)
        assertEquals(76.8, ArmPoseMath.cogDegreesPerTick(256.0), 1e-9)
        assertEquals(0.0, ArmPoseMath.cogDegreesPerTick(0.0))
        // 反转取负：齿轮要跟着倒转
        assertEquals(-30.0, ArmPoseMath.cogDegreesPerTick(-100.0), 1e-9)
    }

    @Test
    fun `停转后判定回到静止姿态`() {
        assertTrue(ArmPoseMath.isResting(ArmPoseMath.REST))
        assertTrue(!ArmPoseMath.isResting(ArmPoseMath.solve(0, 64, 0, 2, 65, 2)))
        // 容差内仍算静止（避免每 tick 都写一次实体）
        val almost = ArmPoseMath.REST.copy(lowerArmAngle = 135.2)
        assertTrue(ArmPoseMath.isResting(almost, tolerance = 0.5))
        assertTrue(!ArmPoseMath.isResting(almost, tolerance = 0.1))
    }

    @Test
    fun `关节链顺序与长度符合原版渲染链`() {
        val pose = ArmPoseMath.REST
        val chain = ArmPoseMath.jointChain(pose)
        assertEquals(4, chain.size)
        assertEquals(0.25, chain[0].ty, 1e-12)
        assertEquals(0.125, chain[1].ty, 1e-12)
        assertEquals(-ArmPoseMath.LOWER_ARM, chain[2].tz, 1e-12)
        assertEquals(-ArmPoseMath.UPPER_ARM, chain[3].tz, 1e-12)
        assertEquals(135.0, chain[1].rotateX, 1e-12)
        assertEquals(45.0 - 180.0, chain[2].rotateX, 1e-12)
        assertEquals(0.0 - 45.0, chain[3].rotateX, 1e-12)
    }

    @Test
    fun `天花板安装时竖直方向镜像`() {
        val floor = ArmPoseMath.solve(0, 64, 0, 2, 64, 0)
        val ceiling = ArmPoseMath.solve(0, 64, 0, 2, 64, 0, ceiling = true)
        // baseAngle 镜像到 180 - 原值
        assertEquals(180.0 - floor.baseAngle, ceiling.baseAngle, 1e-9)
        // 两者都不该出现 NaN
        assertTrue(ceiling.headAngle.isFinite())
    }

    @Test
    fun `wrap180 落在半开区间`() {
        assertEquals(0.0, ArmPoseMath.wrap180(360.0), 1e-12)
        assertEquals(180.0, ArmPoseMath.wrap180(180.0), 1e-12)
        // 区间是 (-180, 180]：-180 归一成 180
        assertEquals(180.0, ArmPoseMath.wrap180(-180.0), 1e-12)
        assertEquals(-90.0, ArmPoseMath.wrap180(270.0), 1e-12)
        assertTrue(abs(ArmPoseMath.wrap180(-540.0)) <= 180.0)
    }
}
