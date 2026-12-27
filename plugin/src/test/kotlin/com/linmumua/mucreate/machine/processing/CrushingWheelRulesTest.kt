package com.linmumua.mucreate.machine.processing

import com.linmumua.mucreate.gear.GearAxis
import org.bukkit.Material
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 粉碎轮缝隙规则的单测（数值逆向自 Create 6.0.10）。
 *
 * 业务原因：粉碎轮是玩家最早接触的矿物翻倍机器。时长、伤害、守恒任何一项偏离原版，
 * 玩家按 Create 经验搭的产线就会"变慢 / 不伤怪 / 少出矿"，且没有报错可查。
 *
 * @author linmumua
 */
class CrushingWheelRulesTest {

    // ============================================== 处理时长
    @Test
    fun `单个物品按原版逐 tick 模拟、转速只影响出配方后的阶段`() {
        // 单个物品：log2(1)=0 → 前段每 tick 恒扣 20（与转速无关）。
        // 配方 250，32 RPM：speed = 32/50*4 = 2.56
        // 前段：250 → 230 … 10，第 12 tick 跌破 20 出配方；后段 10/2.56 → 4 tick 归零。共 16 tick。
        assertEquals(16, CrushingWheelRules.processTicks(250, 32.0, 1))
        // 256 RPM：speed = 20.48 → 夹到 20，后段 1 tick。共 13 tick。
        assertEquals(13, CrushingWheelRules.processTicks(250, 256.0, 1))
    }

    @Test
    fun `整堆越大越慢、转速越高越快`() {
        // 业务原因：原版按 log2(堆叠数) 降速，防止一整组矿石瞬间粉碎完；
        // 同时转速必须有意义，否则高转速传动白搭。
        val small = CrushingWheelRules.processTicks(250, 64.0, 2)!!
        val big = CrushingWheelRules.processTicks(250, 64.0, 64)!!
        assertTrue(big > small, "64 个应比 2 个慢：$big vs $small")
        val slow = CrushingWheelRules.processTicks(250, 16.0, 64)!!
        val fast = CrushingWheelRules.processTicks(250, 128.0, 64)!!
        assertTrue(fast < slow, "高转速应更快：$fast vs $slow")
    }

    @Test
    fun `一整组 64 个在 32 RPM 下的时长与原版公式一致`() {
        // speed = 2.56，log2(64)=6 → 前段 rate = clamp(0.4267, 0.25, 20)
        // 前段：从 250 扣到 < 20 需 ceil(230/0.42667) = 540 tick（按 float 累计），后段 ceil(19.x/2.56)
        val ticks = CrushingWheelRules.processTicks(250, 32.0, 64)!!
        assertTrue(ticks in 540..552, "实际 $ticks")
    }

    @Test
    fun `停转不工作`() {
        assertNull(CrushingWheelRules.processTicks(250, 0.0, 1))
        assertNull(CrushingWheelRules.processTicks(250, 0.0005, 1))
    }

    @Test
    fun `极低转速时长有限`() {
        // 业务原因：不能死循环卡住 region 线程。
        val t = CrushingWheelRules.processTicks(250, 0.01, 64)
        assertNotNull(t)
        assertTrue(t <= ProcessingSpeed.MAX_DURATION_TICKS)
    }

    // ============================================== 伤害
    @Test
    fun `伤害为原版默认 4 点、不随转速缩放、停转为 0`() {
        // 业务原因：原版 crushingDamage 是固定配置值，转速只决定"转不转"。
        assertEquals(4.0, CrushingWheelRules.damageFor(1.0))
        assertEquals(4.0, CrushingWheelRules.damageFor(256.0))
        assertEquals(4.0, CrushingWheelRules.damageFor(-64.0))
        assertEquals(0.0, CrushingWheelRules.damageFor(0.0))
    }

    @Test
    fun `创造、旁观、和平玩家与非生物不受伤`() {
        assertTrue(CrushingWheelRules.shouldHurt(true, 32.0, false, false))
        assertFalse(CrushingWheelRules.shouldHurt(true, 32.0, true, false))
        assertFalse(CrushingWheelRules.shouldHurt(true, 32.0, false, true))
        assertFalse(CrushingWheelRules.shouldHurt(false, 32.0, false, false))
        assertFalse(CrushingWheelRules.shouldHurt(true, 0.0, false, false))
    }

