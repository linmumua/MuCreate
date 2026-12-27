package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.TrackerRegistry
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
 * 回归测试：**拆掉动力源后，传动件在区块卸载/重载（或重新进入视距）重建展示实体时，
 * 新实体必须从当前冻结角生成，不能从 0° 甩过去。**
 *
 * 用户实测现象："把动力源拆掉后传动件停下；可玩家走远（区块卸载/超出视距）再回来，传动件又
 * 自己转起来；走近又停了。"
 *
 * ## 根因
 * 注册表逻辑本身是正确的：拆掉动力源后 [TrackerRegistry.recomputeGearNetwork] 会把整条网
 * `appliedMultiplier` 归零、把驱动时钟 `retime(0)` 冻结——但**冻结角 F 是一个非零的累计角**
 * （本测试里约 190° 量级）。而 `SpinLayerTicker` 的区块重建路径 `respawnChunk` / `rebuildLoaded`
 * / `ensureLayers` 过去都调用 `spawn(anchor)`（默认 `initialAngleDegrees = 0.0`），
 * 新实体落在 0°，再由 `updateAngle` 用 `interpolationDuration = 60 tick` 补间到 F。
 * 于是每次区块重载，客户端都会看到"传动件自己又转大半圈才停"。
 *
 * 修复：重建时用 [SpinLayerTicker.respawnInitialAngle]（= 该锚点当前驱动角）作为生成姿态。
 *
 * ## 改坏哪一行会变红
 * - `respawnInitialAngle` 退回固定 `0.0` → `停转件重建初始角必须等于冻结角而非 0` 变红
 *   （返回值会与冻结角差出大半圈）。
 * - `respawnInitialAngle` 改成读某常量 / 只返回 phase → 同上变红。
 * - 运行中件若被改成返回常量 → `重建初始角随驱动角实时变化` 变红。
 *
 * @author linmumua
 */
class SpinLayerRespawnAngleTest {

    @AfterTest
    fun reset() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    private fun anchorAt(x: Int, y: Int, z: Int, modelId: String, axis: GearAxis = GearAxis.Y, clip: String = "spin") =
        AnimationAnchor(
            world = "world", x = x, y = y, z = z,
            modelId = modelId, clip = clip, rate = 1.0, axis = axis, yOffset = 0.0, mounted = false,
        )

    private fun seedAnchors(registry: TrackerRegistry, vararg anchors: AnimationAnchor) {
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val list = field.get(registry) as MutableList<AnimationAnchor>
        list.addAll(anchors)
    }

    private fun newRegistry(): TrackerRegistry {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        return TrackerRegistry(fakePlugin(), Logger.getLogger("SpinLayerRespawnAngleTest"))
    }

    /** 最短有符号角差（度）。 */
    private fun angleDiff(a: Double, b: Double): Double {
        var d = (a - b) % 360.0
        if (d <= -180.0) d += 360.0
        if (d > 180.0) d -= 360.0
        return d
    }

    /** 归一化到 [0, 360)。 */
    private fun norm(a: Double): Double {
        val m = a % 360.0
        return if (m < 0.0) m + 360.0 else m
    }

