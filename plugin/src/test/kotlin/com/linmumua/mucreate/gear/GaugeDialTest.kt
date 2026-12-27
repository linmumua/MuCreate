package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 速度表 / 应力表指针读数。
 *
 * 期望值逐条来自 Create 6.0.10 的 `SpeedGaugeBlockEntity.getDialTarget` 与
 * `StressGaugeBlockEntity.updateFromNetwork`：改了分段点或上限，这里会失败。
 *
 * @author linmumua
 */
class GaugeDialTest {

    @Test
    fun `速度表三段映射与原版分段点一致`() {
        assertEquals(0.0, GaugeDial.speedDial(0.0), 1e-9, "停转指 0")
        assertEquals(0.225, GaugeDial.speedDial(15.0), 1e-9, "慢速段 [0,30) → [0,0.45)")
        assertEquals(0.45, GaugeDial.speedDial(30.0), 1e-9, "30 RPM 是中速起点")
        assertEquals(0.60, GaugeDial.speedDial(65.0), 1e-9, "中速段 [30,100) → [0.45,0.75)")
        assertEquals(0.75, GaugeDial.speedDial(100.0), 1e-9, "100 RPM 是快速起点")
        assertEquals(1.125, GaugeDial.speedDial(256.0), 1e-9, "256 RPM 满偏")
        assertEquals(1.125, GaugeDial.speedDial(1000.0), 1e-9, "超过上限钳位，不转出表盘")
        assertEquals(GaugeDial.speedDial(32.0), GaugeDial.speedDial(-32.0), 1e-9, "按 |RPM|，反转不影响读数")
    }

    @Test
    fun `应力表按占用比例 过载满偏 无容量为0`() {
        assertEquals(0.5, GaugeDial.stressDial(128.0, 256.0, false), 1e-9)
        assertEquals(0.0, GaugeDial.stressDial(64.0, 0.0, false), 1e-9, "没有容量（无源）指 0")
        assertEquals(1.125, GaugeDial.stressDial(300.0, 256.0, true), 1e-9, "过载时原版直接给 1.125")
    }

    @Test
    fun `档位至少16档 且覆盖0到满偏`() {
        assertTrue(GaugeDial.LEVELS >= 16)
        assertEquals(0, GaugeDial.levelOf(0.0))
        assertEquals(GaugeDial.LEVELS - 1, GaugeDial.levelOf(GaugeDial.MAX_DIAL))
        assertEquals("needle_0", GaugeDial.clipOf(0), "与模型的 needle_<k> 一致，不补零")
        assertEquals("needle_18", GaugeDial.clipOf(18))
        assertEquals(-101.25, GaugeDial.angleOf(18), 1e-9, "满偏 = -90° × 1.125")
        // 16 与 32 RPM 必须落在不同档：一档太粗时速度表对常见转速没有分辨力
        assertNotEquals(GaugeDial.levelOf(GaugeDial.speedDial(16.0)), GaugeDial.levelOf(GaugeDial.speedDial(32.0)))
    }

    @Test
    fun `接入传动网求解结果 速度表读自身转速 应力表读整网占用`() {
        // 马达(16 RPM, 背面朝 +X) → 速度表 → 应力表 → 辊压机（8 SU/RPM × 16 = 128 SU）
        val n = { x: Int, t: GearType -> GearNetwork.Node(x, 0, 0, t, GearAxis.X) }
        val motor = GearNetwork.Node(0, 0, 0, GearType.CREATIVE_MOTOR, GearAxis.X, shaftDir = Triple(1, 0, 0))
        val speedo = n(1, GearType.SPEEDOMETER)
        val stresso = n(2, GearType.STRESSOMETER)
        val press = n(3, GearType.MECHANICAL_PRESS)
        val r = GearNetwork().solveDetailed(listOf(motor, speedo, stresso, press))

        val s = GaugeDial.read(GearType.SPEEDOMETER, r.speeds.getValue(speedo).rpm, r.totalDemandSU, r.totalCapacitySU, r.isOverloaded)!!
        assertEquals(GaugeDial.levelOf(0.24), s.level, "16 RPM → dial 0.24")

        val t = GaugeDial.read(GearType.STRESSOMETER, r.speeds.getValue(stresso).rpm, r.totalDemandSU, r.totalCapacitySU, r.isOverloaded)!!
        assertEquals(0, t.level, "创造马达容量视为无限，占用比例约 0")

        assertNull(GaugeDial.read(GearType.SHAFT, 16.0, 0.0, 0.0, false), "非表类型没有读数")
    }