    // ============================================== 捕获
    @Test
    fun `刚从本缝隙吐出的产物不再被捕获`() {
        // 业务原因：产物（如碎石→沙砾→沙子）若被同一缝隙再吃一次，会链式加工、跳过玩家设计的产线。
        assertFalse(CrushingWheelRules.shouldCapture("w:1,64,0", "w:1,64,0"))
        assertTrue(CrushingWheelRules.shouldCapture("w:9,64,0", "w:1,64,0"))
        assertTrue(CrushingWheelRules.shouldCapture(null, "w:1,64,0"))
    }

    @Test
    fun `无配方物品同样被吸入并按原版100基准计时后销毁`() {
        // 业务原因：原版 checkEntityForProcessing 不看配方，applyRecipe 无配方走 inventory.clear()；
        // 玩家把粉碎轮当"垃圾桶"用，若无配方物品不被吸入，就会卡在缝隙里堵住后续原料。
        // 捕获判定不再接受"是否有配方"参数：任何不带本缝隙 bypass 标记的物品都会被捕获。
        assertTrue(CrushingWheelRules.shouldCapture(null, "w:1,64,0"))
        assertEquals(100, CrushingWheelRules.NO_RECIPE_TICKS)
        // 32 RPM、单个：前段每 tick 扣 20，100→80→…→0 不会跌破 20 前出配方，按原版逐 tick 有限结束
        val t = CrushingWheelRules.processTicks(CrushingWheelRules.NO_RECIPE_TICKS, 32.0, 1)
        assertNotNull(t)
        assertTrue(t in 1..ProcessingSpeed.MAX_DURATION_TICKS)
        // 停转不处理（不会在没转的轮子之间销毁玩家物品）
        assertNull(CrushingWheelRules.processTicks(CrushingWheelRules.NO_RECIPE_TICKS, 0.0, 1))
    }

    @Test
    fun `捕获范围覆盖缝隙上方和仍在下落的下一格、不吸走下方已落地的物品`() {
        // 业务原因：缝隙在服务端是空气、没有原版控制器方块托住；10 tick 一个周期，
        // 下落物品可能已经掉到缝隙下一格。只看缝隙一格会整段漏掉（实测"丢进去没反应"）。
        // 但缝隙下方已落地的东西（刚吐出的产物、下面传送带上的物品）不能被吸回。
        assertTrue(CrushingWheelRules.inCaptureRange(0, onGround = false))
        assertTrue(CrushingWheelRules.inCaptureRange(1, onGround = false))
        assertTrue(CrushingWheelRules.inCaptureRange(CrushingWheelRules.CAPTURE_ABOVE, onGround = true))
        assertTrue(CrushingWheelRules.inCaptureRange(-1, onGround = false))
        assertFalse(CrushingWheelRules.inCaptureRange(-1, onGround = true))
        assertFalse(CrushingWheelRules.inCaptureRange(-2, onGround = false))
        assertFalse(CrushingWheelRules.inCaptureRange(CrushingWheelRules.CAPTURE_ABOVE + 1, onGround = false))
    }

    @Test
    fun `水平面缝隙只沿出口轴两侧捕获、垂直轴不匹配`() {
        // 出口轴 X：只认 dx = ±CAPTURE_SIDE、dz = 0；出口轴 Z：只认 dz = ±CAPTURE_SIDE、dx = 0。
        assertTrue(CrushingWheelRules.inSideCaptureRange(1, 0, GearAxis.X))
        assertTrue(CrushingWheelRules.inSideCaptureRange(-1, 0, GearAxis.X))
        assertTrue(CrushingWheelRules.inSideCaptureRange(0, 0, GearAxis.X))
        assertFalse(CrushingWheelRules.inSideCaptureRange(2, 0, GearAxis.X))
        assertFalse(CrushingWheelRules.inSideCaptureRange(0, 1, GearAxis.X))
        assertTrue(CrushingWheelRules.inSideCaptureRange(0, 1, GearAxis.Z))
        assertTrue(CrushingWheelRules.inSideCaptureRange(0, -1, GearAxis.Z))
        assertFalse(CrushingWheelRules.inSideCaptureRange(1, 0, GearAxis.Z))
        assertFalse(CrushingWheelRules.inSideCaptureRange(0, 0, GearAxis.Y))
    }

    @Test
    fun `堆叠数变化要重新计时`() {
        // 业务原因：时长依赖堆叠数，若合堆后继承进度，大堆会按小堆的时长白捡产物。
        val a = CrushingWheelRules.signature("u1", "COBBLESTONE", 1)
        val b = CrushingWheelRules.signature("u1", "COBBLESTONE", 2)
        assertTrue(a != b)
    }

