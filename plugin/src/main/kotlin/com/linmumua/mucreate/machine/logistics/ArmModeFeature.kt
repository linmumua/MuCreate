package com.linmumua.mucreate.machine.logistics

import com.fentai.arcmenu.api.ArcMenuApi
import com.fentai.arcmenu.api.ArcMenuHistoryPolicy
import com.fentai.arcmenu.api.ArcMenuMenuException
import com.fentai.arcmenu.api.ArcMenuMenuRegistration
import com.fentai.arcmenu.api.ArcMenuOpenOutcome
import com.fentai.arcmenu.api.ArcMenuPointerButton
import com.fentai.arcmenu.api.ArcMenuPointerMode
import com.fentai.arcmenu.api.ArcMenuRegionContext
import com.fentai.arcmenu.api.ArcMenuRegionResult
import com.fentai.arcmenu.api.ArcMenuRegistration
import com.fentai.arcmenu.api.ArcMenuSessionClosedEvent
import com.fentai.arcmenu.api.ArcMenuStateScope
import com.linmumua.mucreate.message.ActionBarOut
import com.linmumua.mucreate.message.ActionBarSource
import com.linmumua.mucreate.message.MuText
import com.linmumua.mucreate.valuebox.menuIdFor
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 机械臂「分配方法」界面。
 *
 * ## 这是哪个方块
 *
 * 截图那块「分配方法 / 轮询调度 / 松开右键以确认」是 **机械臂（mechanical_arm）** 的数值框，
 * 不是机械手（deployer）。依据见 [ArmMode] 的类注释：文案 key `create.logistics.when_multiple_outputs_available`
 * 只被 `ArmBlockEntity`（机械臂）与 `BrassTunnelBlockEntity`（黄铜隧道）使用，而截图里金盘上的刻印字形是
 * `AllIcons.I_ARM_ROUND_ROBIN`（弯箭头 + 右下小方框），黄铜隧道对应的是「三口并列」形状，两者不同；
 * 机械臂这块框由 `ArmBlockEntity.SelectionModeValueBox`（`CenteredSideValueBoxTransform`，贴水平侧面）绘制。
 *
 * ## 两条实现路径
 *
 * 1. **Dialog（主路径，见 [ArmModeDialogPanel]）**：Paper 原生 GUI 窗口，贴图走 CE 位图字形
 *    （`create:armmode` 字体，PNG 由 `tools/bake_armmode_font.py` 从 `arcmenu/images/armmode/` 烘出）。
 *    三维模式各一个按钮，点一下立刻写回并关闭。
 * 2. **ArcMenu（回退路径，见 [ArmModeMath] / [ArmModePanel]）**：原世界内画布面板，视觉一比一复刻原版。
 *    服务端没有 `showDialog`、或 Dialog 构建 / 下发失败时走这条 —— 用户明确要求保留回退，
 *    否则一旦 Dialog 在某个端上不工作，面板就彻底打不开了。
 *
 * ## 交互
 *
 * - 空手右键机械臂 → 打开面板（Dialog，失败则 ArcMenu）；
 * - Dialog：点某个模式按钮 → 写进 [LogisticsStore] 并让 [ArmCycle] 立刻按新模式选点，面板关闭；
 * - ArcMenu：左键点面板 → 切到下一个模式（界面即时刷新，未写回）；右键点面板 → 确认写回；
 * - ESC / 关闭 → 不改存档。
 *
 * @author linmumua
 */
object ArmModeFeature : Listener {

    @Volatile
    private var api: ArcMenuApi? = null

    @Volatile
    private var owner: Plugin? = null

    private val sessions = ConcurrentHashMap<UUID, Session>()

    private val menuRegistrations = ConcurrentHashMap<UUID, ArcMenuMenuRegistration>()

    private val regionRegistrations = ConcurrentHashMap<UUID, ArcMenuRegistration>()

