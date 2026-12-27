package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.RotationDrive
import com.linmumua.mucreate.model.TrackerRegistry
import com.linmumua.mucreate.valuebox.ValueBoxStore
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 回归测试：**重算切换倍率/驱动的那一帧序列里，下发角必须单调、方向不得翻转**。
 *
 * ## 用户现象（测试服 latest.log）
 *
 * ```
 * [spinlayer] creative_motor@-470,68,-373 检测到角度回退（上一帧 129874.208°，本帧 129759.458°，方向=1）
 * [spinlayer] shaft@-473,68,-372          检测到角度回退（上一帧 59059.804°，本帧 58945.054°，方向=1）
 * ```
 *
 * 两处回退量都是 **−114.75°**，且同一网络内多个件在**同一 tick** 同时发生；日志时间戳与
 * `[valuebox] 左键确认，写回 1`（把创造马达从 256 RPM 调到 1 RPM，见 13:55:45）**同一秒**。
 *
 * ## 根因（与"时钟被重置"无关）
 *
 * 展示层下发的是**前视角**：目标角取 `now + lookAheadTicks`，而窗宽由
 * `SpinLayerDisplay.interpolationTicksFor` 按"单段 < 150°"反推，量级恒为 `rate × 窗 ≈ 150°`。
 * 也就是说上一帧承诺给客户端的是**领先约 150° 的未来姿态**。
 *
 * 重算把新驱动钉在 `now`（`Drive.offset` 让 `rawAngleAt(now)` 与重算前一致），但之后仍在
 * `now + 窗` 上采样。倍率一变窗宽就变，两次采样覆盖的**时刻不同**，同一个驱动在这些时刻的角
 * 就会往回走：
 *
 * - 256 RPM → 1 RPM：窗宽 2 tick → 60 tick（低于 2.5 RPM 时被 `MIN/MAX` 钳到 60），
 *   前视图从"未来 153.6°"缩到"未来 18°"，新采样角比上一帧已发出的小一百多度 —— 正是 −114.75° 的量级；
 * - 1 RPM → 256 RPM：窗宽反向收缩，采样时刻倒退，同样出现负增量。
 *
 * 把它错当成"时钟坏了"删告警/放宽阈值都不对：`Clock.retime` 承前角续走、`generation` 也没变，
 * 所以代际判定与半圈兜底**本来就不该**命中。真正的修法见
 * [SpinLayerTicker.holdMonotone]：这一帧钉在**上次已发角**，等新驱动角追上来再继续（自愈）。
 *
 * ## 改坏哪里会让本测试变红
 * - 去掉 `advanceAngle` 里的 `holdMonotone` → 第 1、2 个用例立刻出现负增量（回退 −100° 量级）；
 * - 把 `holdMonotone` 改成"照样下发、只告警"（即旧行为）→ 同上；
 * - 把 `TrackerRegistry` 的发布拆回 `drives` + `appliedMultiplier` 两张表（丢掉快照一致性）
 *   → 第 3 个用例的 `appliedOf` 同一性断言变红。
 *
 * @author linmumua
 */
class SpinLayerRecomputeMonotoneTest {

    private val motorPos = Triple(0, 1, 0)

    @AfterTest
    fun reset() {
        ValueBoxStore.remove("world", motorPos.first, motorPos.second, motorPos.third)
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    // ---------------------------------------------------------------- 被测帧序列

    /** 一层展示状态 + 它真正下发过的连续角（与生产同一个 [SpinLayerTicker.advanceAngle]）。 */
    private class LayerSim {
        val state = SpinLayerTicker.AngleState()
        val emitted = ArrayList<Double>()
    }

    private fun emit(layer: LayerSim, reg: TrackerRegistry, anchor: AnimationAnchor, now: Double): Boolean {
        // 与 computeUpdate 完全同口径：一次快照取驱动 / 倍率 / 高速档。
        val applied = reg.appliedOf(anchor)
        val multiplier = applied?.multiplier ?: 0f
        val drive = applied?.drive
        val rpm = kotlin.math.abs(multiplier) * 30.0
        val rateScale = SpinLayerDisplay.visualRateScaleFor(rpm, applied?.highSpeed == true)
        val phase = RotationDrive.meshPhase(
            GearType.byModelId(anchor.modelId),
            anchor.axis, anchor.x, anchor.y, anchor.z,
        )
        val angle = SpinLayerTicker.advanceAngle(
            state = layer.state,
            drive = drive,
            multiplier = multiplier,
            phase = phase,
            now = now,
            lodFactor = 1,
            label = anchor.label,
            rateScale = rateScale,
        )
        if (angle != null) layer.emitted.add(angle)
        return angle != null
    }

    // ---------------------------------------------------------------- 场景搭建

    private fun anchorAt(x: Int, y: Int, z: Int, modelId: String, clip: String = "spin") = AnimationAnchor(
        world = "world", x = x, y = y, z = z,
        modelId = modelId, clip = clip, rate = 1.0, axis = GearAxis.Y, yOffset = 0.0, mounted = false,
    )

    /** 创造马达（`spin_up` 背面朝下）驱动一段同轴传动杆链 —— 与日志里的 motor + shaft 布局同构。 */
    private val motor get() = anchorAt(0, 1, 0, "create_creative_motor", "spin_up")
    private val shafts get() = listOf(
        anchorAt(0, 2, 0, "create_shaft"),
        anchorAt(0, 3, 0, "create_shaft"),
        anchorAt(0, 4, 0, "create_shaft"),
    )

    private fun newRegistry(vararg anchors: AnimationAnchor): TrackerRegistry {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        val registry = TrackerRegistry(fakePlugin(), Logger.getLogger("SpinLayerRecomputeMonotoneTest"))
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(registry) as MutableList<AnimationAnchor>).addAll(anchors)
        return registry
    }