    @Test
    fun `两条互不相连的网络 应力表读数各自独立`() {
        // 网络 A（z=0）：水车 256 SU → 应力表 → 辊压机 8×8 = 64 SU → 占用 0.25
        val wheelA = GearNetwork.Node(0, 0, 0, GearType.WATER_WHEEL, GearAxis.X, active = true)
        val gaugeA = GearNetwork.Node(1, 0, 0, GearType.STRESSOMETER, GearAxis.X)
        val pressA = GearNetwork.Node(2, 0, 0, GearType.MECHANICAL_PRESS, GearAxis.X)
        // 网络 B（z=10）：水车 256 SU → 应力表 → 5 台辊压机 5×64 = 320 SU → 过载
        val wheelB = GearNetwork.Node(0, 0, 10, GearType.WATER_WHEEL, GearAxis.X, active = true)
        val gaugeB = GearNetwork.Node(1, 0, 10, GearType.STRESSOMETER, GearAxis.X)
        val pressesB = (2..6).map { GearNetwork.Node(it, 0, 10, GearType.MECHANICAL_PRESS, GearAxis.X) }

        val r = GearNetwork().solveDetailed(listOf(wheelA, gaugeA, pressA, wheelB, gaugeB) + pressesB)
        val a = r.networkStress.getValue(gaugeA)
        val b = r.networkStress.getValue(gaugeB)

        assertEquals(256.0, a.capacitySU, 1e-9, "A 只算自己的水车")
        assertEquals(64.0, a.demandSU, 1e-9, "A 只算自己的负载")
        assertEquals(320.0, b.demandSU, 1e-9)
        assertTrue(b.isOverloaded, "B 自身过载")
        assertTrue(!a.isOverloaded, "B 过载不能把 A 判成过载")

        val readA = GaugeDial.read(GearType.STRESSOMETER, 8.0, a.demandSU, a.capacitySU, a.isOverloaded)!!
        val readB = GaugeDial.read(GearType.STRESSOMETER, 8.0, b.demandSU, b.capacitySU, b.isOverloaded)!!
        assertEquals(GaugeDial.levelOf(0.25), readA.level, "A 读自己网络的 64/256，不是世界汇总 384/512")
        assertEquals(GaugeDial.LEVELS - 1, readB.level, "B 过载满偏")
        assertNotEquals(GaugeDial.levelOf(384.0 / 512.0), readA.level, "不能是全世界汇总的比例")
        assertEquals(r.totalDemandSU, a.demandSU + b.demandSU, 1e-9, "分网汇总之和等于整体汇总")
    }

    @Test
    fun `网络B过载只停B 网络A转速不变 速度表各读各的`() {
        // A：马达 16 RPM → 速度表 → 辊压机（128 SU，容量无限，不过载）
        val motorA = GearNetwork.Node(0, 0, 0, GearType.CREATIVE_MOTOR, GearAxis.X, shaftDir = Triple(1, 0, 0))
        val speedoA = GearNetwork.Node(1, 0, 0, GearType.SPEEDOMETER, GearAxis.X)
        val pressA = GearNetwork.Node(2, 0, 0, GearType.MECHANICAL_PRESS, GearAxis.X)
        // B：水车 256 SU → 速度表 → 5 台辊压机 320 SU（过载）
        val wheelB = GearNetwork.Node(0, 0, 10, GearType.WATER_WHEEL, GearAxis.X, active = true)
        val speedoB = GearNetwork.Node(1, 0, 10, GearType.SPEEDOMETER, GearAxis.X)
        val pressesB = (2..6).map { GearNetwork.Node(it, 0, 10, GearType.MECHANICAL_PRESS, GearAxis.X) }
        val a = listOf(motorA, speedoA, pressA)

        val aloneA = GearNetwork().solveDetailed(a).effectiveSpeeds
        val r = GearNetwork().solveDetailed(a + listOf(wheelB, speedoB) + pressesB)
        val eff = r.effectiveSpeeds

        a.forEach { assertEquals(aloneA.getValue(it), eff.getValue(it), "${it.type.id}：B 过载不能改变 A 的转速") }
        assertEquals(16.0, eff.getValue(pressA).rpm, 1e-9)
        assertTrue(a.none { it in r.overloadedNodes }, "A 不在过载集合里")
        (listOf(wheelB, speedoB) + pressesB).forEach {
            assertTrue(it in r.overloadedNodes, "${it.type.id} 属于过载网络 B")
            assertEquals(0.0, eff.getValue(it).rpm, 1e-9, "${it.type.id}：B 整段停转（含水车）")
        }

        val readA = GaugeDial.read(GearType.SPEEDOMETER, eff.getValue(speedoA).rpm, 0.0, 0.0, false)!!
        val readB = GaugeDial.read(GearType.SPEEDOMETER, eff.getValue(speedoB).rpm, 0.0, 0.0, false)!!
        assertEquals(GaugeDial.levelOf(GaugeDial.speedDial(16.0)), readA.level, "A 的速度表照常读 16 RPM")
        assertEquals(0, readB.level, "B 停转，速度表归零")
    }

    @Test
    fun `应力表在水车网络里随负载移动`() {
        val wheel = GearNetwork.Node(0, 0, 0, GearType.WATER_WHEEL, GearAxis.X, active = true)
        val gauge = GearNetwork.Node(1, 0, 0, GearType.STRESSOMETER, GearAxis.X)
        val press = GearNetwork.Node(2, 0, 0, GearType.MECHANICAL_PRESS, GearAxis.X)
        val r = GearNetwork().solveDetailed(listOf(wheel, gauge, press))
        // 水车 256 SU，辊压机 8 × 8 = 64 SU → 0.25
        val reading = GaugeDial.read(GearType.STRESSOMETER, 8.0, r.totalDemandSU, r.totalCapacitySU, r.isOverloaded)!!
        assertEquals(GaugeDial.levelOf(0.25), reading.level)
    }
}
