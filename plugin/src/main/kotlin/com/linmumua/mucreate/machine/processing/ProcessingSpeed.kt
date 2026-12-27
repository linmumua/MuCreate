package com.linmumua.mucreate.machine.processing

import kotlin.math.abs
import kotlin.math.ceil

/**
 * 加工时长与转速的换算（纯函数）。
 *
 * ## 公式
 *
 * Create 的加工机器用「每 tick 推进的进度量 ∝ 转速」实现，等价于
 *
 * ```
 * 实际时长 = 基准时长 × (基准转速 / |RPM|)
 * ```
 *
 * 即 **时长 ∝ 1/RPM**：转速翻倍，处理时间减半。[REFERENCE_RPM] 取 32 RPM
 * （小齿轮 / 手摇曲柄的基准转速，见 `GearType.SMALL`），也就是
 * "一台由单个小齿轮直驱的机器，处理时长正好等于配方的基准时长"。
 *
 * 两端都要夹紧：
 * - 下限 [MIN_DURATION_TICKS]：再快也得占满一个调度周期，否则一次 tick 里
 *   能连出好几份产物，表现上是"物品瞬间消失 + 产物喷泉"，且进度条毫无意义；
 * - 上限 [MAX_DURATION_TICKS]：极低转速（例如 0.01 RPM）算出的时长是几十万 tick，
 *   玩家看到的是"机器在转但永远不出东西"，与卡死无法区分。夹到 1 小时，
 *   至少是个有限、可观测的值。
 *
 * ## 为什么不工作的阈值是 [MIN_WORKING_RPM]
 *
 * 传动网求解在过载 / 无源时给出 0 RPM（见 `TrackerRegistry.currentRpm`），
 * 但浮点求解链路上会留下 1e-15 级的残渣。阈值取 0.001 RPM —— 比任何
 * 真实档位都小好几个数量级，又足以吃掉浮点误差。
 *
 * @author linmumua
 */
object ProcessingSpeed {

    /** 基准转速（RPM）：小齿轮 / 手摇曲柄的基准值。 */
    const val REFERENCE_RPM = 32.0

    /** 低于此转速（绝对值）视为停转，机器不工作。 */
    const val MIN_WORKING_RPM = 0.001

    /** 实际时长下限（tick）。与 `ProcessingMachines.PERIOD_TICKS` 同值，理由见类注释。 */
    const val MIN_DURATION_TICKS = 10

    /** 实际时长上限（tick）= 1 小时。 */
    const val MAX_DURATION_TICKS = 72_000

    /** 转速是否足以驱动加工：|rpm| > [MIN_WORKING_RPM] 才算工作（<= 阈值一律视为停转）。 */
    fun isWorking(rpm: Double?): Boolean = rpm != null && abs(rpm) > MIN_WORKING_RPM

    /**
     * 按转速换算实际处理时长。
     *
     * @param baseDurationTicks 配方的基准时长（≥1）
     * @param rpm               当前转速（取绝对值，方向不影响快慢）
     * @return 实际时长（tick），已夹在 [[MIN_DURATION_TICKS], [MAX_DURATION_TICKS]]；
     *         转速不足时返回 null（表示"不工作"，而不是"时长无限大"——
     *         调用方必须区分这两件事，停转时进度要冻结而非继续爬）
     */
    fun durationTicks(baseDurationTicks: Int, rpm: Double?): Int? {
        require(baseDurationTicks >= 1) { "基准时长必须 ≥ 1 tick：$baseDurationTicks" }
        if (!isWorking(rpm)) return null
        val speed = abs(rpm!!)
        val scaled = ceil(baseDurationTicks * REFERENCE_RPM / speed).toInt()
        return scaled.coerceIn(MIN_DURATION_TICKS, MAX_DURATION_TICKS)
    }

    /**
     * 一个调度周期推进多少进度（tick 当量）。
     *
     * 进度按"已累积的有效 tick"记，与时长同单位，所以周期内直接加 [periodTicks]。
     * 转速不足返回 0：停转时进度**冻结**（不清零也不前进），
     * 这与 Create 一致 —— 断电不会让已经磨了一半的东西白磨。
     */
    fun progressDelta(periodTicks: Int, rpm: Double?): Int =
        if (isWorking(rpm)) periodTicks else 0
}
