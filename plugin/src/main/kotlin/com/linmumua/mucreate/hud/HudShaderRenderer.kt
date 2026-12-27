package com.linmumua.mucreate.hud

import com.linmumua.mucreate.hover.GogglesGate
import com.linmumua.mucreate.hover.HoverGate
import com.linmumua.mucreate.hover.LoreProvider
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import org.bukkit.FluidCollisionMode
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 着色器悬停面板（`hover.mode: shader`）：把 lore 编码成若干条透明 BossBar 标题，
 * 由资源包 `text.vsh` 把字形搬到准心右下并画背景 / 边框（编码见 [HudEncoding]）。
 *
 * 只发包、不生成实体，所以可以在玩家所属区域线程直接调用（由 HoverTicker 派发）。
 * 射线每 tick 都做（感知准星移动），但文本重算按 [REFRESH_INTERVAL_TICKS] 节流：
 * 目标方块变了立即重算，没变则每 N tick 重算一次；`sync` 只在标题真正变化时才 `name(...)` 发包。
 *
 * @author linmumua
 */
class HudShaderRenderer(
    private val provider: LoreProvider,
    /** 某坐标所在连通网络的应力；null 表示无数据（不显示网络行）。 */
    private val stressOf: (world: String, x: Int, y: Int, z: Int) -> HudLore.Stress? = ::defaultStressOf,
) {
    /** 每个玩家当前挂着的 BossBar（顺序 = 绘制顺序：边框在前、文字在后）。 */
    private val bars = ConcurrentHashMap<UUID, MutableList<BossBar>>()

    /** 每个玩家上一次射线命中的目标方块键；用于判定「目标是否变化」。 */
    private val lastKey = ConcurrentHashMap<UUID, String>()

    /** 每个玩家自上次重算文本以来经过的 tick 数；目标不变时用它节流。 */
    private val refreshTicks = ConcurrentHashMap<UUID, Int>()

    /**
     * 每 tick 调用（由 HoverTicker 派发到玩家区域线程）。
     *
     * 射线检测每 tick 都做（否则无法感知准星移动），但**文本重算与发包被节流**：
     * - 目标方块变了 → 立即重算并刷新；
     * - 目标没变 → 每 [REFRESH_INTERVAL_TICKS] tick 才重算一次（应力 / 转速变化靠它反映）；
     * - 其余 tick 直接返回，不动已挂的 BossBar（避免每 tick 反序列化 + 逐条 name() 发包）。
     * `sync` 内部仍只在标题组件真正变化时才 `name(...)`。
     */
    fun tick(player: Player) {
        if (!GogglesGate.worn(player)) { dismiss(player); return }
        val eye = player.eyeLocation
        val hit = player.world.rayTraceBlocks(eye, eye.direction, MAX_DISTANCE, FluidCollisionMode.NEVER, true)
        val block = hit?.hitBlock ?: run { dismiss(player); return }
        val world = player.world.name
        val content = provider.lookup(world, block.x, block.y, block.z)
        if (!HoverGate.visible(true, content)) { dismiss(player); return }

        val id = player.uniqueId
        val key = "$world:${block.x}:${block.y}:${block.z}"
        val changed = key != lastKey[id]
        val due = changed || (refreshTicks[id] ?: 0) + 1 >= REFRESH_INTERVAL_TICKS
        if (!due) {
            refreshTicks[id] = (refreshTicks[id] ?: 0) + 1
            return
        }
        lastKey[id] = key
        refreshTicks[id] = 0

        val stress = runCatching { stressOf(world, block.x, block.y, block.z) }.getOrNull()
        val mini = HudLore.compose(content!!, stress)
        val rows = HudEncoding.rowsOf(MiniMessage.miniMessage().deserialize(mini))
        val titles = if (HudEncoding.fits(rows)) HudEncoding.titles(rows).map { it.component } else emptyList()
        sync(player, titles)
    }

    /** 目标丢失 / 不可见时清掉面板与节流状态；已经清过就不重复调用 hideBossBar。 */
    private fun dismiss(player: Player) {
        val id = player.uniqueId
        val had = bars.containsKey(id) || lastKey.containsKey(id)
        lastKey.remove(id)
        refreshTicks.remove(id)
        if (had) clear(player)
    }

    /** 让玩家身上的 BossBar 与 [titles] 一致：多退少补，名称变了才更新。 */
    private fun sync(player: Player, titles: List<Component>) {
        val list = bars[player.uniqueId]
        if (titles.isEmpty()) {
            if (list != null) clear(player)
            return
        }
        val current = list ?: ArrayList<BossBar>().also { bars[player.uniqueId] = it }
        // 条数变了就整组重建：BossBar 按加入顺序绘制，只追加/移除尾部会打乱"边框在文字之下"的顺序
        if (current.size != titles.size) {
            current.forEach { runCatching { player.hideBossBar(it) } }
            current.clear()
            for (t in titles) {
                val bar = BossBar.bossBar(t, 0f, BossBar.Color.WHITE, BossBar.Overlay.PROGRESS)
                current += bar
                runCatching { player.showBossBar(bar) }
            }
            return
        }
        for ((i, t) in titles.withIndex()) {
            val bar = current[i]
            if (bar.name() != t) bar.name(t)
        }
    }

    fun clear(player: Player) {
        lastKey.remove(player.uniqueId)
        refreshTicks.remove(player.uniqueId)
        bars.remove(player.uniqueId)?.forEach { runCatching { player.hideBossBar(it) } }
    }

    /**
     * 强制重发：丢弃该玩家当前缓存的 BossBar 并隐藏，清掉节流状态，让下一次 [tick] 从头重建并重新
     * `showBossBar`。
     *
     * 为什么需要：BossBar 一旦被外部（例如 ArcMenu 打开调值面板时临时切 MOUSE：相机 + 隐形马、菜单系统
     * 接管画面）从客户端移除，本渲染器的 `bars` 缓存仍以为它还挂着，于是后续 `sync` 只会 `name(...)`、
     * 不再 `showBossBar` → 悬停面板「打开过面板后就不回来了」。会话结束调用本方法即恢复。
     */
    fun resync(player: Player) {
        val id = player.uniqueId
        bars.remove(id)?.forEach { runCatching { player.hideBossBar(it) } }
        lastKey.remove(id)
        refreshTicks.remove(id)
    }

    fun clearAll(online: Collection<Player>) {
        online.forEach { clear(it) }
        bars.clear()
        lastKey.clear()
        refreshTicks.clear()
    }

    companion object {
        const val MAX_DISTANCE = 12.0

        /** 目标不变时重算文本的节流间隔（tick）。目标变化时不受此限、立即重算。 */
        const val REFRESH_INTERVAL_TICKS = 5
    }
}

private fun defaultStressOf(world: String, x: Int, y: Int, z: Int): HudLore.Stress? {
    val registry = runCatching { com.linmumua.mucreate.MuCreatePlugin.registry }.getOrNull() ?: return null
    val s = registry.networkStressAt(world, x, y, z) ?: return null
    return HudLore.Stress(s.demandSU, s.capacitySU)
}
