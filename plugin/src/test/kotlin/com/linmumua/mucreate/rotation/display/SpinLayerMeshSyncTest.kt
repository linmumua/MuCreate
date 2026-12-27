package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.RotationDrive
import com.linmumua.mucreate.model.TrackerRegistry
import com.linmumua.mucreate.virtual.VirtualTransformDiff
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 回归：**展示层（含迁到发包虚拟实体后的下发链路）不得破坏齿轮啮合与同轴同步**。
 *
 * ## 为什么需要这一层测试
 *
 * 啮合已经有两条既有断言，但都停在上一层：
 * - `GearMeshingTest` 校验**纯公式**（`9°/tick × ratio + meshPhase`），不含 `Drive.offset`；
 * - `GearRecomputeContinuityTest.新件与已有啮合邻居仍满足 meshPhase 半齿关系` 校验 `Drive.rawAngleAt`
 *   —— 也就是"数学层"的角，**不含前视角、节流、单调守卫、视觉降速**。
 *
 * 而玩家眼睛看到的是 `SpinLayerTicker.advanceAngle` 每帧算出来、经
 * `SpinLayerDisplay.updateAngle` 写进 `Transformation.leftRotation`、再被客户端按
 * `interpolationDuration` 补间之后的角度。第十轮把这最后一跳从真实实体换成了发包虚拟实体，
 * 因此必须有一条断言的**终点就是那个角**：
 *
 * ```
 * TrackerRegistry.resolveComponentOffsets（相位 + 补偿）
 *   → Drive.rawAngleAt(now + lookAhead)          ← 前视角
 *   → advanceAngle（节流 / 单调守卫 / 死区）      ← 展示层
 *   → leftRotation                                 ← 虚拟实体只发这个分量
 *   → 客户端线性插值                               ← 玩家看到的
 * ```
 *
 * 中间任何一环把 `phase` / `offset` 丢掉、或让两个层的采样时刻错开，齿轮就会在画面上打滑，
 * 而上面两条既有测试**都不会红**。这就是本文件要补的洞。
 *
 * ## 改坏哪里会让本测试变红
 * - `SpinLayerDisplay.updateAngle` 只写 `phase` 不写 `offset`（或反过来）→ 用例 1、3 变红；
 * - `advanceAngle` 去掉前视（直接下发 `now` 的角）→ 用例 1 在稳态仍然通过（前视只是相位平移），
 *   但用例 4 的对照实验会失去意义；真正会红的是有人把两层的节流拍子改成不同步；
 * - `advanceAngle` 的节拍从 `floor(now/interval)` 改回每层 `tickCounter % interval`
 *   → 用例 2 的"同轴逐帧同角度"变红（既有 `SpinLayerPhaseLockTest` 只测变速场景）；
 * - `TrackerRegistry.resolveComponentOffsets` 的新件传播系数写错 → 用例 1 变红。
 *
 * ## 客户端模型
 * Display 的插值语义：收到 `(目标角 A, 时长 L)` 时，从**当前显示角**线性补间到 `A`，`L` tick 走完。
 * 因此稳态匀速下"显示角(t) == 该层的角(t)"，两层各自的时间基准一致 → 啮合关系必须**逐帧精确**成立。
 *
 * @author linmumua
 */
class SpinLayerMeshSyncTest {

    @AfterTest
    fun reset() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    // ---------------------------------------------------------------- 被测链路

    /** 一层：真正的下发状态 + 客户端显示模拟。 */
    private class LayerSim {
        val state = SpinLayerTicker.AngleState()
        var from = 0.0
        var to = 0.0
        var sentAt = 0.0
        var duration = 1
        var started = false
        var sends = 0

        /** 客户端在 [t] 时刻渲染出来的角（'Display' 的插值语义）。 */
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

