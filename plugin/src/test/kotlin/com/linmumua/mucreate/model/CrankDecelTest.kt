package com.linmumua.mucreate.model

import com.linmumua.mucreate.gear.CrankWindow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 手摇曲柄停手后的平滑减速（[CrankWindow] 时间表）。
 *
 * 纯 clip 模式不再有"角度解析式"可测：插件每 tick 只把
 * `baseSpeed × factor(t)` 写进 clip 播放倍率（见 `TrackerRegistry.tickCrankDecay`），
 * 所以本文件钉住的是那条曲线的输入 —— [CrankWindow] 的保持 / 线性减速 / 续摇重置 / 多曲柄取最晚。
 *
 * 钉住的性质：
 * - 持续右键时转速**恒定**（两次右键的间隔被保持段盖住，不会一顿一顿）；
 * - 停手后在保持 + 减速时长内**单调**降到 0，而不是满速骤停；
 * - 减速中再右键**立刻**回到满速；
 * - 同网多个曲柄取最晚停的那条时间表。
 *
 * @author linmumua
 */
class CrankDecelTest {

    /** 可拨表的曲柄窗口：毫秒时钟由 [ms] 注入。 */
    private class Sim(holdMs: Long = 250L, decelMs: Long = 2_000L) {
        var ms = 1_000_000L
        val window = CrankWindow({ holdMs }, { decelMs }) { ms }
    }

    @Test
    fun `持续右键时转速恒定为满速`() {
        val sim = Sim()
        // 每 200 ms 右键一次（比保持段 250 ms 短），持续 3 秒
        var elapsed = 0L
        while (elapsed <= 3_000L) {
            sim.ms = sim.ms + if (elapsed == 0L) 0L else 200L
            sim.window.crank(KEY)
            assertEquals(1.0, sim.window.factor(KEY), 1e-12, "第 ${elapsed}ms 右键后应满速")
            elapsed += 200L
        }
        // 最后一次右键后 200ms（< 250ms 保持段）仍是满速
        sim.ms += 200L
        assertEquals(1.0, sim.window.factor(KEY), 1e-12)
    }

    @Test
    fun `停手后在保持加减速时长内单调降到 0`() {
        val sim = Sim()
        val base = sim.ms
        val stopAt = sim.window.crank(KEY)
        assertEquals(base + 250L + 2_000L, stopAt)

        // 保持段：满速
        for (offset in listOf(0L, 1L, 100L, 249L, 250L)) {
            sim.ms = base + offset
            assertEquals(1.0, sim.window.factor(KEY), 1e-12, "保持段 ${offset}ms")
        }
        // 减速段正中间约为一半（线性）
        sim.ms = base + 250L + 1_000L
        assertEquals(0.5, sim.window.factor(KEY), 1e-12)
        // 单调不增
        var prev = 1.0
        for (offset in 0L..2_250L step 10L) {
            sim.ms = base + offset
            val f = sim.window.factor(KEY)
            assertTrue(f <= prev + 1e-12, "${offset}ms 转速回升：$prev → $f")
            prev = f
        }
        // 停转时刻及之后为 0，记录被清掉
        sim.ms = base + 2_250L
        assertEquals(0.0, sim.window.factor(KEY), 1e-12)
        assertNull(sim.window.envelope(listOf(KEY)))
    }

    @Test
    fun `减速中再右键立即恢复满速`() {
        val sim = Sim()
        val base = sim.ms
        sim.window.crank(KEY)
        sim.ms = base + 1_250L
        assertEquals(0.5, sim.window.factor(KEY), 1e-12)
        sim.window.crank(KEY)
        assertEquals(1.0, sim.window.factor(KEY), 1e-12, "再右键那一刻立即回到满速")
        sim.ms += 249L
        assertEquals(1.0, sim.window.factor(KEY), 1e-12, "新的保持段内满速")
    }

    @Test
    fun `多个曲柄同网 取最晚停的那条时间表`() {
        var ms = 0L
        val window = CrankWindow({ 250L }, { 2_000L }) { ms }
        window.crank("a")
        ms = 1_000L
        window.crank("b")
        val env = window.envelope(listOf("a", "b"))!!
        assertEquals(1_000L + 2_250L, env.stopAt, "最晚摇的曲柄决定整网何时停")
        // a 已减速、b 仍满速：合成曲线在此刻必须是满速（逐点取最大）
        assertEquals(1.0, env.factorAt(ms), 1e-12)
        assertTrue(window.factor("a") < 1.0)
        ms = 2_250L // a 已停
        assertEquals(window.entryOf("b"), window.envelope(listOf("a", "b")))
    }

    @Test
    fun `减速时长为 0 时退化为保持段结束即停`() {
        val sim = Sim(holdMs = 500L, decelMs = 0L)
        val base = sim.ms
        sim.window.crank(KEY)
        sim.ms = base + 499L
        assertEquals(1.0, sim.window.factor(KEY), 1e-12, "保持段最后一刻仍满速")
        sim.ms = base + 500L
        assertEquals(0.0, sim.window.factor(KEY), 1e-12, "没有减速段：保持段一过立即为 0")
    }

    @Test
    fun `forget 清掉记录 拆掉曲柄后不再出力`() {
        val sim = Sim()
        sim.window.crank(KEY)
        assertTrue(sim.window.isActive(KEY))
        sim.window.forget(KEY)
        assertNull(sim.window.entryOf(KEY))
        assertEquals(0.0, sim.window.factor(KEY), 1e-12)
    }

    private companion object {
        const val KEY = "world|0|0|0"
    }
}
