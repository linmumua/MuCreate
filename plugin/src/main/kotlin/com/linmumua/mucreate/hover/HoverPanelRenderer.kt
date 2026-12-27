package com.linmumua.mucreate.hover

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import org.bukkit.Bukkit
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.entity.TextDisplay
import org.bukkit.util.Transformation
import org.bukkit.util.RayTraceResult
import org.joml.Vector3f
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 服务端可实现的悬停面板：用 [TextDisplay] 做世界空间浮空面板。
 *
 * 为什么不是着色器：服务端无法创建 shader，也无法向 shader 传 uniform（见 docs/06 §0）。
 * 本类是把同一套 `LoreContent` + `HoverAnimator` + [PanelAnchor] 逻辑
 * 落到"服务端能真正跑起来"的渲染后端上——先让效果可用，客户端 Mod 到位后换渲染器即可。
 *
 * ## 渲染后端：只有发包虚拟实体
 *
 * 面板实体**只走** [VirtualDisplay]（纯客户端实体，服务端世界里没有它）。
 * 发包后端不可用时面板不显示（记一次 warning），**不再回退真实 [TextDisplay]** ——
 * 按「本插件展示范围零真实 Display」的要求，宁可看不见也不把实体数加回去。
 *
 * **文本渲染路径完全不变**：面板内容是一段普通 MiniMessage（默认字体、无自定义 font 标签、
 * 无标记字形），客户端只按实体类型 `text_display` + 同一批元数据字段渲染，
 * 与实体是发包来的还是世界里的没有关系。这里**不涉及** `ScreenPointer` 的
 * `rendertype_text.vsh` / 标记字形方案 —— 那条链路走的是 ActionBar，与 TextDisplay 无关。
 *
 * Folia 兼容：虚拟实体分支的写入是纯内存操作（发包由 `VirtualEntityHub` 派发到玩家区域线程），
 * 不需要区域调度；[position] / [remove] 里仍保留的 [RegionDispatcher] 调用只是为了与
 * 其它模块的派发口径一致（虚拟实体侧在区域线程上执行同样安全）。
 *
 * @author linmumua
 */
