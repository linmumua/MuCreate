package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 齿轮比与摆放规则的回归测试。
 *
 * 这些测试锁定的是**为什么**：啮合处线速度相等这件事一旦被改错，
 * 表现是"大带小不增速"或"方向不反转"，在游戏里很难反推是哪个环节错。
 *
 * @author linmumua
 */
class GearKinematicsTest {

    @Test
    fun `小带小 转速不变且反转`() {
        val m = GearKinematics.mesh(GearType.SMALL, 32.0, GearType.SMALL)
        assertEquals(32.0, m.rpm, 1e-9)
        assertTrue(m.reversed, "外啮合必须反转方向")
    }

    @Test
    fun `大带小 增速两倍且反转`() {
        // 大齿轮半径 2×，主动轮 16 RPM → 从动轮 32 RPM
        val m = GearKinematics.mesh(GearType.LARGE, 16.0, GearType.SMALL)
        assertEquals(32.0, m.rpm, 1e-9)
        assertTrue(m.reversed)
    }

    @Test
    fun `小带大 减速一半且反转`() {
        // 小齿轮半径 1×，主动轮 32 RPM → 从动轮 16 RPM
        val m = GearKinematics.mesh(GearType.SMALL, 32.0, GearType.LARGE)
        assertEquals(16.0, m.rpm, 1e-9)
        assertTrue(m.reversed)
    }

    @Test
    fun `大带大 转速不变且反转`() {
        val m = GearKinematics.mesh(GearType.LARGE, 16.0, GearType.LARGE)
        assertEquals(16.0, m.rpm, 1e-9)
        assertTrue(m.reversed)
    }

    @Test
    fun `传动杆同轴传递 不反向不调速`() {
        val m = GearKinematics.alongShaft(32.0)
        assertEquals(32.0, m.rpm, 1e-9)
        assertFalse(m.reversed)
    }

    @Test
    fun `倍率换算以 spin clip 为基准`() {
        // spin clip 2 秒一圈 = 30 RPM = 倍率 1.0
        assertEquals(1.0f, GearKinematics.rpmToSpeedMultiplier(30.0), 1e-6f)
        assertEquals(2.0f, GearKinematics.rpmToSpeedMultiplier(60.0), 1e-6f)
    }

    @Test
    fun `倍率有上下限 防止停转与跳帧`() {
        assertEquals(GearKinematics.MIN_SPEED, GearKinematics.rpmToSpeedMultiplier(0.0), 1e-6f)
        assertEquals(GearKinematics.MAX_SPEED, GearKinematics.rpmToSpeedMultiplier(1e9), 1e-6f)
    }

    @Test
    fun `反转时倍率为负`() {
        val f = GearKinematics.rpmToSignedMultiplier(30.0, reversed = true)
        assertTrue(f < 0, "反向应为负倍率")
    }
}

/**
 * 摆放规则测试：逐条对标 Create 的 `CogWheelBlock.isValidCogwheelPosition`。
 *
 * 锁定的**为什么**：大齿轮半径是小齿轮的 2 倍，正交并排时两盘面会互相穿插 ——
 * 所以「大齿轮 + 任意齿轮」正交相邻都必须拒绝，而不只是尺寸不同才拒绝；
 * 同轴堆叠与斜向啮合不抢同一格空间，必须放行，否则玩家做不出真实的齿轮组。
 *
 * @author linmumua
 */
class PlacementRulesTest {

    /** 用「偏移 -> 已放置传动件」的映射模拟世界，并记录 validate 实际查过的偏移。 */
    private class Neighbours(
        private val placed: Map<Triple<Int, Int, Int>, PlacementRules.Placed>,
    ) {
        /** 被查询过的偏移；用来断言斜向根本不参与校验。 */
        val queried = mutableListOf<Triple<Int, Int, Int>>()

        fun at(dx: Int, dy: Int, dz: Int): PlacementRules.Placed? {
            val key = Triple(dx, dy, dz)
            queried += key
            return placed[key]
        }
    }

