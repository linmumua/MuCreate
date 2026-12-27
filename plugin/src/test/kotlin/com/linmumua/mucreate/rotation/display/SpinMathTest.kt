package com.linmumua.mucreate.rotation.display

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 方案 B 的数学不变式。
 *
 * 这些点肉眼看不出来、但错了就「看着怪」：
 * - 同 tick 同转速的同件必须角度一致，否则啮合的齿轮相位永远在漂；
 * - 变速不能跳回 0°（会看到齿轮「啪」地弹一下）；
 * - 反向要真的反着转；
 * - X/Y/Z 三个轴各自转对方向，且旋转中心是**方块中心**而不是物品自己的原点。
 *
 * @author linmumua
 */
class SpinMathTest {

    private val eps = 1.0e-4

    private fun assertNear(expected: Double, actual: Double, tolerance: Double = eps, msg: String = "") {
        assertTrue(
            abs(expected - actual) <= tolerance,
            "$msg 期望 $expected，实际 $actual（容差 $tolerance）",
        )
    }

    private fun assertVec(expected: DoubleArray, actual: DoubleArray, tolerance: Double = eps) {
        assertEquals(expected.size, actual.size)
        for (i in expected.indices) {
            assertNear(expected[i], actual[i], tolerance, "第 $i 个分量不符：")
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // 角度
    // ──────────────────────────────────────────────────────────────────

    @Test
    fun `同一 tick 同转速的两个实例角度相同`() {
        // 两个独立实例（不同锚点），同 tick、同转速、同相位 → 角度必须逐位相同
        val a = SpinMath.start(9.0, 1)
        val b = SpinMath.start(9.0, 1)
        for (tick in longArrayOf(0L, 1L, 37L, 1_000L, 123_456L)) {
            assertEquals(a.angleAt(tick), b.angleAt(tick), "tick=$tick 时两实例角度不同")
        }
        // 也等于无状态公式：θ = tick × 每 tick 度数 × 方向 + 相位
        assertEquals(SpinMath.angleAt(123L, 9.0, 1, 0.0), a.angleAt(123L))
    }

    @Test
    fun `相位不同的两个实例角度差恒等于相位差`() {
        // 啮合半齿错位就是靠相位表达的：任意时刻两者的差都必须是一个常量
        val x = SpinMath.start(9.0, 1, phaseDegrees = 0.0)
        val y = SpinMath.start(9.0, 1, phaseDegrees = 22.5)
        for (tick in longArrayOf(0L, 5L, 99L, 4_000L)) {
            assertNear(22.5, y.angleAt(tick) - x.angleAt(tick), 1.0e-6, "tick=$tick")
        }
    }

    @Test
    fun `变速时角度连续 变速时刻的角度成为新的相位基准 不跳回 0°`() {
        val before = SpinMath.start(9.0, 1)
        val atChange = before.angleAt(100L)
        assertEquals(900.0, atChange) // 100 × 9

        val after = before.retime(100L, 27.0, 1)
        // 变速那一刻角度不变（不跳回 0°）
        assertNear(atChange, after.angleAt(100L), 1.0e-9, "变速瞬间跳角")
        // 之后按新斜率继续走
        assertNear(900.0 + 27.0, after.angleAt(101L), 1.0e-9)
        assertNear(900.0 + 27.0 * 10, after.angleAt(110L), 1.0e-9)
        // 关键反例：若按「tick × 新转速」重算，101 处会是 2727，且变速瞬间会掉到 2700
        assertNotEquals(SpinMath.angleAt(100L, 27.0, 1, 0.0), after.angleAt(100L))
        // 基准角原样承接上一段的角度（不取模），长时间跑也不会在变速处丢角
        assertNear(900.0, after.baseAngle, 1.0e-9, "基准角没有承接上一段")
    }

    @Test
    fun `连续两次变速仍然连续`() {
        val seg1 = SpinMath.start(9.0, 1)
        val seg2 = seg1.retime(10L, 18.0, 1)
        val seg3 = seg2.retime(20L, 4.5, 1)
        // 每段各自的斜率
        assertNear(9.0, seg1.angleAt(10L) - seg1.angleAt(9L), 1.0e-9, "第一段斜率不对：")
        assertNear(18.0, seg2.angleAt(20L) - seg2.angleAt(19L), 1.0e-9, "第二段斜率不对：")
        assertNear(4.5, seg3.angleAt(21L) - seg3.angleAt(20L), 1.0e-9, "第三段斜率不对：")
        // 每次变速的瞬间角度都连续
        assertNear(seg1.angleAt(10L), seg2.angleAt(10L), 1.0e-9, "第 1 次变速跳角")
        assertNear(seg2.angleAt(20L), seg3.angleAt(20L), 1.0e-9, "第 2 次变速跳角")
    }

    @Test
    fun `反向时角度递减`() {
        val fwd = SpinMath.start(9.0, 1)
        val rev = SpinMath.start(9.0, -1)
        for (tick in longArrayOf(0L, 3L, 77L, 500L)) {
            // 反向：后一 tick 的角度必定比前一 tick 小
            assertTrue(rev.angleAt(tick + 1) < rev.angleAt(tick), "tick=$tick 反向没有递减")
            // 正向：后一 tick 必定更大
            assertTrue(fwd.angleAt(tick + 1) > fwd.angleAt(tick), "tick=$tick 正向没有递增")
        }
        assertNear(-9.0, rev.rate, 1.0e-9)
        assertNear(9.0, fwd.rate, 1.0e-9)
        // 同转速、正反两个实例：角度互为相反数（tick 0 起步、无相位）
        assertNear(fwd.angleAt(40L), -rev.angleAt(40L), 1.0e-9)
    }

    @Test
    fun `反向变速也用当时的角做基准 方向不影响连续`() {
        val tl = SpinMath.start(9.0, 1)
        val atChange = tl.angleAt(50L)
        val reversed = tl.retime(50L, 9.0, -1)
        assertNear(atChange, reversed.angleAt(50L), 1.0e-9, "换向瞬间跳角")
        assertNear(atChange - 9.0, reversed.angleAt(51L), 1.0e-9, "换向后没有反向转")
    }

    @Test
    fun `normalize 把任意角度收进一圈`() {
        assertNear(0.0, SpinMath.normalize(0.0), 1.0e-9)
        assertNear(350.0, SpinMath.normalize(-10.0), 1.0e-9)
        assertNear(10.0, SpinMath.normalize(730.0), 1.0e-9)
        assertNear(180.0, SpinMath.normalize(180.0), 1.0e-9)
    }

    // ──────────────────────────────────────────────────────────────────
    // 矩阵：三轴方向
    // ──────────────────────────────────────────────────────────────────

    @Test
    fun `X 轴 旋转 90 度把 Y 转到 Z 且绕方块中心`() {
        // base = 纯位移 (0,1,0)：模拟「物品在方块中心正上方 1 格」
        val base = SpinMath.translation(0.0, 1.0, 0.0)
        val m = FloatArray(SpinMath.MATRIX_SIZE)
        // 逆时针（右手系）绕 +X 转 90°：y → z
        SpinMath.rigidRotateInto(base, SpinAxis.X, 90.0, m)
        assertVec(doubleArrayOf(0.0, 0.0, 1.0), SpinMath.translationOf(m), 1.0e-5)
        // 绕方块中心：不带位移的基础矩阵上，中心点（实体原点）转完仍在原点
        SpinMath.rigidRotateInto(SpinMath.identity(), SpinAxis.X, 90.0, m)
        assertVec(doubleArrayOf(0.0, 0.0, 0.0), SpinMath.applyPoint(m, 0.0, 0.0, 0.0), 1.0e-6)
        // 轴的自身分量不受影响：沿 X 的位移转 90° 后仍是它自己
        SpinMath.rigidRotateInto(SpinMath.translation(2.0, 0.0, 0.0), SpinAxis.X, 90.0, m)
        assertVec(doubleArrayOf(2.0, 0.0, 0.0), SpinMath.translationOf(m), 1.0e-5)
    }

    @Test
    fun `Y 轴 旋转 90 度把 X 转到 -Z 且绕方块中心`() {
        val m = FloatArray(SpinMath.MATRIX_SIZE)
        SpinMath.rigidRotateInto(SpinMath.translation(1.0, 0.0, 0.0), SpinAxis.Y, 90.0, m)
        assertVec(doubleArrayOf(0.0, 0.0, -1.0), SpinMath.translationOf(m), 1.0e-5)
        SpinMath.rigidRotateInto(SpinMath.translation(0.0, 0.0, 1.0), SpinAxis.Y, 90.0, m)
        assertVec(doubleArrayOf(1.0, 0.0, 0.0), SpinMath.translationOf(m), 1.0e-5)
        // 竖直轴上的位移不动（立式齿轮的盘面始终在水平面里转）
        SpinMath.rigidRotateInto(SpinMath.translation(0.0, 3.0, 0.0), SpinAxis.Y, 37.0, m)
        assertVec(doubleArrayOf(0.0, 3.0, 0.0), SpinMath.translationOf(m), 1.0e-5)
    }

    @Test
    fun `Z 轴 旋转 90 度把 X 转到 Y 且绕方块中心`() {
        val m = FloatArray(SpinMath.MATRIX_SIZE)
        SpinMath.rigidRotateInto(SpinMath.translation(1.0, 0.0, 0.0), SpinAxis.Z, 90.0, m)
        assertVec(doubleArrayOf(0.0, 1.0, 0.0), SpinMath.translationOf(m), 1.0e-5)
        // 轴自身分量不受影响
        SpinMath.rigidRotateInto(SpinMath.translation(0.0, 0.0, 5.0), SpinAxis.Z, 123.0, m)
        assertVec(doubleArrayOf(0.0, 0.0, 5.0), SpinMath.translationOf(m), 1.0e-5)
    }

    @Test
    fun `三个轴的旋转矩阵都是正交的纯旋转 没有缩放也没有反射`() {
        for (axis in SpinAxis.entries) {
            for (deg in doubleArrayOf(0.0, 17.0, 90.0, 233.0, 359.0)) {
                val r = SpinMath.rotation(axis, deg)
                // 行列式 = +1（纯旋转，不是镜像）
                val det = r[0] * (r[5] * r[10] - r[9] * r[6]) -
                    r[4] * (r[1] * r[10] - r[9] * r[2]) +
                    r[8] * (r[1] * r[6] - r[5] * r[2])
                assertNear(1.0, det.toDouble(), 1.0e-5, "$axis $deg° 行列式")
                // 单位基向量转完仍然是单位长度：没有缩放
                val p = SpinMath.applyPoint(r, 1.0, 0.0, 0.0)
                assertNear(1.0, Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]), 1.0e-5)
                // 平移分量为 0：纯旋转矩阵
                assertVec(doubleArrayOf(0.0, 0.0, 0.0), SpinMath.translationOf(r), 1.0e-6)
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────
    // 矩阵：刚体旋转 × 基础矩阵
    // ──────────────────────────────────────────────────────────────────

    @Test
    fun `刚体旋转 绕 Y 转 90 度 偏心位移跟着一起转`() {
        // 物品偏离方块中心 0.5 格（模型自身偏移）：转 90° 后应落到另一侧，距离不变
        val base = SpinMath.translation(0.5, 0.0, 0.0)
        val m = FloatArray(SpinMath.MATRIX_SIZE)
        SpinMath.rigidRotateInto(base, SpinAxis.Y, 90.0, m)
        assertVec(doubleArrayOf(0.0, 0.0, -0.5), SpinMath.translationOf(m), 1.0e-5)

        // 后乘（错误做法）对照：base × R 只转物品自己，不动位移
        val wrong = FloatArray(SpinMath.MATRIX_SIZE)
        SpinMath.mulInto(base, SpinMath.rotation(SpinAxis.Y, 90.0), wrong)
        assertVec(doubleArrayOf(0.5, 0.0, 0.0), SpinMath.translationOf(wrong), 1.0e-5)
    }

    @Test
    fun `刚体旋转保留基础矩阵的缩放分量`() {
        // base 带缩放（物品被放大 2 倍）：旋转是刚体变换，不应改缩放
        val base = SpinMath.identity()
        base[0] = 2f
        base[5] = 2f
        base[10] = 2f
        val m = FloatArray(SpinMath.MATRIX_SIZE)
        SpinMath.rigidRotateInto(base, SpinAxis.Z, 40.0, m)
        val p = SpinMath.applyPoint(m, 1.0, 0.0, 0.0)
        assertNear(2.0, Math.sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2]), 1.0e-5, "缩放被破坏")
    }

    @Test
    fun `一圈转满回到原位 角度只看一圈内的量`() {
        val m = FloatArray(SpinMath.MATRIX_SIZE)
        SpinMath.rigidRotateInto(SpinMath.translation(0.3, 0.7, 0.0), SpinAxis.Y, 360.0, m)
        assertVec(doubleArrayOf(0.3, 0.7, 0.0), SpinMath.translationOf(m), 1.0e-5)
        // 大角度（tick 很大时的真实角度）与取模后的角度等价
        SpinMath.rigidRotateInto(SpinMath.translation(0.3, 0.7, 0.0), SpinAxis.Y, 360.0 * 1000 + 90.0, m)
        val shifted = SpinMath.translationOf(m)
        assertNear(0.0, shifted[0], 1.0e-3, "大角度精度丢失")
        assertNear(-0.3, shifted[2], 1.0e-3, "大角度精度丢失")
    }

    @Test
    fun `同一 tick 的两个实例得到完全相同的矩阵`() {
        // 端到端复现 ticker 的用法：同一 tick、同转速 → 矩阵逐位相同
        val tick = 12_345L
        val base = SpinMath.translation(0.0, 0.25, 0.0)
        val a = FloatArray(SpinMath.MATRIX_SIZE)
        val b = FloatArray(SpinMath.MATRIX_SIZE)
        val tl = SpinMath.start(9.0, 1, 11.25)
        SpinMath.rigidRotateInto(base, SpinAxis.Y, tl.angleAt(tick), a)
        SpinMath.rigidRotateInto(base, SpinAxis.Y, SpinMath.start(9.0, 1, 11.25).angleAt(tick), b)
        for (i in 0 until SpinMath.MATRIX_SIZE) assertEquals(a[i], b[i], "第 $i 个元素不同")
    }
}
