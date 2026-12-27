package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 传送带纯逻辑回归测试。
 *
 * 锁定的业务结果：连接判据必须与 Create 一致（否则玩家按原版教程搭的带连不上，或者能连出原版不允许的形状）；
 * 物品速度必须与转速成正比、停转为 0（否则"加速有意义"的玩法失效，停机时物品还在跑）。
 *
 * @author linmumua
 */
class LogisticsMathTest {

    private val a = LPos(0, 64, 0)

    // ---------------------------------------------------------------- 连接合法性

    @Test
    fun `同轴同平面且距离小于20的两根横轴可以连接`() {
        // 轴沿 X，带沿 Z 方向延伸 10 格
        assertNull(BeltMath.validate(a, GearAxis.X, LPos(0, 64, 10), GearAxis.X))
        // 轴沿 Z，带沿 X 方向
        assertNull(BeltMath.validate(a, GearAxis.Z, LPos(-7, 64, 0), GearAxis.Z))
    }

    @Test
    fun `轴向不同不能连接`() {
        assertEquals(BeltReject.AXIS_MISMATCH, BeltMath.validate(a, GearAxis.X, LPos(0, 64, 5), GearAxis.Z))
    }

    @Test
    fun `传动杆的轴沿带方向时不能连接`() {
        // 两根 X 轴传动杆沿 X 摆放：原版 axis.choose(diff) != 0 拒绝
        assertEquals(BeltReject.AXIS_ALONG_BELT, BeltMath.validate(a, GearAxis.X, LPos(5, 64, 0), GearAxis.X))
    }

    @Test
    fun `距离达到20格被拒绝，19格可以`() {
        // Create closerThan(20)：严格小于
        assertEquals(BeltReject.TOO_LONG, BeltMath.validate(a, GearAxis.X, LPos(0, 64, 20), GearAxis.X))
        assertNull(BeltMath.validate(a, GearAxis.X, LPos(0, 64, 19), GearAxis.X))
    }

    @Test
    fun `不在同一直线上被拒绝`() {
        // dz=5, dx=2：没有恰好一对绝对值相等
        assertEquals(BeltReject.AXIS_ALONG_BELT, BeltMath.validate(a, GearAxis.Z, LPos(2, 64, 5), GearAxis.Z))
        assertEquals(BeltReject.NOT_STRAIGHT, BeltMath.validate(a, GearAxis.X, LPos(0, 66, 5), GearAxis.X))
    }

    @Test
    fun `斜向和竖直带原版合法但本插件明确不支持`() {
        // 45° 斜坡：原版允许，本插件简化为只做水平
        assertEquals(BeltReject.UNSUPPORTED, BeltMath.validate(a, GearAxis.X, LPos(0, 67, 3), GearAxis.X))
    }

    @Test
    fun `非传动杆和同一格被拒绝`() {
        assertEquals(BeltReject.NOT_SHAFT, BeltMath.validate(a, null, LPos(0, 64, 3), GearAxis.X))
        assertEquals(BeltReject.SAME_POS, BeltMath.validate(a, GearAxis.X, a, GearAxis.X))
    }

    @Test
    fun `两端转向相反或中间有方块被拒绝`() {
        assertEquals(
            BeltReject.OPPOSITE_SPIN,
            BeltMath.validate(a, GearAxis.X, LPos(0, 64, 4), GearAxis.X, rpmA = 32.0, rpmB = -32.0),
        )
        // 一端停转不算相反（原版 speed != 0 才比较）
        assertNull(BeltMath.validate(a, GearAxis.X, LPos(0, 64, 4), GearAxis.X, rpmA = 32.0, rpmB = 0.0))
        assertEquals(
            BeltReject.BLOCKED,
            BeltMath.validate(a, GearAxis.X, LPos(0, 64, 4), GearAxis.X, blocked = { it.z == 2 }),
        )
    }

    @Test
    fun `传送带格子含两端且分出首中尾`() {
        val line = BeltLine(a, LPos(0, 64, 3))
        assertEquals(4, line.length)
        assertEquals("start", line.partOf(a))
        assertEquals("middle", line.partOf(LPos(0, 64, 1)))
        assertEquals("end", line.partOf(LPos(0, 64, 3)))
        assertTrue(line.contains(0, 64, 2))
        assertTrue(!line.contains(0, 65, 2))
    }