    /** 相对偏移，避免用例里到处写 Triple。 */
    private fun at(dx: Int, dy: Int, dz: Int) = Triple(dx, dy, dz)

    /** 已放置的传动件（默认立式 axis=Y），让用例读起来像一句话。 */
    private fun cog(type: GearType, axis: GearAxis = GearAxis.Y) = type to axis

    /**
     * 跑一次校验。
     *
     * @param placing     要放的传动件
     * @param neighbours  邻居，写法是「偏移 to (类型 to 轴向)」
     * @param placingAxis 自己的自转轴（默认立式 Y）
     */
    private fun check(
        placing: GearType,
        vararg neighbours: Pair<Triple<Int, Int, Int>, Pair<GearType, GearAxis>>,
        placingAxis: GearAxis = GearAxis.Y,
    ): Pair<PlacementRules.Verdict, Neighbours> {
        val world = Neighbours(
            neighbours.associate { (offset, gear) ->
                offset to PlacementRules.Placed(gear.first, gear.second)
            },
        )
        return PlacementRules.validate(placing, placingAxis, world::at) to world
    }

    @Test
    fun `小齿轮正交贴着大齿轮 被拒绝`() {
        // 大齿轮半径 2×，正交并排必然穿插
        val (v, _) = check(GearType.SMALL, at(1, 0, 0) to cog(GearType.LARGE))
        assertFalse(v.allowed, "小齿轮正东是大齿轮，必须拒绝")
        val reason = v.reason.orEmpty()
        assertTrue(reason.contains("大齿轮"), "提示要说明旁边是大齿轮：$reason")
        assertTrue(reason.contains("斜向"), "提示要给出可行做法：$reason")
    }

    @Test
    fun `大齿轮与另一个大齿轮正交相邻 被拒绝`() {
        // 新规则的关键用例：旧实现只看尺寸是否相同，会把这种并排放过去
        val (v, _) = check(GearType.LARGE, at(0, 0, 1) to cog(GearType.LARGE))
        assertFalse(v.allowed, "两个大齿轮正交并排，盘面必然穿插")
        assertTrue(v.reason!!.contains("大齿轮"), "提示要说明旁边是大齿轮：${v.reason}")
    }

    @Test
    fun `大齿轮正交贴着小齿轮 被拒绝`() {
        // 从大齿轮这一侧看：邻居是小齿轮也要拒绝（规则 4）
        val (v, _) = check(GearType.LARGE, at(-1, 0, 0) to cog(GearType.SMALL))
        assertFalse(v.allowed, "大齿轮旁边不能正对小齿轮")
        assertTrue(v.reason!!.contains("小齿轮"), "提示要说明邻居是小齿轮：${v.reason}")
    }

    @Test
    fun `小齿轮与小齿轮正交相邻 允许`() {
        // 小 + 小 正交相邻是 Create 允许的正常啮合摆法
        val (v, _) = check(GearType.SMALL, at(1, 0, 0) to cog(GearType.SMALL))
        assertTrue(v.allowed, "同尺寸小齿轮并排必须允许")
    }

    @Test
    fun `沿轴向相邻 尺寸不同也允许`() {
        // 沿自转轴方向堆叠不抢盘面空间，规则第 1 条直接跳过
        val (v, _) = check(GearType.SMALL, at(0, 1, 0) to cog(GearType.LARGE))
        assertTrue(v.allowed, "沿 Y 轴堆叠大齿轮必须允许")
    }

    @Test
    fun `邻居沿接触方向有轴 允许`() {
        // 东侧是一台卧式大齿轮（axis=X），东方向正好是它的自转轴 → 同轴对接，不穿插
        val (v, _) = check(GearType.SMALL, at(1, 0, 0) to cog(GearType.LARGE, GearAxis.X))
        assertTrue(v.allowed, "沿邻居的自转轴对接必须允许")
    }

    @Test
    fun `四周无齿轮 允许`() {
        val (v, _) = check(GearType.LARGE)
        assertTrue(v.allowed, "四周空旷当然能放")
    }

