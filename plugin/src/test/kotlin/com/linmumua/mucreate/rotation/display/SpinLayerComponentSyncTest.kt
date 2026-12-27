package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.model.RotationDrive
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 第十九轮 P5：**普通大小齿轮低速停/启不同步**的复现与修复回归。
 *
 * ## 用户现象与调查口径
 *
 * 用户实测"低速时大小齿轮不啮合"（指的是普通 cogwheel / large_cogwheel，不是动力臂）。
 * 调查假说是"holdMonotone/holdStopMonotone 逐层钉住 + 大小齿轮前视窗 15/31 不同"，
 * 但这只是假说，不是已证实根因——所以本文件**先用真实 [SpinLayerTicker.advanceAngle] + 共享
 * [RotationDrive.Clock] + 客户端插值轨迹复现**，再钉住修复。
 *
 * ## 根因（被本文件复现并证伪/证实）
 *
 * 稳态匀速下，客户端线性补间恰好还原线性角，所以逐层各自取窗**看不出问题**
 * （见 `SpinLayerMeshSyncTest` 的稳态断言）。真正出问题的是**停/启与变速瞬态**：
 *
 * 停转瞬间，每层最后一包都是"前视到 `now + 自己的前视窗`"。时钟冻结后这一目标都是同一个
 * 冻结角 F，于是各层从各自当前位置**以不同速率、爬不同时长**走向 F。爬行速率
 * `= rate_i × (S − L_i) / W_i`，只有 `W`（前视窗 = 插值时长）相同时才与真实传动比一致。
 * `W` 不同（32 RPM 小齿轮 15 tick、16 RPM 大齿轮 31 tick；低速 LOD 分歧时甚至 60 vs 120）
 * 时，停/启瞬态里啮合关系被破坏：低速下这种错位可持续 1.5~6 秒，肉眼就是"齿对齿/打滑"。
 *
 * 同一个机制也解释"一个层独立角钉住 3 秒"：`holdMonotone` 在窗宽变化时把**单层**钉在
 * 上一帧已发角上，若同组别的成员没被钉，啮合就断开——所以修复要求"每个角始终来自共同 clock
 * 和原相位，不允许一个层独立钉住"。
 *
 * ## 修复（被本文件验收）
 *
 * 同一条传动网（共享同一个 Clock 实例）的所有成员统一：目标采样时刻、前视窗、更新间隔、
 * 分桶、死区触发。前视窗由**最快成员**（最大转速）决定（单段 < 180° 的最紧约束），
 * LOD 由**最近观众**决定（整组统一放大）。实现见 [TickClock.componentForesightTicks] 与
 * [SpinLayerTicker.SharedBeat]。
 *
 * ## 为什么断言可信（独立真值，不用被测同式自证）
 *
 * 断言对象是**客户端真正显示出来的角**（[Client.displayed]，Display 插值语义），真值来自两条
 * 与被测实现无关的东西：
 * 1. `Drive.rawAngleAt(t)`——纯数学的真实角度函数（不含前视/节流/守卫）；
 * 2. [toothError]——纯几何啮合约束（齿必须交错），与 ticker 内部实现完全无关。
 * 每个场景还配一个"对照"：把节拍改回**逐层各自取窗**（`sharedBeat = null`）时断言必须变红，
 * 以此证明断言真的能抓到打滑，而不是空转。
 *
 * @author linmumua
 */
class SpinLayerComponentSyncTest {

    // ---------------------------------------------------------------- 客户端插值模型

    /**
     * Display 的插值语义：收到 `(目标角 A, 时长 L)` 时，从**当前显示角**线性补间到 `A`，`L` tick 走完。
     *
     * 与 `SpinLayerMeshSyncTest` / `SpinLayerPhaseLockTest` 同一模型（这是 Minecraft 客户端
     * `interpolationDuration` 的真实语义），不是被测实现的一部分。
     */
    private class Client {
        val state = SpinLayerTicker.AngleState()
        private var from = 0.0
        private var to = 0.0
        private var sentAt = 0.0
        private var duration = 1
        var started = false
        var sends = 0

        fun displayed(t: Double): Double {
            if (!started) return 0.0
            val k = ((t - sentAt) / duration).coerceIn(0.0, 1.0)
            return from + (to - from) * k
        }

