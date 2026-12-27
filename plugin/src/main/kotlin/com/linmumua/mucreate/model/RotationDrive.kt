package com.linmumua.mucreate.model

import com.linmumua.mucreate.gear.CrankWindow
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import java.util.concurrent.atomic.AtomicLong

/**
 * 转动件的**角度时钟 / 驱动参数**辅助。
 *
 * ## 为什么需要全局时钟（modifier 模式的骨架）
 *
 * 原版 Create 6.0 的传动件没有"当前角度"字段：`KineticBlockEntity` 每一帧都用
 * `AnimationTickHolder.getRenderTime()` 现算角度，也就是**角度 = f(全局时间)**。
 * 本插件按同一口径实现：每条连通传动网持有一个 [Clock]（参考时钟），
 * 每个锚点只保存 `ratio`（相对网速的倍率）与 `phase`（啮合半齿相位），
 * 渲染时由骨骼修饰器按 `Drive(clock, ratio, phase).angleAt(now)` 现算。
 *
 * 这样做的直接好处：
 * - 同网所有件读同一个 Clock，天然同相位，不需要整网重启；
 * - 变速只改 Clock 的斜率（[Clock.retime] 承前角续走），角度连续、不跳 0°；
 * - 齿轮啮合相位由 [meshPhase] 静态决定，与时间无关。
 *
 * ## drive clip 与帧长：为什么是 0.049 而不是 0.025
 *
 * 模型的 `addLocalRotModifier` **只在骨骼推进到新关键帧时**才重算
 * （`BoneStateHandler.tick → updateAfter → after() → modifiedLocalRot`），其余 模型 tick 直接读缓存。
 * 所以修饰器的调用频率完全由 drive clip 的关键帧帧距决定。先分清两种 tick：
 *
 * - **模型 tick = 25ms**：`Tracker.TRACKER_TICK_INTERVAL = 25`，`AnimationStateHandler` 每 25ms 推进一次；
 *   `frame()` / `delay` 的单位都是它。
 * - **MC tick = 50ms**：客户端插值 `DISPLAY_INTERPOLATION_DURATION` 的单位。
 *
 * `frame() = 40 × (关键帧帧距 + 0.001)`、`delay = round(frame())` 个 模型 tick、
 * `duration = round(frame() / 2)` 个 MC tick。要让修饰器**每个 MC tick 恰好调用一次**，
 * 需要的帧距是 **0.049 秒**：
 *
 * ```
 * frame() = 40 × (0.049 + 0.001) = 2.00
 * delay   = round(2.00) = 2 模型 tick = 2 × 25ms = 50ms = 1 MC tick
 * duration= round(2.00 / 2) = 1 MC tick = 50ms
 * ```
 *
 * 而 **0.025 秒**会得到 `frame() = 40 × 0.026 = 1.04 → delay = 1 模型 tick = 25ms`，
 * 也就是**每 MC tick 调用两次修饰器、发两次包** —— 这正是旧版"掉帧"的直接原因。
 * 所以 drive clip 的每个自转关键帧都使用 `0.049 + i×0.0005`（i = 0..20）的绝对时间：
 * 第一个关键帧距离上一帧 0.049s 建立 2 模型 tick 的延迟，其后每个关键帧间隔 0.0005s
 * 落在同一 模型 tick 桶内，整段保持 `delay == 2`、`duration == 1`，不跨桶。
 * 生成与校验细节见 `tools/add_drive_clips.py`。
 *
 * ## 保留下来的纯几何 / 纯换算
 *
 * 1. [meshPhase]：啮合半齿错位（放置 / 静态预览 / 选相位 clip 变体都要用）；
 * 2. [crankProfileTicks]：把曲柄时间表（墙钟毫秒）换算成 tick 时刻，供减速曲线排期；
 * 3. [nowTicks]：进程内单调 tick 时间轴（整数 tick），Clock 与修饰器都读它。
 *
 * 线程安全：[Clock] 的段表整体替换、[Slot.drive] / [Slot.lastAngle] 为 `@Volatile`，
 * 任意线程可读；所有纯函数无共享可变状态。
 *
 * @author linmumua
 */
object RotationDrive {

    /**
     * 倍率 1（30 RPM = spin clip 基准转速）下，每 MC tick 转过的角度。
     *
     * 30 RPM = 每 60 秒 30 圈 = 每秒 0.5 圈 = 每 tick（50ms）0.025 圈 = **9°**。
     * 这是 [rateOf] 的唯一换算常数：`rate = maxAbs × 9.0`（度/tick）。
     */
    const val DEGREES_PER_TICK_AT_1X: Double = 9.0