    /** 被本界面临时切到 MOUSE 的玩家 → 打开前的模式（关闭时还原）。 */
    private val forcedPointerMode = ConcurrentHashMap<UUID, ArcMenuPointerMode>()

    fun install(plugin: Plugin) {
        owner = plugin
        org.bukkit.Bukkit.getPluginManager().registerEvents(this, plugin)
        ensureApi()
    }

    fun shutdown() {
        sessions.values.toList().forEach { it.dispose() }
        sessions.clear()
        releaseAll()
        api = null
    }

    private fun ensureApi(): ArcMenuApi? {
        api?.let { return it }
        val plugin = owner ?: return null
        val service = org.bukkit.Bukkit.getServicesManager().load(ArcMenuApi::class.java) ?: return null
        api = service
        plugin.logger.info("[armmode] 已取得 ArcMenuApi：机械臂分配方法面板可用（${ArmModeMath.APP_ID}）")
        return service
    }

    /**
     * 空手右键已登记的机械臂 → 打开面板。
     *
     * 先走 **Paper Dialog**（主路径）；Dialog 不可用 / 下发失败时退回 **ArcMenu** 世界内面板
     * （用户实测 Dialog 可能有问题，回退路径必须还在，否则面板彻底打不开）。
     *
     * @return true = 已接管这次右键
     */
    fun open(player: org.bukkit.entity.Player, pos: BPos): Boolean {
        val mode = LogisticsStore.armMode(pos) ?: return false
        if (openDialog(player, pos, mode)) return true
        return openArcMenu(player, pos)
    }

    // ---------------------------------------------------------------- Dialog 主路径

    /**
     * Dialog 主路径。返回 true 表示「已交给 Dialog 处理」，调用方不再走 ArcMenu。
     *
     * 线程：本方法由 `PlayerInteractEvent` 触发，已在玩家区域线程；构建 Dialog 是纯内存操作，
     * `showDialog` 只是发一个数据包；按钮回调由 Paper 在该玩家区域线程触发，
     * 所以回调里写 [LogisticsStore.setArmMode] 安全。
     */
    private fun openDialog(player: org.bukkit.entity.Player, pos: BPos, mode: ArmMode): Boolean {
        val plugin = owner ?: return false
        val dialog = runCatching {
            ArmModeDialogPanel.build(
                current = mode,
                onPick = { p, picked -> applyFromDialog(p, pos, mode, picked) },
                onClose = { p ->
                    plugin.logger.fine("[armmode] ${p.name} 关闭 Dialog（分配方法仍为 ${mode.name}）")
                },
            )
        }.onFailure {
            plugin.logger.warning("[armmode] 构建 Dialog 分配方法面板失败，回退 ArcMenu: ${it.message}")
        }.getOrNull() ?: return false

        if (!ArmModeDialogPanel.show(player, dialog)) {
            plugin.logger.warning("[armmode] 下发 Dialog 失败（服务端无 showDialog 实现），回退 ArcMenu 分配方法面板")
            return false
        }
        plugin.logger.info("[armmode] ${player.name} 打开 Dialog 分配方法面板（机械臂 ${pos.encode()} 当前 ${mode.name}）")
        return true
    }