        fun receive(angle: Double, ticks: Int, t: Double) {
            from = if (started) displayed(t) else angle
            to = angle
            sentAt = t
            duration = ticks
            started = true
            sends++
        }
    }

    /** 一颗齿轮在组件里的角度函数定义：`angle = ratio × clock.angleAt(t) + phase`。 */
    private class GearSpec(val ratio: Double, val phase: Double, val type: GearType)

    /**
     * 一个传动组件的仿真：共享同一个 [RotationDrive.Clock]，按生产口径逐 tick 推进每一层。
     *
     * @param useSharedBeat true = 修复后口径（组件统一前视窗/分桶/死区）；false = 修复前口径（逐层各自取窗）
     * @param lods 每层的 LOD 档位；`useSharedBeat = true` 时实际用组内最小档（最近观众决定组 LOD）
     */
    private class ComponentSim(
        private val gears: List<GearSpec>,
        private val clock: RotationDrive.Clock,
        private val useSharedBeat: Boolean,
        private val lods: List<Int>,
    ) {
        val drives = gears.map { RotationDrive.Drive(clock, it.ratio, it.phase) }
        val clients = gears.map { Client() }
        /** 每层的齿轮类型（齿数由它决定），供齿位真值使用。 */
        val types: List<GearType> = gears.map { it.type }
        val groupLod: Int = lods.min()

        /** 生产口径的带符号播放倍率：`rate/9 = ratio × clockRate / 9`。 */
        private fun multiplierOf(i: Int, now: Double): Float =
            (gears[i].ratio * clock.rateAt(now) / RotationDrive.DEGREES_PER_TICK_AT_1X).toFloat()

        /** 组件统一节拍（修复后口径）：最快成员定窗、最近观众定 LOD。 */
        private fun beat(now: Double): SpinLayerTicker.SharedBeat {
            var maxRpm = 0.0
            for (i in gears.indices) {
                val rpm = abs(multiplierOf(i, now)) * 30.0
                if (rpm > maxRpm) maxRpm = rpm
            }
            val lookAhead = TickClock.componentForesightTicks(maxRpm, groupLod)
            val interval = TickClock.updateIntervalTicks(lookAhead)
            val active = maxRpm * TickClock.DEGREES_PER_TICK_PER_RPM * interval >=
                SpinLayerTicker.ANGLE_SKIP_DEGREES
            return SpinLayerTicker.SharedBeat(lookAhead, active)
        }

        /** 推进一步第 [i] 层；返回本 tick 是否真的下发了一帧。 */
        fun step(i: Int, now: Double): Boolean {
            val shared = if (useSharedBeat) beat(now) else null
            val angle = SpinLayerTicker.advanceAngle(
                state = clients[i].state,
                drive = drives[i],
                multiplier = multiplierOf(i, now),
                phase = 0.0, // phase 已烘进 GearSpec.phase（Drive 里）
                now = now,
                lodFactor = if (useSharedBeat) groupLod else lods[i],
                label = "gear$i",
                rateScale = 1.0,
                sharedBeat = shared,
            ) ?: return false
            clients[i].receive(angle, clients[i].state.lastSentInterpolationTicks, now)
            return true
        }

        /**
         * 生产口径：全局展示任务**每 2 tick** 跑一次，只推进偶数 tick。
         *
         * 这条不只是省事——它复现了真实世界里"重算线程冻结时钟"与"展示线程下一次采样"
         * 之间的**相位差**（1~2 tick）。没有这个相位差，客户端在停转那一刻总是恰好停在冻结角上，
         * 停/启瞬态根本不会错位，也就测不出用户报告的现象。所以场景里的停转/变速都安排在
         * **奇数 tick**（= 两次展示采样之间）。
         */
        fun tickAll(now: Double) {
            if (now.toLong() % 2L != 0L) return
            for (i in gears.indices) step(i, now)
        }

        fun displayed(i: Int, t: Double): Double = clients[i].displayed(t)
    }

    // ---------------------------------------------------------------- 齿位真值（纯几何，与实现无关）

    private fun frac(x: Double): Double = ((x % 1.0) + 1.0) % 1.0

