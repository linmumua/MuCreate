package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearNetwork
import com.linmumua.mucreate.gear.GearType
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 传送带「速度随转速线性变化」的回归测试。
 *
 * 锁定的业务结果（原版 Create 6.0.10 口径）：
 * - `BeltBlockEntity.getBeltMovementSpeed() = speed / 480`，**线性、无下限**：
 *   1 RPM 恰好 1/480 格每 tick（480 tick 走 1 格），0 转速纹丝不动；
 * - 带面滚动速度必须同比（`|rpm| / 30` 像素每 tick）。旧实现把滚动压成 1/2/4 三档、
 *   低于 48 RPM 一律按 1 px/tick 播，等于把 0.001~48 RPM 全都播成 30 RPM 的观感——
 *   用户报的「转速降下来带速降不下去」就是这一条，所以这里逐档卡住它。
 *
 * @author linmumua
 */
class BeltSpeedCurveTest {

    private val xLine = BeltLine(LPos(0, 64, 0), LPos(4, 64, 0))
    private val zLine = BeltLine(LPos(0, 64, 0), LPos(0, 64, 4))

    // ------------------------------------------------------------------ 物品速度曲线

    @Test
    fun `停转时物品与带面都不动`() {
        assertEquals(0.0, BeltMath.itemSpeed(0.0))
        // advance 返回的是「推进后的坐标」：停转必须原地不动
        assertEquals(1.25, BeltMath.advance(1.25, GearAxis.X, 0.0, 2), 1e-12)
        assertEquals(0, BeltMath.movementSign(GearAxis.X, 0.0))
        assertEquals("still", BeltMath.scrollState(xLine, 0.0))
    }

    @Test
    fun `1 RPM 对应原版带速 480 tick 走一格`() {
        assertEquals(1.0 / 480.0, BeltMath.itemSpeed(1.0), 1e-12)
        // 一个完整原版转速周期：480 tick 正好推进 1 格；沿带坐标的方向由 movementSign 决定
        // （原版 getMovementFacing 的 `(speed<0) xor (axis==X)`：X 轴带正转朝 -X、Z 轴带正转朝 +Z）
        val signX = BeltMath.movementSign(GearAxis.X, 1.0)
        val signZ = BeltMath.movementSign(GearAxis.Z, 1.0)
        assertEquals(-1, signX)
        assertEquals(1, signZ)
        assertEquals(signX.toDouble(), BeltMath.advance(0.0, GearAxis.X, 1.0, 480), 1e-9)
        assertEquals(signZ.toDouble(), BeltMath.advance(0.0, GearAxis.Z, 1.0, 480), 1e-9)
        // 反转一个周期后回到原点
        assertEquals(0.0, BeltMath.advance(0.0, GearAxis.X, 1.0, 480) + BeltMath.advance(0.0, GearAxis.X, -1.0, 480), 1e-9)
    }

    @Test
    fun `物品速度与转速成正比且无下限`() {
        for (rpm in listOf(0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0, 256.0)) {
            assertEquals(rpm / 480.0, BeltMath.itemSpeed(rpm), 1e-12, "rpm=$rpm")
            // 加倍转速必须恰好加倍速度（旧实现里任何 clamp 都会让这条挂掉）
            assertEquals(2 * BeltMath.itemSpeed(rpm), BeltMath.itemSpeed(rpm * 2), 1e-12, "rpm=$rpm")
        }
        // 低速端必须能低到"几乎不动"：4 RPM = 每 tick 1/120 格
        assertTrue(BeltMath.itemSpeed(4.0) < 0.01)
    }

    // ------------------------------------------------------------------ 带面滚动曲线

    @Test
    fun `带面滚动速度与物品速度同源`() {
        for (rpm in listOf(1.0, 8.0, 30.0, 60.0, 120.0, 256.0)) {
            // 带面 1 格 = 16 像素，物品 1 格/tick ⇒ 16 px/tick
            assertEquals(BeltMath.itemSpeed(rpm) * 16.0, BeltMath.scrollPxPerTick(rpm), 1e-12, "rpm=$rpm")
        }
        assertEquals(1.0, BeltMath.scrollPxPerTick(30.0), 1e-12)
    }

    @Test
    fun `低速时带面滚动档位随转速下降`() {
        // 旧实现：4 RPM 与 32 RPM 都落到 1 px/tick（30 RPM 的观感），这条会直接失败
        val slow = BeltMath.scrollRungFor(4.0).pxPerTick
        val fast = BeltMath.scrollRungFor(32.0).pxPerTick
        assertTrue(slow < fast / 4.0, "4 RPM 的带面必须明显慢于 32 RPM：$slow vs $fast")
        // 极低速之间也要能分出档（不再被"最低 1 px/tick"顶住）
        assertTrue(BeltMath.scrollRungFor(0.5).pxPerTick < BeltMath.scrollRungFor(1.0).pxPerTick)
        assertTrue(BeltMath.scrollRungFor(1.0).pxPerTick < BeltMath.scrollRungFor(8.0).pxPerTick)
        // 1 RPM 的理论滚动速度是 1/30 px/tick，档位必须落在同一量级（相对误差 < 60%）
        val one = BeltMath.scrollRungFor(1.0).pxPerTick
        assertTrue(abs(one - 1.0 / 30.0) / (1.0 / 30.0) < 0.6, "1 RPM 档位=$one")
    }

