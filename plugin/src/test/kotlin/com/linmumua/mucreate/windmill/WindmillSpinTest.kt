package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.model.RotationDrive
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 风车**到底会不会转**的回归用例。
 *
 * ## 这一组用例是在钉什么
 *
 * 线上真实故障：玩家搭好 21 片帆，日志打印
 * `轴承放置 → 帆=21 格=21 波=1 转速=2 RPM`，**帆一片也不动**。
 *
 * 根因是角度链路的最后一步断了：
 *
 * ```
 * RotationDrive.Clock(0.0, now)   // 首段 rate = 0（Clock 只记参考角）
 *     ↓ 没有 retime
 * Drive(clock, ratio = 0.6).rawAngleAt(t)  // = 0.6 × 0 = 0，恒定
 *     ↓
 * degrees 恒 0 ⇒ 第一帧写完 0° 之后每帧都等于 lastDegrees ⇒ 再也不 applyPoses
 * ```
 *
 * 所以这组用例的核心断言是：**给定帆数，连续 tick 的角度必须严格递增**，
 * 而且 2 RPM 的风车必须 600 tick（30 秒）转满一圈。
 *
 * 用例全部是纯逻辑（不碰 Bukkit），因为 [WindmillRenderPlan.Spin] 刻意做成了
 * 不依赖服务端的形状 —— 只有这样才可能在 CI 里复现"不转"。
 *
 * @author linmumua
 */
class WindmillSpinTest {

    private fun close(a: Double, b: Double, eps: Double = 1e-9) = abs(a - b) <= eps

    /**
     * **核心回归**：喂进转速后，角度必须每 tick 推进一个 `rate`。
     *
     * 这条用例在旧写法下是红的 —— 旧写法把"度/tick"塞进 `Drive.ratio`，而时钟斜率恒 0，
     * `ratio × 0` 永远是 0，`degreesAt` 一路返回 0。
     */
    @Test
    fun `spin advances by the fed rate every tick`() {
        val spin = WindmillRenderPlan.Spin(0.0)
        val rate = 0.6 // 2 RPM
        assertTrue(close(spin.degreesAt(0.0, rate), 0.0), "起点必须是 0°")
        assertTrue(close(spin.degreesAt(1.0, rate), 0.6), "1 tick 后必须走 0.6°")
        assertTrue(close(spin.degreesAt(10.0, rate), 6.0), "10 tick 后必须走 6°")
        // 旧写法在这里恒为 0；把"必须严格递增"单独钉一条，读失败时一眼看出症状
        assertTrue(spin.degreesAt(11.0, rate) > spin.degreesAt(10.0, rate), "角度必须递增，否则风车不转")
    }

    /**
     * **整条链路**：21 片帆 → 2 RPM → 0.6°/tick → 600 tick 转满一圈。
     *
     * 这是玩家那条日志的完整复现：帆数算得出来、转速打得出来，角度就必须真的在走。
     */
    @Test
    fun `twenty one sails turn a full revolution in six hundred ticks`() {
        val rate = WindmillRenderPlan.sailRatePerTick(21)
        assertTrue(close(rate, 0.6), "21 片帆 = 2 RPM = 0.6°/tick，实际 $rate")

        val spin = WindmillRenderPlan.Spin(0.0)
        var degrees = 0.0
        for (t in 0..600) degrees = spin.degreesAt(t.toDouble(), rate)
        assertTrue(close(degrees, 360.0, 1e-6), "600 tick（30 秒）必须转满一圈，实际 $degrees")
    }

    /**
     * **读不到帆数不能兜底成转速**。
     *
     * `null` 的语义是"结构还没收集过"，不是"帆数 0"、更不是"给个 1 RPM 先转起来"。
     * 兜底会让还没搭好的风车凭空转，也会把真正的收集失败藏起来。
     */
    @Test
    fun `unknown sail count yields no rotation`() {
        assertTrue(close(WindmillRenderPlan.sailRatePerTick(null), 0.0), "未收集 ⇒ 不转")
        assertTrue(close(WindmillRenderPlan.sailRatePerTick(7), 0.0), "不够 8 片 ⇒ 不装配 ⇒ 不转")
        assertTrue(close(WindmillRenderPlan.sailRatePerTick(8), 0.3), "8 片 = 1 RPM")
        assertTrue(close(WindmillRenderPlan.sailRatePerTick(128), 4.8), "128 片封顶 16 RPM")
    }

