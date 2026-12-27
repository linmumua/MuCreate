package com.linmumua.mucreate.hud

import com.linmumua.mucreate.hover.GogglesGate
import com.linmumua.mucreate.hover.HoverGate
import com.linmumua.mucreate.hover.HoverText
import com.linmumua.mucreate.hover.LoreContent
import com.linmumua.mucreate.hover.LoreProvider
import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.FluidCollisionMode
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 贴图悬停面板（`hover.mode: texture`，**默认**）：把护目镜内容画成一整块**位图字体面板**——
 * 背景分段条 / 边框 / 图标都是资源包里的 PNG 字形，文字用默认字体，载体是透明 BossBar。
 *
 * 与 [HudShaderRenderer]（着色器方案）互斥：二者消费同一份 [LoreProvider] 内容与同一套射线 /
 * 护目镜 / 节流逻辑，只是把「标记色 + text.vsh 搬字形」换成「直接发位图字形 + 负空格排版」。
 *
 * ## 布局
 * 每个文字行 = 一条透明 BossBar（原版自上而下堆叠多条），行内：
 * `背景三联图` → `负空格回到行首` → `正文`（详见 [TexturePanelLayout.composeRows]）。所有行同宽，
 * 因此多条 BossBar 左右对齐拼成一整块面板。**面板只能出现在屏幕顶部 BossBar 区域**（无着色器
 * 无法把 BossBar 移到准心附近），这是如实限制，非 bug。
 *
 * ## 线程
 * 只发包、不生成实体，由 [com.linmumua.mucreate.hover.HoverTicker] 派发到玩家所在区域线程直接调用。
 *
 * @author linmumua
 */
class TextureHudRenderer(
    private val provider: LoreProvider,
    /** 某坐标所在连通网络的应力；null 表示无数据（不显示网络行）。 */
    private val stressOf: (world: String, x: Int, y: Int, z: Int) -> HudLore.Stress? = ::defaultStressOf,
) {
    /** 每个玩家当前挂着的 BossBar（顺序 = 行序：第 0 行在最上）。 */
    private val bars = ConcurrentHashMap<UUID, MutableList<BossBar>>()

    /** 每个玩家上一次射线命中的目标方块键；用于判定「目标是否变化」。 */
    private val lastKey = ConcurrentHashMap<UUID, String>()

    /** 每个玩家自上次重算文本以来经过的 tick 数；目标不变时用它节流。 */
    private val refreshTicks = ConcurrentHashMap<UUID, Int>()

    /** 每 tick 调用（由 HoverTicker 派发到玩家区域线程）。射线每 tick 做，文本重算与发包被节流。 */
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
        val offsetX = runCatching { com.linmumua.mucreate.MuCreateSettings.hud.textureOffsetX }.getOrDefault(0)
        val rows = buildRows(content!!, stress)
        val titles = TexturePanelLayout.composeRows(rows, offsetX)
            .map { MiniMessage.miniMessage().deserialize(it) }
        sync(player, titles)
    }

    /**
     * 把 [LoreContent] + 网络应力整理成行。文字仍是既有文案（[HoverText] / [HudLore] 常量），
     * 只有标题行带护目镜位图图标（[TexturePanelLayout.headerRow] 的 leadingIcon）；**
     * 转速 / 应力 / 正常 / 过载等其余行不再带任何前缀 / 后缀图标**。
     *
     * 声明为 `internal` 以便单测直接核对行结构与行宽（不依赖 Bukkit / 玩家状态）。
     */
    internal fun buildRows(content: LoreContent, stress: HudLore.Stress?): List<TexturePanelLayout.RowInput> {
        val mm = MiniMessage.miniMessage()
        fun measured(textMini: String): Int {
            val plain = runCatching { PlainTextComponentSerializer.plainText().serialize(mm.deserialize(textMini)) }
                .getOrDefault("")
            return TexturePanelLayout.textWidth(plain)
        }
        fun row(textMini: String, lead: Char?, trail: Char?) =
            TexturePanelLayout.RowInput(textMini, measured(textMini), lead, trail)

        val out = ArrayList<TexturePanelLayout.RowInput>()
        val caption = content.caption
            ?.takeIf { it.isNotBlank() }
            ?.let { HoverText.get("header.caption", "name" to it) }
            ?: ""
        // 标题行：前缀图标改成护目镜位图字形（走 headerRow 的 leadingIcon，渲染在 hoverpanel 字体段内），
        // 正文不再带齿轮 `⚙`。只有 hover.mode: texture 才能显示位图，shader 模式回落到齿轮兜底。
        val headerText = HoverText.get(
            "header.line",
            "icon" to "",
            "title" to content.title,
            "caption" to caption,
        )
        out += TexturePanelLayout.headerRow(headerText, measured(headerText))
        // 数据行只保留正文，不再加前缀图标（转速 / 应力等）。
        for (line in content.lines) {
            out += row(line, null, null)
        }
        if (stress != null && !content.placeholder) {
            val text = HudLore.NETWORK_LINE
                .replace("{demand}", HoverText.format(stress.demandSU))
                .replace("{capacity}", HoverText.format(stress.capacitySU))
                .replace("{status}", if (stress.overloaded) HudLore.STATUS_OVERLOADED else HudLore.STATUS_OK)
            // 网络行同样只保留正文，不再加应力前缀与正常 / 过载后缀图标。
            out += row(text, null, null)
        }
        return out.take(TexturePanelLayout.MAX_ROWS)
    }

    /** 目标丢失 / 不可见时清掉面板与节流状态；已经清过就不重复调用 hideBossBar。 */
    private fun dismiss(player: Player) {
        val id = player.uniqueId
        val had = bars.containsKey(id) || lastKey.containsKey(id)
        lastKey.remove(id)
        refreshTicks.remove(id)
        if (had) clear(player)
    }

    /** 让玩家身上的 BossBar 与 [titles] 一致：多退少补，名称变了才更新（内容不变不重发）。 */
    private fun sync(player: Player, titles: List<Component>) {
        val list = bars[player.uniqueId]
        if (titles.isEmpty()) {
            if (list != null) clear(player)
            return
        }
        val current = list ?: ArrayList<BossBar>().also { bars[player.uniqueId] = it }
        if (current.size != titles.size) {
            current.forEach { runCatching { player.hideBossBar(it) } }
            current.clear()
            for (t in titles) {
                // 进度固定 0、轨道贴图已被资源包透明化：即便贴图没加载成功也只露出空槽。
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