    /** 最短有符号角差（度），落在 (-180, 180]。 */
    private fun angleDiff(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d <= -180.0) d += 360.0
        if (d > 180.0) d -= 360.0
        return d
    }

    private fun teeth(type: GearType): Int = if (type == GearType.LARGE) 16 else 8

    /**
     * 齿位互补误差（单位：齿，`0` = 完全咬合，`0.5` = 齿对齿完全穿插）。
     *
     * 与 `SpinLayerMeshSyncTest.toothError` 同一口径：吃的是**客户端补间之后的显示角**，
     * 只依赖啮合几何，不依赖 ticker 的前视/节流/守卫。
     *
     * @param offset 两件在垂直于轴平面内的相对坐标（决定接触方向 α）
     */
    private fun toothError(
        axis: GearAxis,
        offset: Triple<Int, Int, Int>,
        aType: GearType,
        bType: GearType,
        aAngle: Double,
        bAngle: Double,
    ): Double {
        val (u, v) = when (axis) {
            GearAxis.Y -> offset.first to offset.third
            GearAxis.X -> offset.second to offset.third
            GearAxis.Z -> offset.first to offset.second
        }
        val alpha = Math.toDegrees(Math.atan2(v.toDouble(), u.toDouble()))
        val na = teeth(aType)
        val nb = teeth(bType)
        val sa = frac((alpha - aAngle) * na / 360.0)
        val sb = frac((alpha + 180.0 - bAngle) * nb / 360.0)
        return abs(frac(sa + sb) - 0.5)
    }

    // ---------------------------------------------------------------- 场景构造

    /**
     * 大-小 2:1 斜向啮合对（与 `SpinLayerMeshSyncTest` 的摆位一致）。
     *
     * 大齿轮在 (0,1,0)（ratio −0.5、phase 22.5、16 齿），小齿轮在 (1,1,1)（ratio +1、phase 22.5、8 齿）。
     * 该组合在**数学层**恒满足齿位互补（见文件头推导）：`(45−22.5)·8/360 + (225−22.5)·16/360 ≡ 0.5`。
     * 时钟 9.6°/tick 时小齿轮 32 RPM、大齿轮 16 RPM —— 正是用户报告的"前视窗 15 / 31"。
     */
    private fun bigSmallPair() = listOf(
        GearSpec(ratio = -0.5, phase = 22.5, type = GearType.LARGE),
        GearSpec(ratio = 1.0, phase = 22.5, type = GearType.SMALL),
    )

    private val pairOffset = Triple(1, 0, 1)

    private fun pairToothError(sim: ComponentSim, t: Double): Double = toothError(
        GearAxis.Y, pairOffset, sim.types[0], sim.types[1],
        sim.displayed(0, t), sim.displayed(1, t),
    )

    /** 时钟以 [rate]（度/tick）从 [startTick] 起匀速转。 */
    private fun movingClock(rate: Double, startTick: Double): RotationDrive.Clock =
        RotationDrive.Clock(0.0, startTick).also { it.retime(rate, startTick) }

    // ---------------------------------------------------------------- 用例 1：组窗口径

    /**
     * 组件前视窗必须由**最快成员**决定，而不是各层自己的转速。
     *
     * 32 RPM 小齿轮基准窗 15 tick；16 RPM 大齿轮基准窗 31 tick。修复后整组取 15：
     * 15 tick × 0.3 × 32 = 144° < 180°（最快成员安全），大齿轮 15 × 0.3 × 16 = 72° 更安全。
     */
    @Test
    fun `组件前视窗由最快成员决定并保证单段小于180度`() {
        val groupForFastest = TickClock.componentForesightTicks(32.0, 1)
        assertEquals(
            SpinLayerDisplay.interpolationTicksFor(32.0), groupForFastest,
            "组窗应等于最快成员（32 RPM）的基准窗",
        )
        assertTrue(
            TickClock.segmentSafe(32.0, groupForFastest),
            "组窗必须让最快成员单段 < 180°（否则四元数反向）",
        )
        // 对照：慢成员自己算会拿到更大的窗（31），正是停启不同步的来源。
        assertEquals(31, SpinLayerDisplay.interpolationTicksFor(16.0), "前提：大齿轮自身窗是 31（与组窗 15 不同）")
        assertTrue(groupForFastest < 31, "组窗必须收紧到最快成员，不能停在慢成员的 31")
        // LOD 只能放大组窗，且仍安全。
        val lod2 = TickClock.componentForesightTicks(32.0, 2)
        assertTrue(lod2 >= groupForFastest, "LOD 只能放大组窗")
        assertTrue(TickClock.segmentSafe(32.0, lod2), "LOD 放大后最快成员仍须安全")
    }

    // ---------------------------------------------------------------- 用例 2：停启瞬态啮合

    /**
     * **核心复现/验收**：32 RPM 小齿轮 + 16 RPM 大齿轮，匀速 → 突然停转 → 重新起转，
     * 客户端补间之后的齿位误差必须**全程**（含停转爬行段与重启段）保持咬合。
     *
     * 修复前（逐层各自取窗，小 15 / 大 31）：停转瞬间两层爬向冻结角 F 的时长与速率都不同，
     * 齿位误差可达半齿量级并持续 1.5 秒以上 → 这就是"低速停启不啮合"。
     */
    @Test
    fun `停启瞬态组件统一节拍后齿位全程咬合`() {
        val clock = movingClock(9.6, 0.0) // 小 32 RPM / 大 16 RPM
        val sim = ComponentSim(bigSmallPair(), clock, useSharedBeat = true, lods = listOf(1, 1))

        // 停转/重启安排在奇数 tick：两次展示采样之间（复现重算与展示的相位差）。
        val stopAt = 401.0
        val restartAt = 521.0
        var maxErr = 0.0
        var compared = 0
        var t = 0.0
        while (t < 900.0) {
            if (t == stopAt) clock.retime(0.0, t)
            if (t == restartAt) clock.retime(9.6, t)
            sim.tickAll(t)
            // 跳过开局首个窗口（客户端从"首次收到包"开始补间，尚未进入稳态）。
            if (t > 40.0 && sim.clients.all { it.started }) {
                maxErr = maxOf(maxErr, pairToothError(sim, t))
                compared++
            }
            t += 1.0
        }
        assertTrue(compared > 700, "比较帧数太少（$compared）")
        assertTrue(
            maxErr < TOOTH_EPSILON,
            "统一节拍后停启瞬态仍在打滑：最大齿位误差 ${"%.8f".format(maxErr)} 齿" +
                "（应为 ~0；半齿 = 0.5 表示齿对齿穿插）",
        )
    }

    /**
     * **对照**：同样的停启场景，把节拍改回**逐层各自取窗**（`sharedBeat = null`），
     * 同一套齿位断言必须检测出明显打滑 —— 否则用例 2 是空转的。
     *
     * 这条同时把"根因是逐层窗宽不一致"钉成事实：不是相位常数、不是齿数比、
     * 也不是 GearDirection 表的问题。
     */
    @Test
    fun `对照 逐层各自取窗在停启瞬态必然打滑`() {
        val clock = movingClock(9.6, 0.0)
        val sim = ComponentSim(bigSmallPair(), clock, useSharedBeat = false, lods = listOf(1, 1))

        val stopAt = 401.0
        var maxErr = 0.0
        var t = 0.0
        while (t < 560.0) {
            if (t == stopAt) clock.retime(0.0, t)
            sim.tickAll(t)
            if (t > 40.0 && sim.clients.all { it.started }) {
                maxErr = maxOf(maxErr, pairToothError(sim, t))
            }
            t += 1.0
        }
        assertTrue(
            maxErr > 0.05,
            "逐层各自取窗在停启瞬态只打出 ${"%.6f".format(maxErr)} 齿的误差 —— " +
                "说明本文件的齿位断言抓不到'窗宽不一致'（用例 2 因此是空转的）",
        )
    }

    // ---------------------------------------------------------------- 用例 3：低速 0.5 / 1 / 2 RPM

    /**
     * 低速 0.5 / 1 / 2 RPM 的停启：这三档的**基准窗都被上限钳到 60**，所以"15/31"那种窗宽差
     * 在无 LOD 时不存在——本用例确认在这种"看起来最该没事"的档位下，统一节拍仍然全程咬合
     * （防止修复只对 32/16 RPM 生效，而低速另走一条路径又散掉）。
     *
     * 低速真正的散点来自 **LOD 分歧**（见下一个用例）与 `holdStopMonotone` 的逐层钉住
     * （钉住的"已发角"是按各自前视窗承诺的，窗不同就对应不同未来时刻）。
     */
    @Test
    fun `低速半到二RPM停启全程咬合`() {
        for (rpmSmall in listOf(0.5, 1.0, 2.0)) {
            // 小齿轮 = rpmSmall ⇒ 时钟角速度 = rpmSmall × 0.3°/tick（ratio_small = 1）。
            val rate = rpmSmall * TickClock.DEGREES_PER_TICK_PER_RPM
            val clock = movingClock(rate, 0.0)
            val sim = ComponentSim(bigSmallPair(), clock, useSharedBeat = true, lods = listOf(1, 1))
            val stopAt = 401.0
            val restartAt = 801.0
            var maxErr = 0.0
            var t = 0.0
            while (t < 1200.0) {
                if (t == stopAt) clock.retime(0.0, t)
                if (t == restartAt) clock.retime(rate, t)
                sim.tickAll(t)
                if (t > 80.0 && sim.clients.all { it.started }) {
                    maxErr = maxOf(maxErr, pairToothError(sim, t))
                }
                t += 1.0
            }
            assertTrue(
                maxErr < TOOTH_EPSILON,
                "小齿轮 ${rpmSmall} RPM 停启瞬态打滑：最大齿位误差 ${"%.8f".format(maxErr)} 齿",
            )
        }
    }

    // ---------------------------------------------------------------- 用例 4：LOD 分歧

    /**
     * 低速下**同一组件被不同 LOD 档位分别取窗**（近处成员 ×1、远处成员 ×2）时，
     * 前视窗变成 60 vs 120，停启爬行时长差一倍——这是"低速不啮合"在低 RPM 档更明显的原因。
     *
     * 修复后组 LOD = 组内最近观众档（整组统一），全程咬合；对照（逐层各自 LOD）必然打滑。
     */
    @Test
    fun `低速LOD分歧不再破坏啮合`() {
        val rpmSmall = 1.0
        val rate = rpmSmall * TickClock.DEGREES_PER_TICK_PER_RPM
        val stopAt = 401.0

        fun run(shared: Boolean): Double {
            val clock = movingClock(rate, 0.0)
            // 大齿轮远处（LOD 2 → 自身窗 120），小齿轮近处（LOD 1 → 60）。
            val sim = ComponentSim(bigSmallPair(), clock, useSharedBeat = shared, lods = listOf(2, 1))
            var maxErr = 0.0
            var t = 0.0
            while (t < 900.0) {
                if (t == stopAt) clock.retime(0.0, t)
                sim.tickAll(t)
                if (t > 80.0 && sim.clients.all { it.started }) {
                    maxErr = maxOf(maxErr, pairToothError(sim, t))
                }
                t += 1.0
            }
            return maxErr
        }

        val fixed = run(shared = true)
        val broken = run(shared = false)
        assertTrue(
            fixed < TOOTH_EPSILON,
            "组 LOD 统一后低速停启仍打滑：${"%.8f".format(fixed)} 齿",
        )
        assertTrue(
            broken > 0.05,
            "逐层各自 LOD 在低速停启只打出 ${"%.6f".format(broken)} 齿 —— 说明 LOD 分歧这条真值抓不到",
        )
    }

    // ---------------------------------------------------------------- 用例 5：反向与跨零

    /**
     * 反转（负 RPM）与**跨零**（正转 → 停 → 反转）都不能破坏啮合：
     * 方向切换只翻转角度增长方向，`大 = −½·小` 的滚动约束在两种方向下都成立。
     *
     * 这条同时覆盖"不允许一个层独立角钉住"：若某层在换向时被 `holdMonotone` 单独钉住，
     * 齿位误差会在换向窗口内抬起来。
     */
    @Test
    fun `反向与跨零停启全程咬合`() {
        val clock = movingClock(9.6, 0.0)
        val sim = ComponentSim(bigSmallPair(), clock, useSharedBeat = true, lods = listOf(1, 1))
        val stopAt = 301.0
        val reverseAt = 501.0
        var maxErr = 0.0
        var t = 0.0
        while (t < 900.0) {
            if (t == stopAt) clock.retime(0.0, t)      // 跨零：先停
            if (t == reverseAt) clock.retime(-9.6, t)  // 再反转
            sim.tickAll(t)
            if (t > 40.0 && sim.clients.all { it.started }) {
                maxErr = maxOf(maxErr, pairToothError(sim, t))
            }
            t += 1.0
        }
        assertTrue(
            maxErr < TOOTH_EPSILON,
            "反向/跨零停启打滑：最大齿位误差 ${"%.8f".format(maxErr)} 齿",
        )
    }

    // ---------------------------------------------------------------- 用例 6：变速（含大幅减速）

    /**
     * **大幅减速**（256/128 RPM → 1/0.5 RPM）时，整组一起换窗，啮合必须保持；
     * 并且**没有哪一层的显示角被独立钉住**。
     *
     * 为什么必须用"减速"而不是"加速"：加速时新目标时刻仍在旧目标之前方（更快时钟补偿了更短的窗），
     * 不会触发 `holdMonotone`；只有**窗宽大幅变大**（2 → 60 tick）时，新的前视采样角才会落在
     * 上一帧已发角之后，`holdMonotone` 才会钉住。这正是"一个层独立角钉住 3 秒"的来源——
     * 若钉住的"已发角"是按各自窗承诺的（窗不同 → 未来时刻不同），同组就会散开。
     * 统一组窗后两层钉住的是**同一时刻**的角，啮合保持；逐层窗（对照）必然散。
     */
    @Test
    fun `大幅减速时整组一起钉住不打滑`() {
        fun run(shared: Boolean): Double {
            val clock = movingClock(76.8, 0.0) // 小 256 RPM / 大 128 RPM
            val sim = ComponentSim(bigSmallPair(), clock, useSharedBeat = shared, lods = listOf(1, 1))
            val slowAt = 301.0
            var maxErr = 0.0
            var t = 0.0
            while (t < 900.0) {
                if (t == slowAt) clock.retime(0.3, t) // 降到 1 / 0.5 RPM：窗从 2 放大到 60
                sim.tickAll(t)
                if (t > 40.0 && sim.clients.all { it.started }) {
                    maxErr = maxOf(maxErr, pairToothError(sim, t))
                }
                t += 1.0
            }
            return maxErr
        }

        val fixed = run(shared = true)
        val broken = run(shared = false)
        assertTrue(
            fixed < TOOTH_EPSILON,
            "统一组窗后大幅减速仍打滑：最大齿位误差 ${"%.8f".format(fixed)} 齿",
        )
        assertTrue(
            broken > 0.05,
            "逐层窗在 256→1 RPM 减速时只打出 ${"%.6f".format(broken)} 齿 —— " +
                "说明'单层独立钉住'这条真值抓不到",
        )
    }

    // ---------------------------------------------------------------- 用例 7：观众重入

    /**
     * 观众离开可见范围（`lastSentAngle` 被清成 NaN，强制下次重发）后再回来，
     * 必须**从当前驱动角重新对齐**、不留永久相位偏移，且重新对齐后仍咬合。
     *
     * 这正是"不让新观众收到别人旧未来帧"的展示层对应物：重入后第一帧取的是**此刻**的
     * 驱动角（前视到组窗），而不是离开前那层的旧目标角。
     */
    @Test
    fun `观众重入后重新对齐且仍咬合`() {
        val clock = movingClock(9.6, 0.0)
        val sim = ComponentSim(bigSmallPair(), clock, useSharedBeat = true, lods = listOf(1, 1))
        var t = 0.0
        while (t < 200.0) {
            sim.tickAll(t)
            t += 1.0
        }
        // 观众离开：生产路径把 lastSentAngle 清成 NaN（aggregateGroup 的无人观看分支）。
        for (c in sim.clients) c.state.lastSentAngle = Double.NaN
        // 离开期间时间照走（60 tick = 3 秒，足以让驱动角走远）。
        t += 60.0
        // 观众回来：继续推进，断言重入后的帧仍咬合（从当前驱动角重新对齐）。
        var maxErr = 0.0
        var compared = 0
        while (t < 500.0) {
            sim.tickAll(t)
            maxErr = maxOf(maxErr, pairToothError(sim, t))
            compared++
            t += 1.0
        }
        assertTrue(compared > 200, "重入后比较帧数太少（$compared）")
        assertTrue(
            maxErr < TOOTH_EPSILON,
            "观众重入后打滑/残留相位偏移：最大齿位误差 ${"%.8f".format(maxErr)} 齿",
        )
    }

    // ---------------------------------------------------------------- 用例 8：显示角追平驱动角

    /**
     * 稳态下客户端显示角必须追平该层自己的驱动角（前视量 == 插值时长的直接证据）。
     *
     * 注意：这里用**独立真值** `drive.rawAngleAt(t)`（纯数学真实角），而不是拿 ticker 自己的
     * 输出再算一遍。客户端首个窗口有一个恒定时间偏移，会按每下发一次减半收敛；预热 10 个窗口
     * （约 200 tick / 28 次下发）后残差远小于 0.01°。
     */
    @Test
    fun `稳态显示角追平驱动角`() {
        val clock = movingClock(9.6, 0.0)
        val sim = ComponentSim(bigSmallPair(), clock, useSharedBeat = true, lods = listOf(1, 1))
        var t = 0.0
        while (t < 200.0) {
            sim.tickAll(t)
            t += 1.0
        }
        var maxDev = 0.0
        while (t < 320.0) {
            sim.tickAll(t)
            for (i in sim.drives.indices) {
                maxDev = maxOf(maxDev, abs(angleDiff(sim.displayed(i, t), sim.drives[i].rawAngleAt(t))))
            }
            t += 1.0
        }
        assertTrue(
            maxDev < 0.01,
            "稳态显示角未追平驱动角（前视量 ≠ 插值时长）：最大偏差 ${"%.4f".format(maxDev)}°",
        )
    }

    // ---------------------------------------------------------------- 用例 9：组件级 LOD 迟滞

    /**
     * 组件 LOD 迟滞的取值口径：**升档立即、降档需越过门槛 + 余量**。
     *
     * 为什么重要：LOD 是按组件统一施加的，一次档位变化会把整条传动网一起重定时。低速（0.5~4 RPM）
     * 在 1↔2 档之间前视窗差 60 tick，观众在 16 格边界抖动就会让整组在 60/120 tick 之间反复跳变。
     * 迟滞只延后"降档"，不改档位数值，也不允许把同一组件的成员拆成不同前视窗。
     */
    @Test
    fun `组件级LOD迟滞升档立即降档需余量`() {
        val near = SpinLayerTicker.LOD_NEAR_BLOCKS      // 16
        val margin = SpinLayerTicker.LOD_HYSTERESIS_BLOCKS // 4

        // 升档：不管当前档位，变近就立即采用名义档（近观众及时升级）。
        assertEquals(1, SpinLayerTicker.lodWithHysteresis(10.0 * 10.0, cachedLod = 2))
        assertEquals(1, SpinLayerTicker.lodWithHysteresis(10.0 * 10.0, cachedLod = 4))
        assertEquals(2, SpinLayerTicker.lodWithHysteresis(20.0 * 20.0, cachedLod = 4))

        // 降档：在"门槛 + 余量"之内保持旧档（吸收边界抖动）。
        assertEquals(1, SpinLayerTicker.lodWithHysteresis((near + 1.0) * (near + 1.0), cachedLod = 1))
        assertEquals(1, SpinLayerTicker.lodWithHysteresis((near + margin - 0.1) * (near + margin - 0.1), cachedLod = 1))
        // 越过余量才真的降档。
        assertEquals(2, SpinLayerTicker.lodWithHysteresis((near + margin + 0.1) * (near + margin + 0.1), cachedLod = 1))

        // 与名义档位一致：迟滞不改变档位数值，只改变何时降档。
        for (d in listOf(5.0, 15.0, 16.0, 20.0, 31.0, 32.0, 40.0)) {
            val nominal = SpinLayerTicker.lodFactorFor(d * d)
            val hysteretic = SpinLayerTicker.lodWithHysteresis(d * d, cachedLod = nominal)
            assertEquals(nominal, hysteretic, "d=$d 时迟滞在'已在名义档'处必须等于名义档")
        }
    }

    /**
     * **同组所有成员必须共用同一前视窗**（不允许按各自距离/转速拆成不同窗）。
     *
     * 用一个近成员（5 格、32 RPM）和一个远成员（40 格、16 RPM）组成一个组件：
     * 组最近观众 = 5 格 → LOD 1；组最快成员 = 32 RPM → 组窗 = 32 RPM 的基准窗。
     * 若逐件各自取窗，远成员会拿到 LOD 4 + 自身转速的窗（不同），这正是停/启不同步的来源。
     */
    @Test
    fun `组件内所有成员共用同一前视窗`() {
        val group = SpinLayerTicker.GroupWindow()
        group.addMember(visualRpm = 32.0, nearestSq = 5.0 * 5.0)
        group.addMember(visualRpm = 16.0, nearestSq = 40.0 * 40.0)
        group.computeBeat(cachedLod = null)

        assertEquals(5.0 * 5.0, group.nearestSq, 1e-12, "组最近观众取组内最小距离")
        assertEquals(32.0, group.maxRpm, 1e-12, "组转速取组内最快成员")
        assertEquals(1, group.lod, "最近观众在 16 格内 → 组 LOD = 1")
        assertEquals(
            TickClock.componentForesightTicks(32.0, 1), group.beat.lookAheadTicks,
            "组窗必须由最快成员（32 RPM）+ 组 LOD 决定，且全组只有这一个窗",
        )

        // 对照：若按远成员自身（16 RPM、40 格 → LOD 4）单独取窗，会得到不同的窗 —— 证明"逐件会分歧"。
        val farOnly = SpinLayerTicker.GroupWindow()
        farOnly.addMember(visualRpm = 16.0, nearestSq = 40.0 * 40.0)
        farOnly.computeBeat(cachedLod = null)
        assertTrue(
            farOnly.beat.lookAheadTicks != group.beat.lookAheadTicks,
            "逐件各自取窗会得到不同前视窗（${farOnly.beat.lookAheadTicks} vs ${group.beat.lookAheadTicks}）" +
                "——这正是必须按组件统一的原因",
        )
    }

    /**
     * 观众在 16 格边界来回走动（每 10 tick 一次快照）时，整组**不得反复切档**；
     * 真正走近要**立即升级**，真正走远越过余量才降档。
     *
     * 直接跑"快照 → 组窗"的链，用 4 RPM（1↔2 档差 60 tick，最容易看出抖动）。
     */
    @Test
    fun `边界抖动不切档且走近立即升级`() {
        // 每 10 tick 一次的最近观众距离（格）。
        fun chain(distances: List<Double>): List<Int> {
            var cached: Int? = null
            val lods = ArrayList<Int>()
            for (d in distances) {
                val g = SpinLayerTicker.GroupWindow()
                g.addMember(visualRpm = 4.0, nearestSq = d * d)
                g.computeBeat(cached)
                cached = g.lod
                lods += g.lod
            }
            return lods
        }

        // 边界抖动：15.6 / 16.4 / 15.9 / 16.6 … 全在"门槛 + 余量"(20) 之内 → 始终 1 档，绝不切档。
        val jitter = listOf(15.6, 16.4, 15.9, 16.6, 15.7, 16.5, 16.1, 15.8, 16.3, 16.9)
        assertTrue(
            chain(jitter).all { it == 1 },
            "边界抖动不应切档：实际档位序列 ${chain(jitter)}（切档会把整组前视窗在 60/120 tick 间重定时）",
        )

        // 真正走远：越过 20 格才降档，且降档后窗变大。
        val leaving = chain(listOf(15.0, 17.0, 19.0, 20.5, 22.0))
        assertEquals(1, leaving[2], "19 格仍在余量内 → 保持 1 档")
        assertEquals(2, leaving[3], "越过 20 格（16 + 4）→ 降档到 2")

        // 走近立即升级：从 2 档在 15 格处直接回到 1 档（不等余量，近观众必须立刻更平滑）。
        val cached: Int? = 2
        val g = SpinLayerTicker.GroupWindow()
        g.addMember(visualRpm = 4.0, nearestSq = 15.0 * 15.0)
        g.computeBeat(cached)
        assertEquals(1, g.lod, "走近到 15 格（< 16）应立即升级到 1 档")

        // 量化：1↔2 档对 4 RPM 的窗宽差，正是必须迟滞的原因。
        assertEquals(
            60, TickClock.componentForesightTicks(4.0, 2) - TickClock.componentForesightTicks(4.0, 1),
            "前提：4 RPM 的 1→2 档窗宽差应为 60 tick（迟滞防止的就是这个整组跳变）",
        )
    }

    private companion object {
        /** 齿位误差阈值（单位：齿）。1e-4 齿 ≈ 0.002°，远低于可见阈值；真打滑是半齿量级。 */
        const val TOOTH_EPSILON = 1.0e-4
    }
}