    /**
     * 玩家点了某个模式按钮：写回登记表并立刻让状态机按新模式选点。
     *
     * 与 ArcMenu 路径的确认同语义：**模式没变就不写**（不刷存档、不打 info 日志）。
     * 面板点完由 `DialogAfterAction.CLOSE` 关闭，所以这里要给动作栏一句反馈，
     * 否则玩家看不出到底生效没有。
     */
    private fun applyFromDialog(
        player: org.bukkit.entity.Player,
        pos: BPos,
        opened: ArmMode,
        picked: ArmMode,
    ) {
        val plugin = owner ?: return
        if (!ArmModeDialogMath.isChanged(opened, picked)) {
            plugin.logger.fine("[armmode] ${player.name} 选了与当前相同的模式 ${picked.name}，不写回")
            return
        }
        // Dialog 是窗口，玩家可以点开之后走开再点按钮 —— 这里必须自己复核距离，
        // 与 ArcMenu 路径不同（那边的 session 绑在世界内面板上，人走远就关了）。
        val world = org.bukkit.Bukkit.getWorld(pos.world)
        if (world == null) {
            plugin.logger.fine("[armmode] ${player.name} 点选 ${picked.name} 时世界 ${pos.world} 未加载，不写回")
            return
        }
        if (!ArmModeDialogMath.withinReach(player.location.distanceSquared(pos.center(world)))) {
            plugin.logger.info(
                "[armmode] ${player.name} 离机械臂 ${pos.encode()} 太远（>${ArmModeDialogMath.MAX_APPLY_DISTANCE} 格），" +
                    "忽略 ${opened.name} → ${picked.name}",
            )
            return
        }
        val ok = LogisticsStore.setArmMode(pos, picked)
        toast(player, picked)
        plugin.logger.info(
            "[armmode] ${player.name} 机械臂 ${pos.encode()} 分配方法 ${opened.name} → ${picked.name}（写入=$ok）"
        )
    }

    /**
     * 反馈「分配方法已生效」。
     *
     * 走统一动作栏出口的 [ActionBarSource.OPERATION]（而不是直接 `sendActionBar`）：
     * 直接发会被指向箭头的高速状态机当成"内容又变了"覆盖或清屏 —— 玩家看不到自己刚点了什么。
     * OPERATION 有 60 tick 寿命，到期自动让位回常驻内容。
     */
    private fun toast(player: org.bukkit.entity.Player, mode: ArmMode) {
        ActionBarOut.tell(
            player,
            ActionBarSource.OPERATION,
            MuText.line("actionbar.prefix.ok") + ArmModeDialogMath.toast(mode),
        )
    }

    // ---------------------------------------------------------------- ArcMenu 回退路径

    private fun openArcMenu(player: org.bukkit.entity.Player, pos: BPos): Boolean {
        val mode = LogisticsStore.armMode(pos) ?: return false
        val a = ensureApi() ?: return false
        val plugin = owner ?: return false
        val uid = player.uniqueId
        sessions[uid]?.dispose()
        switchToMouse(a, player)
        val reg = ensureRegistration(a, plugin, player) ?: return false
        if (!reg.isRegistered) return false
        val session = Session(plugin, a, player, pos, mode)
        sessions[uid] = session
        val ok = session.open()
        if (!ok) {
            sessions.remove(uid)
            session.dispose()
        }
        return ok
    }

    /** 面板固定屏幕位置需要 MOUSE 指针模式（与调值面板同口径）。 */
    private fun switchToMouse(a: ArcMenuApi, player: org.bukkit.entity.Player) {
        if (forcedPointerMode.containsKey(player.uniqueId)) return
        val current = runCatching { a.pointerMode(player) }.getOrNull() ?: return
        if (current == ArcMenuPointerMode.MOUSE) return
        if (runCatching { a.setPointerMode(player, ArcMenuPointerMode.MOUSE) }.getOrDefault(false)) {
            forcedPointerMode[player.uniqueId] = current
        }
    }

    private fun restorePointerMode(player: org.bukkit.entity.Player) {
        val previous = forcedPointerMode.remove(player.uniqueId) ?: return
        runCatching { api?.setPointerMode(player, previous) }
        runCatching { com.linmumua.mucreate.hover.HoverTicker.resyncHud(player) }
    }

