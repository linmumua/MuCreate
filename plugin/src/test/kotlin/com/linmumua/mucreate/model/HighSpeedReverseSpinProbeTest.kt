package com.linmumua.mucreate.model

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.rotation.display.SpinLayerTicker
import com.linmumua.mucreate.valuebox.ValueBoxStore
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 探针：**高转速下"突然反向回转"** 的两条独立成因。
 *
 * 本文件只做取证，不修改生产代码。两条用例各自独立，命中即说明对应路径上存在
 * 「下发角相对上一帧倒退」的确定性行为。
 *
 * @author linmumua
 */
class HighSpeedReverseSpinProbeTest {

    private val motorPos = Triple(0, 1, 0)

    @AfterTest
    fun reset() {
        ValueBoxStore.remove("world", motorPos.first, motorPos.second, motorPos.third)
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    // ---------------------------------------------------------------- 成因 1

    /**
     * 成因 1：**移动 → 停转** 的那一帧（`SpinLayerTicker.stoppedFreezeAngle`）会无条件下发回退角。
     *
     * 为什么必然回退：
     * - 移动帧的目标时刻是 `now + lookAhead`，`lookAhead = interpolationTicksFor(rpm)`；
     * - 停转帧的目标时刻是 `now + INTERPOLATION_DURATION_TICKS(=60)`，且**跳过 `holdMonotone`**，
     *   并以 `multiplier = 0f` 调 `acceptAngle` —— 而 `acceptAngle` 把"方向变化"当合法重置，
     *   `direction 1 → 0` 必然命中该分支，于是**任何回退量都被放行**；
     * - 时钟已在 `now` 冻结，`rawAngleAt(now + 60) == rawAngleAt(now)`，所以
     *   `Δ = 该件角速度 × (dt − lookAhead) < 0`。
     *
     * 量级：256 RPM（lookAhead=2、单 tick 76.8°）约 −76.8°；32 RPM（lookAhead=15、单 tick 9.6°）
     * 约 −134.4°。两者都 < 180°，客户端四元数走最短路径 → **画面上就是明确的倒转**。
     */
    @Test
    fun `移动转停转的那一帧不得下发回退角`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        clock.retime(76.8, 0.0) // 256 RPM = 76.8°/tick
        val drive = RotationDrive.Drive(clock, ratio = 1.0, phase = 0.0)
        val state = SpinLayerTicker.AngleState()
        val emitted = ArrayList<Pair<String, Double>>()
        val fast = 256f / 30f

        var t = 100.0
        repeat(6) {
            SpinLayerTicker.advanceAngle(state, drive, fast, 0.0, t, 1, "probe")?.let { emitted += "move" to it }
            t += 1.0
        }
        val moveFrames = emitted.size
        assertTrue(moveFrames >= 4, "测试前提：移动段应有足够下发帧（实际 $moveFrames）")

        // 停转：时钟在 now 冻结（过载 / 无源 / 冲突都走这条）
        val stopAt = t - 0.5
        clock.retime(0.0, stopAt)
        repeat(3) {
            SpinLayerTicker.advanceAngle(state, drive, 0f, 0.0, t, 1, "probe")?.let { emitted += "stop" to it }
            t += 1.0
        }
        assertTrue(emitted.size > moveFrames, "测试前提：停转后必须下发冻结帧（旧实现直接不发）")

        val prev = emitted[moveFrames - 1].second
        val stop = emitted[moveFrames].second
        assertTrue(
            stop >= prev - 1e-6,
            "移动→停转那一帧倒转了 ${"%.3f".format(stop - prev)}°" +
                "（上一帧 ${"%.3f".format(prev)}° → 停转帧 ${"%.3f".format(stop)}°，256 RPM / lookAhead=2 / 停转采样 now+60）",
        )
    }

