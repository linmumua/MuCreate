package com.linmumua.mucreate.state

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 滑轮「收放」与活塞「伸缩」的档位换算（纯函数，不碰 Bukkit / 模型）。
 *
 * ## 为什么这两件不能用自转表达
 *
 * 45 个传动件的动件都是绕单轴自转，角度 = 倍率 × 全局时间，一个 spin 骨骼就够（见
 * `RotationDrive`）。但这两类件的动件是**沿轴平移**：
 * - 滑轮把绳子收进 / 放出（Create 的 `AbstractPulleyRenderer` 画的就是一段长度可变的绳）；
 * - 活塞把活塞杆沿自转轴推出 / 收回（Create 的 `LinearActuatorBlockEntity.offset`）。
 *
 * 平移没法用"倍率 × 时间"表达（它会撞到行程末端），只能**按档位推进**：插件记一个累计量，
 * 每档对应模型里的一条 clip（`rope_0..rope_14` / `rod_0..rod_8`），换档时
 * `stopAnimation(旧档)` + `animate(新档)`（与表盘指针 `TrackerRegistry.applyGaugeNow` 同一套）。
 *
 * ## 为什么是"档位"而不是连续位移
 *
 * 模型的 `position` 关键帧本身连续，但插件切 clip 只能整条切。做成连续位移就得
 * 每 tick 新建一条 clip，那等于自己写一个动画引擎。量化成 15 / 9 档后：
 * 换档是离散的（每档 1 px / 1.5 px），但档与档之间由 模型 按 clip 内插值补上，
 * 在正常转速下看起来就是连续推进。
 *
 * ## 与模型侧的契约（**改档位数必须同时改模型，否则 clip 名对不上、`animate` 静默返回 false**）
 *
 * | 件 | 模型 | 骨骼 | clip |
 * |---|---|---|---|
 * | 绳索 / 软管 / 电梯滑轮 | `models/create_*_pulley.bbmodel` | `create_*_pulley_rope` | `rope_0` … `rope_14` |
 * | 动力 / 粘性动力活塞 | `models/create_*mechanical_piston.bbmodel` | `create_*_mechanical_piston_rod` | `rod_0` … `rod_8` |
 *
 * 档位数由 `tools/gen_kinetic_parts.py` 的 `ACTUATORS` 表生成，本文件的 [RopeDial.LEVELS] /
 * [RodDial.LEVELS] 必须与之相同；`ActuatorModelContractTest` 会读模型把这条钉住。
 *
 * ## 尚未接线（重要）
 *
 * 本文件只做"该切到第几档"的换算。[RopeDial] / [RodDial] 的累计量需要按锚点持有，
 * 而**把档位真正下发到 tracker 的那一步还没接**：传动件的 tracker 表是
 * `TrackerRegistry` 的私有字段，本次任务禁止修改该文件，也没有公开的
 * `trackerOf(anchor)` 可取到已有 tracker。缺的具体条件见交付报告的"接线缺口"一节。
 * 因此模型里所有动件的 0 档几何都收在外壳内部 —— 没人驱动时外观与改动前完全一致。
 *
 * @author linmumua
 */
object RopeDial {

    /**
     * 档数：0..14，与三个滑轮模型的 `rope_0` … `rope_14` 一一对应。
     *
     * 为什么不更多：单档在模型里位移 1 单位（1/16 方块 = 1 px），已经是贴图分辨率下的
     * 最小可辨位移；再细分只是把 clip 数量成倍堆上去，看不出差别。
     * 为什么不更少：14 档 × 1 px 才凑出 0.875 方块的行程，低于 ~8 档时每档跨度 2 px，
     * 收放会明显"一跳一跳"。
     */
    const val LEVELS = 15

    /** 累计转角每转多少度推进一档：45° = 1/8 圈。 */
    const val DEGREES_PER_LEVEL = 45.0

    /**
     * 1 RPM 在 1 tick 内转过的角度：1 RPM = 6°/s，1 tick = 1/20 s → 6/20 = 0.3°。
     *
     * 直接用真实角速度，是为了让"转速越高收得越快"与原版的转速语义一致：
     * 32 RPM 下每秒推进 9.6°/tick × 20 / 45 ≈ 4.3 档/秒，走完单程约 3.3 秒。
     */
    const val DEGREES_PER_RPM_TICK = 0.3

    /** 档位 → 模型 clip 名（与 `tools/gen_kinetic_parts.py` 的 `ACTUATORS[].bone == "rope"` 一致）。 */
    fun clipOf(level: Int): String = "rope_${level.coerceIn(0, LEVELS - 1)}"