    /** 1 tick 的纳秒数（20 TPS）。[nowTicks] 用整数除法做地板量化。 */
    private const val NANOS_PER_TICK: Long = 50_000_000L

    /** 1 tick 的毫秒数（[crankProfileTicks] 的墙钟换算）。 */
    private const val MILLIS_PER_TICK: Double = 50.0

    /** 进程内单调时钟起点：只关心相对时间，用 nanoTime 不受系统时间回拨影响。 */
    private val epochNanos: Long = System.nanoTime()

    /**
     * 当前进程时间轴（tick，**只取整数 tick**：0、1、2、…）。
     *
     * 修饰器每个 模型 tick 被调用一次（drive clip 帧距 0.049 时正好 1 MC tick），
     * 目标角由调用方按各自的前视量决定：modifier 回调取 `nowTicks() + 1`（下一次回调），
     * 旋转层取 `nowTicks() + INTERPOLATION_DURATION_TICKS`（客户端插值终点）。
     * 量化到整数 tick 后，每 tick 的目标角恒增 `rate`，与客户端恒定 1 tick 的插值对齐，
     * 否则小数采样会让相邻帧目标角忽远忽近（"一格一格"的抖动来源）。
     *
     * 用 [System.nanoTime] 而不是 `currentTimeMillis`：后者会被 NTP / 手动校时回拨，
     * 一旦回拨，已经排好的减速曲线会瞬间"过期"（曲柄停手后直接停转、没有滑行）。
     */
    fun nowTicks(): Double = ((System.nanoTime() - epochNanos) / NANOS_PER_TICK).toDouble()

    /**
     * 把"倍率"换算成参考角速度（度/tick）。
     *
     * @param maxAbs 一条传动网内最大的绝对播放倍率（= 最大 RPM / 30，可大于 1）
     * @return `maxAbs × 9.0` 度/tick；maxAbs 为 0 时返回 0（时钟斜率 0 = 停转）
     */
    fun rateOf(maxAbs: Double): Double = maxAbs * DEGREES_PER_TICK_AT_1X

    /**
     * 啮合相位偏移（度，spin 骨骼本地角），**逐字对标 Create 6.0**
     * `KineticBlockEntityVisual.rotationOffset` + `shouldOffset`：
     * - 垂直于轴的平面内坐标和为**偶数** → 22.5；
     * - 否则大齿轮 → 11.25，小齿轮 → 0。
     *
     * 为什么这组值能咬合（齿以 0° 为首齿均布、齿数 N、接触方向 α；滚动约束 φB = -φA·NA/NB）：
     * 条件 `(α - oA)·NA/360 + (α + 180 - oB)·NB/360 ≡ 1/2 (mod 1)` 化简后与 α 无关：
     * - 小-小（8 齿，正交相邻，两者奇偶相反）：`oA + oB ≡ 22.5 (mod 45)` → 22.5 + 0 ✓；
     * - 大-小（16 / 8 齿，斜向相邻，两者奇偶相同）：`2·oL + oS ≡ 22.5 (mod 45)`
     *   → 偶：2·22.5 + 22.5 = 67.5 ≡ 22.5 ✓；奇：2·11.25 + 0 = 22.5 ✓。
     * 旧实现大齿轮偶数取 0、小齿轮奇数取 22.5，代入大-小条件得 0 / 45 ≡ 0，正好差半齿 ——
     * 这就是"大小齿轮齿对齿、互相穿插"的根因。
     * 条件与 α 无关、且在镜像（o → -o）下不变，所以 X / Z 轴与镜像 clip 同样成立。
     * 齿数取自模型：create_cogwheel 的齿片按 45° 均布（8 齿，含 0°），create_large_cogwheel 按 22.5°（16 齿，含 0°）。
     *
     * @return 不是齿轮（传动杆 / 齿轮箱 / 只带轴机器 / null）时为 0
     *         （Create 的齿轮箱不是 ICogWheel；只带轴的工作方块没有齿圈，无相位可言）
     */
    fun meshPhase(type: GearType?, axis: GearAxis, x: Int, y: Int, z: Int): Double {
        // 用 [GearType.cog] 而不是 `type == SMALL/LARGE`：内部带小齿轮的工作方块
        // （搅拌器 / 石磨 / 合成器 / 泵）啮合时同样要按小齿轮相位（8 齿）对齿，
        // 否则它旁边的驱动齿轮会"齿对齿穿插"。相位只影响旋转角的常量偏移，
        // 不参与 clip 变体选择（[GearType.needsPhaseVariants] 对这些件仍为 false）。
        val cog = type?.cog ?: GearType.CogClass.NONE
        if (cog == GearType.CogClass.NONE) return 0.0
        if (Math.floorMod(inPlaneSum(axis, x, y, z), 2) == 0) return 22.5
        return if (cog == GearType.CogClass.LARGE) 11.25 else 0.0
    }

