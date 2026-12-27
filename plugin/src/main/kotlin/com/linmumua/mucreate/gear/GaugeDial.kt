package com.linmumua.mucreate.gear

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 速度表 / 应力表的指针读数（纯函数，不碰 Bukkit / 模型）。
 *
 * 数值逐条对照 Create 6.0.10 字节码：
 * - `SpeedGaugeBlockEntity.getDialTarget`：|RPM| 分三段线性映射
 *   [0, medium) → [0, 0.45)，[medium, fast) → [0.45, 0.75)，[fast, max] → [0.75, 1.125]；
 *   默认配置 `CKinetics.mediumSpeed = 30`、`fastSpeed = 100`、`maxRotationSpeed = 256`。
 * - `StressGaugeBlockEntity.updateFromNetwork`：dial = 本网络应力占用 / 本网络容量；容量为 0 → 0；过载 → 1.125。
 * - 渲染（`GaugeRenderer`）：指针绕面法线转 -π/2 × dialState。
 *
 * 指针颜色不做：6.0 的指针是 gauge.png 的固定贴图，`GaugeBlockEntity.color` 只用于被观察时的粒子。
 *
 * 本插件把 dial 量化为 [LEVELS] 档（每档 1/16），对应模型里的 `needle_<k>` clip（k = 0..18，不补零）（见 [clipOf]）。
 *
 * @author linmumua
 */
object GaugeDial {

    /** 档数：0..18，覆盖原版 dial 的 0..1.125。 */
    const val LEVELS = 19

    /** 每档的 dial 步长（1/16）。 */
    const val STEP = 0.0625

    /** 原版 dial 上限（过载 / 超过最大转速）。 */
    const val MAX_DIAL = 1.125

    const val MEDIUM_SPEED = 30.0
    const val FAST_SPEED = 100.0
    const val MAX_SPEED = 256.0

    /** 一次读数：指针档位。 */
    data class Reading(val level: Int)

    /** 速度表的 dial 目标值（原版 getDialTarget）。 */
    fun speedDial(rpm: Double): Double {
        val s = abs(rpm)
        return when {
            s == 0.0 -> 0.0
            s < MEDIUM_SPEED -> lerp(s / MEDIUM_SPEED, 0.0, 0.45)
            s < FAST_SPEED -> lerp((s - MEDIUM_SPEED) / (FAST_SPEED - MEDIUM_SPEED), 0.45, 0.75)
            // 超过 maxRotationSpeed 原版不钳位，这里钳到 MAX_DIAL 免得指针转出表盘
            else -> lerp((s - FAST_SPEED) / (MAX_SPEED - FAST_SPEED), 0.75, MAX_DIAL).coerceAtMost(MAX_DIAL)
        }
    }

    /** 应力表的 dial 目标值（原版 updateFromNetwork）。 */
    fun stressDial(demandSU: Double, capacitySU: Double, overloaded: Boolean): Double = when {
        overloaded -> MAX_DIAL
        capacitySU <= 0.0 -> 0.0
        else -> (demandSU / capacitySU).coerceIn(0.0, MAX_DIAL)
    }

    /** dial → 档位（四舍五入到最近一档）。 */
    fun levelOf(dial: Double): Int = (dial / STEP).roundToInt().coerceIn(0, LEVELS - 1)

    /** 档位 → 模型 clip 名（与 models/create_speedometer.bbmodel 的 `needle_0` … `needle_18` 一致）。 */
    fun clipOf(level: Int): String = "needle_${level.coerceIn(0, LEVELS - 1)}"

    /** 第 [level] 档的指针角度（度）：-90° × dial。 */
    fun angleOf(level: Int): Double = -90.0 * level.coerceIn(0, LEVELS - 1) * STEP

    /**
     * 按表的类型求读数；非表类型返回 null。
     *
     * @param rpm 该表自身所在轴的生效转速（所在网络过载时为 0）
     * @param demandSU / capacitySU / overloaded 表**所在连通网络**的应力汇总
     */
    fun read(type: GearType, rpm: Double, demandSU: Double, capacitySU: Double, overloaded: Boolean): Reading? =
        when (type) {
            GearType.SPEEDOMETER -> Reading(levelOf(speedDial(rpm)))
            GearType.STRESSOMETER -> Reading(levelOf(stressDial(demandSU, capacitySU, overloaded)))
            else -> null
        }

    /** 是否是带指针的表。 */
    fun isGauge(type: GearType): Boolean = type == GearType.SPEEDOMETER || type == GearType.STRESSOMETER

    private fun lerp(t: Double, a: Double, b: Double) = a + (b - a) * t
}