    @Test
    fun `档位阶梯单调且低速段细分足够`() {
        val rungs = BeltMath.SCROLL_RUNGS
        assertTrue(rungs.size >= 12, "档位太少会退化成档位取整：${rungs.size}")
        assertEquals(rungs.map { it.pxPerTick }.sorted(), rungs.map { it.pxPerTick })
        for ((a, b) in rungs.zipWithNext()) {
            // 低速段必须细（相邻 ≤ 1.5 倍），高速段贴图本来就在糊成一片，2 倍跨度可接受
            val limit = if (a.pxPerTick < 2.0) 1.5 else 2.0
            assertTrue(b.pxPerTick / a.pxPerTick <= limit + 1e-9, "${a.suffix} → ${b.suffix} 跨度过大")
        }
        // 每个档位的动画帧数必须是整数（16 行贴图平移 step 像素整除）
        for (r in rungs) assertEquals(0, 16 % r.step, "step 必须整除 16：${r.suffix}")
    }

    @Test
    fun `档位随转速单调不减`() {
        var prev = 0.0
        for (rpm in listOf(0.1, 0.5, 1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0, 256.0)) {
            val px = BeltMath.scrollRungFor(rpm).pxPerTick
            assertTrue(px >= prev, "rpm=$rpm 的档位回退了")
            prev = px
        }
    }

    @Test
    fun `滚动方向只由走向与符号决定`() {
        assertEquals("still", BeltMath.scrollState(xLine, 0.0))
        for (rpm in listOf(4.0, 30.0, 128.0)) {
            val state = BeltMath.scrollState(xLine, rpm)
            val towardEnd = BeltMath.movementSign(xLine.axis, rpm) * BeltMath.startToEndSign(xLine) > 0
            assertEquals(if (towardEnd) 'p' else 'n', state[0], "rpm=$rpm state=$state")
            // 反转只翻方向，档位不变
            assertEquals(state.substring(1), BeltMath.scrollState(xLine, -rpm).substring(1))
        }
        assertEquals("still", BeltMath.scrollState(zLine, 0.0))
    }

    // ------------------------------------------------------------------ 中段传动杆

    @Test
    fun `中段传动杆轴向必须垂直于带走向`() {
        assertEquals(GearAxis.Z, BeltMath.middleShaftAxis(GearAxis.X))
        assertEquals(GearAxis.X, BeltMath.middleShaftAxis(GearAxis.Z))
        // 沿 X 走的带：中段轴只能是 Z
        assertTrue(BeltMath.middleShaftAxisOk(GearAxis.X, GearAxis.Z))
        assertTrue(!BeltMath.middleShaftAxisOk(GearAxis.X, GearAxis.X))
        assertTrue(!BeltMath.middleShaftAxisOk(GearAxis.X, GearAxis.Y))
        assertTrue(!BeltMath.middleShaftAxisOk(GearAxis.X, null))
        assertTrue(BeltMath.middleShaftAxisOk(GearAxis.Z, GearAxis.X))
    }

    @Test
    fun `中段传动杆串进传动链且两端同速`() {
        val belt = Belt("w", BeltLine(LPos(0, 64, 0), LPos(0, 64, 4)))
        // 沿 Z 的带：两端与中段传动杆都绕 X 轴；中段在 (0,64,2)
        val shafts = mapOf(
            Triple(0, 64, 0) to GearAxis.X,
            Triple(0, 64, 2) to GearAxis.X,
            Triple(0, 64, 4) to GearAxis.X,
        )
        val links = BeltMath.beltLinks("w", listOf(belt)) { _, x, y, z -> shafts[Triple(x, y, z)] }
        // A → 中段 → B 串成两条边（不再额外补 A↔B 直连，避免闭环）
        assertEquals(
            listOf(Triple(0, 64, 0) to Triple(0, 64, 2), Triple(0, 64, 2) to Triple(0, 64, 4)),
            links,
        )

        val motor = GearNetwork.Node(-1, 64, 0, GearType.CREATIVE_MOTOR, GearAxis.X, shaftDir = Triple(1, 0, 0))
        val a = GearNetwork.Node(0, 64, 0, GearType.SHAFT, GearAxis.X)
        val mid = GearNetwork.Node(0, 64, 2, GearType.SHAFT, GearAxis.X)
        val b = GearNetwork.Node(0, 64, 4, GearType.SHAFT, GearAxis.X)
        val r = GearNetwork().solveDetailed(listOf(motor, a, mid, b), links = links)
        val ra = r.speeds.getValue(a)
        assertTrue(ra.rpm > 0.0)
        assertEquals(ra.rpm, r.speeds.getValue(mid).rpm, 1e-9)
        assertEquals(ra.rpm, r.speeds.getValue(b).rpm, 1e-9)
        assertTrue(r.conflicts.isEmpty(), "中段轴串成链不该产生方向冲突")
    }

    @Test
    fun `轴向不对的中段轴不参与联动`() {
        val belt = Belt("w", BeltLine(LPos(0, 64, 0), LPos(0, 64, 4)))
        // 中段轴上沿带走向（Z 轴）——非法姿态，必须忽略
        val links = BeltMath.beltLinks("w", listOf(belt)) { _, x, _, z ->
            if (x == 0 && z == 2) GearAxis.Z else null
        }
        assertEquals(listOf(Triple(0, 64, 0) to Triple(0, 64, 4)), links)
    }

    @Test
    fun `没有中段轴时仍是一条两端直连`() {
        val belt = Belt("w", BeltLine(LPos(0, 64, 0), LPos(0, 64, 4)))
        assertEquals(
            listOf(Triple(0, 64, 0) to Triple(0, 64, 4)),
            BeltMath.beltLinks("w", listOf(belt)),
        )
    }
}