    /** 垂直于轴的平面内两坐标之和。 */
    fun inPlaneSum(axis: GearAxis, x: Int, y: Int, z: Int): Int = when (axis) {
        GearAxis.Y -> x + z
        GearAxis.X -> y + z
        GearAxis.Z -> x + y
    }

    /**
     * 曲柄时间表（毫秒，[CrankWindow] 口径）换算成 tick 时刻。
     *
     * 两个时钟起点不同，所以按"距现在多久"换算。@return `(holdEnd, stopAt)`，单位 tick。
     */
    fun crankProfileTicks(
        entry: CrankWindow.Entry,
        nowMillis: Long,
        now: Double = nowTicks(),
    ): Pair<Double, Double> =
        (now + (entry.holdEnd - nowMillis) / MILLIS_PER_TICK) to (now + (entry.stopAt - nowMillis) / MILLIS_PER_TICK)

    /**
     * 一条传动网的**参考时钟**：把全局时间映射成参考角度（度）。
     *
     * 内部保存一串 [Segment]（斜率段），每段记录：
     * - 段起点 [Segment.startTick] / [Segment.startAngle]；
     * - 基础角速度 [Segment.rate]（度/tick）；
     * - 可选的曲柄减速区间 `[holdEnd, stopAt]`：率按 `factor` 线性从 1 降到 0。
     *
     * [retime] 从**当前角度**接上新斜率（承前角续走），所以换挡 / 接入动力 / 手摇减速都不会跳角。
     * [angleAt] 对时间做解析积分，[rateAt] 给瞬时角速度，[factorAt] 给减速比例。
     *
     * 线程：段表用 `@Volatile` 整体替换，读侧无锁；写侧（重算线程）用内部锁串行化。
     */
    class Clock(startAngle: Double, startTick: Double) {

        /**
         * 时钟代际号：**每一次 `new Clock(...)` 都全局递增**。
         *
         * 为什么需要它：网络拆分 / 合并时 [TrackerRegistry.claimClock] 会新建一个 Clock，
         * 并把起始角规范到 `[0, 360)`（`start % WRAP`）。对旋转层来说连续角会从
         * 「例如 1000°」瞬间掉到「例如 280°」——这是合法的时钟重建，不是异常回退。
         * `SpinLayerTicker` 用代际号识别这种情况：代际一变就重置自己的角度基准并接受本帧，
         * 否则它会把新时钟的每一帧都判成回退，齿轮永久不动。
         *
         * 代际号挂在 Clock 而不是 Drive 上：同一个 Clock 被多条重算复用（Drive 重建）时
         * 代际必须保持不变；只有 Clock 换了才是真正的角度断点。
         */
        val generation: Long = GENERATION.incrementAndGet()

