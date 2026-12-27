package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.model.RotationDrive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 旋转层「停转相位冻结 / 重启连续」回归测试（对应两个用户反馈的 bug）。
 *
 * 业务原因（为什么这几个断言重要）：
 * 1. **停转后相邻件截面错位**：同一传动链共用同一个 [RotationDrive.Clock]，停转后所有件的连续角都应
 *    等于时钟的冻结角 `F`。但旧实现对"停转"直接 `return null`（不下发），于是每层停在它**上一次移动时**
 *    下发的目标角上——那个目标角是在 `now + 前视量` 采样的，前视量随转速/LOD 不同，往往不等于 F，
 *    相邻两段轴就停在**不同角度**，截面明显错开。
 * 2. **停转后再摇先回转再正转**：旧实现停转分支还会把 `pendingAngle` 拽到回退公式的 `phase`（≈0），
 *    且让时钟从真实冻结角 F 继续；于是重启时客户端从错误角度被拉回 F 附近，表现为"先倒转一下"。
 *
 * 本测试用真实的 [SpinLayerTicker.advanceAngle] 模拟"匀速转 → 突然失去动力停转 → 重新起转"，
 * 钉住：停转帧必须等于驱动时钟冻结角 F（相邻件一致），重启后角度单调不回退。
 *
 * @author linmumua
 */
class SpinLayerStopAlignmentTest {

    /** 模拟一个相邻传动杆（每层状态 + LOD + 初始节拍相位）。 */
    private class LayerSim(val lod: Int, startCounter: Long) {
        val state = SpinLayerTicker.AngleState().also { it.tickCounter = startCounter }
        /** 本层所有真正下发（非 null）的连续角，按时间顺序。 */
        val emitted = ArrayList<Double>()
    }

    private fun emit(layer: LayerSim, drive: RotationDrive.Drive, multiplier: Float, now: Double): Boolean {
        val angle = SpinLayerTicker.advanceAngle(
            state = layer.state,
            drive = drive,
            multiplier = multiplier,
            phase = 0.0,
            now = now,
            lodFactor = layer.lod,
            label = "sim",
        )
        if (angle != null) layer.emitted.add(angle)
        return angle != null
    }

    @Test
    fun `停转时相邻件冻结到同一驱动角且等于时钟冻结角`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        clock.retime(9.0, 0.0) // 1 倍速 = 9°/tick
        val drive = RotationDrive.Drive(clock, ratio = 1.0, phase = 0.0)
        val layers = listOf(LayerSim(1, 0L), LayerSim(2, 1L), LayerSim(4, 2L))

        val stopTick = 200.0
        // 匀速段
        var t = 0.0
        while (t < stopTick) {
            layers.forEach { emit(it, drive, 1.0f, t) }
            t += 2.0
        }
        // 突然失去动力：时钟在此刻冻结（overload / 冲突 / 断电那类非预告停转）
        clock.retime(0.0, stopTick)
        val frozenAngle = clock.angleAt(stopTick)
        assertEquals(1800.0, frozenAngle, 1e-9, "测试前提：F = 9 × 200")

        // 停转段：记录每层在停转后下发的所有帧
        val afterStop = layers.map { it.emitted.size }
        while (t <= stopTick + 40.0) {
            layers.forEach { emit(it, drive, 0.0f, t) }
            t += 2.0
        }

        for ((i, layer) in layers.withIndex()) {
            val stopFrames = layer.emitted.drop(afterStop[i])
            assertTrue(stopFrames.isNotEmpty(), "第 $i 件停转后必须下发一帧冻结角（旧实现直接不发 → 停在错位角）")
            // 所有停转帧都应等于时钟冻结角 F（连续角口径）
            stopFrames.forEach { assertEquals(frozenAngle, it, 1e-6, "第 $i 件停转帧应等于时钟冻结角 F") }
        }
        // 相邻件停转后显示的截面必须一致：normalize 后同角
        val displayAngles = layers.map { SpinMath.normalize(it.emitted.last()) }
        displayAngles.forEach {
            assertEquals(displayAngles.first(), it, 1e-6, "停转后相邻件截面必须对齐（显示角=${displayAngles}）")
        }
    }

    @Test
    fun `停转后再摇从冻结角连续正转不回退`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        clock.retime(9.0, 0.0)
        val drive = RotationDrive.Drive(clock, ratio = 1.0, phase = 0.0)
        val layers = listOf(LayerSim(1, 0L), LayerSim(2, 1L), LayerSim(4, 2L))

        val stopTick = 200.0
        var t = 0.0
        while (t < stopTick) {
            layers.forEach { emit(it, drive, 1.0f, t) }
            t += 2.0
        }
        clock.retime(0.0, stopTick)
        val frozenAngle = clock.angleAt(stopTick)
        // 停转维持一段时间
        val stopEnd = stopTick + 120.0
        while (t < stopEnd) {
            layers.forEach { emit(it, drive, 0.0f, t) }
            t += 2.0
        }

        // 记录重启前最后下发角（连续角）；正确实现应等于冻结角 F
        val beforeRestart = layers.map { it.emitted.last() }
        beforeRestart.forEach {
            assertEquals(frozenAngle, it, 1e-6, "重启前应停在冻结角 F（否则重启会回跳）")
        }

        // 重新摇：时钟从冻结角 F 以正斜率续走
        clock.retime(9.0, stopEnd)
        // 重启段：收集下发帧
        val mark = layers.map { it.emitted.size }
        while (t <= stopEnd + 60.0) {
            layers.forEach { emit(it, drive, 1.0f, t) }
            t += 2.0
        }

        for ((i, layer) in layers.withIndex()) {
            val restartFrames = layer.emitted.drop(mark[i])
            assertTrue(restartFrames.isNotEmpty(), "第 $i 件重启后必须下发新的前进帧")
            // 重启后的角度必须 >= 冻结角（正转只增不减，绝不能先回退）
            restartFrames.forEach {
                assertTrue(
                    it >= frozenAngle - 1e-6,
                    "第 $i 件重启后角度 ${it} 回退到冻结角 $frozenAngle 之下 → 会出现『先回转再正转』",
                )
            }
        }
    }
}
