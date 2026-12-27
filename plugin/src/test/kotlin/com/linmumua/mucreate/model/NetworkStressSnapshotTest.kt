package com.linmumua.mucreate.model

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * 回归测试：重算后必须留存每个节点所在网络的应力快照，悬停面板靠 [TrackerRegistry.networkStressAt] 读「应力」行。
 *
 * 为什么要钉住：求解器的 `networkStress` 以前只是重算里的局部变量，面板因此恒显示「未接入」。
 * 这里用「创造马达带一个粉碎轮」的最小网络，粉碎轮按 Create 口径产生 `8 SU/RPM × 16 RPM = 128 SU`
 * 的需求，断言面板数据源能读到这个真实数值，而不是 null 或 0。
 *
 * ## 改坏哪一行会变红
 * - 删掉 `recomputeGearNetwork` 里的 `lastNetworkStress = ...` 写入行 → 读回 null，第 1 个测试红。
 * - 漏写 `lastStressWorld = world` → 世界判定失败读回 null，第 1 个测试红。
 * - `networkStressAt` 不校验世界名 → 第 2 个测试（别的世界同坐标必须为 null）红。
 * - 坐标键拼错（如 x/z 互换、漏 y）→ 读不到对应节点，第 1 个测试红。
 *
 * @author linmumua
 */
class NetworkStressSnapshotTest {

    @AfterTest
    fun reset() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
    }

    private fun anchorAt(x: Int, y: Int, z: Int, modelId: String) = AnimationAnchor(
        world = "world", x = x, y = y, z = z,
        modelId = modelId, clip = "spin", rate = 1.0, axis = GearAxis.Y, yOffset = 0.0, mounted = false,
    )

    private fun registryWithLoad(): TrackerRegistry {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        val registry = TrackerRegistry(fakePlugin(), Logger.getLogger("NetworkStressSnapshotTest"))
        val field = TrackerRegistry::class.java.getDeclaredField("anchors")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val list = field.get(registry) as MutableList<AnimationAnchor>
        list.add(anchorAt(0, 2, 0, "create_creative_motor").copy(clip = "spin_up").copy(clip = "spin_up"))
        list.add(anchorAt(0, 1, 0, "create_crushing_wheel"))
        registry.recomputeGearNetwork("world", 1_000.0)
        return registry
    }

    @Test
    fun `重算后能按坐标读到所在网络的需求应力`() {
        val registry = registryWithLoad()

        val atWheel = assertNotNull(registry.networkStressAt("world", 0, 1, 0), "粉碎轮坐标必须有应力快照")
        val atMotor = assertNotNull(registry.networkStressAt("world", 0, 2, 0), "马达坐标必须有应力快照")
        // 粉碎轮 8 SU/RPM × 创造马达 16 RPM
        assertEquals(128.0, atWheel.demandSU, 1e-9, "需求应力应为 8×16=128 SU")
        // 同一条网络共享同一份汇总（面板读到的是网络口径，不是单件口径）
        assertSame(atWheel, atMotor, "同一连通网络的节点应读到同一份 NetworkStress")
        // 空坐标没有记录
        assertNull(registry.networkStressAt("world", 5, 5, 5))
    }

    @Test
    fun `其它世界同坐标不得读到本世界的应力`() {
        val registry = registryWithLoad()
        assertNull(registry.networkStressAt("world_nether", 0, 1, 0), "快照只属于最近一次重算的世界")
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