        /**
         * 一段恒定 / 线性减速的角速度曲线。
         *
         * @property startTick 段起点的全局 tick
         * @property startAngle 段起点的角度（连续角度，可超过 360；构造时只把首段规范到 [0,360)）
         * @property rate 满速角速度（度/tick，可为 0）
         * @property holdEnd 满速保持到该 tick（含）；`POSITIVE_INFINITY` 表示不减速
         * @property stopAt 减速到 0 的 tick；`POSITIVE_INFINITY` 表示不减速
         */
        data class Segment(
            @JvmField val startTick: Double,
            @JvmField val startAngle: Double,
            @JvmField val rate: Double,
            @JvmField val holdEnd: Double = Double.POSITIVE_INFINITY,
            @JvmField val stopAt: Double = Double.POSITIVE_INFINITY,
        ) {
            /** 该段内 [t] 时刻的减速比例（1 = 满速，0 = 停）。 */
            fun factorAt(t: Double): Double = when {
                holdEnd == Double.POSITIVE_INFINITY || stopAt == Double.POSITIVE_INFINITY -> 1.0
                t <= holdEnd -> 1.0
                t >= stopAt -> 0.0
                stopAt - holdEnd <= TIME_EPSILON -> 0.0
                else -> ((stopAt - t) / (stopAt - holdEnd)).coerceIn(0.0, 1.0)
            }

            /** 该段内 [t] 时刻的瞬时角速度（度/tick）。 */
            fun rateAt(t: Double): Double = rate * factorAt(t)

            /**
             * 从本段起点积分到 [t] 的角度增量（度）。
             *
             * **返回连续角度、不取模**：`Drive` 里的 `ratio × clock.angleAt(t)` 必须拿到
             * 完整累计角，否则 `ratio = 1.5` 这类非整数倍率会在 Clock 每转一圈时丢掉 180°。
             * 取模只在 [Drive.angleAt] 的最后一步做。
             *
             * 减速段 factor 是线性的，积分是二次的：
             * `Δ = rate × [(stopAt - startOfDecel)² - (stopAt - t)²] / (2 × (stopAt - holdEnd))`。
             */
            fun angleAt(t: Double): Double {
                if (t <= startTick) return startAngle
                if (holdEnd == Double.POSITIVE_INFINITY || stopAt == Double.POSITIVE_INFINITY) {
                    return startAngle + rate * (t - startTick)
                }
                if (t <= holdEnd) {
                    return startAngle + rate * (t - startTick)
                }
                val decelStart = holdEnd.coerceAtLeast(startTick)
                val decelSpan = (stopAt - decelStart).coerceAtLeast(0.0)
                val constantPart = rate * (decelStart - startTick)
                val decelPart = if (t >= stopAt || decelSpan <= TIME_EPSILON) {
                    rate * decelSpan / 2.0
                } else {
                    rate * (decelSpan * decelSpan - (stopAt - t) * (stopAt - t)) / (2.0 * decelSpan)
                }
                return startAngle + constantPart + decelPart
            }
        }

        /** 段表。整体替换，读侧直接读这个 immutable list 引用。 */
        @Volatile
        private var segments: List<Segment> = listOf(Segment(startTick, normalize(startAngle), 0.0))

        private val lock = Any()

        /**
         * [t] 时刻的参考角度（**连续角度**，可超过 360；取模由 [Drive.angleAt] 负责）。
         *
         * 取"最后一个起点不晚于 t 的段"；若 t 早于首段起点，按首段起点角度返回
         * （防止极小的时间倒流把角度甩到别处）。
         */
        fun angleAt(t: Double): Double {
            val snapshot = segments
            val segment = snapshot.lastOrNull { it.startTick <= t + TIME_EPSILON } ?: snapshot.first()
            return segment.angleAt(t)
        }

        /** [t] 时刻的瞬时角速度（度/tick）。 */
        fun rateAt(t: Double): Double {
            val snapshot = segments
            val segment = snapshot.lastOrNull { it.startTick <= t + TIME_EPSILON } ?: snapshot.first()
            return segment.rateAt(t)
        }

        /** [t] 时刻的减速比例（1 = 满速，0 = 停）。 */
        fun factorAt(t: Double): Double {
            val snapshot = segments
            val segment = snapshot.lastOrNull { it.startTick <= t + TIME_EPSILON } ?: snapshot.first()
            return segment.factorAt(t)
        }

        /**
         * [t] 时刻该时钟是否**已经停转**：已停返回停转的起始 tick，仍在转返回 null。
         *
         * 旋转层的停转帧靠它区分两种"冻结角落在上一帧已发角之后"（见 `SpinLayerTicker.holdStopMonotone`）：
         * - 停转恰好发生在 [t]（`stopTick == t`）：客户端此刻刚走到冻结角，还没越过它，按
         *   "同链所有件冻结到同一个 F"的对齐口径照常下发冻结角即可；
         * - 停转早于 [t]（`stopTick < t`）：重算线程先冻结时钟，展示线程要到下一 tick 才看到倍率变 0，
         *   这段时间里客户端已经按上一帧的前视承诺**越过了**冻结角；此时再下发它，客户端四元数会
         *   沿最短路径往回补间 —— 这就是"停转瞬间反向回转"的来源。
         *
         * 减速段（曲柄滑行）返回的是 `stopAt`：滑行结束才真正停住。
         */
        fun stoppedSince(t: Double): Double? {
            val snapshot = segments
            val segment = snapshot.lastOrNull { it.startTick <= t + TIME_EPSILON } ?: snapshot.first()
            if (kotlin.math.abs(segment.rateAt(t)) > RATE_EPSILON) return null
            // rate == 0 的段从一开始就停着；只有减速段（rate > 0 且已过 stopAt）才是"后来才停的"。
            return if (kotlin.math.abs(segment.rate) <= RATE_EPSILON) segment.startTick else segment.stopAt
        }

