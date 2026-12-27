package com.linmumua.mucreate.message

import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 玩家可见动作栏（ActionBar）的**唯一发送出口**。
 *
 * ## 为什么不允许各处直接 `player.sendActionBar(...)`
 *
 * ActionBar 是全服共享的单槽位，谁最后发谁占屏。此前每个功能各发各的：
 * 指向箭头每 20 tick 保活一次、机械臂的取放反馈直接 `sendActionBar`，
 * 于是"箭头状态机发现内容变了 → 发下一帧"和"操作反馈刚显示就被擦掉"互相打架。
 *
 * 现在所有发送都经过 [ActionBarArbiter]：
 * - 箭头这种**常驻**内容用 [ActionBarSource.POINTER]，它抢不过一次操作反馈，
 *   也不会去清别人的屏；
 * - 操作反馈用 [ActionBarSource.OPERATION]，错误原因用 [ActionBarSource.ALERT]
 *   （同值也重发，不会被节流吞掉）；
 * - 每条内容都有 TTL，到点自动让位，不会永久占屏。
 *
 * ## tick 从哪来
 *
 * 仲裁器要的是单调递增的 tick。这里统一用 `System.currentTimeMillis() / 50`（20 tick/秒）：
 * 不依赖任何调度器，因此停用某个 ticker、或 UI 线程与区域线程混用时都不会出现"时钟停走
 * 导致 TTL 永不过期"。单测直接给仲裁器喂自己的 tick，不经过本对象。
 *
 * ## 生命周期
 *
 * [install] 注册断线 / 换世界释放：玩家下线时连接已断（不必发空包，只丢状态），
 * 换世界时客户端那一行随场景重建消失（同样只丢状态）。插件停用走 [shutdown]。
 *
 * 线程：所有入口都是"当前线程直接发包"。Bukkit 的 `sendActionBar` 只是发一个数据包，
 * 因此与既有实现（[com.linmumua.mucreate.hover.ScreenPointerTicker] 在玩家区域线程、
 * 机械臂反馈在事件线程）一致，无需额外调度。
 *
 * @author linmumua
 */
object ActionBarOut : Listener {

    /** 每玩家一个仲裁器；只在 map 上用并发容器，仲裁器内部自带同步。 */
    private val arbiters = ConcurrentHashMap<UUID, ActionBarArbiter>()

    @Volatile
    private var owner: Plugin? = null

    /**
     * 注册生命周期监听并接上宿主插件（`onEnable` 调用，幂等）。
     *
     * 不注册也不会崩：只是断线/换世界时那一份仲裁状态留到下次同一个玩家上线才被复用，
     * 表现是"上线第一次同内容可能不重发"。
     */
    fun install(plugin: Plugin) {
        if (owner === plugin) return
        owner = plugin
        runCatching { Bukkit.getPluginManager().registerEvents(this, plugin) }
    }

    /**
     * 停用：丢掉全部仲裁状态。
     *
     * **不发空包**：停用时各 ticker 自己会清屏，这里再发一遍只会造成重复包；
     * 而且停用阶段拿不到"屏幕上到底是谁的内容"的可靠信息。
     */
    fun shutdown() {
        arbiters.clear()
        owner = null
    }

    // ---------------------------------------------------------------- 发送

    /**
     * 请求显示一段**由调用方渲染**的内容（箭头这类每帧可能变化的东西走这里）。
     *
     * @param key 内容标识，用于同值去重；null 表示"这个来源现在没有内容"（等价于 [release]）
     * @param build 真正下发时才构建组件 —— 被去重掉的 tick 不会产生任何分配
     */
    fun offer(player: Player, source: ActionBarSource, key: Any?, build: () -> Component?) {
        val step = arbiter(player).offer(source, key, now())
        when (step) {
            ActionBarArbiter.Step.Idle -> Unit
            is ActionBarArbiter.Step.Send ->
                send(player, if (step.key == null) Component.empty() else build() ?: Component.empty())
        }
    }

    /**
     * 发一段现成的组件（[ActionBarSource.ALERT] 同值重发靠 [force]）。
     *
     * @param key 去重标识，默认就是组件本身（组件是值对象，同文案即同内容）
     */
    fun tellComponent(
        player: Player,
        source: ActionBarSource,
        component: Component,
        key: Any = component,
        force: Boolean = false,
    ) {
        val step = arbiter(player).offer(source, key, now(), force)
        when (step) {
            ActionBarArbiter.Step.Idle -> Unit
            is ActionBarArbiter.Step.Send ->
                send(player, if (step.key == null) Component.empty() else component)
        }
    }