    // ============================================== 守恒
    @Test
    fun `整堆处理时保底产物恰好为 个数乘堆叠数`() {
        // 业务原因：原版对堆里每个物品各摇一次；少算是吞矿，多算是复制。
        val outputs = listOf(
            ProcessingRecipes.Output(Material.SAND, 1),
            ProcessingRecipes.Output(Material.FLINT, 1, 0.1),
        )
        val never = CrushingWheelRules.rollStack(outputs, 37) { 0.99 }
        assertEquals(listOf(ProcessingRecipes.Output(Material.SAND, 37)), never)
        val always = CrushingWheelRules.rollStack(outputs, 37) { 0.0 }
        assertEquals(37, always.first { it.material == Material.SAND }.amount)
        assertEquals(37, always.first { it.material == Material.FLINT }.amount)
    }

    @Test
    fun `拆堆总数不变`() {
        val parts = CrushingWheelRules.splitStacks(150, 64)
        assertEquals(listOf(64, 64, 22), parts)
        assertEquals(150, parts.sum())
        assertEquals(emptyList(), CrushingWheelRules.splitStacks(0, 64))
    }

    // ============================================== 出口方向（六种正交摆法）
    @Test
    fun `水平并排的轮子出口竖直且随负端轮转向翻转`() {
        // 两轮沿 X 并排、轴沿 Z：Z × X = +Y。负端轮正转朝上、反转朝下（原版如此，不是固定向下）。
        assertEquals(Triple(0, 1, 0), CrushingWheelRules.outputDirection(GearAxis.X, GearAxis.Z, 32.0))
        assertEquals(Triple(0, -1, 0), CrushingWheelRules.outputDirection(GearAxis.X, GearAxis.Z, -32.0))
        // 两轮沿 Z 并排、轴沿 X：X × Z = -Y。
        assertEquals(Triple(0, -1, 0), CrushingWheelRules.outputDirection(GearAxis.Z, GearAxis.X, 32.0))
        assertEquals(Triple(0, 1, 0), CrushingWheelRules.outputDirection(GearAxis.Z, GearAxis.X, -32.0))
    }

    @Test
    fun `上下叠放的轮子水平吐出且两种轮轴都正确`() {
        // 两轮沿 Y 叠放、轴沿 X：X × Y = +Z，方向随负端轮转向。
        assertEquals(Triple(0, 0, 1), CrushingWheelRules.outputDirection(GearAxis.Y, GearAxis.X, 32.0))
        assertEquals(Triple(0, 0, -1), CrushingWheelRules.outputDirection(GearAxis.Y, GearAxis.X, -32.0))
        // 两轮沿 Y 叠放、轴沿 Z：Z × Y = -X。
        assertEquals(Triple(-1, 0, 0), CrushingWheelRules.outputDirection(GearAxis.Y, GearAxis.Z, 32.0))
        assertEquals(Triple(1, 0, 0), CrushingWheelRules.outputDirection(GearAxis.Y, GearAxis.Z, -32.0))
    }