    @Test
    fun `大小齿轮斜向相邻 不被校验 允许`() {
        // 斜向不占方块空间；validate 只查正交偏移，斜向那个格子根本不会被读到
        val (v, world) = check(GearType.SMALL, at(1, 1, 0) to cog(GearType.LARGE))
        assertTrue(v.allowed, "斜向啮合必须允许")
        assertFalse(
            at(1, 1, 0) in world.queried,
            "斜向偏移不应被查询，实际查过：${world.queried}",
        )
        // 立式齿轮（axis=Y）沿 Y 的正负两个方向会被规则 1 直接跳过、不读邻居，
        // 所以只有 4 个水平偏移会落到 neighborAt 上
        assertEquals(4, world.queried.size, "只应查询 4 个水平方向，实际：${world.queried}")
        assertTrue(
            world.queried.all { q -> q.first != 0 || q.third != 0 },
            "被查询的偏移不应沿 Y 轴：${world.queried}",
        )
    }

    // ---------------------------------------------------- 横放（axis=x/z）下的并排规则

    @Test
    fun `横放齿轮 沿自身轴向相邻不校验`() {
        // 轴向决定「哪个方向算同轴」。轴沿 X 时，X 正负两个偏移必须被跳过，
        // 否则横放的传动杆/齿轮就没法首尾对接。
        val (v, world) = check(GearType.SMALL, placingAxis = GearAxis.X)
        assertTrue(v.allowed)
        assertTrue(
            world.queried.none { it.first != 0 && it.second == 0 && it.third == 0 },
            "轴沿 X 时不应查询 X 方向：${world.queried}",
        )
        assertEquals(4, world.queried.size, "应查询 4 个非轴向偏移，实际：${world.queried}")
    }

    @Test
    fun `横放时大齿轮仍不能与齿轮正交并排`() {
        // 并排限制与朝向无关，但**偏移不能落在自身轴向**上——沿轴向是合法对接，
        // 规则 1 会直接跳过。所以每个轴向配一个非该轴的偏移。
        val perpendicular = mapOf(
            GearAxis.X to Triple(0, 0, 1),   // 轴沿 X 时，查 Z 方向
            GearAxis.Y to Triple(1, 0, 0),   // 轴沿 Y 时，查 X 方向
            GearAxis.Z to Triple(1, 0, 0),   // 轴沿 Z 时，查 X 方向
        )
        for ((axis, offset) in perpendicular) {
            val (v, _) = check(GearType.SMALL, offset to cog(GearType.LARGE), placingAxis = axis)
            assertFalse(v.allowed, "轴向 $axis 下小齿轮贴大齿轮（偏移 $offset）也必须拒绝")
        }
    }

    @Test
    fun `横放时小齿轮之间可以正交并排`() {
        // 小齿轮尺寸相同、不穿插，正交并排是合法的啮合形态。
        // 同样避开自身轴向（那是「沿轴对接」，走的是另一条规则）。
        val perpendicular = mapOf(
            GearAxis.X to Triple(0, 0, 1),
            GearAxis.Y to Triple(1, 0, 0),
            GearAxis.Z to Triple(1, 0, 0),
        )
        for ((axis, offset) in perpendicular) {
            val (v, _) = check(GearType.SMALL, offset to cog(GearType.SMALL), placingAxis = axis)
            assertTrue(v.allowed, "轴向 $axis 下小齿轮并排（偏移 $offset）应允许")
        }
    }
}

/**
 * 大齿轮「L 形」（两颗大齿轮的自转轴互相垂直）咬合规则的回归测试。
 *
 * 锁定的**为什么**：这条规则极容易被"看着像"改坏。两个常见误判：
 * 1. 「两颗大齿轮斜向挨着就该咬合」——**错**。同轴的大齿轮盘面半径 15/16 格，
 *    斜向盘心距只有 √2 ≈ 1.414 格，两块盘面直接重叠，不存在齿缘相切；
 *    Create 的 `isLargeToLargeGear` 第一句就是 `if (axisFrom == axisTo) return false`。
 * 2. 「符号是个常数，反向转就完了」——**错**。`getRotationSpeedModifier` 用
 *    `(diffFrom > 0) xor (diffTo > 0)` 判定：两个平面分量同号 +1、异号 −1。
 *    改成常数会让一半对角线上的 L 形咬合转反。
 *
 * 因此本类同时钉住「哪些相对位置不咬合」和「四条对角线的符号分别是什么」。
 *
 * @author linmumua
 */
