package com.linmumua.mucreate.model

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.rotation.display.SpinLayerTicker
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 旋转层接管的边界契约：**只**跳过 模型 创建，不跳过 `drives` 角度。
 *
 * 背景：cogwheel 以前是「模型 tracker + 事后把 display 压成 viewRange=0 + 另建 ItemDisplay」，
 * 用户实测 模型 的受光照模型仍会漏出来，与全亮旋转层叠成两个齿轮。现在展示层全权渲染，
 * registry 不再创建任何模型 tracker，但仍必须为锚点写入 `drives[anchor].drive`。
 *
 * 本测试钉住三件事，防止将来"清理 模型 代码"时顺手把角度来源也一起删掉：
 * 1. `TAKEOVER_CE_IDS` 与判定口径覆盖预期件；
 * 2. `recomputeGearNetwork` 对无 tracker 的接管件仍写入可读的 Drive；
 * 3. `forceRotation` 写入的 Drive 角度可读，且 `size()` 恒为 0（无模型 tracker）。
 *
 * @author linmumua
 */
class SpinLayerTakeoverTest {

    private fun anchor(modelId: String = "create_cogwheel"): AnimationAnchor = AnimationAnchor(
        world = "world",
        x = 1,
        y = 64,
        z = -3,
        modelId = modelId,
        clip = "spin",
        rate = 1.0,
        axis = GearAxis.Y,
        yOffset = 0.0,
        mounted = false,
    )

    private fun anchorAt(
        x: Int,
        y: Int,
        z: Int,
        modelId: String,
        axis: GearAxis,
        clip: String,
    ): AnimationAnchor = AnimationAnchor(
        world = "world",
        x = x,
        y = y,
        z = z,
        modelId = modelId,
        clip = clip,
        rate = 1.0,
        axis = axis,
        yOffset = 0.0,
        mounted = false,
    )

    /**
     * 直接向 `TrackerRegistry.anchors` 塞锚点。
     *
     * 为什么不调 `registry.add`：那条路径会先 `Bukkit.getWorld` 再 `spawn`，纯 JVM 单测没有
     * Bukkit 服务器实现。本测试只验证 `recomputeGearNetwork` 的纯求解与 drives 写入，
     * 锚点表就是它唯一需要的输入，因此用反射构造前置状态，不把测试拖进 Bukkit 生命周期。
     */
    private fun seedAnchors(registry: TrackerRegistry, vararg anchors: AnimationAnchor) {
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val list = field.get(registry) as MutableList<AnimationAnchor>
        list.addAll(anchors)
    }

    /**
     * 临时把 `SpinLayerTicker` 的私有 `plugin` 填成非 null 测试代理。
     *
     * 目的：`spawn` 在 takeover 判断之后才有 `plugin ?: return null`。如果测试里 plugin 是
     * null，那么即使把 `isTakeoverCeId` 的闸门删掉，`spawn` 依然返回 null —— 测试"空过"。
     * 填上非 null 后，未被闸门拦截的 id 会走到 `Bukkit.getWorld` 并抛异常，测试才会真正变红。
     */
    private fun <T> withTickerPlugin(block: () -> T): T {
        val pluginField = SpinLayerTicker::class.java.getDeclaredField("plugin")
        pluginField.isAccessible = true
        val loggerField = SpinLayerTicker::class.java.getDeclaredField("logger")
        loggerField.isAccessible = true
        val oldPlugin = pluginField.get(null)
        val oldLogger = loggerField.get(null)
        pluginField.set(null, fakePlugin())
        loggerField.set(null, Logger.getLogger("SpinLayerTakeoverTest"))
        return try {
            block()
        } finally {
            pluginField.set(null, oldPlugin)
            loggerField.set(null, oldLogger)
        }
    }