        /**
         * 从 [now] 起把角速度改成 [rate]（恒定），角度从 [angleAt] 当前值接着走。
         *
         * 重复调用同一斜率（相邻 tick 的重算）不会无限追加段：参数相同且起点相近时直接返回。
         */
        fun retime(rate: Double, now: Double) = retime(rate, now, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY)

        /**
         * 从 [now] 起把角速度改成 [rate]，并在 `[holdEnd, stopAt]` 区间按线性 factor 减速到 0。
         *
         * @param holdEnd 满速保持到该 tick（tick 轴，见 [crankProfileTicks]）
         * @param stopAt 减速到 0 的 tick；必须 ≥ holdEnd
         */
        fun retime(rate: Double, now: Double, holdEnd: Double, stopAt: Double) {
            synchronized(lock) {
                val last = segments.last()
                val safeHold = maxOf(holdEnd, now)
                val safeStop = maxOf(stopAt, safeHold)
                val sameProfile = kotlin.math.abs(last.rate - rate) < TIME_EPSILON &&
                    kotlin.math.abs(last.holdEnd - safeHold) < TIME_EPSILON &&
                    kotlin.math.abs(last.stopAt - safeStop) < TIME_EPSILON &&
                    kotlin.math.abs(last.startTick - now) < TIME_EPSILON
                if (sameProfile) return
                val angle = angleAt(now)
                val next = Segment(now, angle, rate, safeHold, safeStop)
                // 只保留最近 16 段：重算频率远高于此，旧段只影响历史外推（angleAt 只读当前段）。
                segments = (segments + next).takeLast(16)
            }
        }

        companion object {
            /** 一整圈的角度。Drive 的 `% 360` 与 [claimClock] 的取模都用它。 */
            const val WRAP: Double = 360.0

            /** 时间比较的容差（tick）：吸收浮点累积误差，避免同一 tick 被拆成两段。 */
            const val TIME_EPSILON: Double = 1.0e-9

            /** 判定"角速度是否为 0"的容差（度/tick）；见 [stoppedSince]。 */
            const val RATE_EPSILON: Double = 1.0e-9

            /** 全局递增的时钟代际发生器。进程内只增不减，不依赖任何 Bukkit 状态。 */
            private val GENERATION = AtomicLong(0L)

            /** 把角度规范到 `[0, 360)`，负角也处理。 */
            fun normalize(angle: Double): Double {
                val wrapped = angle % WRAP
                return if (wrapped < 0.0) wrapped + WRAP else wrapped
            }
        }
    }