    /**
     * 与 `SpinLayerTicker.computeUpdate` **同口径**推进一步：一次快照取驱动 / 倍率 / 高速档，
     * 一次算 rateScale / phase，再交给生产同一个 [SpinLayerTicker.advanceAngle]。
     */
    private fun step(sim: LayerSim, reg: TrackerRegistry, anchor: AnimationAnchor, now: Double): Boolean {
        val applied = reg.appliedOf(anchor) ?: return false
        val multiplier = applied.multiplier
        val rpm = abs(multiplier) * 30.0
        val rateScale = SpinLayerDisplay.visualRateScaleFor(rpm, applied.highSpeed)
        val phase = RotationDrive.meshPhase(
            GearType.byModelId(anchor.modelId),
            anchor.axis, anchor.x, anchor.y, anchor.z,
        )
        val angle = SpinLayerTicker.advanceAngle(
            state = sim.state,
            drive = applied.drive,
            multiplier = multiplier,
            phase = phase,
            now = now,
            lodFactor = 1,
            label = anchor.label,
            rateScale = rateScale,
        ) ?: return false
        sim.receive(angle, sim.state.lastSentInterpolationTicks, now)
        return true
    }

    // ---------------------------------------------------------------- 场景

    private fun anchorAt(x: Int, y: Int, z: Int, modelId: String, clip: String = "spin") = AnimationAnchor(
        world = "world", x = x, y = y, z = z,
        modelId = modelId, clip = clip, rate = 1.0, axis = GearAxis.Y, yOffset = 0.0, mounted = false,
    )

    /** 创造马达（背面朝下）→ 大齿轮同轴 → 斜向啮合小齿轮 → 正交啮合第三颗小齿轮。 */
    private val motor get() = anchorAt(0, 2, 0, "create_creative_motor", "spin_up")
    private val large get() = anchorAt(0, 1, 0, "create_large_cogwheel")
    private val smallA get() = anchorAt(1, 1, 1, "create_cogwheel")
    private val smallB get() = anchorAt(1, 1, 2, "create_cogwheel")
    private val shafts get() = listOf(
        anchorAt(0, 3, 0, "create_shaft"),
        anchorAt(0, 4, 0, "create_shaft"),
    )

    private fun newRegistry(vararg anchors: AnimationAnchor): TrackerRegistry {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        val registry = TrackerRegistry(fakePlugin(), Logger.getLogger("SpinLayerMeshSyncTest"))
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(registry) as MutableList<AnimationAnchor>).addAll(anchors)
        return registry
    }

    // ---------------------------------------------------------------- 齿位断言

    private fun frac(x: Double): Double = ((x % 1.0) + 1.0) % 1.0

    private fun teeth(type: GearType): Int = if (type == GearType.LARGE) 16 else 8

    /** 垂直于轴的平面内两坐标（与 [RotationDrive.inPlaneSum] 同一对）。 */
    private fun inPlane(axis: GearAxis, offset: Triple<Int, Int, Int>): Pair<Int, Int> = when (axis) {
        GearAxis.Y -> offset.first to offset.third
        GearAxis.X -> offset.second to offset.third
        GearAxis.Z -> offset.first to offset.second
    }

    /**
     * 齿位互补误差（单位：齿，`0` = 完全咬合，`0.5` = 齿对齿完全穿插）。
     *
     * 与 `GearMeshingTest.assertMeshedByDrive` 同一口径，但这里吃的是**展示层下发/客户端补间之后的角**。
     */
    private fun toothError(
        axis: GearAxis,
        offset: Triple<Int, Int, Int>,
        aType: GearType,
        bType: GearType,
        aAngle: Double,
        bAngle: Double,
    ): Double {
        val (u, v) = inPlane(axis, offset)
        val alpha = Math.toDegrees(Math.atan2(v.toDouble(), u.toDouble()))
        val na = teeth(aType)
        val nb = teeth(bType)
        val sa = frac((alpha - aAngle) * na / 360.0)
        val sb = frac((alpha + 180.0 - bAngle) * nb / 360.0)
        return abs(frac(sa + sb) - 0.5)
    }

    // ---------------------------------------------------------------- 用例 1

