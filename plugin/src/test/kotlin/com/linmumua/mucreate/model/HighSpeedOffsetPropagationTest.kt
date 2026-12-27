package com.linmumua.mucreate.model

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 回归：高速档（≥128 RPM）期间新接入的一节传动杆必须与同轴邻居截面对齐（"轴和轴之间错位"根因二）。
 *
 * 高速档的 offset 由 `TrackerRegistry.resolveHighSpeedOffsets` 求：已有件钉角（offset 是重算前后
 * ratio 变化留下的任意常量），新件若直接取 0，就会与同轴邻居永久差一个固定角。修复后新件从正交相邻、
 * 已定相的邻居继承 `δ新 = (m新/m邻) × δ邻`；没有正交相邻的已定相邻居时取 0。
 *
 * 把 `resolveHighSpeedOffsets` 改回"新件 offset 恒为 0"时，`高速档新接入的轴继承同轴邻居补偿` 变红。
 *
 * 场景（全部 Y 轴）：创造马达 (0,1,0) 带大齿轮 L(0,0,0) 16 RPM，经三级大带小升到 S3(3,2,3) = 128 RPM，
 * 其上同轴传动杆 A(3,3,3)。第二次重算同时接入：升到 256 RPM 的支路（让已有件 ratio 减半、offset ≠ 0）
 * 和与 A 同轴相邻的新传动杆 B(3,4,3)。
 */
class HighSpeedOffsetPropagationTest {

    @AfterTest
    fun reset() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    private fun anchorAt(x: Int, y: Int, z: Int, modelId: String) = AnimationAnchor(
        world = "world", x = x, y = y, z = z,
        modelId = modelId, clip = "spin", rate = 1.0, axis = GearAxis.Y, yOffset = 0.0, mounted = false,
    )

    private fun seedAnchors(registry: TrackerRegistry, vararg anchors: AnimationAnchor) {
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (field.get(registry) as MutableList<AnimationAnchor>).addAll(anchors)
    }

    private fun angleDiff(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d <= -180.0) d += 360.0
        if (d > 180.0) d -= 360.0
        return d
    }

    private val large = "create_large_cogwheel"
    private val small = "create_cogwheel"
    private val shaft = "create_shaft"

    @Test
    fun `高速档新接入的轴继承同轴邻居补偿`() {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        val registry = TrackerRegistry(fakePlugin(), Logger.getLogger("HighSpeedOffsetPropagationTest"))
        // 16 → 32 → 64 → 128 RPM 的升速链，末端同轴接传动杆 A。
        // 动力源：创造马达 16 RPM，背面朝下接大齿轮（无源网络整段转速为 0，进不了高速档）。
        val chain = listOf(
            anchorAt(0, 1, 0, "create_creative_motor").copy(clip = "spin_up").copy(clip = "spin_up"),
            anchorAt(0, 0, 0, large), anchorAt(1, 0, 1, small),
            anchorAt(1, 1, 1, large), anchorAt(2, 1, 2, small),
            anchorAt(2, 2, 2, large), anchorAt(3, 2, 3, small),
        )
        val shaftA = anchorAt(3, 3, 3, shaft)
        seedAnchors(registry, *chain.toTypedArray(), shaftA)
        val t0 = 1_000.0
        registry.recomputeGearNetwork("world", t0)
        val firstA = assertNotNull(registry.driveOf(shaftA), "A 必须有 Drive")
        assertTrue(registry.isHighSpeedAnchor(shaftA), "测试前提：A 所在网络应处于高速档（128 RPM）；倍率=" +
            (chain + shaftA).joinToString { "${it.x},${it.y},${it.z}:${registry.appliedMultiplierOf(it)}" })

        // 升到 256 RPM 的支路：L3(2,2,2) 斜向带小齿轮 (3,2,1)=128，同轴大齿轮 (3,3,1)=128，再斜向带小齿轮 (4,3,2)=256。
        val branchSmall = anchorAt(3, 2, 1, small)
        val branch = listOf(branchSmall, anchorAt(3, 3, 1, large), anchorAt(4, 3, 2, small))
        val shaftB = anchorAt(3, 4, 3, shaft)
        seedAnchors(registry, *branch.toTypedArray(), shaftB)
        val t1 = t0 + 37.0
        registry.recomputeGearNetwork("world", t1)

        val driveA = assertNotNull(registry.driveOf(shaftA))
        val driveB = assertNotNull(registry.driveOf(shaftB), "新传动杆 B 必须有 Drive")
        assertTrue(registry.isHighSpeedAnchor(shaftB), "测试前提：第二次重算仍在高速档")
        assertTrue(abs(driveA.ratio - firstA.ratio) > 0.1, "测试前提：maxAbs 翻倍应改变 A 的 ratio（旧=${firstA.ratio} 新=${driveA.ratio}）")
        assertTrue(abs(angleDiff(driveA.offset, 0.0)) > 1.0, "测试前提：A 的补偿 δ 不能恰好 ≡ 0（实际 ${driveA.offset}）")
        assertEquals(driveA.ratio, driveB.ratio, 1e-9, "同轴传动杆转速/方向一致")

        // 核心：δB = (mB/mA) × δA，同轴 m 相等 → δB = δA；截面在任意时刻都对齐。
        assertEquals(driveA.offset, driveB.offset, 1e-6, "B 的 offset 应继承 A（新件取 0 会与邻居永久错开）")
        for (dt in listOf(0.0, 13.0, 120.0)) {
            val d = abs(angleDiff(driveA.rawAngleAt(t1 + dt), driveB.rawAngleAt(t1 + dt)))
            assertTrue(d < 1e-6, "t1+$dt 时 A/B 截面差 ${d}°（应为 0）")
        }

        // 无正交相邻的已定相邻居（支路小齿轮只与 L3 斜向啮合）→ offset 取 0。
        assertEquals(0.0, assertNotNull(registry.driveOf(branchSmall)).offset, 0.0, "无正交邻居的新件 offset 应为 0")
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