    /**
     * **换挡不跳角**：转速变化那一刻，角度必须与变化前完全相同（承前角续走）。
     *
     * 加帆 / 拆帆会改转速。若换挡时角度被重置回 0，玩家看到的是帆"瞬移"一下。
     */
    @Test
    fun `changing rate keeps the angle continuous`() {
        val spin = WindmillRenderPlan.Spin(0.0)
        val slow = WindmillRenderPlan.sailRatePerTick(21) // 0.6°/tick
        val fast = WindmillRenderPlan.sailRatePerTick(128) // 4.8°/tick

        for (t in 0..100) spin.degreesAt(t.toDouble(), slow)
        val before = spin.degreesAt(100.0, slow)
        assertTrue(close(before, 60.0, 1e-6), "100 tick × 0.6 = 60°，实际 $before")

        val atSwitch = spin.degreesAt(100.0, fast)
        assertTrue(close(atSwitch, before, 1e-9), "换挡瞬间角度不能跳：$before → $atSwitch")
        assertTrue(close(spin.degreesAt(101.0, fast) - atSwitch, 4.8, 1e-9), "换挡后按新速率走")
    }

    /**
     * **转速归零只冻结、不清零**：拆掉几片帆后角度停在原处，补回来时从那一点接着转。
     *
     * 如果归零时把角度重置成 0，帆会突然"倒回起点"再开始转 —— 比不转还难看。
     */
    @Test
    fun `zero rate freezes the angle and resumes from it`() {
        val spin = WindmillRenderPlan.Spin(0.0)
        val rate = WindmillRenderPlan.sailRatePerTick(21)

        for (t in 0..100) spin.degreesAt(t.toDouble(), rate)
        val frozen = spin.degreesAt(100.0, rate)
        assertTrue(close(frozen, 60.0, 1e-6), "实际 $frozen")

        // 帆被拆到门槛以下 / 帆数读不到：rate = 0
        for (t in 100..200) assertTrue(close(spin.degreesAt(t.toDouble(), 0.0), frozen, 1e-9), "冻结期间角度不得变化")
        assertTrue(close(spin.degreesAt(200.0, 0.0), frozen, 1e-9), "冻结后仍是 $frozen")

        // 帆补回来：从冻结角继续，不回到 0
        assertTrue(close(spin.degreesAt(200.0, rate), frozen, 1e-9), "恢复瞬间角度不能跳")
        assertTrue(close(spin.degreesAt(201.0, rate), frozen + 0.6, 1e-9), "恢复后按原速率走")
    }

    /**
     * **旧写法必须是错的**（把这条钉住，防止有人"简化"回去）。
     *
     * 旧代码是 `Drive(Clock(0.0, now), ratio = degreesPerTick(rpm))`：时钟从没被 retime，
     * 斜率恒 0，于是 `ratio × clock.angleAt(t)` 恒为 0。这里直接断言这个恒等式，
     * 让"ratio 塞绝对角速度"这条路一眼看穿。
     */
    @Test
    fun `drive over an un-retimed clock never advances`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        val drive = RotationDrive.Drive(clock, ratio = WindmillRenderPlan.degreesPerTick(2.0), phase = 0.0)
        assertTrue(close(WindmillRenderPlan.degreesAt(drive, 0.0), 0.0))
        assertTrue(
            close(WindmillRenderPlan.degreesAt(drive, 600.0), 0.0),
            "时钟没喂转速时角度恒 0 —— 这正是风车不转的根因，别把 ratio 当角速度用",
        )
        // 喂了转速才有角度；且斜率才是"度/tick"，ratio 是相对它的无量纲倍率
        clock.retime(1.0, 0.0)
        assertTrue(close(WindmillRenderPlan.degreesAt(drive, 600.0), 360.0), "600 tick × 1°/tick × ratio 0.6 = 360°")
    }

    /** 起点可以不是 0：时钟从 `track` 那一刻开始记，之后 tick 只往前推。 */
    @Test
    fun `spin starting at a later tick still advances`() {
        val spin = WindmillRenderPlan.Spin(500.0)
        val rate = 0.6
        assertEquals(0.0, spin.degreesAt(500.0, rate), "起点角为 0")
        assertTrue(close(spin.degreesAt(510.0, rate), 6.0), "510 - 500 = 10 tick ⇒ 6°")
    }
}
