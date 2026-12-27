package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 玩家站在传送带上的运动契约（[BeltPlayerMotion]）。
 *
 * 锁定的业务结果，全部对应用户报的实机现象「站在带上被吸到中线、变慢、跳不起来」：
 * - **不拉中**：横向分量一个字节都不许改；
 * - **不顶掉跳跃**：竖直分量原样写回，滞空时整轮不碰；
 * - **不钳带速**：冲刺叠上带贡献只会更快，逆行叠上带贡献仍是自己的方向；
 * - **不无界累加**：每轮冲量有限，速度收敛到稳态，停带就自然衰减；
 * - **不双倍搬运**：端点/重叠的两条带同一轮只搬一次。
 *
 * 这里只测纯数学，不需要世界。真实客户端手感只能在实服验收（见交付报告的限制说明）。
 *
 * 轴与符号：`movementSign(X, 正rpm) = -1`、`movementSign(Z, 正rpm) = +1`（Create 口径），
 * 所以「正向」用例统一用 [GearAxis.Z]，「逆行/反向」用例用 [GearAxis.X]，不硬编码符号。
 *
 * @author linmumua
 */
class BeltPlayerMotionTest {

    /** 与 [LogisticsModule.PERIOD] 同值：一轮 = 2 tick。写死是为了让数学推导独立于实现。 */
    private val period = 2

    /**
     * 按模型的摩擦递推跑 [cycles] 轮，返回每轮**开始时**的速度。
     *
     * 模型：每轮开始叠一次冲量，轮内两 tick 位移依次为 `v`、`v·f`，轮末 `v ← v·f²`。
     */
    private fun run(impulse: Double, cycles: Int, v0: Double = 0.0): List<Double> {
        var v = v0
        val out = ArrayList<Double>(cycles)
        repeat(cycles) {
            v += impulse
            out += v
            v *= BeltPlayerMotion.decay(period)
        }
        return out
    }

    // ---------------------------------------------------------------- 横向：不拉中

    @Test
    fun `横向分量原样写回，带只动沿轴那一个分量`() {
        val impulse = BeltPlayerMotion.impulsePerCycle(48.0, GearAxis.X, period)
        // 玩家正在往侧面走（横向 0.3），带沿 X 走
        val (x, y, z) = BeltPlayerMotion.combine(0.0, 0.0, 0.3, GearAxis.X, impulse)
        assertEquals(impulse, x, 1e-15)
        assertEquals(0.0, y, 1e-15)
        assertEquals(0.3, z, 1e-15, "横向分量必须一个字节都不改（原版对玩家不做居中）")
    }

    @Test
    fun `沿 Z 的带只改 Z，X 分量原样`() {
        val impulse = BeltPlayerMotion.impulsePerCycle(48.0, GearAxis.Z, period)
        val (x, y, z) = BeltPlayerMotion.combine(0.25, -0.08, 0.0, GearAxis.Z, impulse)
        assertEquals(0.25, x, 1e-15)
        assertEquals(-0.08, y, 1e-15)
        assertEquals(impulse, z, 1e-15)
    }

    // ---------------------------------------------------------------- 竖直：不顶掉跳跃

    @Test
    fun `跳跃的 Y 原样写回，滞空时整轮不搬`() {
        val impulse = BeltPlayerMotion.impulsePerCycle(48.0, GearAxis.Z, period)
        val (_, y, _) = BeltPlayerMotion.combine(0.0, 0.42, 0.0, GearAxis.Z, impulse)
        assertEquals(0.42, y, 1e-15, "起跳速度必须原样保留：速度包是三轴整体覆盖，写错就等于取消跳跃")

        val top = BeltMath.CARRIER_TOP_Y
        assertTrue(BeltPlayerMotion.appliesTo(top, 0.0, sneaking = false, grounded = true), "站在格顶上就该被搬")
        assertFalse(
            BeltPlayerMotion.appliesTo(top, 0.0, sneaking = false, grounded = false),
            "自报滞空时一律不搬，否则起跳那一轮会被覆盖掉 Y",
        )
    }