    @Test
    fun `中段插了传动杆的格子给 middle_shaft 部位`() {
        val line = BeltLine(a, LPos(0, 64, 3))
        val withShaft = setOf(LPos(0, 64, 1), LPos(0, 64, 3))
        // 中段有传动杆 → middle_shaft（要套和两端同款包环）
        assertEquals("middle_shaft", line.partOf(LPos(0, 64, 1)) { it in withShaft })
        // 两端格不管有没有传动件都还是 start / end：那里本来就是驱动轴格
        assertEquals("start", line.partOf(a) { it in withShaft })
        assertEquals("end", line.partOf(LPos(0, 64, 3)) { it in withShaft })
        // 默认查询（没有中段传动杆）口径不变 → middle，包环不该出现在空格上
        assertEquals("middle", line.partOf(LPos(0, 64, 1)))
        // 变体名必须与 belt.yml 逐字一致（still 不带后缀，其余 部位_档位）
        assertEquals("middle_shaft", BeltMath.variantOf(line.partOf(LPos(0, 64, 1)) { it in withShaft }, "still"))
        assertEquals("middle_shaft_p1x8", BeltMath.variantOf(line.partOf(LPos(0, 64, 1)) { it in withShaft }, "p1x8"))
    }

    // ---------------------------------------------------------------- 中间格占用（bug 回归）

    @Test
    fun `空气格不算阻挡`() {
        // 真空气格：没有传动件、没有 lore、可替换 → 可以通过
        assertFalse(BeltMath.middleCellBlocks(GearAxis.X, null, null, null, replaceable = true))
    }

    @Test
    fun `真实不可替换方块算阻挡`() {
        assertTrue(BeltMath.middleCellBlocks(GearAxis.X, null, null, null, replaceable = false))
    }

    @Test
    fun `传送带自身的幽灵占位不算阻挡`() {
        // belt_connector 被历史放置监听误写成 lore 占位，但这格其实是空气 —— 必须不阻挡
        assertFalse(BeltMath.middleCellBlocks(GearAxis.X, null, null, "create:belt_connector", replaceable = true))
        // 传送带分段家具的占位同理
        assertFalse(BeltMath.middleCellBlocks(GearAxis.X, null, null, "create:belt", replaceable = true))
        assertFalse(BeltMath.middleCellBlocks(GearAxis.X, null, null, "create:belt_segment_middle", replaceable = true))
        assertTrue(BeltMath.isBeltGhostLore("create:belt_connector"))
        assertTrue(BeltMath.isBeltGhostLore("create:belt_segment_start"))
        assertFalse(BeltMath.isBeltGhostLore("create:depot"))
        assertFalse(BeltMath.isBeltGhostLore(null))
    }

    @Test
    fun `真实非传动件家具算阻挡`() {
        // depot / funnel 之类有 lore 登记、真实存在的家具 —— 传送带不该穿过
        assertTrue(BeltMath.middleCellBlocks(GearAxis.X, null, null, "create:depot", replaceable = true))
    }

    @Test
    fun `同轴传动杆可穿过其余传动件算阻挡`() {
        // 同轴传动杆：不阻挡（Create 口径）
        assertFalse(BeltMath.middleCellBlocks(GearAxis.X, GearType.SHAFT, GearAxis.X, "create:shaft", replaceable = true))
        // 异轴传动杆：阻挡
        assertTrue(BeltMath.middleCellBlocks(GearAxis.X, GearType.SHAFT, GearAxis.Z, "create:shaft", replaceable = true))
        // 其它传动件（小齿轮）：阻挡
        assertTrue(BeltMath.middleCellBlocks(GearAxis.X, GearType.SMALL, GearAxis.X, "create:cogwheel", replaceable = true))
    }