    /**
     * 成因 1 的低速对照：**两档都不得回退**。
     *
     * ## 这条用例被改写过（必须说明，否则会被当成"放宽断言"）
     *
     * 它最初是**刻画旧 bug 幅度关系**的：断言 `低速档回退量 < 高速档回退量`（因为低速的
     * `lookAhead` 被钳到 60，前视量更大 → 回退更多；修复前实测 256 RPM = −115.2°、
     * 32 RPM = −139.2°）。它的用途是钉住"成因 1 不是高速专属"，本身描述的是**bug 的幅度**。
     *
     * 修复后两档的回退量都恒为 0，`low < high` 这条幅度关系不再成立（0 不小于 0）——
     * 它守的是 bug，不是行为。因此改为直接守修复后真正要保证的不变量：
     * **任何转速下，移动 → 停转那一帧都不得回退**。
     *
     * 这比原断言**更强**（原来只要求"低速回退得更多"，现在两档都要求非负），不是放宽；
     * 两档的实测回退量仍然打印出来，便于回归时看量级。
     */
    @Test
    fun `低速与高速在移动转停转时都不得回退`() {
        fun stopRegression(rate: Double): Double {
            val clock = RotationDrive.Clock(0.0, 0.0)
            clock.retime(rate, 0.0)
            val drive = RotationDrive.Drive(clock, ratio = 1.0, phase = 0.0)
            val state = SpinLayerTicker.AngleState()
            var t = 100.0
            var last = Double.NaN
            repeat(6) {
                SpinLayerTicker.advanceAngle(state, drive, (rate / 9.0).toFloat(), 0.0, t, 1, "probe")
                    ?.let { last = it }
                t += 1.0
            }
            clock.retime(0.0, t - 0.5)
            var first = Double.NaN
            repeat(2) {
                SpinLayerTicker.advanceAngle(state, drive, 0f, 0.0, t, 1, "probe")
                    ?.let { if (first.isNaN()) first = it }
                t += 1.0
            }
            return first - last
        }

        val high = stopRegression(76.8) // 256 RPM
        val low = stopRegression(9.6) // 32 RPM
        println("[probe] 移动→停转回退量：256RPM=${"%.2f".format(high)}°，32RPM=${"%.2f".format(low)}°")
        assertTrue(
            !high.isNaN() && high >= -1e-6,
            "256 RPM 停转帧回退了 ${"%.2f".format(high)}°（停转后必须仍然下发一帧，且不得倒转）",
        )
        assertTrue(
            !low.isNaN() && low >= -1e-6,
            "32 RPM 停转帧回退了 ${"%.2f".format(low)}°（停转后必须仍然下发一帧，且不得倒转）",
        )
    }

    /**
     * 成因 1 的**重启侧**：冻结滞后 > 0 时，停转帧会被钉在"已承诺角" P 上（见
     * `SpinLayerTicker.holdStopMonotone`），而时钟仍停在更早的冻结角 F（P > F）。
     *
     * 于是重启后的第一帧有回退风险：时钟从 F 续走，若直接下发驱动角，就会从 P 往回跳到 F ——
     * 等于把"停转反向"挪成"重启反向"，还是同一个 bug。本用例把重启段的单调性钉住。
     *
     * 为什么实际不会回退（数值依据）：重启第一帧下发的是 `F + 该件角速度 × lookAhead`，而钉住角
     * `P = F + 该件角速度 × (上一帧 + lookAhead − 冻结 tick)`，其中 `上一帧 ≤ 冻结 tick`，所以
     * `P ≤ F + 该件角速度 × lookAhead` —— 重启帧恒在钉住角**之上**，不需要额外的守卫。
     * 这条用例把该推导锁住：谁把停转帧改成"钉在别处"或改前视量，这里会立刻红。
     */
    @Test
    fun `停转被钉住后重启不得先往回补间`() {
        val clock = RotationDrive.Clock(0.0, 0.0)
        clock.retime(76.8, 0.0) // 256 RPM = 76.8°/tick
        val drive = RotationDrive.Drive(clock, ratio = 1.0, phase = 0.0)
        val state = SpinLayerTicker.AngleState()
        val fast = 256f / 30f

        var t = 100.0
        var lastMove = Double.NaN
        repeat(6) {
            SpinLayerTicker.advanceAngle(state, drive, fast, 0.0, t, 1, "probe")?.let { lastMove = it }
            t += 1.0
        }
        // 停转：时钟冻结在 105.5（展示线程滞后 0.5 tick 才看到倍率变 0）→ 停转帧被钉住
        clock.retime(0.0, t - 0.5)
        val held = assertNotNull(
            SpinLayerTicker.advanceAngle(state, drive, 0f, 0.0, t, 1, "probe"),
            "停转帧必须下发",
        )
        assertTrue(held >= lastMove - 1e-6, "测试前提：停转帧已被钉在已承诺角上（$held vs $lastMove）")
        t += 1.0
        // 停转维持几帧
        repeat(3) {
            SpinLayerTicker.advanceAngle(state, drive, 0f, 0.0, t, 1, "probe")?.let {
                assertTrue(it >= held - 1e-6, "停转期间不得回退（$it vs $held）")
            }
            t += 1.0
        }

        // 重启：时钟从冻结角 F 以正斜率续走
        clock.retime(76.8, t)
        var previous = held
        var restartFrames = 0
        repeat(6) {
            SpinLayerTicker.advanceAngle(state, drive, fast, 0.0, t, 1, "probe")?.let {
                assertTrue(
                    it >= previous - 1e-6,
                    "重启后角度 ${"%.3f".format(it)}° 回退到钉住角 ${"%.3f".format(previous)}° 之下 → " +
                        "画面会先往回补间一次",
                )
                previous = it
                restartFrames++
            }
            t += 1.0
        }
        assertTrue(restartFrames > 0, "测试前提：重启后必须下发新的前进帧")
    }