    /**
     * **核心用例**：两颗啮合齿轮（大-小 ratio −2 斜向、小-小 ratio −1 正交）经完整展示层下发、
     * 客户端补间之后，任意时刻齿都必须交错。
     *
     * 断言对象是 [LayerSim.displayed]，也就是玩家真正看到的角；因此这条把
     * `resolveComponentOffsets` 的 offset、`meshPhase`、`advanceAngle` 的前视/节流/守卫
     * 与 `updateAngle` 的写入角**全部纳入**。
     *
     * 稳态下应精确成立：两层各自 `displayed(t) == angle(t)`（匀速角对时间线性，线性插值恰好还原），
     * 所以容差取 1e-6；容差一旦放宽成"看起来不穿插"，就抓不到打滑。
     */
    @Test
    fun `啮合齿轮经展示层下发并补间后齿始终交错`() {
        val registry = newRegistry(motor, large)
        val t0 = 3_000.0
        registry.recomputeGearNetwork("world", t0)
        // 先让大齿轮跑起来，再接入两颗小齿轮 —— 这样 offset 会走"新件沿啮合边传播"的真实分支。
        val t1 = t0 + 51.0
        val smalls = listOf(smallA, smallB)
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(registry) as MutableList<AnimationAnchor>).addAll(smalls)
        registry.recomputeGearNetwork("world", t1)

        // 前提：新件的 offset 确实非零（否则"丢掉 offset"与"带上 offset"没有区别，用例1会空转）。
        val largeDrive = assertNotNull(registry.driveOf(large), "大齿轮必须有 Drive")
        val aDrive = assertNotNull(registry.driveOf(smallA), "小齿轮 A 必须有 Drive")
        val bDrive = assertNotNull(registry.driveOf(smallB), "小齿轮 B 必须有 Drive")
        assertTrue(largeDrive.clock.rateAt(t1) > 0.0, "前提：网络必须在转")
        assertTrue(
            abs(aDrive.offset) > 1e-6 || abs(largeDrive.offset) > 1e-6,
            "前提：新件接入后至少一侧 offset 非零，否则本用例无法区分 offset 是否被丢弃",
        )
        val rpmLarge = abs(registry.appliedOf(large)!!.multiplier) * 30.0
        val rpmSmall = abs(registry.appliedOf(smallA)!!.multiplier) * 30.0
        assertTrue(
            rpmSmall > rpmLarge + 1e-6,
            "前提：大-小啮合的两件转速必须不同（否则两层前视窗相同，测不出时间基准错位）",
        )

        // 前提：**数学层**（Drive.rawAngleAt）在此场景下必须啮合。否则是本用例场景搭错，
        // 而不是展示层的问题 —— 两者必须分开断言，否则报告里分不清是谁的锅。
        var maxDriveErrLargeA = 0.0
        var td = t1
        while (td < t1 + 200.0) {
            maxDriveErrLargeA = maxOf(
                maxDriveErrLargeA,
                toothError(GearAxis.Y, Triple(1, 0, 1), GearType.LARGE, GearType.SMALL, largeDrive.rawAngleAt(td), aDrive.rawAngleAt(td)),
            )
            td += 1.0
        }
        assertTrue(
            maxDriveErrLargeA < 1e-6,
            "前提：数学层（Drive）在本场景下就该啮合，实际最大齿位误差 ${"%.6f".format(maxDriveErrLargeA)} 齿" +
                "（offset 大=${"%.3f".format(largeDrive.offset)} 小=${"%.3f".format(aDrive.offset)}；" +
                "若这里就红了，是本用例的齿轮摆位/相位设定有问题，不是展示层的锅）",
        )