    private fun ensureRegistration(a: ArcMenuApi, plugin: Plugin, player: org.bukkit.entity.Player): ArcMenuMenuRegistration? {
        val uid = player.uniqueId
        menuRegistrations[uid]?.takeIf { it.isRegistered }?.let { return it }
        val menuId = menuIdFor(ArmModeMath.APP_ID, uid)
        val reg = try {
            a.menus().register(plugin, menuId, ArmModePanel.menuYaml(), ArmModePanel.animationsYaml())
        } catch (error: ArcMenuMenuException) {
            plugin.logger.warning("[armmode] 注册菜单 $menuId 失败: ${error.problems.joinToString("; ")}")
            return null
        } catch (error: RuntimeException) {
            plugin.logger.warning("[armmode] 注册菜单 $menuId 失败（${error.javaClass.simpleName}）: ${error.message}")
            return null
        }
        menuRegistrations[uid] = reg
        regionRegistrations.remove(uid)?.let { runCatching { it.unregister() } }
        runCatching {
            a.menus().registerRegionHandler(plugin, menuId, ArmModeMath.REGION_ID) { ctx ->
                sessions[ctx.player.uniqueId]?.handleRegion(ctx) ?: ArcMenuRegionResult.CONTINUE_YAML
            }
        }.onFailure { plugin.logger.warning("[armmode] 注册点击区域失败: ${it.message}") }
            .getOrNull()?.let { regionRegistrations[uid] = it }
        return reg
    }

    private fun releaseRegistration(uid: UUID) {
        menuRegistrations.remove(uid)?.let { runCatching { it.unregister() } }
        regionRegistrations.remove(uid)?.let { runCatching { it.unregister() } }
    }

    private fun releaseAll() {
        menuRegistrations.keys.toList().forEach { releaseRegistration(it) }
    }

    /**
     * ArcMenu 重新注册服务（reload）后换的是新 API 实例：清掉缓存与旧注册，下一次右键重新绑定。
     * 不做这一步的话，`/arcmenu reload` 之后本界面会拿着失效实例静默打不开。
     */
    @EventHandler
    fun onServiceRegister(event: org.bukkit.event.server.ServiceRegisterEvent) {
        if (event.provider.service != ArcMenuApi::class.java) return
        api = null
        ensureApi()
    }

    @EventHandler
    fun onServiceUnregister(event: org.bukkit.event.server.ServiceUnregisterEvent) {
        if (event.provider.service != ArcMenuApi::class.java) return
        api = null
        releaseAll()
    }

    @EventHandler
    fun onSessionClosed(event: ArcMenuSessionClosedEvent) {        val session = sessions[event.player.uniqueId] ?: return
        if (event.session.id != session.menuId) return
        if (session.token != null && event.session.token != session.token) return
        // 确认（右键）会先写回再 close；这里只负责清理，不再写回。
        session.dispose()
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        sessions.remove(event.player.uniqueId)?.dispose()
        restorePointerMode(event.player)
        releaseRegistration(event.player.uniqueId)
    }

