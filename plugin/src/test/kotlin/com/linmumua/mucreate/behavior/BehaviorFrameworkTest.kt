package com.linmumua.mucreate.behavior

import com.linmumua.mucreate.behavior.behaviors.DecorativeBehavior
import com.linmumua.mucreate.behavior.behaviors.DrivetrainBehavior
import com.linmumua.mucreate.behavior.behaviors.SeatBehavior
import com.linmumua.mucreate.behavior.behaviors.StorageBehavior
import com.linmumua.mucreate.gear.GearType
import org.bukkit.entity.Player
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 方块行为框架的回归测试。
 *
 * 锁定的都是**为什么**，不是实现细节：
 * - 显式登记必须压过规则兜底 —— 否则 `black_seat` 会被装饰行为抢走，
 *   座椅的功能层就永远接不到自己的方块；
 * - 规则型行为（encased 变体 / `*_seat` / `*_toolbox`）必须在没有 CE 清单时照样生效 ——
 *   清单来自 jar 内资源，读不到时不应该连带丢掉这些确定的功能；
 * - 清单解析必须剥掉命名空间并对齐语言键 —— 否则 `behaviorFor("create:cogwheel")`
 *   永远查不到，表现为"右键毫无反应"；
 * - 右键只保留放置：行为不再往聊天栏写任何文字，但返回值（是否消费交互）保持原样 ——
 *   否则要么插件刷屏，要么家具周围被拦得放不下东西。
 *
 * @author linmumua
 */
class BehaviorFrameworkTest {

    /** 最小行为替身：只用来验证注册表的查找与优先级。 */
    private fun fixed(vararg ids: String): BlockBehavior = object : BlockBehavior {
        override val ids: Set<String> = ids.toSet()
        override fun onPlaced(ctx: BehaviorContext) = Unit
    }

    @Test
    fun `显式登记的 id 能查到对应行为`() {
        val registry = BehaviorRegistry()
        val behavior = fixed("cogwheel")
        registry.register(behavior)

        assertSame(behavior, registry.behaviorFor("cogwheel"))
        assertEquals(setOf("cogwheel"), registry.ids())
        assertEquals(1, registry.size())
    }

    @Test
    fun `查表时允许带命名空间`() {
        val registry = BehaviorRegistry()
        val behavior = fixed("cogwheel")
        registry.register(behavior)

        // 调用方拿到的是 CE 的完整 id，不该让每个调用点自己切字符串
        assertSame(behavior, registry.behaviorFor("create:cogwheel"))
    }

    @Test
    fun `没有任何行为认领时返回 null`() {
        val registry = BehaviorRegistry()
        registry.register(fixed("cogwheel"))

        assertNull(registry.behaviorFor("fluid_tank"), "未认领的 id 必须返回 null，让调用方走通用兜底")
    }

    @Test
    fun `同一个 id 被两个行为认领时 先注册者胜出`() {
        val registry = BehaviorRegistry()
        val first = fixed("black_seat")
        val second = fixed("black_seat")
        registry.register(first)
        registry.register(second)

        assertSame(first, registry.behaviorFor("black_seat"), "后注册的行为不能覆盖已有归属")
    }

    @Test
    fun `规则型行为在显式清单之外也能命中`() {
        val registry = BehaviorRegistry()
        registry.register(StorageBehavior())
        registry.register(DecorativeBehavior(setOf("acacia_window")))

        // 工具箱靠后缀规则认领，不在 StorageBehavior.ids 里
        assertTrue(registry.behaviorFor("black_toolbox") is StorageBehavior)
        assertTrue(registry.behaviorFor("acacia_window") is DecorativeBehavior)
    }

    @Test
    fun `传动行为覆盖 GearType 全部基础件`() {
        val behavior = DrivetrainBehavior()

        assertEquals(GearType.entries.map { it.id }.toSet(), behavior.ids)
        GearType.entries.forEach { assertTrue(behavior.matches(it.id), "缺少 ${it.id}") }
    }

    @Test
    fun `传动行为按后缀认领 encased 变体`() {
        val behavior = DrivetrainBehavior()

        assertTrue(behavior.matches("andesite_encased_cogwheel"))
        assertTrue(behavior.matches("brass_encased_large_cogwheel"))
        assertTrue(behavior.matches("metal_girder_encased_shaft"))
        assertFalse(behavior.matches("fluid_tank"), "储罐不是传动件")
        assertFalse(behavior.matches("black_seat"), "座椅不是传动件")
    }

    @Test
    fun `存储行为按后缀认领工具箱与板条箱`() {
        val behavior = StorageBehavior()

        assertTrue(behavior.matches("black_toolbox"))
        assertTrue(behavior.matches("light_gray_toolbox"))
        assertTrue(behavior.matches("creative_crate"))
        assertTrue(behavior.matches("fluid_tank"))
        assertTrue(behavior.matches("creative_fluid_tank"))
        assertFalse(behavior.matches("cogwheel"))
    }

    @Test
    fun `座椅行为只认 后缀为 _seat 的 id`() {
        val behavior = SeatBehavior()

        assertTrue(behavior.matches("black_seat"))
        assertTrue(behavior.matches("light_blue_seat"))
        assertFalse(behavior.matches("black_toolbox"), "工具箱不能被座椅认领")
        assertFalse(behavior.matches("seat_belt"), "只认后缀，不认前缀")
    }