    /**
     * 单个锚点的角度驱动：`angle = (ratio × clock.angleAt(t) + phase + offset) % 360`。
     *
     * - [ratio]：该锚点相对网络参考时钟的倍率（带符号；同网各件按传动比成比例）；
     * - [phase]：啮合半齿相位（见 [meshPhase]）；
     * - [offset]：**每锚点角度补偿**（度，见 [TrackerRegistry.recomputeGearNetwork]）。
     *   重算改变 [ratio]（例如网络中新增一件导致 maxAbs 变化）时，如果只换 ratio，
     *   `ratio × clock.angleAt(now)` 会因为 ratio 变化而整体跳变；这里的 offset 是在重算
     *   瞬间「把该件在 now 时刻的显示角钉回重算前的值」所加的常量：
     *   `offset = oldDrive.rawAngleAt(now) - (newRatio × clock.angleAt(now) + phase)`。
     *   它对时间恒定，不改变角速度，所以之后仍按新角速度连续推进。
     * - [generation]：来源 [Clock] 的代际号（每次新建 Clock 自增）。旋转层靠它识别
     *   "Clock 重建导致连续角跳变"这种合法断点，避免把回退误判成异常。
     *
     * 不可变；Clock 本身可变但线程安全，重算时整体替换 Slot.drive 即可。
     */
    class Drive(
        @JvmField val clock: Clock,
        @JvmField val ratio: Double,
        @JvmField val phase: Double,
        /** 每锚点角度补偿（度）；见类注释。默认 0 时行为与旧版完全一致。 */
        @JvmField val offset: Double = 0.0,
        /** 时钟代际号；默认跟 [clock] 走，独立传值只用于测试/诊断。 */
        @JvmField val generation: Long = clock.generation,
    ) {
        /**
         * [t] 时刻该锚点的**连续角**（度，**不取模**）。
         *
         * 旋转层用连续角判断单调性：取模后 359° → 0° 会被误判成回退，连续角不会。
         */
        fun rawAngleAt(t: Double): Double = ratio * clock.angleAt(t) + phase + offset

        /**
         * [t] 时刻的连续角，但把**角速度**按 [rateScale] 缩放（`0..1`，1 = 原速）。
         *
         * 只缩放 `ratio × clock.angleAt(t)` 这一随时间增长的分量，[phase] / [offset] 常量保持不变。
         * 相位与补偿一致，因此同一驱动、同一 [rateScale] 的两层得到**逐字相同**的角度函数
         * （这正是合并判定所需的"角度函数完全相同"）。用于超高转速的视觉防混叠：当实际转速
         * 超过 `SpinLayerDisplay.SAFE_VISUAL_RPM`（默认 max-rotation-speed = 256 RPM）时，
         * 取 `rateScale = visualRpmFor(rpm) / rpm`（见 `SpinLayerDisplay.visualRateScaleFor`），
         * 插值窗口可随之收缩，而 `ratio` / `phase` / `offset` / `clock` 本体（真实转速、啮合关系）完全不动。
         *
         * 默认上限内（≤256 RPM）`rateScale` 恒为 1（本函数走 [`rawAngleAt`] 快路径），因此不会因
         * 转速变化产生任何缩放跳变；只有服主把 `max-rotation-speed` 调到 256 以上、转速跨过
         * `SAFE_VISUAL_RPM` 时，`rateScale` 才会随转速连续变化。那时由于 [offset] 按未缩放角求得，
         * 缩放系数变化可能在那一刻造成一次角度跳变（超默认配置的已知现象）。
         */
        fun scaledRawAngleAt(t: Double, rateScale: Double): Double =
            if (rateScale == 1.0) rawAngleAt(t) else rateScale * ratio * clock.angleAt(t) + phase + offset

        /** [t] 时刻该锚点的本地角度（度，规范到 `[0, 360)`）。 */
        fun angleAt(t: Double): Double = Clock.normalize(rawAngleAt(t))
    }

    /**
     * 某锚点**一次原子发布**的完整驱动状态：驱动 + 播放倍率 + 高速档标记。
     *
     * ## 为什么必须是同一个对象
     *
     * 旧实现把这三项分别写进三张表（`drives` / `appliedMultiplier` / `highSpeedAnchors`），
     * 重算时是**三个独立循环**：先按网络逐件换 Drive，最后再整表刷倍率。展示层读它们时
     * 也是三次独立查找。于是重算窗口内（Folia 上重算线程与展示线程甚至不在同一线程）
     * 一帧可能读到「**新 Drive + 旧倍率**」：
     *
     * - 倍率决定方向（`directionOf`）→ 方向判定与真实驱动相反，角度一路被判成回退；
     * - 倍率决定前视量 `interpolationTicksFor(|m|·30)` → 用旧转速的窗宽去采样新驱动的角，
     *   得到的目标角既不是旧轨迹也不是新轨迹。
     *
     * 打成不可变快照后，一次 `ConcurrentHashMap` 读就拿到**同一次求解**的三项，
     * 撕裂读在结构上不可能发生。
     */
    class Applied(
        /** 该锚点本次求解下发的驱动（角度函数已按 `now` 钉定，见 [Drive.offset]）。 */
        @JvmField val drive: Drive,
        /** 同一次求解得出的带符号播放倍率（0 = 已判定停转）。 */
        @JvmField val multiplier: Float,
        /** 该锚点所在网络本次是否处于高速解耦档。 */
        @JvmField val highSpeed: Boolean,
    )

    /**
     * 一个锚点的驱动槽位。
     *
     * `drive` 可能在修饰器回调线程读取，重算线程写入 → `@Volatile`。
     * [calls] / [lastAngle] 只给探针和诊断用，不参与渲染决策。
     */
    class Slot {
        @Volatile
        @JvmField
        var drive: Drive? = null

        /** 修饰器被调用次数（每根主骨骼每次回调 +1）。 */
        @JvmField
        val calls: AtomicLong = AtomicLong()

        /** 最近一次由修饰器算出的角度（度），仅探针用。 */
        @Volatile
        @JvmField
        var lastAngle: Double = 0.0
    }
}