    @Test
    fun `传送带分段计划给出统一朝向与部位`() {
        // 沿 +Z：yaw = 0（南），首中尾正确
        val zPlans = BeltMath.segmentPlans(BeltLine(LPos(0, 64, 0), LPos(0, 64, 3)))
        assertEquals(4, zPlans.size)
        assertTrue(zPlans.all { it.yaw == 0f })
        assertEquals(listOf("start", "middle", "middle", "end"), zPlans.map { it.part })
        assertEquals(listOf(0, 1, 2, 3), zPlans.map { it.z })
        assertTrue(zPlans.all { it.y == 64 })

        // 沿 +X（start→end 向东）：yaw = 270
        val xPlans = BeltMath.segmentPlans(BeltLine(LPos(0, 64, 0), LPos(5, 64, 0)))
        assertEquals(6, xPlans.size)
        assertTrue(xPlans.all { it.yaw == 270f })
        assertEquals("start", xPlans.first().part)
        assertEquals("end", xPlans.last().part)

        // 反向沿 X（start→end 向西）：yaw = 90
        val xBack = BeltMath.segmentPlans(BeltLine(LPos(5, 64, 0), LPos(0, 64, 0)))
        assertTrue(xBack.all { it.yaw == 90f })
    }

    @Test
    fun `分段计划把插了传动杆的中段格标成 middle_shaft`() {
        // 带生成时中段格可能已经插着传动杆（同轴传动杆不算中间阻挡），这一格必须直接落包环变体
        val line = BeltLine(LPos(0, 64, 0), LPos(0, 64, 3))
        val plans = BeltMath.segmentPlans(line) { it == LPos(0, 64, 2) }
        assertEquals(listOf("start", "middle", "middle_shaft", "end"), plans.map { it.part })
    }

    @Test
    fun `validate 对中间真实方块报 BLOCKED 对幽灵占位放行`() {
        // 中间格 z=2 是真实方块 → BLOCKED
        assertEquals(
            BeltReject.BLOCKED,
            BeltMath.validate(a, GearAxis.X, LPos(0, 64, 4), GearAxis.X, blocked = { it.z == 2 }),
        )
        // 中间格只有 belt_connector 幽灵占位 → 不阻挡，可以连接
        assertNull(
            BeltMath.validate(
                a, GearAxis.X, LPos(0, 64, 4), GearAxis.X,
                blocked = { BeltMath.middleCellBlocks(GearAxis.X, null, null, "create:belt_connector", replaceable = true) },
            ),
        )
    }

    // ---------------------------------------------------------------- 速度

    @Test
    fun `物品速度与转速成正比，停转为0`() {
        assertEquals(0.0, BeltMath.itemSpeed(0.0))
        val s32 = BeltMath.itemSpeed(32.0)
        val s64 = BeltMath.itemSpeed(64.0)
        assertEquals(32.0 / 480.0, s32, 1e-12)
        assertEquals(2 * s32, s64, 1e-12)
        // 反转只改方向不改快慢
        assertEquals(s32, BeltMath.itemSpeed(-32.0), 1e-12)
    }

    @Test
    fun `停转时物品不动，反转时方向相反`() {
        assertEquals(5.0, BeltMath.advance(5.0, GearAxis.Z, 0.0, 20))
        val fwd = BeltMath.advance(5.0, GearAxis.Z, 48.0, 10) - 5.0
        val back = BeltMath.advance(5.0, GearAxis.Z, -48.0, 10) - 5.0
        assertEquals(1.0, kotlin.math.abs(fwd), 1e-9) // 48/480*10 = 1 格
        assertEquals(-fwd, back, 1e-9)
    }

    @Test
    fun `方向口径与Create的getMovementFacing一致`() {
        // Create：(speed<0) xor (axis==X) → 负向
        assertEquals(1, BeltMath.movementSign(GearAxis.Z, 10.0))
        assertEquals(-1, BeltMath.movementSign(GearAxis.Z, -10.0))
        assertEquals(-1, BeltMath.movementSign(GearAxis.X, 10.0))
        assertEquals(1, BeltMath.movementSign(GearAxis.X, -10.0))
        assertEquals(0, BeltMath.movementSign(GearAxis.X, 0.0))
    }
}