    @Test
    fun `装饰行为按传入清单认领 清单外不认领`() {
        val behavior = DecorativeBehavior(setOf("acacia_window", "andesite_pillar"))

        assertTrue(behavior.matches("acacia_window"))
        assertTrue(behavior.matches("andesite_pillar"))
        assertFalse(behavior.matches("cogwheel"), "传动件不在清单里就不该被装饰行为认领")
    }

    @Test
    fun `没有玩家时 装饰行为不消费交互`() {
        val behavior = DecorativeBehavior(setOf("acacia_window"))
        val ctx = BehaviorContext("world", 0, 64, 0, "acacia_window", player = null)

        assertFalse(behavior.onInteract(ctx), "装饰方块不拦截原版交互，避免家具周围变粘手")
    }

    @Test
    fun `右键存储 座椅 装饰方块都不再往聊天栏写任何东西`() {
        // 需求：右键只保留放置，不显示其他信息。返回值语义保持不变 ——
        // 存储/座椅依旧消费右键，装饰依旧放行原版交互。
        val calls = mutableListOf<String>()
        val player = recordingPlayer(calls)

        assertTrue(
            StorageBehavior().onInteract(BehaviorContext("world", 0, 64, 0, "black_toolbox", player)),
            "存储方块依旧消费右键，只是不再发文字",
        )
        assertTrue(
            SeatBehavior().onInteract(BehaviorContext("world", 1, 64, 0, "black_seat", player)),
            "座椅依旧消费右键，只是不再发文字",
        )
        assertFalse(
            DecorativeBehavior(setOf("acacia_window"))
                .onInteract(BehaviorContext("world", 2, 64, 0, "acacia_window", player)),
            "装饰方块依旧放行原版交互",
        )

        val printed = calls.filter { it.startsWith("send") }
        assertTrue(printed.isEmpty(), "右键不该再打印任何文字，实际调用了：$printed")
    }

    /**
     * 记录上调用的 Player 替身：动态代理 Bukkit 的 Player 接口，
     * 只把方法名记进 [calls]，不实现任何行为 —— 被测行为本来就不该碰玩家。
     */
    private fun recordingPlayer(calls: MutableList<String>): Player {
        val handler = InvocationHandler { proxy, method, _ ->
            calls += method.name
            when (method.name) {
                "toString" -> "recordingPlayer"
                "hashCode" -> System.identityHashCode(proxy)
                else -> null
            }
        }
        return Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java), handler) as Player
    }

    @Test
    fun `按 onEnable 的注册顺序 功能行为优先于装饰兜底`() {
        // 与 MuCreatePlugin.onEnable 的注册顺序保持一致；装饰行为拿到的是完整家具清单，
        // 因此每个 id 都会同时被「功能行为」和「装饰行为」认领，归属必须落在前者
        val catalog = setOf("cogwheel", "black_seat", "black_toolbox", "acacia_window")
        val registry = BehaviorRegistry().also {
            it.register(DrivetrainBehavior())
            it.register(StorageBehavior())
            it.register(SeatBehavior())
            it.register(DecorativeBehavior(catalog))
        }

        assertTrue(registry.behaviorFor("cogwheel") is DrivetrainBehavior)
        assertTrue(registry.behaviorFor("black_seat") is SeatBehavior)
        assertTrue(registry.behaviorFor("black_toolbox") is StorageBehavior)
        assertTrue(registry.behaviorFor("acacia_window") is DecorativeBehavior)
        assertEquals(4, registry.size())
    }

    @Test
    fun `清单解析 剥掉命名空间并取出中文名`() {
        val furniture = """
            furniture:
              create:acacia_window:
                settings:
                  item: create:acacia_window
              create:black_seat:
                settings:
                  item: create:black_seat
        """.trimIndent()
        val lang = """
            lang:
              zh_cn:
                'item.create.acacia_window': '金合欢木窗户'
                'create:black_seat': '黑色座椅'
        """.trimIndent()

        val catalog = FurnitureCatalog.parse(listOf(furniture), listOf(lang))

        assertEquals(setOf("acacia_window", "black_seat"), catalog.ids)
        assertEquals("金合欢木窗户", catalog.nameOf("acacia_window"))
        assertEquals("黑色座椅", catalog.nameOf("black_seat"), "两种语言键写法都要能解析")
        assertNull(catalog.nameOf("cogwheel"))
    }

    @Test
    fun `清单解析 手写语言文件优先于生成物`() {
        val handWritten = """
            lang:
              zh_cn:
                'item.create.gearbox': '十字齿轮箱'
        """.trimIndent()
        val generated = """
            lang:
              zh_cn:
                'item.create.gearbox': '齿轮箱'
        """.trimIndent()

        val catalog = FurnitureCatalog.parse(emptyList(), listOf(handWritten, generated))

        assertEquals("十字齿轮箱", catalog.nameOf("gearbox"))
    }

    @Test
    fun `空清单不抛异常`() {
        val catalog = FurnitureCatalog.parse(emptyList(), emptyList())

        assertTrue(catalog.ids.isEmpty())
        assertNull(catalog.nameOf("cogwheel"))
    }
}