    /** 一次面板会话（一个玩家 + 一个机械臂）。 */
    private class Session(
        private val plugin: Plugin,
        private val api: ArcMenuApi,
        private val player: org.bukkit.entity.Player,
        private val pos: BPos,
        private val opened: ArmMode,
    ) {
        val menuId = menuIdFor(ArmModeMath.APP_ID, player.uniqueId)

        /** 界面预览值（右键确认前不写存档）。 */
        private var pending: ArmMode = opened

        @Volatile
        var token: UUID? = null

        private var disposed = false

        private val createdAt: Long = System.currentTimeMillis()

        fun open(): Boolean {
            applyMetas()
            val request = runCatching {
                api.menus().open(
                    plugin, player, menuId, emptyList<String>(), ArcMenuHistoryPolicy.PUSH,
                    java.util.function.Consumer<ArcMenuOpenOutcome> { outcome ->
                        if (outcome.kind == com.fentai.arcmenu.api.ArcMenuOpenOutcomeKind.OPENED) {
                            token = outcome.session?.token
                        } else {
                            plugin.logger.fine("[armmode] ${player.name} 打开菜单结果 ${outcome.kind}（${outcome.reason}）")
                            if (outcome.kind != com.fentai.arcmenu.api.ArcMenuOpenOutcomeKind.ROUTE_HANDLED) dispose()
                        }
                    },
                )
            }.onFailure { plugin.logger.warning("[armmode] 打开菜单 $menuId 异常: ${it.message}") }.getOrNull()
            if (request == null || !request.isAccepted) {
                plugin.logger.warning("[armmode] ${player.name} 菜单 $menuId 打开请求未被接受")
                return false
            }
            return true
        }

        fun handleRegion(ctx: ArcMenuRegionContext): ArcMenuRegionResult {
            if (disposed || ctx.player.uniqueId != player.uniqueId) return ArcMenuRegionResult.CONTINUE_YAML
            val action = ArmModeMath.classifyClick(
                left = ctx.button == ArcMenuPointerButton.LEFT,
                right = ctx.button == ArcMenuPointerButton.RIGHT,
                sinceOpenMillis = System.currentTimeMillis() - createdAt,
            )
            when (action) {
                ArmModeMath.Click.NEXT -> {
                    pending = ArmModeMath.previewAfterClick(pending)
                    applyMetas()
                    refreshNodes()
                }
                ArmModeMath.Click.CONFIRM -> confirm()
                ArmModeMath.Click.IGNORE -> Unit
            }
            return ArcMenuRegionResult.CONTINUE_YAML
        }

        /** 「松开 / 右键 以确认」：写回登记表并立刻让状态机按新模式选点。 */
        private fun confirm() {
            if (pending != opened) {
                val ok = LogisticsStore.setArmMode(pos, pending)
                // 与 Dialog 路径同口径：面板立刻关闭，不给一句反馈玩家看不出生效没有
                ArmModeFeature.toast(player, pending)
                plugin.logger.info("[armmode] ${player.name} 机械臂 ${pos.encode()} 分配方法 ${opened.name} → ${pending.name}（写入=$ok）")
            }
            close()
        }

        private fun close() {
            runCatching { api.close(player) }
            dispose()
        }

        /**
         * 把「当前 / 下一个」字形与模式名写进会话 META。
         *
         * ArcMenu 的 `image` 节点 source 在注册期只接受固定 PNG 路径，运行期能原地改的只有 text 的
         * `{meta:...}`，所以盘内字形用 text + `arcmenu:images` 字体（与调值面板的旋钮同一套路）。
         */
        private fun applyMetas() {
            runCatching {
                val state = api.state()
                state.set(player, ArcMenuStateScope.META, ArmModeMath.META_CUR, glyphOf(pending))
                state.set(player, ArcMenuStateScope.META, ArmModeMath.META_NEXT, glyphOf(pending.next()))
                state.set(player, ArcMenuStateScope.META, ArmModeMath.META_NAME, ArmModeMath.labelOf(pending))
            }.onFailure { plugin.logger.fine("[armmode] 写界面 META 失败: ${it.message}") }
        }

        private fun refreshNodes() {
            runCatching {
                api.refresh(player, ArmModeMath.NODE_CUR_GLYPH)
                api.refresh(player, ArmModeMath.NODE_NEXT_GLYPH)
                api.refresh(player, ArmModeMath.NODE_VALUE)
            }
        }

        /** 取 ArcMenu 索引出的字形字符；图片未索引（没 `/arcmenu reload all`）时返回空串 = 不显示图标。 */
        private fun glyphOf(mode: ArmMode): String =
            runCatching { api.resources().image(mode.glyph)?.character }.getOrNull().orEmpty()

        fun dispose() {
            if (disposed) return
            disposed = true
            val state = runCatching { api.state() }.getOrNull()
            if (state != null) {
                runCatching { state.remove(player, ArcMenuStateScope.META, ArmModeMath.META_CUR) }
                runCatching { state.remove(player, ArcMenuStateScope.META, ArmModeMath.META_NEXT) }
                runCatching { state.remove(player, ArcMenuStateScope.META, ArmModeMath.META_NAME) }
            }
            restorePointerMode(player)
            sessions.remove(player.uniqueId, this)
        }
    }
}