    // ---------------------------------------------------------------- 自主输入：不钳速、不改向

    @Test
    fun `冲刺玩家叠上同向带贡献只会更快，不会被钳回带速`() {
        val sprint = 0.2806 // 原版疾跑 ≈ 5.612 格/秒
        val impulse = BeltPlayerMotion.impulsePerCycle(48.0, GearAxis.Z, period)
        assertTrue(impulse > 0.0)
        val (_, _, z) = BeltPlayerMotion.combine(0.0, 0.0, sprint, GearAxis.Z, impulse)
        assertTrue(z > sprint, "冲刺不能被带速钳住")
        assertTrue(z > BeltMath.itemSpeed(48.0) * 2, "结果必须明显快于带速，而不是被覆盖成带速")
    }

    @Test
    fun `逆行叠上小冲量后仍是玩家自己的方向`() {
        // 带沿 X、48 RPM 时 movementSign(X) = -1，即带往 -X 走；玩家硬往 +X 走
        val impulse = BeltPlayerMotion.impulsePerCycle(48.0, GearAxis.X, period)
        assertTrue(impulse < 0.0, "48 RPM 沿 X 的带贡献应当指向 -X")
        val walking = 0.216 // 原版步行 ≈ 4.317 格/秒
        val (x, _, _) = BeltPlayerMotion.combine(walking, 0.0, 0.0, GearAxis.X, impulse)
        assertTrue(x > 0.0, "逆行时玩家输入方向必须保留，不能被强制改成带向")
        assertTrue(x < walking, "但带确实要提供自己那一份反向贡献（否则等于带没在动）")
    }

    // ---------------------------------------------------------------- 不搬的条件

    @Test
    fun `潜行不搬`() {
        assertFalse(BeltPlayerMotion.appliesTo(BeltMath.CARRIER_TOP_Y, 0.0, sneaking = true, grounded = true))
    }

    @Test
    fun `离带不搬：高度窗口与横向窗口复用物品生物的口径`() {
        val top = BeltEntityMotion.STAND_SURFACE_Y
        assertFalse(BeltPlayerMotion.appliesTo(BeltEntityMotion.MIN_HEIGHT - 0.01, 0.0, false, true))
        assertFalse(BeltPlayerMotion.appliesTo(top + BeltEntityMotion.MAX_ABOVE_SURFACE + 0.05, 0.0, false, true))
        assertFalse(BeltPlayerMotion.appliesTo(top, BeltEntityMotion.MAX_CENTER_DIFF + 0.01, false, true))
        assertTrue(BeltPlayerMotion.appliesTo(top, 0.0, false, true))
    }

    @Test
    fun `停带或低于 1 RPM 没有带贡献`() {
        assertEquals(0.0, BeltPlayerMotion.impulsePerCycle(0.0, GearAxis.X, period), 1e-15)
        assertEquals(0.0, BeltPlayerMotion.impulsePerCycle(-0.0, GearAxis.Z, period), 1e-15)
        // 原版 BeltMovementHandler 对实体有 |speed| < 1 RPM 不搬的门槛，物品照走；这里与之一致
        assertEquals(0.0, BeltPlayerMotion.impulsePerCycle(0.5, GearAxis.X, period), 1e-15)
        assertTrue(BeltPlayerMotion.impulsePerCycle(1.0, GearAxis.Z, period) != 0.0)
    }

    // ---------------------------------------------------------------- 有界 / 收敛

