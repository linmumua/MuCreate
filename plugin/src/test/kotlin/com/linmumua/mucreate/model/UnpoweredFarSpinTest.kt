package com.linmumua.mucreate.model

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.rotation.display.SpinLayerTicker
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 回归测试：**玩家走远再走近，无动力源的传动结构不得自己转起来。**
 *
 * 用户实测：没有动力源的结构，走远后自己转，走回去又停。
 *
 * ## 根因
 * 展示层在锚点"从未被求解"（[TrackerRegistry.appliedMultiplierOf] 为 null、没有 Drive）时，
 * 把倍率回退成 `anchor.rate`。这个字段是放置初值，恒为 1.0，也就是 **30 RPM**。
 * 于是区块重建 / 对账补建出来的层，在第一轮整网重算落地之前（或重算被跳过时），
 * 会按 30 RPM 一直转；等重算写进 0 倍率后又停下。
 *
 * ## 改坏哪一行会变红
 * - `SpinLayerTicker.currentAngleOf` 的回退改回 `anchor.rate` → `未求解锚点重建角不随时间变化` 变红；
 * - `advanceAngle` 的停转分支被改成按回退倍率外推 → `未求解锚点每帧下发角恒定` 变红；
 * - 求解器给无源分量非 0 转速 → `无源分量倍率为 0 且时钟冻结` 变红；
 * - 拆分后断开段沿用旧驱动 → `网络拆分后断开段停转并冻结` 变红；
 * - `needsResolve` 判断失效 → 区块加载不会补排重算，`未求解锚点会被识别为需要补算` 变红。
 */
class UnpoweredFarSpinTest {

    @AfterTest
    fun reset() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    private fun anchorAt(x: Int, y: Int, z: Int, modelId: String) = AnimationAnchor(
        world = "world", x = x, y = y, z = z,
        modelId = modelId, clip = "spin", rate = 1.0, axis = GearAxis.Y, yOffset = 0.0, mounted = false,
    )

    private fun newRegistry(): TrackerRegistry {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        return TrackerRegistry(fakePlugin(), Logger.getLogger("UnpoweredFarSpinTest"))
    }

    private fun seed(registry: TrackerRegistry, vararg anchors: AnimationAnchor) {
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(registry) as MutableList<AnimationAnchor>).addAll(anchors)
    }

    @Test
    fun `未求解锚点重建角不随时间变化`() {
        val registry = newRegistry()
        val gear = anchorAt(0, 0, 0, "create_cogwheel")
        seed(registry, gear)
        // 刻意不重算：模拟区块重建时第一轮求解还没落地。
        val a = SpinLayerTicker.respawnInitialAngle(registry, gear, 100.0)
        val b = SpinLayerTicker.respawnInitialAngle(registry, gear, 400.0)
        // 旧回退 anchor.rate = 1.0 时，300 tick 会多转 2700°。
        assertEquals(a, b, 1e-9, "未求解锚点必须按停转显示，不能按 anchor.rate 的 30 RPM 外推")
    }

    @Test
    fun `未求解锚点每帧下发角恒定`() {
        val state = SpinLayerTicker.AngleState()
        val sent = ArrayList<Double>()
        // computeUpdate 对未求解锚点传入的倍率（修复后为 0）与 null Drive。
        for (t in 0 until 200) {
            SpinLayerTicker.advanceAngle(state, null, 0f, 22.5, t.toDouble(), 1)?.let { sent += it }
        }
        assertTrue(sent.isNotEmpty(), "首帧应下发一次冻结角")
        assertTrue(sent.all { kotlin.math.abs(it - sent.first()) < 1e-9 }, "停转件每次下发的角必须相同：$sent")
        assertEquals(1, sent.size, "冻结角不变时只应下发一次，不应持续发包")
    }

    @Test
    fun `无源分量倍率为 0 且时钟冻结`() {
        val registry = newRegistry()
        // 有源分量：马达 → 轴；无源分量：远处一根孤立的轴 + 齿轮。
        val motor = anchorAt(0, 2, 0, "create_creative_motor").copy(clip = "spin_up").copy(clip = "spin_up")
        val shaft = anchorAt(0, 1, 0, "create_shaft")
        val farShaft = anchorAt(100, 1, 100, "create_shaft")
        val farGear = anchorAt(100, 0, 100, "create_cogwheel")
        seed(registry, motor, shaft, farShaft, farGear)

        registry.recomputeGearNetwork("world", 1000.0)

        assertTrue((registry.appliedMultiplierOf(shaft) ?: 0f) != 0f, "前提：有源分量应在转")
        for (a in listOf(farShaft, farGear)) {
            assertEquals(0f, registry.appliedMultiplierOf(a), "无源分量 ${a.label} 倍率必须为 0")
            val drive = assertNotNull(registry.driveOf(a))
            assertEquals(drive.rawAngleAt(1010.0), drive.rawAngleAt(5000.0), 1e-9, "无源分量 ${a.label} 角度必须冻结")
            assertFalse(registry.needsResolve(a), "求解后不应再被判为需要补算")
        }
    }

    @Test
    fun `网络拆分后断开段停转并冻结`() {
        val registry = newRegistry()
        val motor = anchorAt(0, 3, 0, "create_creative_motor").copy(clip = "spin_up").copy(clip = "spin_up")
        val mid = anchorAt(0, 2, 0, "create_shaft")
        val tail = anchorAt(0, 1, 0, "create_shaft")
        val gear = anchorAt(0, 0, 0, "create_cogwheel")
        seed(registry, motor, mid, tail, gear)

        registry.recomputeGearNetwork("world", 1000.0)
        assertTrue((registry.appliedMultiplierOf(gear) ?: 0f) != 0f, "前提：整条链应在转")

        // 拆掉中间一节：tail + gear 成为无源分量。
        registry.remove(mid)
        registry.recomputeGearNetwork("world", 1040.0)

        for (a in listOf(tail, gear)) {
            assertEquals(0f, registry.appliedMultiplierOf(a), "断开段 ${a.label} 倍率必须为 0，不能残留旧倍率")
            val drive = assertNotNull(registry.driveOf(a))
            assertEquals(0.0, drive.clock.rateAt(2000.0), 1e-9, "断开段 ${a.label} 时钟斜率必须为 0")
            assertEquals(drive.rawAngleAt(1100.0), drive.rawAngleAt(9000.0), 1e-9, "断开段 ${a.label} 角度必须冻结")
        }
        assertTrue((registry.appliedMultiplierOf(motor) ?: 0f) != 0f, "源侧仍应在转")
    }

    @Test
    fun `未求解锚点会被识别为需要补算`() {
        val registry = newRegistry()
        val gear = anchorAt(0, 0, 0, "create_cogwheel")
        seed(registry, gear)
        assertTrue(registry.needsResolve(gear), "从未求解的锚点必须被识别出来，区块加载时据此补排重算")
        registry.recomputeGearNetwork("world", 10.0)
        assertFalse(registry.needsResolve(gear))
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
