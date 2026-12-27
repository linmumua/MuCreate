package com.linmumua.mucreate.model

import com.linmumua.mucreate.gear.CrankWindow
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [RotationDrive] 的纯数学契约：啮合相位、全局时钟、驱动比例、时间轴与曲柄换算。
 *
 * modifier 模式的角度 = `Drive(clock, ratio, phase).angleAt(t)`，所以 Clock 的
 * 斜率切换（[RotationDrive.Clock.retime]）必须承前角续走、Drive 必须按 ratio/phase 正确折算。
 * 这些是"变速不跳角、同网同相位"的数学基础，全部可离线钉住。
 *
 * @author linmumua
 */
class RotationDriveTest {

    // ---------------------------------------------------------------- 啮合半齿

    @Test
    fun `小齿轮相邻两颗按平面坐标奇偶错开半齿`() {
        val a = RotationDrive.meshPhase(GearType.SMALL, GearAxis.Y, 0, 0, 0)
        val b = RotationDrive.meshPhase(GearType.SMALL, GearAxis.Y, 1, 0, 0)
        // Create 6.0 shouldOffset：平面坐标和为偶 → 22.5，奇 → 0（8 齿，半齿 22.5°）
        assertEquals(22.5, a, 1e-9)
        assertEquals(0.0, b, 1e-9, "相邻的小齿轮必须错开半齿，否则齿顶撞齿顶")
    }

    @Test
    fun `大齿轮半齿是 11_25 度`() {
        // Create 6.0 rotationOffset：偶 → 22.5（与小齿轮同），奇 → 11.25（16 齿半齿）
        assertEquals(22.5, RotationDrive.meshPhase(GearType.LARGE, GearAxis.Y, 0, 0, 0), 1e-9)
        // 16 齿 → 一齿 22.5°，半齿 11.25°
        assertEquals(11.25, RotationDrive.meshPhase(GearType.LARGE, GearAxis.Y, 1, 1, 0), 1e-9)
    }

    @Test
    fun `非齿轮不设相位 相位只看垂直于轴的平面`() {
        assertEquals(0.0, RotationDrive.meshPhase(GearType.SHAFT, GearAxis.Y, 1, 0, 0), 1e-9)
        assertEquals(0.0, RotationDrive.meshPhase(null, GearAxis.Y, 1, 0, 0), 1e-9)
        assertEquals(0.0, RotationDrive.meshPhase(GearType.GEARBOX, GearAxis.Y, 1, 0, 0), 1e-9)
        // 沿轴方向的坐标不参与奇偶（绕轴转半齿只与盘面内的位置有关）
        val same = RotationDrive.meshPhase(GearType.SMALL, GearAxis.Y, 1, 7, 0)
        val moved = RotationDrive.meshPhase(GearType.SMALL, GearAxis.Y, 1, 0, 0)
        assertEquals(moved, same, 1e-9)
        // 轴换成 X 时，平面是 y-z
        assertEquals(0.0, RotationDrive.meshPhase(GearType.SMALL, GearAxis.X, 0, 1, 0), 1e-9)
        assertEquals(22.5, RotationDrive.meshPhase(GearType.SMALL, GearAxis.X, 1, 0, 0), 1e-9)
    }

    @Test
    fun `inPlaneSum 取垂直于轴的两个坐标`() {
        assertEquals(5, RotationDrive.inPlaneSum(GearAxis.Y, 2, 99, 3))
        assertEquals(5, RotationDrive.inPlaneSum(GearAxis.X, 99, 2, 3))
        assertEquals(5, RotationDrive.inPlaneSum(GearAxis.Z, 2, 3, 99))
    }

    // ---------------------------------------------------------------- 时间轴 / 曲柄换算

    @Test
    fun `nowTicks 是整数 tick 且永不回退`() {
        var prev = RotationDrive.nowTicks()
        repeat(100) {
            val cur = RotationDrive.nowTicks()
            assertTrue(cur >= prev, "时间轴回退了：$prev → $cur")
            assertEquals(0.0, cur % 1.0, 1e-9, "nowTicks 必须量化到整数 tick")
            prev = cur
        }
    }

    @Test
    fun `crankProfileTicks 把墙钟毫秒换算成相对当前 tick 的时刻`() {
        // 绝对毫秒 250 / 2250（相对 nowMillis=0）→ 相对当前 tick 10 的 15 / 55
        val entry = CrankWindow.Entry(holdEnd = 250L, stopAt = 2_250L)
        val (hold, stop) = RotationDrive.crankProfileTicks(entry, nowMillis = 0L, now = 10.0)
        assertEquals(15.0, hold, 1e-9)
        assertEquals(55.0, stop, 1e-9)
        // 已经过去 100ms：剩余时长同步缩短
        val (hold2, stop2) = RotationDrive.crankProfileTicks(entry, nowMillis = 100L, now = 10.0)
        assertEquals(13.0, hold2, 1e-9)
        assertEquals(53.0, stop2, 1e-9)
    }