class HoverPanelRenderer(
    /** 着色器面板（hud/HudShaderRenderer）复用同一份内容来源，因此对外可读。 */
    val provider: LoreProvider,
) {

    /**
     * 面板实体的最小写入面：真实 [TextDisplay] 与虚拟 [VirtualDisplay] 各一份实现。
     *
     * 二者在协议上是**同一个实体类型**、同一批元数据字段，差别只在"怎么写"，
     * 所以把这层差异收敛在这里，[tick] / [position] / [remove] 不必分叉。
     */
    private interface PanelHandle {

        /**
         * 面板位置副本。
         *
         * 单独维护而不是读真实实体：Folia 下读 `display.location` 是跨区读，会抛异常被吞掉，
         * 表现是实体没删掉、永久泄漏（与 `PlacementGuide.ArrowHandle` 同一口径）。
         */
        val location: org.bukkit.Location

        fun setText(text: Component)

        fun moveTo(target: org.bukkit.Location)

        fun setTransformation(transformation: Transformation)

        fun remove()
    }

    /** 发包虚拟实体后端；位置副本由 [VirtualDisplay] 自己维护。 */
    private class VirtualPanel(private val display: VirtualDisplay) : PanelHandle {

        override val location: org.bukkit.Location get() = display.location

        override fun setText(text: Component) {
            display.text = text
        }

        override fun moveTo(target: org.bukkit.Location) {
            display.teleport(target)
        }

        override fun setTransformation(transformation: Transformation) {
            display.transformation = transformation
        }

        override fun remove() {
            display.remove()
        }
    }

    /** 每个玩家当前的面板实体。 */
    private val panels = ConcurrentHashMap<UUID, PanelHandle>()

    /** 每个玩家的动画状态。 */
    private val animators = ConcurrentHashMap<UUID, HoverAnimator>()

    /** 每个玩家当前指向的目标键，用于判定"内容是否变化"。 */
    private val currentKey = ConcurrentHashMap<UUID, String>()

    /** 每个玩家自上次刷新文本以来经过的 tick 数，用于「目标不变、转速变化」时的节流刷新。 */
    private val refreshTicks = ConcurrentHashMap<UUID, Int>()

    private val log get() = MuCreatePlugin.plugin.logger

    /** 每 tick 调用（由调度器驱动）。必须在玩家所属区域线程上调用（读玩家装备/位置）。 */
    fun tick(player: Player) {
        val loc = player.location
        val world = player.world

        // 护目镜门槛：只有头部装备护目镜时才去射线检测 / 渲染面板。
        // 头盔槽只能在玩家所属区域线程读——本方法已由 HoverTicker 派发到该线程，沿用同一上下文，不新开线程。
        val worn = GogglesGate.worn(player)

        var block: org.bukkit.block.Block? = null
        var content: LoreContent? = null
        var key: String? = null
        if (worn) {
            val eye = player.eyeLocation
            // 射线检测：最大 12 格，忽略液体，只取方块
            val hit: RayTraceResult? = world.rayTraceBlocks(
                eye, eye.direction, MAX_DISTANCE,
                org.bukkit.FluidCollisionMode.NEVER, true,
            )
            block = hit?.hitBlock
            content = block?.let { provider.lookup(world.name, it.x, it.y, it.z) }
            key = block?.let { "${world.name}:${it.x}:${it.y}:${it.z}" }
        }

        val prevKey = currentKey[player.uniqueId]

        val animator = animators.computeIfAbsent(player.uniqueId) { HoverAnimator() }

        // 可见性决策收敛在 HoverGate：没戴护目镜 或 无内容（未命中/无参数件）→ 一律不显示
        if (!HoverGate.visible(worn, content)) {
            // 未命中 / 未戴护目镜 / 内容为空：走淡出（与命中同一条路径，不在代码里分叉）
            if (prevKey != null) {
                currentKey.remove(player.uniqueId)
                animator.toHidden()
            }
            // 目标消失时清掉刷新计数，避免残留
            refreshTicks.remove(player.uniqueId)
        } else {
            if (key != prevKey) {
                currentKey[player.uniqueId] = key!!
                animator.toShown()
                // 目标变了才重建文本，避免每帧刷新
                updateText(player, content!!)
                refreshTicks[player.uniqueId] = 0
            } else if (dueRefresh(player.uniqueId)) {
                // 目标没变，但转速 / 应力可能已变：按 REFRESH_INTERVAL_TICKS 节流刷新文本。
                // content 是本 tick 现算的（含最新转速），直接复用，不必重新查一次
                updateText(player, content!!)
            }
        }

        animator.tick(0.05f)   // 20tps 固定步长

        if (animator.visible) {
            val dist = block?.let {
                player.location.distance(
                    org.bukkit.Location(world, it.x + 0.5, it.y + 0.5, it.z + 0.5),
                )
            } ?: 0.0
            val flip = block?.let {
                PanelAnchor.shouldFlip(it.x, it.z, loc.x, loc.z, loc.yaw)
            } ?: false
            position(player, block, loc.yaw, dist, flip, animator)
        } else {
            remove(player)
        }
    }

    /**
     * 是否到了刷新文本的节流点：目标不变时每 [REFRESH_INTERVAL_TICKS] tick 刷新一次，
     * 让「转速 / 应力」变化能反映到面板上，又不会每 tick 重建一次组件。
     */
    private fun dueRefresh(id: UUID): Boolean {
        val next = (refreshTicks[id] ?: 0) + 1
        return if (next >= REFRESH_INTERVAL_TICKS) {
            refreshTicks[id] = 0
            true
        } else {
            refreshTicks[id] = next
            false
        }
    }

    private fun updateText(player: Player, content: LoreContent) {
        // Create 护目镜风格：整面板是一段 MiniMessage（标题行 + 数据行 / 占位块），一次反序列化渲染。
        //
        // 先反序列化、再建实体：虚拟实体在 attach 时**立刻**下发全量元数据，文本必须在那时就已经
        // 写在实体上；否则首帧是一帧空面板（真实实体靠随后的 setText 补，虚拟实体要等下一 tick
        // 的差量包，会出现一次可感知的"面板先空一帧"）。反序列化失败时什么都不建 ——
        // 与原来"实体建出来但没有文本"相比只是少一个不可见的空实体。
        val component = runCatching {
            MiniMessage.miniMessage().deserialize(HoverText.compose(content))
        }.getOrNull() ?: return
        val panel = panels.getOrPut(player.uniqueId) { spawnPanel(player, component) ?: return }
        panel.setText(component)
    }

    /**
     * 生成面板实体。
     *
     * 唯一路径是发包虚拟实体；后端不可用时**明确失败**（记一次 warning，返回 `null`），
     * 不再回退真实 [TextDisplay]（本插件展示范围已改为零真实 Display）。
     */
    private fun spawnPanel(player: Player, text: Component): PanelHandle? {
        val world = player.world
        val loc = player.location
        if (!VirtualEntityHub.requireAvailable("hover-panel")) return null
        val virtual = runCatching {
            VirtualDisplay.text(world, loc, text) {
                billboard = Display.Billboard.CENTER
                seeThrough = true
                shadowed = false
                backgroundColor = org.bukkit.Color.fromARGB(0, 20, 10, 30)
                alignment = TextDisplay.TextAlignment.LEFT
                lineWidth = 220
                viewRange = 0.6f
                // 迁移前这个实体**没有** isVisibleByDefault = false，即对所有在可见距离内的玩家可见。
                // 这里显式写出来（默认值本来就是 All），避免被误读成"只对本人可见"。
                visibleToAll()
                label = "hover-panel:${player.name}"
            }
        }.getOrNull()
        if (virtual == null) {
            log.warning("[hover] 悬停面板发包实体创建失败，本次不显示：${VirtualEntityHub.unavailableReason ?: "未知"}")
            return null
        }
        return VirtualPanel(virtual)
    }

    private fun position(
        player: Player,
        block: org.bukkit.block.Block?,
        yaw: Float,
        distance: Double,
        flip: Boolean,
        animator: HoverAnimator,
    ) {
        if (block == null) return
        val point = PanelAnchor.solve(block.x, block.y, block.z, yaw, distance, flip)
        val panel = panels[player.uniqueId] ?: return
        val world = player.world
        val target = org.bukkit.Location(world, point.x, point.y, point.z)
        RegionDispatcher.runAtSmart(MuCreatePlugin.plugin, target) {
            runCatching {
                panel.moveTo(target)
                // 缩放与位移：淡入时略小、略低，做出"浮起"感
                val s = PanelAnchor.scaleFor(distance) * (0.92f + 0.08f * animator.alpha)
                panel.setTransformation(
                    Transformation(
                        Vector3f(0f, animator.offsetY * 0.01f, 0f),
                        org.joml.Quaternionf(),
                        Vector3f(s.toFloat(), s.toFloat(), s.toFloat()),
                        org.joml.Quaternionf(),
                    ),
                )
            }
        }
    }

    private fun remove(player: Player) {
        panels.remove(player.uniqueId)?.let { panel ->
            // 用面板自己维护的坐标派发（见 [PanelHandle.location]）：不能读真实实体位置
            val loc = panel.location
            RegionDispatcher.runAtSmart(MuCreatePlugin.plugin, loc) {
                runCatching { panel.remove() }
            }
        }
    }

    /** 玩家退出时清理，避免残留实体。 */
    fun clear(player: Player) {
        currentKey.remove(player.uniqueId)
        animators.remove(player.uniqueId)
        refreshTicks.remove(player.uniqueId)
        remove(player)
    }

    fun clearAll() {
        Bukkit.getOnlinePlayers().forEach { clear(it) }
        panels.clear()
        animators.clear()
        currentKey.clear()
        refreshTicks.clear()
    }

    companion object {
        /** 射线最大距离（格）。 */
        const val MAX_DISTANCE = 12.0

        /** 目标不变时刷新转速 / 应力文本的节流间隔（tick）。 */
        const val REFRESH_INTERVAL_TICKS = 10
    }
}