    @Test
    fun `接管集合包含全部 A 类件且排除 B C 类与 mesh 件`() {
        withSpinLayerSwitch("all") {
            // 原有灰度件与第 2 批新增件都必须在接管集合里。
            val expected = setOf(
                "cogwheel", "large_cogwheel", "shaft", "hand_crank",
                "andesite_encased_cogwheel", "brass_encased_cogwheel",
                "andesite_encased_large_cogwheel", "brass_encased_large_cogwheel",
                "andesite_encased_shaft", "brass_encased_shaft",
                "encased_chain_drive", "adjustable_chain_gearshift", "clutch", "gearshift",
                "mechanical_press", "creative_motor", "encased_fan", "mechanical_drill",
                "mechanical_saw", "mechanical_mixer", "millstone", "sequenced_gearshift",
                "rotation_speed_controller", "gantry_shaft", "metal_girder_encased_shaft",
                "mechanical_pump", "turntable", "deployer", "mechanical_crafter",
                "weighted_ejector", "mechanical_roller",
                "water_wheel", "large_water_wheel", "flywheel", "crushing_wheel",
                // 第 4 批：轴承双层（旋转层 Axis + 静态层 Top），同样由旋转层接管、不再建 模型 tracker
                "mechanical_bearing", "clockwork_bearing", "windmill_bearing",
            )
            assertEquals(expected, TrackerRegistry.TAKEOVER_CE_IDS)
            assertTrue(TrackerRegistry.isSpinLayerTakeover(anchor("create_cogwheel")))
            // 旧锚点文件可能保留 _x / _z 后缀，必须按同一 ceId 命中
            assertTrue(TrackerRegistry.isSpinLayerTakeover(anchor("create_cogwheel_x")))
            assertTrue(TrackerRegistry.isSpinLayerTakeover(anchor("create_large_cogwheel")))
            assertTrue(TrackerRegistry.isSpinLayerTakeover(anchor("create_shaft")))
            assertTrue(TrackerRegistry.isSpinLayerTakeover(anchor("create_andesite_encased_cogwheel")))
            // B 类（多轴）、C 类（非旋转动件）、mesh 几何必须继续 模型。
            assertFalse(TrackerRegistry.isSpinLayerTakeover(anchor("create_gearbox")))
            assertFalse(TrackerRegistry.isSpinLayerTakeover(anchor("create_rope_pulley")))
            assertFalse(TrackerRegistry.isSpinLayerTakeover(anchor("create_speedometer")))
            assertTrue(TrackerRegistry.isSpinLayerTakeover(anchor("create_flywheel")))
            // 轴承三件已改为「旋转层 + 静态层」双层接管：不再保留 模型，由旋转层（Axis）+ 静态层（Top）渲染。
            assertTrue(TrackerRegistry.isSpinLayerTakeover(anchor("create_mechanical_bearing")))
            assertTrue(TrackerRegistry.isSpinLayerTakeover(anchor("create_clockwork_bearing")))
            assertTrue(TrackerRegistry.isSpinLayerTakeover(anchor("create_windmill_bearing")))
        }
        // 开关关闭 / 只开别的件时不能让 模型 也停掉，否则齿轮两边都没有
        withSpinLayerSwitch("off") {
            assertFalse(TrackerRegistry.isSpinLayerTakeover(anchor("create_cogwheel")))
        }
        withSpinLayerSwitch("large_cogwheel") {
            assertFalse(TrackerRegistry.isSpinLayerTakeover(anchor("create_cogwheel")))
            assertTrue(TrackerRegistry.isSpinLayerTakeover(anchor("create_large_cogwheel")))
        }
    }

    @Test
    fun `旋转层只为接管集合建层`() = withSpinLayerSwitch("all") {
        // 接管闸门在 SpinLayerTicker.spawn：A 类件放行，B/C 类在碰插件/世界之前就返回 null。
        assertTrue(SpinLayerTicker.isTakeoverCeId("cogwheel"))
        assertTrue(SpinLayerTicker.isTakeoverCeId("large_cogwheel"))
        assertTrue(SpinLayerTicker.isTakeoverCeId("andesite_encased_cogwheel"))
        assertTrue(SpinLayerTicker.isTakeoverCeId("mechanical_roller"))
        assertFalse(SpinLayerTicker.isTakeoverCeId("gearbox"))
        assertFalse(SpinLayerTicker.isTakeoverCeId("rope_pulley"))
        // 注意：plugin 为 null 时 spawn 会在 takeover 闸门之后才因为 `plugin ?: return null`
        // 提前返回，这两条断言会"空过"。所以先把 ticker 的私有 plugin 填成非 null 测试代理：
        // 若接管闸门被改坏，gearbox 会继续走到 Bukkit.getWorld(...) 并抛异常 → 测试变红。
        withTickerPlugin {
            assertNull(SpinLayerTicker.spawn(anchor("create_gearbox")))
            assertNull(SpinLayerTicker.spawn(anchor("create_rope_pulley")))
        }
    }