    @Test
    fun `连续多轮有界：从静止收敛到稳态，绝不无界累加`() {
        val impulse = BeltPlayerMotion.impulsePerCycle(64.0, GearAxis.Z, period)
        val steady = BeltPlayerMotion.steadyVelocity(impulse, period)
        assertTrue(steady > 0.0, "沿 Z 正转的稳态速度应为正")

        val seq = run(impulse, 200)
        assertTrue(seq.zipWithNext().all { (a, b) -> b >= a - 1e-15 }, "从静止上带应当单调加速")
        assertTrue(seq.all { it <= steady + 1e-12 }, "任何一轮都不能超过稳态速度：$seq")
        assertEquals(steady, seq.last(), 1e-9)
    }

    @Test
    fun `带着比稳态更快的初速上带时被摩擦拉回稳态而不是继续加速`() {
        val impulse = BeltPlayerMotion.impulsePerCycle(64.0, GearAxis.Z, period)
        val steady = BeltPlayerMotion.steadyVelocity(impulse, period)
        val v0 = 5.0
        val seq = run(impulse, 200, v0 = v0)
        // 上限是「初速 + 一次冲量」：之后必须单调回落，而不是一轮轮叠上去
        assertTrue(seq.all { it <= v0 + impulse + 1e-12 }, "不会超过初速加一次冲量继续累加：$seq")
        assertTrue(seq.zipWithNext().all { (a, b) -> b <= a + 1e-15 }, "初速高于稳态时应当单调回落")
        assertEquals(steady, seq.last(), 1e-9)
    }

    @Test
    fun `带间反向切换后仍有界，并收敛到新方向的稳态`() {
        val fwd = BeltPlayerMotion.impulsePerCycle(64.0, GearAxis.Z, period)
        val steady = BeltPlayerMotion.steadyVelocity(fwd, period)
        val first = run(fwd, 40)
        val seq = first + run(-fwd, 40, v0 = first.last())
        assertTrue(seq.all { abs(it) <= steady + 1e-9 }, "换向过程中也不许超过稳态幅度")
        assertEquals(-steady, seq.last(), 1e-9)
    }

    // ---------------------------------------------------------------- 端点 / 双带去重

    @Test
    fun `同一周期被两条带同时选中时只搬一次`() {
        assertTrue(BeltPlayerMotion.claim(cycle = 120L, lastAppliedCycle = null))
        assertFalse(BeltPlayerMotion.claim(cycle = 120L, lastAppliedCycle = 120L), "同一轮第二次必须放手")
        assertTrue(BeltPlayerMotion.claim(cycle = 122L, lastAppliedCycle = 120L), "下一轮可以再搬")
    }

    @Test
    fun `脚下属于另一条带时本带放手，交给脚下那条`() {
        assertFalse(BeltPlayerMotion.ownsFootprint("belt-a", "belt-b"), "端点相接时另一条带必须放手")
        assertTrue(BeltPlayerMotion.ownsFootprint("belt-a", "belt-a"))
        assertFalse(
            BeltPlayerMotion.ownsFootprint("belt-a", null),
            "脚下不是可信载体格时必须不搬：冲量系数只对载体滑度 0.6 成立",
        )
    }

    // ---------------------------------------------------------------- 接线：什么情况下不搬

    /**
     * 把「不搬」的每一条否决理由都从 [BeltPlayerMotion.impulseFor] 的**入口**走一遍。
     *
     * 这些是接线级断言：单独测 `appliesTo` 只能证明判定本身，证明不了
     * 「判定结果为假时确实不会叠冲量、也不会消耗本轮的幂等名额」。
     */
    @Test
    fun `接线：滞空时即使高度窗口完全合法也不搬`() {
        val top = BeltMath.CARRIER_TOP_Y
        // 高度落在窗口正中、脚下是本带载体、周期也没重复 —— 唯一的否决理由就是 grounded
        for (height in listOf(BeltEntityMotion.MIN_HEIGHT, BeltMath.SURFACE_Y, top, top + BeltEntityMotion.MAX_ABOVE_SURFACE)) {
            assertEquals(
                0.0,
                impulseFor(height = height, grounded = false),
                1e-15,
                "grounded=false 时 height=$height 也必须不搬（否则速度包会把跳跃 Y 顶掉）",
            )
            assertTrue(impulseFor(height = height, grounded = true) > 0.0, "grounded=true 时 height=$height 应当被搬")
        }
    }