class LargeGearPerpendicularMeshTest {

    /** 把「沿 [a] 轴取 [sa]、沿 [b] 轴取 [sb]、第三轴取 0」拼成方块偏移。 */
    private fun diagOffset(a: GearAxis, b: GearAxis, sa: Int, sb: Int): Triple<Int, Int, Int> {
        fun on(axis: GearAxis, v: Int) = when (axis) {
            GearAxis.X -> Triple(v, 0, 0)
            GearAxis.Y -> Triple(0, v, 0)
            GearAxis.Z -> Triple(0, 0, v)
        }
        val p = on(a, sa)
        val q = on(b, sb)
        return Triple(p.first + q.first, p.second + q.second, p.third + q.third)
    }

    private fun ratio(a: GearAxis, b: GearAxis, offset: Triple<Int, Int, Int>) =
        GearKinematics.ratio(GearType.LARGE, a, GearType.LARGE, b, offset)

    /**
     * Create `getRotationSpeedModifier` 尾段的符号口径：
     * 两个平面分量**同号** → `+1`，**异号** → `-1`。
     */
    private fun expectedSign(sa: Int, sb: Int): Double = if ((sa > 0) xor (sb > 0)) -1.0 else 1.0

    @Test
    fun `六种有序轴对的四条对角线 符号随对角线变化`() {
        // 大齿轮的 L 形咬合：轴必须互相垂直，offset 落在两轴张成的平面内且两个分量都是 ±1。
        val axisPairs = listOf(
            GearAxis.X to GearAxis.Y,
            GearAxis.Y to GearAxis.X,
            GearAxis.Y to GearAxis.Z,
            GearAxis.Z to GearAxis.Y,
            GearAxis.Z to GearAxis.X,
            GearAxis.X to GearAxis.Z,
        )
        var checked = 0
        for ((a, b) in axisPairs) {
            for (sa in intArrayOf(-1, 1)) {
                for (sb in intArrayOf(-1, 1)) {
                    val offset = diagOffset(a, b, sa, sb)
                    assertEquals(
                        expectedSign(sa, sb),
                        ratio(a, b, offset),
                        "轴 $a→$b、offset=$offset 的大-大垂直咬合符号不对",
                    )
                    checked++
                }
            }
        }
        assertEquals(24, checked, "6 个有序轴对 × 4 条对角线，必须逐个断言")
    }

    @Test
    fun `同轴大齿轮 四条斜向对角线都不咬合`() {
        // Create `isLargeToLargeGear` 的第一句：`if (axisFrom == axisTo) return false;`
        // 几何依据：models/create_large_cogwheel.bbmodel 的包络是 ±15 单位（直径 1.875 格），
        // 同轴斜向摆放时盘心距 √2 ≈ 1.414 格 < 两倍半径 1.875 格 —— 盘面重叠，不可能相切。
        val planes = mapOf(
            GearAxis.X to (GearAxis.Y to GearAxis.Z),
            GearAxis.Y to (GearAxis.X to GearAxis.Z),
            GearAxis.Z to (GearAxis.X to GearAxis.Y),
        )
        var checked = 0
        for ((axis, plane) in planes) {
            for (sa in intArrayOf(-1, 1)) {
                for (sb in intArrayOf(-1, 1)) {
                    val offset = diagOffset(plane.first, plane.second, sa, sb)
                    assertEquals(
                        0.0,
                        GearKinematics.ratio(GearType.LARGE, axis, GearType.LARGE, axis, offset),
                        "同轴 $axis 的大齿轮斜向 $offset 会重叠，不能咬合",
                    )
                    checked++
                }
            }
        }
        assertEquals(12, checked, "3 个轴 × 4 条对角线，必须逐个断言")
    }

