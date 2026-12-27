package com.linmumua.mucreate.model

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.valuebox.ValueBoxStore
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 高速档（≥128 RPM）必须**仍然按传动网求解结果决定转向与转速比**，不能"随便转"。
 *
 * 「高速不做啮合相位对齐」只允许跳过视觉相位（mesPhase / offset），**方向和倍率必须照旧**。
 * 根因：`ValueBoxStore.rpm` 旧实现取 `abs`，把马达正/反转的符号抹平，传到求解器恒为正，
 * 于是无论面板怎么调、无论低速还是高速，旋转层永远同向 —— 高速时表现为"乱转 / 方向不对"。
 *
 * 本测试用同一套 ≥128 RPM 的升速链，只把马达 ValueBox 从 +16 改成 -16，断言：
 * - 网络进入高速档（前提）；
 * - 每个锚点的 `appliedMultiplier` 幅值不变、符号整体取反（= 转向按求解结果、转速比不变）。
 *
 * 恢复 `rpm()` 的 abs、或在求解层丢掉符号，本测试都会变红。
 */
class HighSpeedDirectionFollowsSolveTest {

    @AfterTest
    fun reset() {
        ValueBoxStore.remove("world", 0, 1, 0)
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    private fun anchorAt(x: Int, y: Int, z: Int, modelId: String) = AnimationAnchor(
        world = "world", x = x, y = y, z = z,
        modelId = modelId, clip = "spin", rate = 1.0, axis = GearAxis.Y, yOffset = 0.0, mounted = false,
    )

    private fun seedAnchors(registry: TrackerRegistry, anchors: List<AnimationAnchor>) {
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(registry) as MutableList<AnimationAnchor>).addAll(anchors)
    }

    private val large = "create_large_cogwheel"
    private val small = "create_cogwheel"
    private val shaft = "create_shaft"

    /** 16→32→64→128 RPM 的升速链（马达背面朝下接大齿轮），末端同轴接传动杆 A。 */
    private fun chain(): List<AnimationAnchor> = listOf(
        anchorAt(0, 1, 0, "create_creative_motor").copy(clip = "spin_up"),
        anchorAt(0, 0, 0, large), anchorAt(1, 0, 1, small),
        anchorAt(1, 1, 1, large), anchorAt(2, 1, 2, small),
        anchorAt(2, 2, 2, large), anchorAt(3, 2, 3, small),
        anchorAt(3, 3, 3, shaft),
    )

    private fun compute(motorValue: Int): Map<AnimationAnchor, Float> {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        ValueBoxStore.set("world", 0, 1, 0, motorValue)
        val registry = TrackerRegistry(fakePlugin(), Logger.getLogger("HighSpeedDirectionFollowsSolveTest"))
        val anchors = chain()
        seedAnchors(registry, anchors)
        registry.recomputeGearNetwork("world", 1_000.0)
        // 前提：末端传动杆处于高速档（128 RPM）
        assertTrue(registry.isHighSpeedAnchor(anchors.last()), "测试前提：末端应在高速档（≥128 RPM）")
        return anchors.associateWith { registry.appliedMultiplierOf(it) ?: 0f }
    }

    @Test
    fun `高速档正反源只翻转方向 幅值与转速比不变`() {
        val positive = compute(16)
        val negative = compute(-16)

        // 源（马达）方向确实随符号翻转（绝对方向还叠加了 clip 朝向符号，这里只看"正反源互为反向"）
        val motor = chain().first()
        val pm = positive.getValue(motor)
        val nm = negative.getValue(motor)
        assertTrue(pm * nm < 0f, "把 ValueBox 由 +16 改成 -16，马达旋转方向必须翻转（+16→$pm，-16→$nm）")

        // 全链：幅值不变、符号整体取反（= 转向按求解、转速比不变）
        for ((anchor, pos) in positive) {
            val neg = negative.getValue(anchor)
            assertEquals(
                abs(pos.toDouble()), abs(neg.toDouble()), 1e-4,
                "锚点 $anchor 幅值应不变（正=$pos 负=$neg）：高速时转速比必须仍按求解结果",
            )
            assertEquals(
                -pos.toDouble(), neg.toDouble(), 1e-4,
                "锚点 $anchor 方向应随源符号整体翻转（正=$pos 负=$neg）",
            )
        }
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