    /** 断言下发序列在给定方向下单调，且没有任何一帧出现反向增量。 */
    private fun assertMonotone(layer: LayerSim, direction: Int, what: String) {
        val values = layer.emitted
        assertTrue(values.size >= 5, "$what：下发帧太少（${values.size}），测试前提不成立")
        // 1) 已下发的角不得逆着方向走。
        for (i in 1 until values.size) {
            val delta = values[i] - values[i - 1]
            val ok = if (direction >= 0) delta >= -1e-9 else delta <= 1e-9
            assertTrue(ok, "$what：第 $i 帧逆着方向变化（Δ=$delta°），窗口=${window(values, i)}")
        }
        // 2) 必须**没有跳过任何一帧**：旧行为把失配的那帧判成"角度回退"直接丢掉
        //    （日志里的"已跳过该帧"），emitted 里就看不到回退值了 —— 只查单调是查不出来的。
        assertFalse(
            layer.state.gate.warnedBackward,
            "$what：重算瞬态被判定为角度回退并跳帧（哨兵已触发），说明前视窗失配没有被处理",
        )
    }

    /** 该锚点当前倍率的符号（+1 / -1 / 0）。 */
    private fun directionOf(reg: TrackerRegistry, anchor: AnimationAnchor): Int {
        val m = reg.appliedOf(anchor)?.multiplier ?: 0f
        return when {
            m > 1e-6f -> 1
            m < -1e-6f -> -1
            else -> 0
        }
    }

    /** 违规点前后 3 帧的连续角，便于定位是"重算瞬态"还是"稳态回退"。 */
    private fun window(values: List<Double>, i: Int): String =
        (maxOf(0, i - 3)..minOf(values.size - 1, i + 2)).joinToString(",") { idx ->
            if (idx == i) "[%.3f]".format(values[idx]) else "%.3f".format(values[idx])
        }

    // ---------------------------------------------------------------- 用例

    /**
     * 对照实验（证明"守卫是必需的那一行"）：
     *
     * 在同一段"256 RPM → 极低速"的帧序列上，用**旧口径**（采样值直接进 `acceptAngle`，
     * 也就是把 `advanceAngle` 里的 `holdMonotone` 去掉）跑一遍，断言它**确实会跳帧**。
     *
     * 这样做的意义：其它用例只检查"已下发的角单调"，而旧行为遇到失配是**丢掉那一帧**
     * （日志里的"已跳过该帧"），丢帧后的序列本身仍是单调的 —— 只查单调根本抓不到这个 bug。
     * 本用例把"旧口径必然跳帧"钉住，等于给守卫这一行上了锁：一旦有人删掉 `holdMonotone`，
     * 第 1 个用例的 `warnedBackward` 断言就会红，而本用例会红在"旧口径居然没跳帧"上。
     */
    @Test
    fun `旧口径 采样值直接进 acceptAngle 时必然跳帧`() {
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 256)
        val registry = newRegistry(motor, *shafts.toTypedArray())
        val shaft = shafts.first()

        var now = 5_000.0
        registry.recomputeGearNetwork("world", now)
        val fast = assertNotNull(registry.appliedOf(shaft))