    @Test
    fun `同轴直线对接仍为 +1`() {
        for (axis in GearAxis.entries) {
            val step = when (axis) {
                GearAxis.X -> Triple(1, 0, 0)
                GearAxis.Y -> Triple(0, 1, 0)
                GearAxis.Z -> Triple(0, 0, 1)
            }
            assertEquals(1.0, GearKinematics.ratio(GearType.LARGE, axis, GearType.LARGE, axis, step))
            assertEquals(
                1.0,
                GearKinematics.ratio(
                    GearType.LARGE,
                    axis,
                    GearType.LARGE,
                    axis,
                    Triple(-step.first, -step.second, -step.third),
                ),
            )
        }
    }

    @Test
    fun `大带小 -2 小带大 -0点5 不受影响`() {
        assertEquals(
            -2.0,
            GearKinematics.ratio(GearType.LARGE, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(1, 0, 1)),
        )
        assertEquals(
            -0.5,
            GearKinematics.ratio(GearType.SMALL, GearAxis.Y, GearType.LARGE, GearAxis.Y, Triple(1, 0, 1)),
        )
    }

    @Test
    fun `小-小 正交相邻仍为 -1`() {
        assertEquals(
            -1.0,
            GearKinematics.ratio(GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(1, 0, 0)),
        )
        assertEquals(
            -1.0,
            GearKinematics.ratio(GearType.SMALL, GearAxis.Z, GearType.SMALL, GearAxis.Z, Triple(0, 1, 0)),
        )
    }

    @Test
    fun `镜像到另一条对角线 符号必须相反`() {
        // 「符号不能是常数」的正确验证方式：把偏移镜像到另一条对角线。
        // startY=(+1,+1,0) 与 (+1,-1,0) 只差一个分量符号，符号必须翻转。
        assertEquals(1.0, ratio(GearAxis.Y, GearAxis.X, Triple(1, 1, 0)))
        assertEquals(-1.0, ratio(GearAxis.Y, GearAxis.X, Triple(1, -1, 0)))
        assertEquals(-1.0, ratio(GearAxis.Y, GearAxis.X, Triple(-1, 1, 0)))
        assertEquals(1.0, ratio(GearAxis.Y, GearAxis.X, Triple(-1, -1, 0)))
    }

    @Test
    fun `交换主动与从动 符号必须一致`() {
        // |ratio| = 1 的边必须互逆：ratio(a→b) 与 ratio(b→a) 同号，
        // 否则同一个环走两圈会得出两个答案（求解器会把整段判成冲突）。
        // 注意这与「符号随对角线变化」不矛盾：变的是对角线，不是主动/从动身份。
        for (offset in listOf(Triple(1, 1, 0), Triple(1, -1, 0), Triple(-1, 1, 0), Triple(-1, -1, 0))) {
            val forward = ratio(GearAxis.Y, GearAxis.X, offset)
            val backward = GearKinematics.ratio(
                GearType.LARGE,
                GearAxis.X,
                GearType.LARGE,
                GearAxis.Y,
                Triple(-offset.first, -offset.second, -offset.third),
            )
            assertEquals(forward, backward, "offset=$offset 的正反两个方向必须同号")
        }
    }

    @Test
    fun `不相邻或隔两格仍为 0`() {
        // 斜向隔两格（Manhattan 4）与直线隔两格（Manhattan 2）都不是咬合
        assertEquals(0.0, ratio(GearAxis.Y, GearAxis.X, Triple(2, 2, 0)))
        assertEquals(0.0, ratio(GearAxis.Y, GearAxis.X, Triple(1, 2, 0)))
        assertEquals(0.0, ratio(GearAxis.Y, GearAxis.Y, Triple(0, 2, 0)))
        // 第三轴分量非 0：不在两轴张成的平面内
        assertEquals(0.0, ratio(GearAxis.Y, GearAxis.X, Triple(1, 1, 1)))
        // 正交相邻：大-大不能并排（盘面穿插）
        assertEquals(0.0, ratio(GearAxis.Y, GearAxis.X, Triple(1, 0, 0)))
    }
}