    // ---------------------------------------------------------------- 成因 2

    /**
     * 成因 2：**高速档期间接入、且只有斜向啮合的件**，在回落到普通档时被 `TrackerRegistry:497`
     * 的 `coupledPrevious = null` 当成"新件"重新传播 offset，于是 offset 从 0 突变成
     * `(m/m邻) × δ邻`，跳角量可达半圈、且符号可能反转。
     *
     * 与"取消高速解耦"无关：解耦设计本身（高速档不做全网传播）必须保留；
     * 问题只在**回落瞬间把连续性丢掉**（`previousDrive` 被替换成 null）。
     */
    @Test
    fun `高速档新件的 offset 在回落普通档时不得突变`() {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        val registry = TrackerRegistry(fakePlugin(), Logger.getLogger("HighSpeedReverseSpinProbeTest"))

        // 16 → 32 → 64 → 128 的升速链（末端同轴接传动杆 A）
        val large = "create_large_cogwheel"
        val small = "create_cogwheel"
        val chain = listOf(
            anchorAt(0, 1, 0, "create_creative_motor", "spin_up"),
            anchorAt(0, 0, 0, large), anchorAt(1, 0, 1, small),
            anchorAt(1, 1, 1, large), anchorAt(2, 1, 2, small),
            anchorAt(2, 2, 2, large), anchorAt(3, 2, 3, small),
        )
        val shaftA = anchorAt(3, 3, 3, "create_shaft")
        seedAnchors(registry, *(chain + shaftA).toTypedArray())
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 16)
        registry.recomputeGearNetwork("world", 1_000.0)
        assertTrue(registry.isHighSpeedAnchor(shaftA), "测试前提：首轮应在高速档（128 RPM）")

        // 升到 256 RPM 的支路：让已有件 ratio 减半 → offset 非零
        val branch = listOf(
            anchorAt(3, 2, 1, small), anchorAt(3, 3, 1, large), anchorAt(4, 3, 2, small),
        )
        // 高速档下接入的**只斜向啮合**新件：没有正交邻居 → offset 恒为 0，并进 meshDecoupled
        val diagonalNew = anchorAt(3, 1, 2, small)
        seedAnchors(registry, *(branch + diagonalNew).toTypedArray())
        registry.recomputeGearNetwork("world", 1_037.0)

        val aOffset = assertNotNull(registry.driveOf(shaftA)).offset
        val newOffsetHigh = assertNotNull(registry.driveOf(diagonalNew), "新件必须有 Drive").offset
        assertTrue(
            registry.isHighSpeedAnchor(diagonalNew),
            "测试前提：新件应在高速档（128+ RPM）",
        )
        assertTrue(
            kotlin.math.abs(aOffset) > 1.0,
            "测试前提：已有件 A 的 offset 必须非零（实际 $aOffset）",
        )
        println("[probe] 高速档：A.offset=$aOffset，只斜向啮合的新件 offset=$newOffsetHigh")