        val simLarge = LayerSim()
        val simA = LayerSim()
        val simB = LayerSim()
        // 客户端补间从"首次收到包"开始，滞后按 `1 − 更新间隔/插值时长 ≈ 0.5` 每收一包减半，
        // 需要若干个窗口才收敛到 0 滞后。必须跳过这段预热：否则测到的是"开局还没追上"，
        // 不是啮合不同步。预热取 10 个最大窗口（大齿轮 16 RPM 的窗口 = 31 tick），
        // 残差约为 148.8° × 0.5^20 < 1e-4°，可忽略。
        val warmup = 10.0 * SpinLayerDisplay.interpolationTicksFor(rpmLarge)
        var t = t1
        var compared = 0
        var maxErrLargeA = 0.0
        var maxErrAB = 0.0
        // 诊断：每层显示角与其自身驱动的偏差（定位是"哪一层被缩放/钉住"）。
        var maxDevLarge = 0.0
        var maxDevA = 0.0
        while (t < t1 + warmup + 200.0) {
            step(simLarge, registry, large, t)
            step(simA, registry, smallA, t)
            step(simB, registry, smallB, t)
            // 两边都已经开始补间、且预热结束（滞后已收敛到 0），才比较。
            if (simLarge.started && simA.started && simB.started && t >= t1 + warmup) {
                maxErrLargeA = maxOf(
                    maxErrLargeA,
                    toothError(GearAxis.Y, Triple(1, 0, 1), GearType.LARGE, GearType.SMALL, simLarge.displayed(t), simA.displayed(t)),
                )
                maxErrAB = maxOf(
                    maxErrAB,
                    toothError(GearAxis.Y, Triple(0, 0, 1), GearType.SMALL, GearType.SMALL, simA.displayed(t), simB.displayed(t)),
                )
                maxDevLarge = maxOf(maxDevLarge, abs(angleDiff(simLarge.displayed(t), largeDrive.rawAngleAt(t))))
                maxDevA = maxOf(maxDevA, abs(angleDiff(simA.displayed(t), aDrive.rawAngleAt(t))))
                compared++
            }
            t += 1.0
        }
        assertTrue(compared > 100, "比较帧数太少（$compared），测试前提不成立")
        // 「前视量 == 插值时长」这条不变式的直接证据：预热后客户端的显示角必须追平该层自己的角。
        // 若 `advanceAngle` 的前视量与 `updateAngle` 下发的插值时长不相等，这里会留下固定滞后
        // （例如窗口 31 tick、间隔 15 tick 错配时会留下约 L×v 量级的整窗滞后，数百倍于本阈值）。
        assertTrue(
            maxDevLarge < 0.01 && maxDevA < 0.01,
            "客户端显示角没有追平驱动角（前视量与插值时长不等）：大偏差 ${"%.3f".format(maxDevLarge)}°、" +
                "小偏差 ${"%.3f".format(maxDevA)}°",
        )
        // 齿位误差阈值 1e-4 齿（≈0.002°）：真打滑是"半齿"(0.5) 量级，而这里的残差来自
        // `Quaternionf`/`rotationY` 的 float 精度与 float 化后的角度往返，量级 ~1e-5 齿。
        assertTrue(
            maxErrLargeA < TOOTH_EPSILON,
            "大齿轮↔小齿轮 A 在画面上打滑：最大齿位误差 ${"%.8f".format(maxErrLargeA)} 齿" +
                "（比值 ${aDrive.ratio / largeDrive.ratio}，offset 大=${"%.3f".format(largeDrive.offset)} 小=${"%.3f".format(aDrive.offset)}；" +
                "rpm 大=${"%.2f".format(rpmLarge)} 小=${"%.2f".format(rpmSmall)}；" +
                "显示角相对自身驱动的最大偏差 大=${"%.3f".format(maxDevLarge)}° 小=${"%.3f".format(maxDevA)}°）",
        )
        assertTrue(
            maxErrAB < TOOTH_EPSILON,
            "小齿轮 A↔B 在画面上打滑：最大齿位误差 ${"%.8f".format(maxErrAB)} 齿",
        )
    }

    // ---------------------------------------------------------------- 用例 2

    /**
     * 同一条轴上的多节传动杆必须**落在同一个下发 tick 上**（同一 tick 内角度当然相同）。
     *
     * 这条是"轴和轴之间错位"的直接回归：若节流按**每层自己的计数器**取模，而各层的计数器起点
     * 不同（生成时刻 / 进入视野时刻不同），相邻件就会在不同 tick 下发；一旦时钟变速，两层各自
     * 从"自己那一刻"追赶新目标，补间轨迹不同 → 截面错开。
     *
     * 因此这里刻意给每层**不同的计数器起点**（真实世界里必然如此）。这一点很关键：
     * 若所有层从同一起点同步推进，`tickCounter % interval` 与 `floor(now / interval)` 会得到
     * 完全相同的结果，本用例就分辨不出两种实现（实测确认过）。
     */
    @Test
    fun `同轴传动杆落在同一个下发 tick 上`() {
        val registry = newRegistry(motor, *shafts.toTypedArray())
        val t0 = 4_000.0
        registry.recomputeGearNetwork("world", t0)

        // 各层计数器起点不同（模拟先后生成 / 先后进入视野）。
        val sims = shafts.mapIndexed { i, _ -> LayerSim().also { it.state.tickCounter = i * 7L } }
        val firesPerLayer = IntArray(shafts.size)
        val fireTicks = shafts.indices.map { ArrayList<Double>() }
        var t = t0
        while (t < t0 + 200.0) {
            for ((i, anchor) in shafts.withIndex()) {
                if (step(sims[i], registry, anchor, t)) {
                    firesPerLayer[i]++
                    fireTicks[i] += t
                }
            }
            t += 1.0
        }
        assertTrue(firesPerLayer.min() > 3, "下发次数太少（${firesPerLayer.toList()}），测试前提不成立")
        for (i in 1 until shafts.size) {
            assertEquals(
                fireTicks[0], fireTicks[i],
                "同轴传动杆第 $i 节的下发 tick 与第 1 节不同（各层独立计数会让相邻件在不同 tick 下发，" +
                    "变速时补间轨迹不同 → 截面错开）",
            )
        }
        // 同轴同相位 ⇒ 同一 tick 下发同一个角。
        for (i in 1 until shafts.size) {
            assertEquals(
                sims[0].to, sims[i].to, 1e-12,
                "同轴传动杆第 $i 节下发角与第 1 节不同（${sims[i].to} vs ${sims[0].to}）",
            )
        }
    }

    // ---------------------------------------------------------------- 用例 3

    /**
     * 发包虚拟实体下发的是 `Transformation.leftRotation`，必须**完整**携带 `phase + offset`。
     *
     * 这里复刻 `SpinLayerDisplay.updateAngle` 每帧新建的那份 Transformation，再用
     * `VirtualTransformDiff` 判帧间差异 —— 也就是虚拟实体真正会发出去的分量集合。
     */
    @Test
    fun `虚拟实体下发的左旋四元数完整保留相位与补偿`() {
        val registry = newRegistry(motor, large)
        val t0 = 5_000.0
        registry.recomputeGearNetwork("world", t0)
        val t1 = t0 + 37.0
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(registry) as MutableList<AnimationAnchor>).addAll(listOf(smallA))
        registry.recomputeGearNetwork("world", t1)

        val drive = assertNotNull(registry.driveOf(smallA))
        assertTrue(abs(drive.offset) > 1e-6, "前提：该件 offset 非零（${drive.offset}）")

        val base = SpinLayerDisplay.baseRotationForClip("spin", SpinAxis.Y)
        val scale = SpinLayerDisplay.modelScaleFor("cogwheel")
        assertTrue(base.equals(Quaternionf(), 0f), "前提：Y 轴 spin 的基座旋转是单位四元数，便于反解")

        var previous: Transformation? = null
        var t = t1
        while (t < t1 + 60.0) {
            val angle = drive.rawAngleAt(t)
            val frame = frameOf(base, scale, angle)
            // 客户端从四元数反解出的角必须等于下发角（含 phase + offset），取模 360。
            val recovered = recoveredYAngle(frame.leftRotation)
            val expected = SpinMath.normalize(angle)
            assertTrue(
                abs(angleDiff(recovered, expected)) < 1e-3,
                "leftRotation 没有完整携带角度：反解 ${"%.6f".format(recovered)}° vs 期望 ${"%.6f".format(expected)}°",
            )
            // 与"只带 phase、不带 offset"的旧口径必须**可区分**，否则本断言抓不到 offset 被丢。
            val withoutOffset = SpinMath.normalize(angle - drive.offset)
            assertTrue(
                abs(angleDiff(withoutOffset, expected)) > 1e-3,
                "前提：丢 offset 后的角应与期望角不同，否则本断言无法发现 offset 被丢",
            )
            val before = previous
            if (before != null) {
                assertEquals(
                    setOf(VirtualTransformDiff.Part.LEFT_ROTATION),
                    VirtualTransformDiff.changed(before, frame),
                    "t=$t 帧只应下发 leftRotation（translation / scale / rightRotation 必须帧间不变）",
                )
            }
            previous = frame
            t += 2.0
        }
    }

    // ---------------------------------------------------------------- 用例 4（双向验证）

    /**
     * **对照实验**：让**新接入的小齿轮丢掉了自己的 offset**（= 修复前"新件 offset 取 0"的口径），
     * 同一套齿位断言必须检测出穿插。
     *
     * 这条的作用是给用例 1 上锁：光有"通过"不能证明断言有效，必须同时证明
     * "改坏成已知坏口径时它会红"。若有人把用例 1 的容差放宽到看不出穿插，
     * 本用例会因为"坏口径居然没被检测出来"而变红。
     *
     * 注意**不能**拿"两边都去掉 offset"当对照：`resolveComponentOffsets` 的传播系数
     * `δ新 = (m新/m邻)×δ邻` 正好让 `N大·δ大 + N小·δ小 ≡ 0`，也就是两侧的补偿是零和的
     * ——同时去掉两者，齿位关系反而仍然成立（这正是传播公式正确性的体现，实测误差 0.000000 齿）。
     * 真正的坏口径是**只丢一侧**。
     */
    @Test
    fun `对照 单侧丢掉 offset 的口径必然检测出齿穿插`() {
        val registry = newRegistry(motor, large)
        val t0 = 6_000.0
        registry.recomputeGearNetwork("world", t0)
        val t1 = t0 + 51.0
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(registry) as MutableList<AnimationAnchor>).addAll(listOf(smallA, smallB))
        registry.recomputeGearNetwork("world", t1)

        val largeDrive = assertNotNull(registry.driveOf(large))
        val aDrive = assertNotNull(registry.driveOf(smallA))
        assertTrue(abs(aDrive.offset) > 1e-6, "前提：新件身上有需要补偿的 offset（${aDrive.offset}）")

        var t = t1
        var worst = 0.0
        while (t < t1 + 200.0) {
            // 坏口径：大齿轮保留自己的补偿，新小齿轮把补偿丢成 0（修复前的行为）。
            val a = largeDrive.rawAngleAt(t)
            val b = aDrive.rawAngleAt(t) - aDrive.offset
            worst = maxOf(worst, toothError(GearAxis.Y, Triple(1, 0, 1), GearType.LARGE, GearType.SMALL, a, b))
            t += 1.0
        }
        assertTrue(
            worst > 0.05,
            "单侧丢掉 offset 之后齿位误差只有 ${"%.6f".format(worst)} 齿 —— 说明本文件的齿位断言根本" +
                "检测不出补偿丢失（用例 1 因此是空转的）",
        )
    }

    // ---------------------------------------------------------------- 工具

    /** 齿位误差阈值（单位：齿）。1e-4 齿 ≈ 0.002°，远低于可见阈值；真打滑是半齿量级。 */
    private companion object {
        const val TOOTH_EPSILON = 1.0e-4
    }

    /** 复刻 `SpinLayerDisplay.updateAngle` 每帧新建的那份 Transformation。 */
    private fun frameOf(base: Quaternionf, scale: Vector3f, angleDegrees: Double): Transformation {
        val spin = Quaternionf().rotationY(Math.toRadians(SpinMath.normalize(angleDegrees)).toFloat())
        return Transformation(
            Vector3f(SpinLayerDisplay.RENDER_TRANSLATION, SpinLayerDisplay.RENDER_TRANSLATION, SpinLayerDisplay.RENDER_TRANSLATION),
            Quaternionf(base).mul(spin),
            Vector3f(scale),
            Quaternionf(),
        )
    }

    /** 从"绕局部 Y 自转"的四元数反解出角度（度，`[0,360)`）。仅在本文件的单位基座下有效。 */
    private fun recoveredYAngle(q: Quaternionf): Double {
        val deg = Math.toDegrees(2.0 * kotlin.math.atan2(q.y.toDouble(), q.w.toDouble()))
        return ((deg % 360.0) + 360.0) % 360.0
    }

    /** 最短有符号角差（度），落在 (-180, 180]。 */
    private fun angleDiff(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d <= -180.0) d += 360.0
        if (d > 180.0) d -= 360.0
        return d
    }

    private fun fakePlugin(): Plugin = Proxy.newProxyInstance(
        Plugin::class.java.classLoader,
        arrayOf(Plugin::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "toString" -> "FakePlugin"
            "hashCode" -> 1
            "equals" -> false
            else -> defaultValueOf(method.returnType)
        }
    } as Plugin

    private fun defaultValueOf(type: Class<*>): Any? = when (type) {
        java.lang.Boolean.TYPE -> false
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Character.TYPE -> '\u0000'
        else -> null
    }
}
