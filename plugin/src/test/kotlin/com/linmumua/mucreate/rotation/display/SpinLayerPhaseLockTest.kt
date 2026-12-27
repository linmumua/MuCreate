package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.model.RotationDrive
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 回归：同轴相邻两节轴在变速后不能错开（用户反馈"轴和轴之间错位"）。
 *
 * 根因：[SpinLayerTicker.advanceAngle] 旧实现用每层自己的 `tickCounter % interval` 节流，
 * 相邻件的计数器起点不同（生成/进入视野的 tick 不同），于是在不同 tick 下发。匀速时客户端线性补间
 * 恰好都落在同一条直线上看不出来；一旦时钟变速（曲柄滑行、网络重算），两层各自从"自己那一刻"的
 * 显示角追赶新目标，补间轨迹不同，截面就错开，低速（interval 30 tick）要好几秒才收敛。
 *
 * 修复：节拍改成 `floor(now / interval)` 全局分桶，同间隔的层同 tick 触发、同目标角。
 * 把节拍判断改回 `tickCounter % interval` 时本测试变红。
 *
 * 客户端模型：收到 (目标角 A, 时长 L) 时，从当前显示角线性补间到 A，L tick 走完（Display 插值语义）。
 */
class SpinLayerPhaseLockTest {

    private class ClientSim(startCounter: Long) {
        val state = SpinLayerTicker.AngleState().also { it.tickCounter = startCounter }
        var from = 0.0
        var to = 0.0
        var sentAt = 0.0
        var duration = 1
        var started = false

        fun displayed(t: Double): Double {
            if (!started) return 0.0
            val k = ((t - sentAt) / duration).coerceIn(0.0, 1.0)
            return from + (to - from) * k
        }

        fun receive(angle: Double, ticks: Int, t: Double) {
            from = if (started) displayed(t) else angle
            to = angle
            sentAt = t
            duration = ticks
            started = true
        }
    }

    private fun step(sim: ClientSim, drive: RotationDrive.Drive, multiplier: Float, t: Double): Boolean {
        val angle = SpinLayerTicker.advanceAngle(sim.state, drive, multiplier, 0.0, t, lodFactor = 1, label = "lock")
            ?: return false
        sim.receive(angle, sim.state.lastSentInterpolationTicks, t)
        return true
    }

    @Test
    fun `变速后同轴相邻件客户端显示角逐帧一致`() {
        // 4 RPM：倍率 4/30，插值 60 tick、间隔 30 tick（低速档，最容易看出错位）。
        val m1 = (4.0 / 30.0).toFloat()
        val m2 = (8.0 / 30.0).toFloat()
        val clock = RotationDrive.Clock(0.0, 0.0)
        val t0 = 1_000.0
        clock.retime(m1 * RotationDrive.DEGREES_PER_TICK_AT_1X, t0)
        val drive = RotationDrive.Drive(clock, ratio = 1.0, phase = 0.0)
        // 两节相邻轴：节拍计数器起点不同（模拟先后生成 / 先后进入视野）。
        val a = ClientSim(0L)
        val b = ClientSim(7L)

        val changeAt = t0 + 200.0
        var maxDiff = 0.0
        var sendsA = 0
        var sendsB = 0
        var t = t0
        while (t < t0 + 600.0) {
            if (t == changeAt) clock.retime(m2 * RotationDrive.DEGREES_PER_TICK_AT_1X, t)
            val m = if (t >= changeAt) m2 else m1
            if (step(a, drive, m, t)) sendsA++
            if (step(b, drive, m, t)) sendsB++
            // 只比较双方都已开始显示之后、且变速之后的帧。
            if (t >= changeAt) maxDiff = maxOf(maxDiff, abs(a.displayed(t) - b.displayed(t)))
            t += 1.0
        }

        assertTrue(
            maxDiff < 1.0e-6,
            "变速后相邻两节轴的客户端显示角最大差 ${"%.3f".format(maxDiff)}°（应为 0；每层独立计数会让两层在不同 tick 追赶新目标而错开）",
        )
        // 发包量不变：每层在 600 tick 内的下发次数与"每 interval 一次"一致（4 RPM 间隔 30、8 RPM 间隔 30 / 首帧 1）。
        assertEquals(sendsA, sendsB, "相邻件下发次数应相同")
        assertTrue(sendsA <= 600 / 30 + 2, "节拍对齐不得增加发包：实际 $sendsA 次")
    }

    @Test
    fun `同间隔的层在同一全局 tick 触发`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        clock.retime(1.2, 0.0)
        val drive = RotationDrive.Drive(clock, ratio = 1.0, phase = 0.0)
        val m = (4.0 / 30.0).toFloat()
        val a = SpinLayerTicker.AngleState().also { it.tickCounter = 3L }
        val b = SpinLayerTicker.AngleState().also { it.tickCounter = 19L }
        val firesA = ArrayList<Int>()
        val firesB = ArrayList<Int>()
        for (tick in 500 until 700) {
            if (SpinLayerTicker.advanceAngle(a, drive, m, 0.0, tick.toDouble(), 1) != null) firesA += tick
            if (SpinLayerTicker.advanceAngle(b, drive, m, 0.0, tick.toDouble(), 1) != null) firesB += tick
        }
        // 首帧（lastSentAngle 为 NaN）立即发；之后都落在 tick % 30 == 0。
        assertEquals(firesA, firesB, "两层触发 tick 必须完全相同")
        assertTrue(firesA.drop(1).all { it % 30 == 0 }, "非首帧必须对齐到全局 tick % interval == 0：$firesA")
    }
}
