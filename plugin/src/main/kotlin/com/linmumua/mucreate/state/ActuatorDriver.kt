package com.linmumua.mucreate.state

import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.model.AnimationAnchor

/**
 * 动件（滑轮收放 / 活塞伸缩）的档位分类、档位累计量与切档判定的**纯逻辑**。
 *
 * 可见运动由 `rotation/display/MotionLayerTicker` 的展示实体承担：它按 [ActuatorState]
 * 算出的档位驱动 ItemDisplay 的平移，本文件只负责"该是第几档"的算术。
 *
 * 档位换算本身是纯函数，放在 `state/ActuatorDial.kt` 的 [RopeDial] / [RodDial] 里。
 *
 * @author linmumua
 */

/**
 * 动件类型：决定一个锚点该按哪套档位推进、clip 名前缀是什么。
 *
 * 分类走 [GearType]（`GearType.byModelId` 已负责剥掉 `_x` / `_z` 朝向后缀与识别 encased 别名）。
 */
internal enum class ActuatorKind {

    /** 绳索 / 软管 / 电梯滑轮：累计转角 → 三角波档位（[RopeDial]）。 */
    ROPE,

    /** 动力 / 粘性动力活塞：行程比例 → 档位（[RodDial]）。 */
    ROD,
    ;

    /** 档位 → 该类型对应模型里的 clip / 档位名。 */
    fun clipOf(level: Int): String = when (this) {
        ROPE -> RopeDial.clipOf(level)
        ROD -> RodDial.clipOf(level)
    }

    companion object {
        /** 按模型 id 分类；不是这两类动件时返回 null。 */
        fun of(modelId: String): ActuatorKind? = when (GearType.byModelId(modelId)) {
            GearType.ROPE_PULLEY, GearType.HOSE_PULLEY, GearType.ELEVATOR_PULLEY -> ROPE
            GearType.MECHANICAL_PISTON, GearType.STICKY_MECHANICAL_PISTON -> ROD
            else -> null
        }
    }
}

/**
 * `modelId` → [ActuatorKind] 的**记忆化分类器**。
 *
 * 存在的唯一理由是省掉重复的 `GearType.byModelId`：它每次都要剥 `_x`/`_z` 后缀、
 * 线性扫描全部枚举项并查 encased 别名表，而模型名的值域只有几十种。
 *
 * 缓存里存 `null`（= 不是动件）也是**有效结果**，所以取值必须先 [HashMap.containsKey]。
 *
 * 线程：不加锁，只允许在构造它的那个线程上使用。
 *
 * @param classify 分类函数；默认走 [ActuatorKind.of]，单测可替换成计数用的实现
 */
internal class ActuatorKindCache(
    private val classify: (String) -> ActuatorKind? = ActuatorKind::of,
) {

    private val kinds = HashMap<String, ActuatorKind?>()

    /** 真正调用 [classify] 的次数（诊断/单测用）。 */
    var computed = 0
        private set

    /** 已缓存的模型名个数（诊断用）。 */
    val size: Int get() = kinds.size

    /** 分类一个模型 id；同一 id 只会算一次。 */
    fun of(modelId: String): ActuatorKind? {
        if (kinds.containsKey(modelId)) return kinds[modelId]
        computed++
        val kind = classify(modelId)
        kinds[modelId] = kind
        return kind
    }
}

/**
 * 从全量锚点里筛出动件锚点（纯函数，可单测）。
 *
 * @param classify 分类函数（生产传 [ActuatorKindCache.of]，保证同一模型只算一次）
 */
internal fun actuatorAnchors(
    all: List<AnimationAnchor>,
    classify: (String) -> ActuatorKind?,
): List<AnimationAnchor> = all.filter { classify(it.modelId) != null }

/**
 * 单个锚点的档位累计量。
 *
 * 两类动件的累计量语义不同（绳索是**有符号**的累计转角，活塞是 0..1 的行程），
 * 所以各存一份、按 [ActuatorKind] 分派 —— 让一个锚点从滑轮换成活塞（同坐标重建）
 * 时不会把绳子的角度当成活塞行程用。
 *
 * 线程：只在 [com.linmumua.mucreate.rotation.display.MotionLayerTicker] 的周期任务线程上读写，不加锁。
 *
 * @author linmumua
 */
internal class ActuatorState {

    /** 绳索的累计转角（度，有符号；负 = 反向收放）。 */
    private var degrees: Double = 0.0

    /** 活塞的行程比例（0 = 完全收回，1 = 完全伸出）。 */
    private var progress: Double = 0.0

    /**
     * 推进 [ticks] 个 tick 并返回推进后的档位。
     *
     * 累计量从 0 起：`RopeDial.levelOf(0) == 0`、`RodDial.levelOf(0) == 0`，
     * 所以新放置的方块第一帧就是 0 档，不会出现"随机档"。
     *
     * @param rpm 该锚点自身所在轴的生效转速（过载 / 无源时为 0）
     */
    fun advance(kind: ActuatorKind, rpm: Double, ticks: Int): Int = when (kind) {
        ActuatorKind.ROPE -> {
            degrees = RopeDial.advance(degrees, rpm, ticks)
            RopeDial.levelOf(degrees)
        }
        ActuatorKind.ROD -> {
            progress = RodDial.advance(progress, rpm, ticks)
            RodDial.levelOf(progress)
        }
    }
}

/**
 * 一次切档要做的两个动作：停掉哪条旧档、播哪条新档（保留给单测与诊断）。
 *
 * @param stopClip 要停掉的旧档 clip；null 表示当前没有旧档（新件 / 首次下发）
 * @param playClip 要播放的新档 clip
 */
internal data class LevelSwitch(val stopClip: String?, val playClip: String)

/**
 * 计算一次切档计划；档位没变返回 null（= 本周期什么都不发）。
 *
 * @param applied 当前已经生效的档位；-1 表示"还没有下发过"
 * @param next 本周期算出来的目标档位
 */
internal fun planLevelSwitch(kind: ActuatorKind, applied: Int, next: Int): LevelSwitch? =
    if (applied == next) {
        null
    } else {
        LevelSwitch(
            stopClip = if (applied >= 0) kind.clipOf(applied) else null,
            playClip = kind.clipOf(next),
        )
    }