    // ---------------------------------------------------------------- 全局时钟 / 驱动比例

    @Test
    fun `rateOf 用 9 度每 tick 换算倍率`() {
        assertEquals(9.0, RotationDrive.DEGREES_PER_TICK_AT_1X, 1e-12)
        assertEquals(9.0, RotationDrive.rateOf(1.0), 1e-12)
        assertEquals(22.5, RotationDrive.rateOf(2.5), 1e-12)
        assertEquals(0.0, RotationDrive.rateOf(0.0), 1e-12)
    }

    @Test
    fun `Clock 匀速时按 rate 线性推进并保持连续角度`() {
        val clock = RotationDrive.Clock(30.0, 100.0)
        clock.retime(9.0, 100.0)
        assertEquals(30.0, clock.angleAt(100.0), 1e-9, "起点角度必须保留")
        assertEquals(120.0, clock.angleAt(110.0), 1e-9)
        // Clock 返回连续角度（390° = 30 + 9×40），取模由 Drive 负责：
        // 若 Clock 先取模，ratio=1.5 这类非整数倍率会丢掉半圈。
        assertEquals(390.0, clock.angleAt(140.0), 1e-9)
        assertEquals(9.0, clock.rateAt(110.0), 1e-9)
    }

    @Test
    fun `Clock retime 承前角续走 不跳角`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        clock.retime(9.0, 0.0)
        assertEquals(90.0, clock.angleAt(10.0), 1e-9)
        // 10 tick 时把斜率翻倍：10 tick 前的角必须原样接上
        clock.retime(18.0, 10.0)
        assertEquals(90.0, clock.angleAt(10.0), 1e-9)
        assertEquals(180.0, clock.angleAt(15.0), 1e-9)
        // 再停转：角度冻结在 180°
        clock.retime(0.0, 15.0)
        assertEquals(180.0, clock.angleAt(20.0), 1e-9)
    }

    @Test
    fun `Clock 减速段按线性 factor 积分`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        clock.retime(9.0, 0.0, holdEnd = 10.0, stopAt = 20.0)
        assertEquals(90.0, clock.angleAt(10.0), 1e-9, "保持段应走满 9×10")
        assertEquals(4.5, clock.rateAt(15.0), 1e-9, "中点瞬时速度应为一半")
        assertEquals(0.5, clock.factorAt(15.0), 1e-9)
        // 10→15 的积分：9 × (10² − 5²) / (2×10) = 33.75
        assertEquals(123.75, clock.angleAt(15.0), 1e-9)
        // 10→20 的积分 = 9 × 10 / 2 = 45
        assertEquals(135.0, clock.angleAt(20.0), 1e-9)
        assertEquals(0.0, clock.rateAt(20.0), 1e-9)
    }

    @Test
    fun `Drive 按 ratio 与 phase 折算并处理负角`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        clock.retime(9.0, 0.0)
        val drive = RotationDrive.Drive(clock, ratio = 2.0, phase = 22.5)
        assertEquals(22.5, drive.angleAt(0.0), 1e-9)
        assertEquals(202.5, drive.angleAt(10.0), 1e-9)
        // 20 tick：2×180+22.5 = 382.5 → 22.5
        assertEquals(22.5, drive.angleAt(20.0), 1e-9)
        // 负 ratio（反转）也应规范到 [0,360)
        val reverse = RotationDrive.Drive(clock, ratio = -1.0, phase = 0.0)
        assertEquals(270.0, reverse.angleAt(10.0), 1e-9)
    }

    @Test
    fun `每次新建 Clock 获得新代际 Drive 默认继承时钟代际`() {
        val first = RotationDrive.Clock(0.0, 0.0)
        val second = RotationDrive.Clock(0.0, 0.0)
        assertTrue(second.generation > first.generation, "Clock 代际必须全局递增")
        assertEquals(first.generation, RotationDrive.Drive(first, ratio = 1.0, phase = 0.0).generation)
        assertEquals(second.generation, RotationDrive.Drive(second, ratio = 1.0, phase = 0.0).generation)
        // 同一个 Clock 被重算复用时（Drive 重建），代际必须不变
        assertEquals(
            first.generation,
            RotationDrive.Drive(first, ratio = 2.0, phase = 11.25).generation,
            "Drive 重建不能换 Clock 代际，否则旋转层会误判角度断点",
        )
    }

    @Test
    fun `Slot 默认无驱动且探针计数从零开始`() {
        val slot = RotationDrive.Slot()
        assertEquals(null, slot.drive)
        assertEquals(0L, slot.calls.get())
        assertEquals(0.0, slot.lastAngle, 1e-9)
        slot.lastAngle = 12.5
        assertEquals(12.5, slot.lastAngle, 1e-9)
    }
}
