package com.linmumua.mucreate.model

import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.gear.GearAxis
import org.bukkit.plugin.Plugin
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 回归测试：重启（anchors.yml save → load）后，网络应力 / 转速 / 悬停登记必须与重启前一致。
 *
 * 用户现象："退出服务器后，之前放置的方块应力等信息看不到了，要重新放置才正常"。
 * 两个根因各有一个测试钉住：
 * - 求解快照只存"最后一次重算的世界"：启动时逐世界重算，后算的世界把前一个冲掉 →
 *   [多世界重算后各自的应力快照都还在]；
 * - 悬停面板的「坐标 → CE id」登记表只在内存里，重启后为空，面板整块不弹 →
 *   [按锚点回填悬停登记]。
 *
 * @author linmumua
 */
class AnchorPersistenceRoundTripTest {

    private val tmp: File = Files.createTempDirectory("mucreate-anchors").toFile()

    @AfterTest
    fun reset() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
        tmp.deleteRecursively()
    }

    private fun anchor(world: String, x: Int, y: Int, z: Int, modelId: String, mounted: Boolean = false) =
        AnimationAnchor(
            world = world, x = x, y = y, z = z, modelId = modelId, clip = "spin",
            rate = 1.0, axis = GearAxis.Y, yOffset = 0.0, mounted = mounted,
        )

    private fun newRegistry(): TrackerRegistry {
        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        return TrackerRegistry(fakePlugin(tmp), Logger.getLogger("AnchorPersistenceRoundTripTest"))
    }

    @Suppress("UNCHECKED_CAST")
    private fun anchorsOf(r: TrackerRegistry): MutableList<AnimationAnchor> {
        val f = TrackerRegistry::class.java.getDeclaredField("anchors")
        f.isAccessible = true
        return f.get(r) as MutableList<AnimationAnchor>
    }

    /** 两个世界各一条「创造马达 + 粉碎轮」：粉碎轮 8 SU/RPM × 16 RPM = 128 SU。 */
    private fun seed(r: TrackerRegistry) {
        val list = anchorsOf(r)
        for (w in listOf("world", "world_nether")) {
            list.add(anchor(w, 0, 2, 0, "create_creative_motor").copy(clip = "spin_up").copy(clip = "spin_up"))
            list.add(anchor(w, 0, 1, 0, "create_crushing_wheel"))
        }
    }

    @Test
    fun `锚点 save 后 load 往返，重算出的网络应力与转速与重启前一致`() {
        val before = newRegistry()
        seed(before)
        before.recomputeGearNetwork("world", 1_000.0)
        before.recomputeGearNetwork("world_nether", 1_000.0)
        val stressBefore = assertNotNull(before.networkStressAt("world", 0, 1, 0)).demandSU
        val rpmBefore = before.currentRpm("world", 0, 1, 0)
        assertTrue(before.saveAnchors(force = true), "强制保存必须成功")

        // 模拟重启：全新的注册表只从文件恢复
        val after = newRegistry()
        assertEquals(4, after.loadAnchors(), "四条锚点都要从 anchors.yml 读回")
        assertEquals(before.snapshot().toSet(), after.snapshot().toSet(), "锚点字段（类型/轴/clip/挂载）往返不得丢失")
        after.recomputeGearNetwork("world", 2_000.0)
        after.recomputeGearNetwork("world_nether", 2_000.0)

        assertEquals(stressBefore, assertNotNull(after.networkStressAt("world", 0, 1, 0)).demandSU, 1e-9)
        assertEquals(128.0, stressBefore, 1e-9)
        assertEquals(rpmBefore, after.currentRpm("world", 0, 1, 0))
    }

    @Test
    fun `多世界重算后各自的应力快照都还在`() {
        val r = newRegistry()
        seed(r)
        // 启动时 respawnAll 逐世界重算：旧实现第二次重算会把第一个世界的快照冲掉
        r.recomputeGearNetwork("world", 1_000.0)
        r.recomputeGearNetwork("world_nether", 1_000.0)
        assertNotNull(r.networkStressAt("world", 0, 1, 0), "先算的世界不得被后算的世界覆盖")
        assertNotNull(r.networkStressAt("world_nether", 0, 1, 0))
        assertNotNull(r.currentRpm("world", 0, 1, 0), "机器读的 currentRpm 同样要按世界保留")
    }

    @Test
    fun `世界里最后一个传动件拆掉后快照一起清掉`() {
        val r = newRegistry()
        seed(r)
        r.recomputeGearNetwork("world", 1_000.0)
        anchorsOf(r).removeIf { it.world == "world" }
        r.recomputeGearNetwork("world", 1_100.0)
        kotlin.test.assertNull(r.networkStressAt("world", 0, 1, 0), "拆空后不得读到幽灵应力")
    }

    @Test
    fun `按锚点回填悬停登记，只补缺、不覆盖、跳过吸附曲柄`() {
        val r = newRegistry()
        val list = anchorsOf(r)
        list.add(anchor("world", 0, 1, 0, "create_crushing_wheel"))
        list.add(anchor("world", 3, 1, 0, "create_andesite_encased_cogwheel"))
        // 吸附曲柄与宿主同格：回填它会把宿主的 id 顶成 hand_crank
        list.add(anchor("world", 3, 1, 0, "create_hand_crank", mounted = true))
        list.add(anchor("world", 6, 1, 0, "create_cogwheel"))

        val lore = HashMap<String, String>()
        lore["world|6|1|0"] = "create:brass_encased_cogwheel" // 已有真实登记，不能被覆盖
        val n = r.backfillLoreIds(
            idAt = { w, x, y, z -> lore["$w|$x|$y|$z"] },
            register = { w, x, y, z, id -> lore["$w|$x|$y|$z"] = id },
        )

        assertEquals(2, n)
        assertEquals("create:crushing_wheel", lore["world|0|1|0"])
        assertEquals("create:andesite_encased_cogwheel", lore["world|3|1|0"], "encased 变体必须回填各自的 id")
        assertEquals("create:brass_encased_cogwheel", lore["world|6|1|0"])
    }

    @Test
    fun `casingYaw 90 180 270 保存后重新加载往返相等`() {
        val before = newRegistry()
        val yaws = listOf(90f, 180f, 270f)
        val list = anchorsOf(before)
        yaws.forEachIndexed { i, yaw ->
            list.add(
                AnimationAnchor(
                    world = "world", x = i, y = 64, z = 0,
                    modelId = "create_mechanical_drill", clip = "spin",
                    rate = 1.0, axis = GearAxis.Y, yOffset = 0.0, casingYaw = yaw,
                ),
            )
        }
        assertTrue(before.saveAnchors(force = true), "强制保存必须成功")

        // 模拟重启：全新的注册表只从文件恢复
        val after = newRegistry()
        assertEquals(3, after.loadAnchors(), "三条带 casingYaw 的锚点都要读回")
        val loaded = after.snapshot().filter { it.world == "world" }.sortedBy { it.x }
        assertEquals(yaws, loaded.map { it.casingYaw }, "casingYaw 90/180/270 往返必须逐条相等")
    }

    private fun fakePlugin(dataFolder: File): Plugin = Proxy.newProxyInstance(
        Plugin::class.java.classLoader,
        arrayOf(Plugin::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getDataFolder" -> dataFolder
            "toString" -> "FakePlugin"
            "hashCode" -> 1
            "equals" -> false
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Double.TYPE -> 0.0
                java.lang.Float.TYPE -> 0f
                else -> null
            }
        }
    } as Plugin
}
