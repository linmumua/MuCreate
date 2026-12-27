package com.linmumua.mucreate.hover

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import org.bukkit.Bukkit
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.scheduler.BukkitTask

/**
 * 悬停面板的驱动层：每 tick 对每个玩家做一次指向检测。
 *
 * 为什么每 tick 而不是事件驱动：指向对象随准星实时变化，
 * 没有"准星进入某个方块"这类事件可用，只能轮询射线检测。
 * 但**内容与纹理仍然是事件驱动**——只有目标键变化时才重建文本（见 HoverPanelRenderer.tick）。
 *
 * Folia 兼容：全局任务只负责遍历玩家，实体的读写都派发到玩家所在区域线程。
 *
 * @author linmumua
 */
class HoverTicker(
    private val renderer: HoverPanelRenderer,
    /** 放置引导：与面板共用同一套射线轮询（准星指向没有对应事件，只能轮询）。可为 null 表示不启用。 */
    private val guide: com.linmumua.mucreate.placement.PlacementGuide? = null,
) : Listener {

    private var task: Any? = null

    fun start() {
        if (task != null) return
        active = this
        val plugin = MuCreatePlugin.plugin
        // 两套调度器返回的是不同接口（ScheduledTask / BukkitTask），统一用 Any? 持有
        task = if (RegionDispatcher.isFolia) {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ ->
                tickAll()
            }, 1L, 1L)
        } else {
            Bukkit.getScheduler().runTaskTimer(plugin, Runnable { tickAll() }, 1L, 1L)
        }
        plugin.logger.info(
            "[hover] 悬停面板已启用（每 tick 射线检测，folia=${RegionDispatcher.isFolia}）"
        )
        // 启动时把 hover.shader.* 写进 CE 的 text.vsh 常量块（此后只在 config reload 时再写）
        applyHudShader()
    }

    /** 着色器面板（hover.mode: shader）。 */
    private val shaderRenderer = com.linmumua.mucreate.hud.HudShaderRenderer(renderer.provider)

    /** 贴图面板（hover.mode: texture，默认）。与实体 / 着色器面板三选一，见 [tickAll]。 */
    private val textureRenderer = com.linmumua.mucreate.hud.TextureHudRenderer(renderer.provider)

    /** 上一次写进 text.vsh 的配置；配置变化后不同就重写常量块。 */
    @Volatile
    private var appliedHud: com.linmumua.mucreate.hud.HudSettings? = null

    /** 上一次生效的面板模式；只在**模式变化**那一次清理另一侧面板，避免每 tick 反复 clear。 */
    @Volatile
    private var lastMode: com.linmumua.mucreate.hud.HudSettings.Mode? = null

    /**
     * 把 `hover.shader.*` 写进 CE 资源目录的 `text.vsh`（常量块）。
     *
     * **只在启动与配置热重载时调用一次**，不再每 tick 检查：每 tick 写盘既浪费，也可能让
     * CraftEngine 在打包时读到写了一半的文件。启动由 [start] 调用；`/mucreate config reload`
     * 之后需要主类再调一次（接入点见汇报）。
     */
    fun applyHudShader() {
        val hud = com.linmumua.mucreate.MuCreateSettings.hud
        if (hud == appliedHud) return
        appliedHud = hud
        // 着色器已从资源包移除（会让 26.3 客户端整包加载失败），只有显式选 shader 模式才去写
        if (hud.mode != com.linmumua.mucreate.hud.HudSettings.Mode.SHADER) return
        val plugin = MuCreatePlugin.plugin
        runCatching {
            com.linmumua.mucreate.hud.HudShaderWriter.apply(plugin.dataFolder.parentFile, hud, plugin.logger)
        }
    }

    private fun tickAll() {
        val mode = com.linmumua.mucreate.MuCreateSettings.hud.mode
        val modeChanged = mode != lastMode
        lastMode = mode
        for (player in Bukkit.getOnlinePlayers()) {
            // 玩家实体只能在所属区域线程上读
            RegionDispatcher.runAtSmart(MuCreatePlugin.plugin, player.location) {
                // 只在**模式切换的那一 tick** 清理「当前模式以外」的两套面板，避免热重载换模式后留残影；
                // 平时不再每 tick 去 clear 其它模式（那是无谓的对实体/发包操作）。
                if (modeChanged) {
                    if (mode != com.linmumua.mucreate.hud.HudSettings.Mode.SHADER) shaderRenderer.clear(player)
                    if (mode != com.linmumua.mucreate.hud.HudSettings.Mode.TEXTURE) textureRenderer.clear(player)
                    if (mode != com.linmumua.mucreate.hud.HudSettings.Mode.ENTITY) renderer.clear(player)
                }
                // 当前模式只驱动自己那一侧
                when (mode) {
                    com.linmumua.mucreate.hud.HudSettings.Mode.SHADER ->
                        runCatching { shaderRenderer.tick(player) }
                            .onFailure { MuCreatePlugin.plugin.logger.warning("[hud] tick 异常: ${it.message}") }
                    com.linmumua.mucreate.hud.HudSettings.Mode.TEXTURE ->
                        runCatching { textureRenderer.tick(player) }
                            .onFailure { MuCreatePlugin.plugin.logger.warning("[hud] texture tick 异常: ${it.message}") }
                    com.linmumua.mucreate.hud.HudSettings.Mode.ENTITY ->
                        runCatching { renderer.tick(player) }
                            .onFailure { MuCreatePlugin.plugin.logger.warning("[hover] tick 异常: ${it.message}") }
                }
                guide?.let { g ->
                    runCatching { g.tick(player) }
                        .onFailure { MuCreatePlugin.plugin.logger.warning("[guide] tick 异常: ${it.message}") }
                }
                // 数值框：同一轮射线派发、同一区域线程（不护目镜门槛，原版也不需要）
                runCatching { com.linmumua.mucreate.valuebox.ValueBoxFeature.renderer.tick(player) }
                    .onFailure { MuCreatePlugin.plugin.logger.warning("[valuebox] tick 异常: ${it.message}") }
            }
        }
    }

    fun stop() {
        runCatching {
            when (val t = task) {
                is org.bukkit.scheduler.BukkitTask -> t.cancel()
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> t.cancel()
                else -> Unit
            }
        }
        task = null
        if (active === this) active = null
        renderer.clearAll()
        shaderRenderer.clearAll(Bukkit.getOnlinePlayers())
        textureRenderer.clearAll(Bukkit.getOnlinePlayers())
        guide?.shutdown()
    }

    /** 让着色器悬停 HUD 重新下发 BossBar（供调值面板会话结束后恢复 HUD，见 [com.linmumua.mucreate.valuebox.ValueBoxFeature]）。 */
    fun resyncHud(player: org.bukkit.entity.Player) {
        runCatching { shaderRenderer.resync(player) }
    }

    companion object {
        @Volatile
        private var active: HoverTicker? = null

        /**
         * 静态入口：让当前 HoverTicker 实例对 [player] 重发着色器 HUD（无实例时安全忽略）。
         * 由 `ValueBoxFeature` 在调值会话关闭、还原指针模式后调用，修复「打开过调值面板后护目镜着色器面板不回来」。
         */
        fun resyncHud(player: org.bukkit.entity.Player) {
            active?.resyncHud(player)
        }
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        renderer.clear(event.player)
        shaderRenderer.clear(event.player)
        textureRenderer.clear(event.player)
        guide?.clear(event.player)
        com.linmumua.mucreate.valuebox.ValueBoxFeature.renderer.clear(event.player)
    }
}