    /**
     * 发一条**模板**（MiniMessage 或 `§` 颜色码，自动识别），`{name}` 占位符就地替换。
     *
     * @param force 同值也重发：错误原因用它，避免"同一个失败连续两次、第二次没有任何反馈"
     */
    fun tell(
        player: Player,
        source: ActionBarSource,
        template: String,
        vararg placeholders: Pair<String, String>,
        force: Boolean = false,
    ) {
        val component = MuText.render(template, *placeholders)
        tellComponent(player, source, component, key = component, force = force)
    }

    /**
     * 发一条**可热重载**的文案：`key` 是 [MuText] 的完全限定键（如 `actionbar.error`、
     * `arm.extract_from`），改完 messages 章节文件重载即生效。
     *
     * @param force 同值也重发（错误原因用）
     * @param fallback 键不存在时的兜底；默认把键名本身甩出去，便于发现漏配
     */
    fun tellKey(
        player: Player,
        source: ActionBarSource,
        key: String,
        vararg placeholders: Pair<String, String>,
        force: Boolean = false,
        fallback: String = key,
    ) {
        val text = MuText.lineOr(key, fallback, *placeholders)
        tellComponent(player, source, MuText.componentOf(text), key = text, force = force)
    }

    /**
     * 失败播报的便捷入口：走 [ActionBarSource.ALERT]（最高优先 + 同值重发）。
     *
     * 用 `actionbar.error` 模板（`操作失败：{reason}`），错误原因不会被任何节流吞掉。
     */
    fun reject(player: Player, reason: String) {
        tellKey(player, ActionBarSource.ALERT, "actionbar.error", "reason" to reason, force = true)
    }

    // ---------------------------------------------------------------- 清除 / 状态

    /**
     * 按来源清除。
     *
     * 只有当前持有者清除才会真的发空包：箭头在机械臂反馈显示期间调用本方法不会擦掉它。
     */
    fun release(player: Player, source: ActionBarSource) {
        val step = arbiter(player).release(source, now())
        when (step) {
            ActionBarArbiter.Step.Idle -> Unit
            is ActionBarArbiter.Step.Send -> send(player, Component.empty())
        }
    }

    /** 忘掉状态但**不发**空包（换世界 / 死亡 / 停用）。 */
    fun forget(player: Player) {
        arbiters[player.uniqueId]?.forget()
    }

    /**
     * 只忘掉某个来源的状态（不发包）。
     *
     * 指针箭头切换显示通道时用它：内容标识没变、渲染出的字符变了，必须重发一次；
     * 但不能把正在显示的操作反馈一起忘掉（那会让指针下一条 offer 顶掉它）。
     */
    fun forget(player: Player, source: ActionBarSource) {
        arbiters[player.uniqueId]?.forget(source)
    }

    /** 屏幕上当前的内容是否由 [source] 提供（ticker 用它回填"现在有没有显示"）。 */
    fun showing(player: Player, source: ActionBarSource): Boolean =
        arbiters[player.uniqueId]?.isShowing(source) == true

    // ---------------------------------------------------------------- 生命周期事件

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        // 连接已断，屏幕内容随客户端消失：不发包，只丢状态
        arbiters.remove(event.player.uniqueId)
    }

    @EventHandler
    fun onChangedWorld(event: PlayerChangedWorldEvent) {
        // 换世界/换维度：客户端那一行已随场景重建消失，忘掉即可（下一次会重新发）
        forget(event.player)
    }

    // ---------------------------------------------------------------- 内部

    private fun arbiter(player: Player): ActionBarArbiter =
        arbiters.computeIfAbsent(player.uniqueId) { ActionBarArbiter() }

    /** 20 tick/秒的单调时钟（见类注释）。 */
    private fun now(): Long = System.currentTimeMillis() / MILLIS_PER_TICK

    private fun send(player: Player, component: Component) {
        runCatching { player.sendActionBar(component) }
    }

    /** 1 tick = 50 ms。 */
    private const val MILLIS_PER_TICK = 50L
}