    @Test
    fun `recomputeGearNetwork 为无 tracker 的 cogwheel 写入 Drive`() {
        // B2：真正执行 recomputeGearNetwork，而不是手工调 forceRotation 假装 drives 已存在。
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        val registry = TrackerRegistry(fakePlugin(), Logger.getLogger("SpinLayerTakeoverTest"))
        val anchor = anchor()
        seedAnchors(registry, anchor)

        assertEquals(0, registry.size(), "测试前提：cogwheel 由旋转层接管，不创建 模型 tracker")
        registry.recomputeGearNetwork("world")

        assertEquals(0, registry.size(), "重算后仍不应给接管件创建 模型 tracker")
        val drive = registry.driveOf(anchor)
        assertNotNull(drive, "无 tracker 的 cogwheel 必须在 recomputeGearNetwork 后拿到 drives[anchor].drive")
        // 孤立无动力源的 cogwheel 转速为 0：Drive 必须存在且角度冻结（不是 null）。
        assertEquals(
            registry.driveRawAngleOf(anchor, 100.0),
            registry.driveRawAngleOf(anchor, 10_000.0),
            "孤立无源件应冻结在固定角",
        )
    }

    @Test
    fun `冲突卡死时无 tracker 件写入角度冻结的 Drive`() {
        // A2：用真实求解器造一个"三个垂直轴大齿轮"的冲突环（GearNetworkTest 已钉住该几何必然冲突）。
        // 动力源用 creative_motor（active 恒 true，不需要 Bukkit / 曲柄窗口）。
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        val registry = TrackerRegistry(fakePlugin(), Logger.getLogger("SpinLayerTakeoverTest"))
        val p = anchorAt(0, 0, 0, "create_large_cogwheel", GearAxis.Y, "spin")
        val q = anchorAt(1, 1, 0, "create_large_cogwheel", GearAxis.X, "spin_x")
        val r = anchorAt(0, 1, 1, "create_large_cogwheel", GearAxis.Z, "spin_z")
        val motor = anchorAt(0, 1, 0, "create_creative_motor", GearAxis.Y, "spin_up")
        seedAnchors(registry, p, q, r, motor)

        // 先给 p 造一个正常 Drive：验证"已有 Drive 时复用同一个 Clock 做 retime(0)"这条分支。
        // （spinAt 只写 drives，不会像 forceRotation 那样登记 forcedRpm 把节点排除出求解。）
        assertTrue(registry.spinAt("world", 0, 0, 0, 32.0))
        val pGeneration = assertNotNull(registry.driveOf(p)).generation

        registry.recomputeGearNetwork("world")

        assertEquals(
            pGeneration,
            assertNotNull(registry.driveOf(p)).generation,
            "已有 Drive 的冲突件必须复用同一 Clock 冻结；换独立 Clock 会在恢复时被旧时钟追帧跳角",
        )
        for (anchor in listOf(p, q, r, motor)) {
            val drive = assertNotNull(registry.driveOf(anchor), "冲突件 ${anchor.label} 必须写角度冻结的 Drive，不能留 null")
            val checkTick = RotationDrive.nowTicks() + 100.0
            assertEquals(0.0, drive.clock.rateAt(checkTick), 1e-9, "冲突卡死件 ${anchor.label} 的时钟斜率必须为 0")
            assertEquals(
                drive.angleAt(checkTick),
                drive.angleAt(checkTick + 50_000.0),
                1e-9,
                "冲突卡死件 ${anchor.label} 的角度必须恒定（rate=0）",
            )
        }
    }

    @Test
    fun `forceRotation 为无 tracker 件写入可读的 Drive`() = withSpinLayerSwitch("all") {
        val registry = TrackerRegistry(fakePlugin(), Logger.getLogger("SpinLayerTakeoverTest"))
        val anchor = anchor()

        // 32 RPM -> 倍率 32/30，10 tick 的转角一定不为 0。
        registry.forceRotation(anchor, 32.0)
        val tick = RotationDrive.nowTicks() + 10.0
        // driveAngleOf 的实现就是 drives[anchor]?.drive?.angleAt(tick)：直接钉住展示层读取路径。
        val before = registry.driveAngleOf(anchor, tick)
        assertNotNull(before, "forceRotation 后应能读到 Drive 角度")
        assertNotEquals(0.0, kotlin.math.abs(before % 360.0), "Drive.angleAt(t) 不应为 0")
        assertNotNull(registry.driveRawAngleOf(anchor, tick), "SpinLayerTicker 使用的连续角 getter 也应可读")
        assertEquals(0, registry.size(), "展示实体化后不创建任何 旧版模型 tracker")
    }

    /** 临时改 `mucreate.spinlayer` 系统属性并在结束时恢复，避免测试间互相污染。 */
    private fun <T> withSpinLayerSwitch(value: String, block: () -> T): T {
        val key = "mucreate.spinlayer"
        val old = System.getProperty(key)
        System.setProperty(key, value)
        return try {
            block()
        } finally {
            if (old == null) System.clearProperty(key) else System.setProperty(key, old)
        }
    }

    /** 构造一个只满足 `TrackerRegistry` 构造签名的 Plugin 代理（测试不触达任何插件方法）。 */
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