    @Test
    fun `接线：停带时返回 0，且不消耗本轮的幂等名额`() {
        assertEquals(0.0, impulseFor(rpm = 0.0), 1e-15)
        assertEquals(0.0, impulseFor(rpm = 0.5), 1e-15)
        // 停带被否决后，同一轮转速恢复（或换到另一条带）仍然能搬：claim 放在最后才有的性质
        assertTrue(impulseFor(rpm = 64.0, lastAppliedCycle = null) > 0.0)
    }

    @Test
    fun `接线：双带归属 —— 脚下是本带才搬，另一条带与无载体都不搬`() {
        assertTrue(impulseFor(beltId = "belt-a", underFeet = "belt-a") > 0.0)
        assertEquals(0.0, impulseFor(beltId = "belt-a", underFeet = "belt-b"), 1e-15, "重叠的另一条带必须放手")
        assertEquals(0.0, impulseFor(beltId = "belt-a", underFeet = null), 1e-15, "脚下无可信载体必须不搬")
    }

    @Test
    fun `接线：同一轮第二次调用返回 0，下一轮恢复`() {
        assertTrue(impulseFor(cycle = 200L, lastAppliedCycle = 198L) > 0.0)
        assertEquals(0.0, impulseFor(cycle = 200L, lastAppliedCycle = 200L), 1e-15)
        assertTrue(impulseFor(cycle = 202L, lastAppliedCycle = 200L) > 0.0)
    }

    @Test
    fun `接线：潜行与偏离中线同样在入口被挡下`() {
        assertEquals(0.0, impulseFor(sneaking = true), 1e-15)
        assertEquals(0.0, impulseFor(diffCenter = BeltEntityMotion.MAX_CENTER_DIFF + 0.01), 1e-15)
    }

    /** 一次「一切合法」的调用，逐项覆盖成某个否决理由。 */
    private fun impulseFor(
        height: Double = BeltMath.CARRIER_TOP_Y,
        diffCenter: Double = 0.0,
        sneaking: Boolean = false,
        grounded: Boolean = true,
        beltId: String = "belt-a",
        underFeet: String? = "belt-a",
        rpm: Double = 64.0,
        cycle: Long = 100L,
        lastAppliedCycle: Long? = null,
    ): Double = BeltPlayerMotion.impulseFor(
        height, diffCenter, sneaking, grounded,
        beltId, underFeet, rpm, GearAxis.Z, period, cycle, lastAppliedCycle,
    )

    // ---------------------------------------------------------------- 与物品同速

    @Test
    fun `稳态平均位移等于物品速度：玩家和带上的物品同速`() {
        for (rpm in listOf(1.0, 8.0, 32.0, 64.0, 128.0, 256.0)) {
            for (axis in listOf(GearAxis.X, GearAxis.Z)) {
                val impulse = BeltPlayerMotion.impulsePerCycle(rpm, axis, period)
                val avg = BeltPlayerMotion.steadyAverageSpeed(impulse, period)
                val item = BeltMath.movementSign(axis, rpm) * BeltMath.itemSpeed(rpm)
                assertEquals(item, avg, 1e-12, "rpm=$rpm axis=$axis：玩家平均速度必须等于物品速度")
            }
        }
    }

    @Test
    fun `负转速与正转速方向相反、大小相同`() {
        for (axis in listOf(GearAxis.X, GearAxis.Z)) {
            val pos = BeltPlayerMotion.impulsePerCycle(64.0, axis, period)
            val neg = BeltPlayerMotion.impulsePerCycle(-64.0, axis, period)
            assertEquals(-pos, neg, 1e-15)
        }
    }
}