        // 降速：16 → 4 RPM，链末端 32 RPM，整网回落到普通档
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 4)
        registry.recomputeGearNetwork("world", 1_074.0)
        assertTrue(
            !registry.isHighSpeedAnchor(diagonalNew),
            "测试前提：降速后必须回落到普通档（否则测不到 coupledPrevious 翻转）",
        )
        val newOffsetLow = assertNotNull(registry.driveOf(diagonalNew)).offset
        println("[probe] 普通档：新件 offset=$newOffsetLow（高速档时 $newOffsetHigh）")
        assertTrue(
            kotlin.math.abs(newOffsetLow - newOffsetHigh) < 1e-6,
            "档位回落瞬间新件的 offset 从 $newOffsetHigh 突变到 $newOffsetLow" +
                "（差 ${"%.3f".format(newOffsetLow - newOffsetHigh)}°）→ 视觉上跳角/反向",
        )
    }

    // ---------------------------------------------------------------- 成因 3（阈值无迟滞）

    /**
     * 成因 3（待验证项）：`isHighSpeedMultiplier` 是**无迟滞的硬阈值**。
     *
     * 怀疑链条：`maxAbs` 在 `128/30 ≈ 4.2667` 附近抖动 → 每次重算在两套 offset 算法之间来回切换
     * → 两者结果不同 → 跳角。
     *
     * ## 结论：怀疑不成立，不需要加迟滞带
     *
     * 1. **对已有件，两套算法是同一个公式**：`resolveComponentOffsets` 与 `resolveHighSpeedOffsets`
     *    对 `previousDrive != null` 的件都算 `offset = old.rawAngleAt(now) − (ratio×clock.angleAt(now) + phase)`，
     *    与"是否高速档"无关。切档时已有件的 `rawAngleAt(now)` 必然守恒。
     * 2. 两者真正不同的只有**"新件当轮的 offset"**（高速只沿正交邻居传播），而一个件只会在它接入
     *    的那一轮是"新件"，下一轮就有 `previousDrive` 了；抖动不可能让它反复变回新件。
     *
     * 所以阈值抖动本身不产生跳角。跳角的真正通道是**回落普通档时把 `previousDrive` 丢掉重新传播**
     * （成因 2 的那一行），已在本轮修掉。
     *
     * ## 这条用例为什么不是空断言（双向验证实测）
     *
     * 把成因 2 的那一行（`coupledPrevious`）加回去跑本用例，它立刻变红，且暴露出比"单件跳角"更
     * 严重的事实：**第一轮高速档里所有件都是新件，于是全部进了 `meshDecoupled`；回落到普通档时
     * 整网的 `previousDrive` 一起被清空、offset 全部归零**（实测 11 件全部 `prevNull=true, offset=0.0`），
     * 整条传动链在同一帧跳角。
     *
     * 本用例因此永久保留：它守的是"**档位在阈值附近反复切换时，所有件的角度与 offset 必须连续**"，
     * 既覆盖回落那一轮（旧口径在这里红），也覆盖后续纯抖动轮（第 3~6 轮，两套算法来回切）。
     */
    @Test
    fun `阈值附近抖动切换档位时已有件的角度必须连续`() {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        val registry = TrackerRegistry(fakePlugin(), Logger.getLogger("HighSpeedReverseSpinProbeTest"))

        val large = "create_large_cogwheel"
        val small = "create_cogwheel"
        val chain = listOf(
            anchorAt(0, 1, 0, "create_creative_motor", "spin_up"),
            anchorAt(0, 0, 0, large), anchorAt(1, 0, 1, small),
            anchorAt(1, 1, 1, large), anchorAt(2, 1, 2, small),
            anchorAt(2, 2, 2, large), anchorAt(3, 2, 3, small),
        )
        val shaftA = anchorAt(3, 3, 3, "create_shaft")
        // 16 → 32 → 64 → 256 的支路：末端转速 = 16 × 马达转速，用来把 maxAbs 停在阈值两侧
        val branch = listOf(
            anchorAt(3, 2, 1, small), anchorAt(3, 3, 1, large), anchorAt(4, 3, 2, small),
        )
        seedAnchors(registry, *(chain + shaftA).toTypedArray())
        val all = chain + branch + shaftA

        // 第 1 轮：只有链（16 → 32 → 64 → 128 RPM），末端 128 RPM 进高速档；全是新件 → offset 全 0
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 16)
        registry.recomputeGearNetwork("world", 1_000.0)
        assertTrue(registry.isHighSpeedAnchor(shaftA), "测试前提：首轮应在高速档（128 RPM）")
        assertEquals(0.0, assertNotNull(registry.driveOf(shaftA)).offset, 1e-6, "测试前提：首轮新件 offset 应为 0")

        // 第 2 轮：接入 16 → 32 → 64 → 256 的支路。maxAbs 从 128 抬到 256 RPM，
        // 已有件的 ratio 全部减半 → offset 变非零（这就是抖动用例需要的"非零基线"）。
        seedAnchors(registry, *branch.toTypedArray())
        registry.recomputeGearNetwork("world", 1_037.0)
        val offsetsAtHigh = all.associateWith { assertNotNull(registry.driveOf(it)).offset }
        assertTrue(
            kotlin.math.abs(offsetsAtHigh.getValue(shaftA)) > 1.0,
            "测试前提：A 的 offset 必须非零（实际 ${offsetsAtHigh.getValue(shaftA)}）",
        )

        // 之后在马达 8 / 7 / 9 之间抖动：支路末端 = 128 / 112 / 144 RPM，
        // 阈值 128 RPM 恰好被跨过（128 进档、112 出档、144 再进档）。
        val rounds = listOf(
            8 to true, // 128 RPM：恰好进档
            7 to false, // 112 RPM：出档（就是旧实现"回落瞬间重传播"的那一步）
            9 to true, // 144 RPM：再进档
            7 to false, // 112 RPM：再出档
            8 to true, // 128 RPM：再进档
        )
        var now = 1_074.0
        for ((rpm, expectHigh) in rounds) {
            // 重算**前**用同一个 now 采样旧驱动：只有"同一时刻的新旧角度"才能判连续性
            // （拿上一轮 now 的值去比本轮 now 的值，会把时钟正常推进的量误判成跳角）。
            val before = all.associateWith { assertNotNull(registry.driveOf(it)).rawAngleAt(now) }
            ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, rpm)
            registry.recomputeGearNetwork("world", now)
            assertEquals(
                expectHigh, registry.isHighSpeedAnchor(shaftA),
                "测试前提：马达 $rpm RPM 时档位应为 highSpeed=$expectHigh（支路末端 ${rpm * 16} RPM）",
            )
            for (anchor in all) {
                val drive = assertNotNull(registry.driveOf(anchor))
                // 重算瞬间的角度必须守恒：这是"不跳角"的唯一判据（客户端只看这个）。
                assertEquals(
                    before.getValue(anchor), drive.rawAngleAt(now), 1e-6,
                    "马达 $rpm RPM 那一轮重算让 ${anchor.modelId}@(${anchor.x},${anchor.y},${anchor.z}) 的角度跳了" +
                        "（档位切换不得改变已有件在重算时刻的角度）",
                )
                // offset 也必须逐位不变：它一旦被重新传播，就会在这里暴露。
                assertEquals(
                    offsetsAtHigh.getValue(anchor), drive.offset, 1e-6,
                    "马达 $rpm RPM 那一轮重算让 ${anchor.modelId}@(${anchor.x},${anchor.y},${anchor.z}) 的 offset 被重新传播了",
                )
            }
            now += 37.0
        }
        println("[probe] 阈值抖动：5 轮换档后所有件的角度与 offset 均连续（A.offset=${offsetsAtHigh.getValue(shaftA)}）")
    }

    // ---------------------------------------------------------------- 替身

    private fun anchorAt(x: Int, y: Int, z: Int, modelId: String, clip: String = "spin") = AnimationAnchor(
        world = "world", x = x, y = y, z = z,
        modelId = modelId, clip = clip, rate = 1.0, axis = GearAxis.Y, yOffset = 0.0, mounted = false,
    )

    private fun seedAnchors(registry: TrackerRegistry, vararg anchors: AnimationAnchor) {
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(registry) as MutableList<AnimationAnchor>).addAll(anchors)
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