        // 旧口径：不走 holdMonotone，直接把前视采样值交给 acceptAngle（= 修复前的 advanceAngle）。
        val gate = SpinLayerTicker.AngleGate()
        var skipped = 0
        var lastAngle: Double? = null
        fun oldEmit(t: Double, applied: com.linmumua.mucreate.model.RotationDrive.Applied) {
            val rpm = kotlin.math.abs(applied.multiplier) * 30.0
            val look = SpinLayerDisplay.interpolationTicksFor(rpm)
            val raw = applied.drive.scaledRawAngleAt(t + look, 1.0)
            val accepted = SpinLayerTicker.acceptAngle(gate, raw, applied.multiplier, applied.drive.generation, "old")
            if (accepted == null) skipped++ else lastAngle = accepted
        }

        var t = now
        while (t < now + 40.0) {
            oldEmit(t, fast)
            t += 2.0
        }

        // 重算落在两帧之间（上一帧 t-2、下一帧 t，重算在 t-1）
        val switchTick = t - 1.0
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 1)
        registry.recomputeGearNetwork("world", switchTick)
        val slow = assertNotNull(registry.appliedOf(shaft))
        assertTrue(
            kotlin.math.abs(slow.multiplier) < kotlin.math.abs(fast.multiplier),
            "测试前提：倍率必须真的降下来（${fast.multiplier} → ${slow.multiplier}）",
        )

        while (t <= switchTick + 200.0) {
            oldEmit(t, slow)
            t += 2.0
        }

        assertTrue(
            skipped > 0,
            "旧口径（不经过 holdMonotone）在重算瞬态竟然没有跳帧：$skipped 帧被跳过、" +
                "哨兵=${gate.warnedBackward}。若生产代码已是守卫口径，说明本对照没有复现失配，" +
                "需要检查时序（重算必须落在两帧之间）",
        )
        assertTrue(gate.warnedBackward, "旧口径应当把失配帧判定为角度回退并告警（这就是日志里那条 WARN）")
        assertNotNull(lastAngle, "测试前提：旧口径也应发出过帧")
    }

    @Test
    fun `创造马达 256 RPM 压到 1 RPM 重算后下发角不回退`() {
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 256)
        val registry = newRegistry(motor, *shafts.toTypedArray())

        var now = 1_000.0
        registry.recomputeGearNetwork("world", now)
        val fastMultiplier = registry.appliedMultiplierOf(motor) ?: 0f
        assertTrue(
            kotlin.math.abs(kotlin.math.abs(fastMultiplier) - 256f / 30f) < 1e-3,
            "测试前提：马达应为 256 RPM（|倍率|≈8.533），实际=$fastMultiplier",
        )
        // 注意：方向符号逐锚点不同（clip 朝向参与折算，马达的 spin_up 与传动杆的 spin 可能相反），
        // 所以断言时按**该锚点自己**的倍率取方向，不能用马达的符号代表整链。

        val layers = shafts.map { it to LayerSim() }.toMap().toMutableMap()
        // 高速段：帧间隔 2 tick（与全局 ticker 周期一致）
        var t = now
        while (t < now + 40.0) {
            layers.forEach { (anchor, layer) -> emit(layer, registry, anchor, t) }
            t += 2.0
        }

        // === 用户操作：valuebox 写回 1 RPM（日志 13:55:45）→ 立刻整网重算 ===
        // 时序必须落在**两帧之间**：上一帧在 t-2、下一帧在 t，重算发生在 t-1（valuebox 写回可以
        // 落在任意 tick）。只有这样上一帧承诺的前视终点才落在 now 之后 —— 这才是日志里的那个瞬态；
        // 若把重算对齐到帧节拍（now = t = 上一帧+2），失配刚好抵消，测不出这个 bug。
        val switchTick = t - 1.0
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 1)
        registry.recomputeGearNetwork("world", switchTick)
        // 低速档：倍率幅值必须小到让插值窗被钳在 60 tick（rpm < 2.5），这正是日志里
        // "写回 1" 触发的那个不对称区间。
        val slowMultiplier = registry.appliedMultiplierOf(motor) ?: 0f
        assertTrue(
            kotlin.math.abs(slowMultiplier) * 30.0 < 2.5,
            "测试前提：重算后应为极低速（<2.5 RPM，窗宽钳到 60），实际 RPM=${kotlin.math.abs(slowMultiplier) * 30.0}",
        )

        // 低速段：继续按 ticker 周期采样，覆盖至少两个完整插值窗（60 tick）
        while (t <= switchTick + 200.0) {
            layers.forEach { (anchor, layer) -> emit(layer, registry, anchor, t) }
            t += 2.0
        }

        for ((anchor, layer) in layers) {
            assertMonotone(layer, directionOf(registry, anchor), "256→1 RPM 重算后 ${anchor.label}")
            // 不能永久钉死：必须重新开始推进（自愈，不是把齿轮冻在那）
            val tail = layer.emitted.takeLast(3)
            assertTrue(
                kotlin.math.abs(tail.last() - tail.first()) > 1e-6,
                "${anchor.label} 在重算后永久停住，没有恢复推进（尾部=$tail）",
            )
        }
    }

    @Test
    fun `创造马达 1 RPM 提到 256 RPM 重算后下发角不回退`() {
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 1)
        val registry = newRegistry(motor, *shafts.toTypedArray())

        var now = 2_000.0
        registry.recomputeGearNetwork("world", now)

        val layers = shafts.map { it to LayerSim() }.toMap().toMutableMap()
        var t = now
        while (t < now + 200.0) {
            layers.forEach { (anchor, layer) -> emit(layer, registry, anchor, t) }
            t += 2.0
        }

        // === 提速：1 RPM → 256 RPM ===（同样落在两帧之间，见上一个用例的时序说明）
        val switchTick = t - 1.0
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 256)
        registry.recomputeGearNetwork("world", switchTick)

        while (t <= switchTick + 200.0) {
            layers.forEach { (anchor, layer) -> emit(layer, registry, anchor, t) }
            t += 2.0
        }

        for ((anchor, layer) in layers) {
            assertMonotone(layer, directionOf(registry, anchor), "1→256 RPM 重算后 ${anchor.label}")
        }
    }

    @Test
    fun `重算把源反转时按下新方向单调且不误判回退`() {
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 256)
        val registry = newRegistry(motor, *shafts.toTypedArray())

        var now = 3_000.0
        registry.recomputeGearNetwork("world", now)
        val before = registry.appliedMultiplierOf(motor) ?: 0f

        val shaft = shafts.first()
        val layer = LayerSim()
        var t = now
        while (t < now + 40.0) {
            emit(layer, registry, shaft, t)
            t += 2.0
        }

        // === 反转：256 → -256 ===（同样落在两帧之间）
        val switchTick = t - 1.0
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, -256)
        registry.recomputeGearNetwork("world", switchTick)
        val after = registry.appliedMultiplierOf(motor) ?: 0f
        assertTrue(before * after < 0f, "测试前提：源应反转（$before → $after）")

        // 方向切换后重置基准：后续帧按**新**方向单调（不反向、不永久冻结）
        val fromSwitch = layer.emitted.size
        while (t <= switchTick + 200.0) {
            emit(layer, registry, shaft, t)
            t += 2.0
        }
        val tail = layer.emitted.drop(fromSwitch)
        assertTrue(tail.size >= 5, "反转后下发帧太少（${tail.size}）")
        val shaftDirection = directionOf(registry, shaft)
        assertTrue(shaftDirection != 0, "测试前提：反转后传动杆仍应在转")
        for (i in 1 until tail.size) {
            val delta = tail[i] - tail[i - 1]
            val ok = if (shaftDirection > 0) delta >= -1e-9 else delta <= 1e-9
            assertTrue(ok, "反转后第 $i 帧逆着新方向变化（Δ=$delta°），窗口=${window(tail, i)}")
        }
    }

    @Test
    fun `驱动 倍率 高速档必须是同一份原子快照`() {
        ValueBoxStore.set("world", motorPos.first, motorPos.second, motorPos.third, 256)
        val registry = newRegistry(motor, *shafts.toTypedArray())
        registry.recomputeGearNetwork("world", 4_000.0)

        for (anchor in listOf(motor) + shafts) {
            val applied = assertNotNull(registry.appliedOf(anchor), "${anchor.label} 必须有已发布快照")
            // 三项同源：视图函数必须都来自同一个对象（拆表就会在这里变红）
            assertSame(applied.drive, registry.driveOf(anchor), "${anchor.label} 的 Drive 必须来自同一份快照")
            assertEquals(
                applied.multiplier, registry.appliedMultiplierOf(anchor),
                "${anchor.label} 的倍率必须来自同一份快照",
            )
            assertEquals(
                applied.highSpeed, registry.isHighSpeedAnchor(anchor),
                "${anchor.label} 的高速档标记必须来自同一份快照",
            )
            // 同一网络共享同一个 Clock（同相位的前提），且倍率与 ratio×rate 同号。
            assertTrue(applied.drive.ratio != 0.0, "${anchor.label} 的 ratio 不应为 0")
        }
        // 256 RPM = 8.533 倍率（符号由 clip 朝向折算，这里只校验幅值），整链 1:1 同向
        assertEquals(256.0 / 30.0, kotlin.math.abs((registry.appliedMultiplierOf(motor) ?: 0f).toDouble()), 1e-3)
        assertSame(
            registry.driveOf(motor)?.clock, registry.driveOf(shafts.first())?.clock,
            "同网必须共享同一个 Clock",
        )
    }

    // ---------------------------------------------------------------- 测试替身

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