    @Test
    fun `六种正交摆法都能配对、缝隙坐标正确、出口轴与朝向正确`() {
        data class Case(
            val wheelAxis: GearAxis,
            val gapAxis: GearAxis,
            val offset: Triple<Int, Int, Int>,
            val positiveExit: Triple<Int, Int, Int>,
        )
        val cases = listOf(
            // 标准水平并排：轮轴 Z / 缝隙 X → 出口 +Y
            Case(GearAxis.Z, GearAxis.X, Triple(2, 0, 0), Triple(0, 1, 0)),
            // 竖直叠放：轮轴 Z / 缝隙 Y → 出口 -X
            Case(GearAxis.Z, GearAxis.Y, Triple(0, 2, 0), Triple(-1, 0, 0)),
            // 竖直叠放：轮轴 X / 缝隙 Y → 出口 +Z
            Case(GearAxis.X, GearAxis.Y, Triple(0, 2, 0), Triple(0, 0, 1)),
            // 水平并排（另一方向）：轮轴 X / 缝隙 Z → 出口 -Y
            Case(GearAxis.X, GearAxis.Z, Triple(0, 0, 2), Triple(0, -1, 0)),
            // 平躺轮水平并排：轮轴 Y / 缝隙 X → 出口 -Z
            Case(GearAxis.Y, GearAxis.X, Triple(2, 0, 0), Triple(0, 0, -1)),
            // 平躺轮水平并排：轮轴 Y / 缝隙 Z → 出口 +X
            Case(GearAxis.Y, GearAxis.Z, Triple(0, 0, 2), Triple(1, 0, 0)),
        )
        for (c in cases) {
            val a = CrushingWheelPairing.Wheel(0, 64, 0, c.wheelAxis, 32.0)
            val b = CrushingWheelPairing.Wheel(
                c.offset.first, 64 + c.offset.second, c.offset.third, c.wheelAxis, -32.0,
            )
            val pair = CrushingWheelPairing.pair(a, b, middleIsEmpty = true)
            assertNotNull(pair, "摆法应能配对：${c.wheelAxis}/${c.gapAxis}")
            assertEquals(c.gapAxis, pair.gapAxis, "缝隙轴：${c.wheelAxis}/${c.gapAxis}")
            assertEquals(c.offset.first / 2, pair.crushX, "缝隙 X：${c.wheelAxis}/${c.gapAxis}")
            assertEquals(64 + c.offset.second / 2, pair.crushY, "缝隙 Y：${c.wheelAxis}/${c.gapAxis}")
            assertEquals(c.offset.third / 2, pair.crushZ, "缝隙 Z：${c.wheelAxis}/${c.gapAxis}")
            val expectedExitAxis = when {
                c.positiveExit.first != 0 -> GearAxis.X
                c.positiveExit.second != 0 -> GearAxis.Y
                else -> GearAxis.Z
            }
            assertEquals(expectedExitAxis, CrushingWheelRules.exitAxis(c.gapAxis, c.wheelAxis))
            // a 在缝隙轴负端（偏移全为正），referenceRpm 应为 +32；正转出口 = positiveExit
            assertEquals(32.0, pair.referenceRpm)
            assertEquals(
                c.positiveExit,
                CrushingWheelRules.outputDirection(pair.gapAxis, c.wheelAxis, pair.referenceRpm),
                "出口方向：${c.wheelAxis}/${c.gapAxis}",
            )
            // 反序配对必须得到同一个参考轮与同一个出口，不能随遍历顺序翻转
            val reversed = CrushingWheelPairing.pair(b, a, middleIsEmpty = true)
            assertNotNull(reversed)
            assertEquals(pair.referenceRpm, reversed.referenceRpm, "参考轮：${c.wheelAxis}/${c.gapAxis}")
            assertEquals(
                c.positiveExit,
                CrushingWheelRules.outputDirection(reversed.gapAxis, c.wheelAxis, reversed.referenceRpm),
                "反序出口：${c.wheelAxis}/${c.gapAxis}",
            )
        }
    }

    // ============================================== 转速非零即可配对（根因隔离）
    @Test
    fun `只要两轮转速非零就能形成粉碎区`() {
        // 业务原因：本模块不负责传动接入；只要 TrackerRegistry 给出非零转速，这里必须工作。
        val a = CrushingWheelPairing.Wheel(0, 64, 0, GearAxis.Z, 32.0)
        val b = CrushingWheelPairing.Wheel(2, 64, 0, GearAxis.Z, 32.0)
        assertNotNull(CrushingWheelPairing.pair(a, b, middleIsEmpty = true))
        assertNull(CrushingWheelPairing.pair(a.copy(signedRpm = 0.0), b, middleIsEmpty = true))
    }

    // 业务原因：玩家站在轮顶 / 缝隙边时必须被送进缝隙并夹住，否则永远不受粉碎伤害
    @Test
    fun `轮顶推力朝向缝隙且足以越过半格、已在缝隙上方不推`() {
        kotlin.test.assertTrue(CrushingWheelRules.topPush(1.0) > 0.0)
        kotlin.test.assertTrue(CrushingWheelRules.topPush(-1.0) < 0.0)
        kotlin.test.assertEquals(0.0, CrushingWheelRules.topPush(0.01))
        kotlin.test.assertTrue(CrushingWheelRules.topPush(5.0) <= 0.4)
    }

    @Test
    fun `缝隙内拉力指向中心且有上限`() {
        kotlin.test.assertTrue(CrushingWheelRules.centerPull(0.3) > 0.0)
        kotlin.test.assertTrue(CrushingWheelRules.centerPull(-0.3) < 0.0)
        kotlin.test.assertEquals(0.2, CrushingWheelRules.centerPull(10.0))
    }
}
