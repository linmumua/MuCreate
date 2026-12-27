package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.model.RotationDrive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 旋转层角度单调性守卫（A1）的边界契约。
 *
 * 这组测试锁的是"为什么"而不是实现细节：
 * - Clock 重建（网络拆分/合并、区块重载后的重算）会让连续角从例如 1000° 合法地掉到
 *   280°；若按普通回退处理，`lastRawAngle` 永不更新，之后每一帧都被丢弃 → 齿轮永久不动；
 * - 同一次 Clock 生命周期内的小幅回退只可能是数据异常，必须跳过而不推进基准；
 * - 单次回退 > 180° 是兜底重置阈值：正常帧间最大转角约 154°，不会误伤。
 *
 * @author linmumua
 */
class SpinLayerAngleGateTest {

    private fun gate(): SpinLayerTicker.AngleGate = SpinLayerTicker.AngleGate()

    @Test
    fun `首帧无条件接受并建立基准`() {
        val gate = gate()
        assertEquals(1000.0, SpinLayerTicker.acceptAngle(gate, 1000.0, 1.0f, 7L))
        assertEquals(1000.0, gate.lastRawAngle)
        assertEquals(1, gate.lastDirection)
        assertEquals(7L, gate.lastClockGeneration)
    }

    @Test
    fun `同代小幅回退被跳过且基准不前进`() {
        val gate = gate()
        assertEquals(100.0, SpinLayerTicker.acceptAngle(gate, 100.0, 1.0f, 1L))
        // 正转时 100 → 99 是异常回退：本帧丢弃，lastRawAngle 必须仍是 100
        assertNull(SpinLayerTicker.acceptAngle(gate, 99.0, 1.0f, 1L))
        assertEquals(100.0, gate.lastRawAngle)
        // 下一帧 101 能接受，证明基准没有被回退帧污染
        assertEquals(101.0, SpinLayerTicker.acceptAngle(gate, 101.0, 1.0f, 1L))
    }

    @Test
    fun `Clock 重建代际变化时大幅回退被接受并重置基准`() {
        val gate = gate()
        // 旧 Clock 已经转到 1000°
        assertEquals(1000.0, SpinLayerTicker.acceptAngle(gate, 1000.0, 1.0f, generation = 1L))
        // claimClock 新建 Clock：起始角规范到 10°，代际变成 2 —— 必须接受而不是永久冻结
        assertEquals(10.0, SpinLayerTicker.acceptAngle(gate, 10.0, 1.0f, generation = 2L))
        assertEquals(10.0, gate.lastRawAngle)
        assertEquals(2L, gate.lastClockGeneration)
        // 新代际内正常前进
        assertEquals(11.0, SpinLayerTicker.acceptAngle(gate, 11.0, 1.0f, generation = 2L))
    }

    @Test
    fun `同代单次回退超过180度视为合法重置`() {
        val gate = gate()
        assertEquals(1000.0, SpinLayerTicker.acceptAngle(gate, 1000.0, 1.0f, 1L))
        // 1000 → 800 回退 200°：超过 180° 阈值，按兜底重置接受
        assertEquals(800.0, SpinLayerTicker.acceptAngle(gate, 800.0, 1.0f, 1L))
        assertEquals(800.0, gate.lastRawAngle)
    }

    @Test
    fun `恰好180度回退仍按异常跳过`() {
        val gate = gate()
        assertEquals(1000.0, SpinLayerTicker.acceptAngle(gate, 1000.0, 1.0f, 1L))
        // 阈值是严格大于 180°：恰好半圈仍有方向歧义，按异常处理（跳帧）
        assertNull(SpinLayerTicker.acceptAngle(gate, 820.0, 1.0f, 1L))
        assertEquals(1000.0, gate.lastRawAngle)
    }

    @Test
    fun `方向切换是合法重置 不判回退`() {
        val gate = gate()
        assertEquals(1000.0, SpinLayerTicker.acceptAngle(gate, 1000.0, 1.0f, 1L))
        // 正转 → 反转：角度减少是正常方向，不能报警/跳帧
        assertEquals(999.0, SpinLayerTicker.acceptAngle(gate, 999.0, -1.0f, 1L))
        assertEquals(-1, gate.lastDirection)
    }

    @Test
    fun `区块重载后新建的 Layer 不继承旧基准 首帧直接接受`() {
        // 模拟区块卸载：旧 Layer 的 gate 随 display 一起消失，旧基准停在 1000°
        val oldLayerGate = gate()
        assertEquals(1000.0, SpinLayerTicker.acceptAngle(oldLayerGate, 1000.0, 1.0f, 1L))
        // 区块加载：respawnChunk 用新的 AngleGate（lastRawAngle=null）重建，首帧接受新角
        val reborn = gate()
        assertEquals(12.0, SpinLayerTicker.acceptAngle(reborn, 12.0, 1.0f, 2L))
        assertEquals(12.0, reborn.lastRawAngle)
    }

    @Test
    fun `真实 Clock 重建 从旧 Drive 连续角接到新 Clock 起始角`() {
        // 模拟 claimClock 的场景：旧时钟转到 1000° 后网络拆分，新时钟从 start % 360 开始
        val oldClock = RotationDrive.Clock(0.0, 0.0)
        oldClock.retime(9.0, 0.0)
        val oldDrive = RotationDrive.Drive(oldClock, ratio = 1.0, phase = 0.0)
        val oldRaw = oldDrive.rawAngleAt(110.0)
        assertEquals(990.0, oldRaw, 1e-9)

        val newClock = RotationDrive.Clock(oldRaw % RotationDrive.Clock.WRAP, 110.0)
        val newDrive = RotationDrive.Drive(newClock, ratio = 1.0, phase = 0.0)
        assertTrue(newDrive.generation > oldDrive.generation, "新建 Clock 必须获得新代际")

        val gate = gate()
        assertEquals(oldRaw, SpinLayerTicker.acceptAngle(gate, oldRaw, 1.0f, oldDrive.generation))
        val newRaw = newDrive.rawAngleAt(116.0)
        assertEquals(newRaw, SpinLayerTicker.acceptAngle(gate, newRaw, 1.0f, newDrive.generation))
        assertEquals(newRaw, gate.lastRawAngle)
    }

    @Test
    fun `Drive 的连续角不取模 大于一圈时保持累计值`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        clock.retime(9.0, 0.0)
        val drive = RotationDrive.Drive(clock, ratio = 2.0, phase = 22.5)
        assertEquals(742.5, drive.rawAngleAt(40.0), 1e-9, "2×360 + 22.5：连续角不能取模")
        assertEquals(22.5, drive.angleAt(40.0), 1e-9, "显示角才取模")
        assertNotNull(drive.clock)
    }
}