    @Test
    fun `停转件重建初始角必须等于冻结角而非 0`() {
        val registry = newRegistry()
        // 马达（源）→ 轴 → 齿轮，沿 Y 轴同轴传动。
        val motor = anchorAt(0, 2, 0, "create_creative_motor").copy(clip = "spin_up").copy(clip = "spin_up")
        val shaft = anchorAt(0, 1, 0, "create_shaft")
        val gear = anchorAt(0, 0, 0, "create_cogwheel")
        seedAnchors(registry, motor, shaft, gear)

        // 1) 转动一段：建立非零的累计角。
        registry.recomputeGearNetwork("world", 1000.0)
        assertTrue(
            (registry.appliedMultiplierOf(gear) ?: 0f) != 0f,
            "测试前提：初始网络应在转动（applied=${registry.appliedMultiplierOf(gear)}）",
        )

        // 2) 拆掉动力源并重算 → 整网停转、驱动时钟冻结在非零角 F。
        registry.remove(motor)
        registry.recomputeGearNetwork("world", 1040.0)

        assertEquals(0.0f, registry.appliedMultiplierOf(gear), "拆掉动力源后传动件倍率必须归零")
        val drive = assertNotNull(registry.driveOf(gear), "停转后仍应保留冻结的 Drive")
        assertEquals(0.0, drive.clock.rateAt(1200.0), 1e-9, "冻结后时钟斜率必须为 0")

        // 在停转后的任意时刻取"当前冻结角"（重建时新实体应当落在它上面）。
        val probeTick = 1300.0
        val frozen = drive.rawAngleAt(probeTick)
        val respawn = SpinLayerTicker.respawnInitialAngle(registry, gear, probeTick)

        // 核心断言：重建初始角 == 冻结角（不是 0）。角度函数对时间恒定，故连续角相等即成立。
        assertEquals(frozen, respawn, 1e-6, "重建初始角必须等于冻结角 F，而不是 0°（否则补间会甩大半圈）")

        // 冻结角本身必须离 0° 足够远——否则本用例钉不住"从 0° 甩过去"这个 bug。
        assertTrue(
            abs(angleDiff(norm(frozen), 0.0)) > 10.0,
            "测试前提：冻结角应明显非零（当前 ${norm(frozen)}°），否则看不出从 0 甩过来",
        )
        assertTrue(
            abs(angleDiff(norm(respawn), 0.0)) > 10.0,
            "重建初始角若接近 0° 就说明又退回了 spawn(anchor) 的 0° 默认值（当前 ${norm(respawn)}°）",
        )
    }

    @Test
    fun `停转件重建初始角在后续时刻保持恒定不漂移`() {
        val registry = newRegistry()
        val motor = anchorAt(0, 2, 0, "create_creative_motor").copy(clip = "spin_up").copy(clip = "spin_up")
        val gear = anchorAt(0, 1, 0, "create_cogwheel")
        seedAnchors(registry, motor, gear)

        registry.recomputeGearNetwork("world", 500.0)
        registry.remove(motor)
        registry.recomputeGearNetwork("world", 560.0)

        // 停转后无论何时重建（区块可能拖延几 tick 才加载），初始角都必须一致 = 冻结角。
        val a = SpinLayerTicker.respawnInitialAngle(registry, gear, 600.0)
        val b = SpinLayerTicker.respawnInitialAngle(registry, gear, 900.0)
        assertEquals(a, b, 1e-6, "停转件在任意重建时刻的初始角都应相同（冻结角），不得随时间漂移")
    }

    @Test
    fun `运行中件重建初始角随驱动角实时变化`() {
        val registry = newRegistry()
        val motor = anchorAt(0, 2, 0, "create_creative_motor").copy(clip = "spin_up").copy(clip = "spin_up")
        val gear = anchorAt(0, 1, 0, "create_cogwheel")
        seedAnchors(registry, motor, gear)

        registry.recomputeGearNetwork("world", 2000.0)
        val drive = assertNotNull(registry.driveOf(gear))

        val t1 = 2010.0
        val t2 = 2050.0
        val a1 = SpinLayerTicker.respawnInitialAngle(registry, gear, t1)
        val a2 = SpinLayerTicker.respawnInitialAngle(registry, gear, t2)

        // 应等于驱动在此刻的连续角（非高速档 → rateScale = 1）。
        assertEquals(drive.rawAngleAt(t1), a1, 1e-6)
        assertEquals(drive.rawAngleAt(t2), a2, 1e-6)
        // 运行中角速度为正 → 后续时刻角更大（证明取的是"实时驱动角"而非某个常量）。
        assertTrue(a2 > a1 + 1.0, "运行中件重建初始角应随驱动角推进（a1=$a1, a2=$a2）")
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
