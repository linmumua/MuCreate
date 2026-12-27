package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.rotation.display.AnimationSampleBudget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 风车帆**采样窗口**的边界：降频必须先过弦高闸门，不能只为少发包而压视觉。
 *
 * ## 为什么"<180°"远远不够
 *
 * 展示实体的 `translation = R(θ)Bᵢ − Bᵢ` 是非线性的，而客户端对 `translation` 与
 * `leftRotation` **各自线性插值** —— 两帧之间帆走的是**弦**，不是弧。真实偏差是
 *
 * ```
 * 弦高 = r · (1 − cos(Δθ/2))
 * ```
 *
 * 与半径成正比。所以"间隔 4 tick 在 2 RPM 下很安全"这句话，在 16 RPM、半径 24 格时
 * 就变成帆明显切进圆里。风车的转速上限是 16 RPM（[WindmillSpeed.MAX_RPM]），
 * 而结构半径可以到十几格，因此这条闸门是必需的，不是保守估计。
 *
 * ## 这些用例钉什么
 *
 * 1. **低速小结构真的能降频**（否则"减半"根本无从谈起）；
 * 2. **高速 / 大半径自动回退到每 tick**（宁可多发包，也不让几何变形）；
 * 3. 全部走 [AnimationSampleBudget] 的同一套函数 —— 与运行期接线是同一段代码，
 *    不是测试里另写一份数学。
 *
 * @author linmumua
 */
class WindmillSailSamplingTest {

    private val tolerance = AnimationSampleBudget.DEFAULT_CHORD_TOLERANCE_BLOCKS

    @Test
    fun `低速小结构可以把窗口拉到跟手性上限`() {
        // 2 RPM（21 片帆）× 半径 8 格：4 tick 一帧，弦高远在 1 个模型像素之内
        val interval = AnimationSampleBudget.intervalTicksWithinChordError(
            rpm = WindmillSpeed.rpmOf(21).toDouble(),
            radiusBlocks = 8.0,
            lodFactor = 1,
            maxIntervalTicks = WindmillSailRender.MAX_SAIL_SAMPLE_INTERVAL_TICKS,
        )
        assertEquals(
            WindmillSailRender.MAX_SAIL_SAMPLE_INTERVAL_TICKS,
            interval,
            "低速小结构应当吃满跟手性上限（这才是提交次数下降的来源）",
        )
        assertTrue(AnimationSampleBudget.chordErrorAcceptable(WindmillSpeed.rpmOf(21).toDouble(), 8.0, interval))
    }

    @Test
    fun `高速风车按弦高回退到更短的窗口`() {
        // 16 RPM（最快）× 半径 8 格：4 tick 的弦高超出容差，必须收到 2 tick
        val interval = AnimationSampleBudget.intervalTicksWithinChordError(
            rpm = WindmillSpeed.MAX_RPM.toDouble(),
            radiusBlocks = 8.0,
            lodFactor = 1,
            maxIntervalTicks = WindmillSailRender.MAX_SAIL_SAMPLE_INTERVAL_TICKS,
        )
        assertEquals(2L, interval, "16 RPM / r=8：2 tick 合格，3 tick 就不合格")
        assertTrue(AnimationSampleBudget.chordErrorAcceptable(WindmillSpeed.MAX_RPM.toDouble(), 8.0, interval))
        assertTrue(
            !AnimationSampleBudget.chordErrorAcceptable(WindmillSpeed.MAX_RPM.toDouble(), 8.0, 3L),
            "3 tick 必须被判不合格，否则等于默认放行了可见误差",
        )
    }

    @Test
    fun `大半径高速风车不降频`() {
        // 16 RPM × 半径 24 格：连 2 tick 都超过一个模型像素 → 保持每 tick 提交
        assertTrue(
            !AnimationSampleBudget.chordErrorAcceptable(WindmillSpeed.MAX_RPM.toDouble(), 24.0, 2L),
            "大半径 + 高速下 2 tick 的弦高就已超容差",
        )
        assertEquals(
            1L,
            AnimationSampleBudget.intervalTicksWithinChordError(
                rpm = WindmillSpeed.MAX_RPM.toDouble(),
                radiusBlocks = 24.0,
                lodFactor = 1,
                maxIntervalTicks = WindmillSailRender.MAX_SAIL_SAMPLE_INTERVAL_TICKS,
            ),
            "不合格时必须回退到 1 tick：不为了包数牺牲几何",
        )
    }

    @Test
    fun `弦高与半径成正比`() {
        // 同一角位移下，半径翻倍则弦高翻倍 —— 这条解释了为什么闸门必须按结构半径算
        val atEight = AnimationSampleBudget.chordErrorBlocks(8.0, 9.6)
        val atSixteen = AnimationSampleBudget.chordErrorBlocks(16.0, 9.6)
        assertEquals(2.0, atSixteen / atEight, 1e-9)
        assertTrue(atEight < tolerance, "r=8 / 9.6° 仍在容差内")
        assertTrue(AnimationSampleBudget.chordErrorBlocks(24.0, 9.6) > tolerance, "r=24 / 9.6° 超出容差")
    }

    @Test
    fun `停转不产生采样窗口`() {
        // 停转时角度不变，本来就不会提交；间隔回落到每 tick 只是为了让"停下来"那一帧立刻发出
        assertEquals(0.0, AnimationSampleBudget.updatesPerSecond(0.0), 1e-9)
        assertTrue(AnimationSampleBudget.updatesPerSecond(WindmillSpeed.rpmOf(21).toDouble()) < 20.0)
    }

    @Test
    fun `低速风车的提交次数确实下降`() {
        // 离线计数（不代表实机字节收益）：21 片帆 2 RPM，1 秒内每片帆的提交次数
        val interval = AnimationSampleBudget.intervalTicksWithinChordError(
            rpm = WindmillSpeed.rpmOf(21).toDouble(),
            radiusBlocks = 8.0,
            maxIntervalTicks = WindmillSailRender.MAX_SAIL_SAMPLE_INTERVAL_TICKS,
        )
        val updates = AnimationSampleBudget.countUpdates(
            degreesPerTick = WindmillRenderPlan.degreesPerTick(WindmillSpeed.rpmOf(21).toDouble()),
            viewers = 1,
            ticks = 20,
            maxIntervalTicks = WindmillSailRender.MAX_SAIL_SAMPLE_INTERVAL_TICKS,
        )
        assertEquals((20 / interval).toInt(), updates, "间隔 $interval tick ⇒ 20 tick 内 $updates 次")
        assertTrue(updates <= 5, "应当不超过 5 次/秒（原 20 次/秒）")
    }
}