    /**
     * 累计转角 → 档位。**三角波**：0 → 14 → 0 → 14 … 来回，而不是锯齿。
     *
     * 为什么不用锯齿（到顶直接归零）：归零那一帧绳子会从最长"啪"地跳回最短，
     * 看上去像穿模。三角波让绳子"放到头再收回"，全程连续，正好对应"转动时来回收放"的观感。
     *
     * 取 `mod`（恒非负）而不是 `%`：反向转动时累计角为负，`mod` 会把它折回同一段周期里，
     * 于是反转 = 沿原路退回，而不是跳档。
     *
     * @param degrees 有符号的累计转角（度）；正负只决定推进方向
     */
    fun levelOf(degrees: Double): Int {
        val period = 2.0 * (LEVELS - 1)
        val t = degrees / DEGREES_PER_LEVEL
        val p = t.mod(period)
        val v = if (p <= LEVELS - 1) p else period - p
        return v.roundToInt().coerceIn(0, LEVELS - 1)
    }

    /**
     * 推进累计转角。
     *
     * @param degrees 当前累计转角（度）
     * @param rpm 该锚点自身所在轴的生效转速（过载停转时为 0 —— 停转就不该继续收放）
     * @param ticks 距上次推进过了多少 tick
     */
    fun advance(degrees: Double, rpm: Double, ticks: Int): Double =
        degrees + rpm * DEGREES_PER_RPM_TICK * ticks

    /** 是否在动（转速非 0）。停转时 [advance] 不改变累计量，档位自然停住。 */
    fun isMoving(rpm: Double): Boolean = rpm != 0.0
}

/**
 * 活塞「伸缩」的档位换算（纯函数，不碰 Bukkit / 模型）。
 *
 * ## 语义：有转速就伸出，没转速就收回
 *
 * 这条不是本插件编的，是 Create 6.0.10 的 `LinearActuatorBlockEntity.tick()` 字节码：
 * `assembleNextTick` 时，`running == false && getSpeed() != 0` → `assemble()`（伸出去），
 * `running == true && getSpeed() == 0` → `tryDisassemble()`（收回来）。
 * 也就是说**动力活塞的伸缩只取决于有没有转速**，不需要红石信号、不需要额外的状态机
 * —— 这正是它能做对的原因（与"绳索长度"那种必须由世界状态决定的东西不同）。
 *
 * 因此这里用 [advance] 把"进度"当成一个积分量：有转速就往 1 推，没转速就往 0 拉。
 *
 * ## 与模型侧的契约
 *
 * 模型 `models/create_mechanical_piston.bbmodel` / `create_sticky_mechanical_piston.bbmodel`
 * 的 `create_*_rod` 骨骼（挂在 `_root` 下，随朝向沿轴伸出）配 `rod_0` … `rod_8`。
 *
 * @author linmumua
 */
object RodDial {

    /**
     * 档数：0..8，与两个活塞模型的 `rod_0` … `rod_8` 一一对应。
     *
     * 比滑轮少得多，因为 Create 的活塞本质是**二态**（伸出 / 收回），中间过程只是一次
     * 0.5 秒左右的过渡，不需要细档位去表达"半伸"；9 档（每档 1.5 px，全程 12 单位
     * = 0.75 方块）足够让过渡看起来是连续推出来的。
     */
    const val LEVELS = 9

    /** 有转速时每 1 RPM 每 tick 推进的行程比例：32 RPM → 0.064/tick → 约 16 tick 走完全程。 */
    const val PROGRESS_PER_RPM_TICK = 0.002

    /** 无转速时每 tick 收回的行程比例：0.05/tick → 20 tick 收完（约 1 秒）。 */
    const val RETRACT_PER_TICK = 0.05

    /** 档位 → 模型 clip 名。 */
    fun clipOf(level: Int): String = "rod_${level.coerceIn(0, LEVELS - 1)}"

    /** 行程比例（0..1）→ 档位。 */
    fun levelOf(progress: Double): Int =
        (progress.coerceIn(0.0, 1.0) * (LEVELS - 1)).roundToInt().coerceIn(0, LEVELS - 1)

    /**
     * 推进行程比例。
     *
     * @param progress 当前行程（0 = 完全收回，1 = 完全伸出）
     * @param rpm 该锚点自身所在轴的生效转速
     * @param ticks 距上次推进过了多少 tick
     */
    fun advance(progress: Double, rpm: Double, ticks: Int): Double {
        val rate = if (abs(rpm) > 0.0) abs(rpm) * PROGRESS_PER_RPM_TICK else -RETRACT_PER_TICK
        return (progress + rate * ticks).coerceIn(0.0, 1.0)
    }

    /** 完全伸出时返回 true（诊断用）。 */
    fun isExtended(progress: Double): Boolean = progress >= 1.0
}
