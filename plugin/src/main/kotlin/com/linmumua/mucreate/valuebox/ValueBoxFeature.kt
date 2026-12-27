package com.linmumua.mucreate.valuebox

import com.fentai.arcmenu.api.ArcMenuApi
import com.fentai.arcmenu.api.ArcMenuHistoryPolicy
import com.fentai.arcmenu.api.ArcMenuMenuException
import com.fentai.arcmenu.api.ArcMenuMenuRegistration
import com.fentai.arcmenu.api.ArcMenuOpenOutcome
import com.fentai.arcmenu.api.ArcMenuOpenOutcomeKind
import com.fentai.arcmenu.api.ArcMenuPointerButton
import com.fentai.arcmenu.api.ArcMenuPointerMode
import com.fentai.arcmenu.api.ArcMenuRegionContext
import com.fentai.arcmenu.api.ArcMenuRegionResult
import com.fentai.arcmenu.api.ArcMenuRegistration
import com.fentai.arcmenu.api.ArcMenuSessionClosedEvent
import com.fentai.arcmenu.api.ArcMenuStateScope
import com.linmumua.mucreate.MuCreatePlugin
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import org.bukkit.Bukkit
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.plugin.Plugin

/**
 * 数值框入口：显示（[ValueBoxRenderer]，由 HoverTicker 驱动）+ 调值（ArcMenu **代码注册菜单** + [ValueBoxPanel]）。
 *
 * 交互：对准槽右键 → 打开 ArcMenu 菜单 `mucreate:valuebox/<玩家UUID>`，屏幕上固定出现一块调值面板。
 * 应用内：左键「抓取」后移动指针连续改值，再左键「确认」写回转速并触发传动网重算；抓取中右键取消并恢复原值。
 *
 * ## 为什么用「代码注册菜单」而不是「托管应用 + spawnPrivate」（上一轮根因修复）
 *
 * 旧实现把面板画在 [com.fentai.arcmenu.api.ArcMenuSurface] 上一块按开屏瞬间的视线方向临时生成的世界平面上，
 * 面板屏幕落点会跟着「玩家站哪、朝哪、俯仰多少、离马达多远」漂移。改成代码注册的 ArcMenu 菜单 YAML 后，
 * 菜单由 ArcMenu 按画布 / 屏幕平面渲染，配合 MOUSE 指针模式（视野固定），面板钉在固定屏幕位置。
 *
 * ## 本轮：给所有「静默退出路径」补日志（排查「右键什么都不出现、日志里没有任何 [valuebox] 行」）
 *
 * 反编译 ArcMenu-3.4.2 后核对（见 [decideOutcomeAction]/[decideDuplicateOpen]/[isValidMenuId] 与类注释）：
 * - `ArcMenuOpenOutcomeKind` 共 9 个取值：OPENED / ROUTE_HANDLED / REJECTED / SUPERSEDED / CANCELLED /
 *   TIMED_OUT / PLAYER_LEFT / OWNER_DISABLED / ERROR。旧 [onOutcome] 只处理 OPENED / ERROR，
 *   其余 7 种（如 REJECTED / SUPERSEDED）**静默吞掉**，既不写日志也不清理会话 —— 正是「什么都不出现且无日志」的
 *   一大来源（open 请求被接受后才异步回调 outcome，若回调的是 REJECTED 而旧码不处理，就什么都不发生）。
 * - 菜单 id 必须符合 `namespace:path`（反编译 `com.fentai.arcmenu.paper.wZ.o`：`Registered menus must use
 *   namespace:path, such as myaddon:shop`，且会先 trim + 小写再匹配）。本插件用 `mucreate:valuebox/<uuid>`，合法。
 * - `menuId` 重复注册会抛 `Menu <id> is already registered by <plugin>`；若旧会话未释放又重开，re-register 会失败。
 * - open 有区域线程守卫（`com.fentai.arcmenu.paper.jB`：`ArcMenu entity operations require the owning
 *   player/region thread`），本 `PlayerInteractEvent` 在玩家区域线程触发，满足要求。
 * - PUSH 历史策略在「当前没有会话」时只是跳过入栈、不会拒绝打开（反编译 `eR.L` 的 case 1：`var30 == null` 直接 break）。
 *
 * 因此本轮把「happy path / 每个失败 kind / 每个提前 return」全部补上 info/warning：再次右键后应能直接从日志
 * 看到卡在哪一步（aimedSlot=null / 重复打开 IGNORE / 注册失败 / open 被拒 / outcome=REJECTED 等）。
 *
 * @author linmumua
 */
object ValueBoxFeature : Listener {

    /** 应用/菜单命名空间前缀；每玩家的菜单 id 为 `[APP_ID]/<uuid>`。 */
    const val APP_ID = "mucreate:valuebox"

    /** 重复打开的宽限期（毫秒）。 */
    private const val OPEN_GRACE_MS = 1500L

    val renderer = ValueBoxRenderer()

    @Volatile
    private var api: ArcMenuApi? = null

    /** 绑定标记（本版本不再 registerApplication；有值即代表曾成功取得过 API）。 */
    @Volatile
    private var handle: Any? = null

    @Volatile
    private var owner: Plugin? = null

    private val bindLock = Any()

    /** 每个玩家当前的调值会话（防重复打开 + 关闭清理）。 */
    private val sessions = java.util.concurrent.ConcurrentHashMap<java.util.UUID, PanelSession>()

    /** 已在运行的调值会话玩家集合（供 [decideDuplicateOpen] 判定）。 */
    private val openPlayers: MutableSet<java.util.UUID> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<java.util.UUID, Boolean>())

    private val openedAt: MutableMap<java.util.UUID, Long> = java.util.concurrent.ConcurrentHashMap()

    /** 被本应用临时切到 MOUSE 的玩家 → 打开前的原始模式（关闭时还原）。 */
    private val forcedPointerMode: MutableMap<java.util.UUID, ArcMenuPointerMode> =
        java.util.concurrent.ConcurrentHashMap()

    /**
     * 每玩家的菜单注册缓存（**打开一次、复用多次**）。
     *
     * 菜单定义与具体数值无关（值/滑块走会话 META），menuId 又是按玩家固定的，所以同一个玩家只需
     * `menus().register()` 一次；之后每次右键打开直接对该已注册菜单 `open`，不必重新序列化 / 解析 / 注册。
     * 直到玩家退服、插件关闭或 ArcMenu 换实例（reload）才 `unregister`。
     */
    private val menuRegistrations = java.util.concurrent.ConcurrentHashMap<java.util.UUID, ArcMenuMenuRegistration>()

    /** 每玩家的点击区域注册缓存（只注册一次；回调动态派发到「当前」会话，避免复用后指向旧会话）。 */
    private val regionRegistrations = java.util.concurrent.ConcurrentHashMap<java.util.UUID, ArcMenuRegistration>()

    fun install(plugin: Plugin) {
        owner = plugin
        ValueBoxStore.load(plugin)
        Bukkit.getPluginManager().registerEvents(this, plugin)
        val bound = runCatching { ensureApi() }
            .onFailure { plugin.logger.warning("[valuebox] 初始化 ArcMenu 调值菜单异常（不影响启停，降级为只显示）: ${it.message}") }
            .getOrNull()
        if (bound == null) {
            plugin.logger.info("[valuebox] ArcMenu 尚未启用或注册失败：数值框当前只显示；待其注册服务后再补绑调值菜单")
        }
    }

    private fun ensureApi(): ArcMenuApi? = synchronized(bindLock) {
        val plugin = owner
        val current = if (plugin == null) null else Bukkit.getServicesManager().load(ArcMenuApi::class.java)
        when (decideApiBind(plugin != null, current, api, handle != null)) {
            ApiBindAction.NO_OWNER, ApiBindAction.NO_SERVICE -> null
            ApiBindAction.REUSE -> current
            ApiBindAction.REGISTER -> register(current!!, plugin!!)
            ApiBindAction.REBIND -> {
                handle = null
                api = null
                // 旧 API 实例的注册全部失效（reload 换了实现），先释放本地缓存
                releaseAllRegistrations()
                plugin!!.logger.info("[valuebox] 检测到 ArcMenuApi 实例已更换，重新绑定 $APP_ID")
                register(current!!, plugin)
            }
        }
    }

    /**
     * 缓存 ArcMenuApi（不再 registerApplication —— 调值面板改成「按需代码注册菜单」）。
     * 菜单注册改成「每玩家注册一次、复用多次」（见 [ensureRegistration]），只有 ArcMenu 换实例时整体释放。
     */
    private fun register(a: ArcMenuApi, plugin: Plugin): ArcMenuApi? {
        api = a
        handle = Any()
        plugin.logger.info("[valuebox] 已取得 ArcMenuApi：调值面板改用代码注册菜单渲染（$APP_ID）")
        return a
    }

    /**
     * 保证该玩家的调值菜单已注册，返回其注册句柄（**复用**：已有且仍注册则直接返回，不再解析/注册）。
     *
     * 菜单定义与数值无关、menuId 按玩家固定，所以每个玩家只注册一次；点击区域也只注册一次，
     * 回调动态派发到 `sessions[uid]`（当前会话），复用后不会指向旧会话。
     *
     * @return 注册句柄；失败（id 非法 / 解析异常）返回 null。
     */
    private fun ensureRegistration(a: ArcMenuApi, plugin: Plugin, player: org.bukkit.entity.Player): ArcMenuMenuRegistration? {
        val uid = player.uniqueId
        menuRegistrations[uid]?.let { existing ->
            if (decideRegistrationReuse(existingPresent = true, existingRegistered = existing.isRegistered) == RegistrationReuse.REUSE) {
                return existing
            }
        }
        val menuId = menuIdFor(APP_ID, uid)
        if (!isValidMenuId(menuId)) {
            plugin.logger.warning("[valuebox] ${player.name} 菜单 id '$menuId' 不符合 ArcMenu 的 namespace:path 规则，跳过注册")
            return null
        }
        val menu = ValueBoxPanel.menuYaml()
        val animations = ValueBoxPanel.animationsYaml()
        val reg = try {
            a.menus().register(plugin, menuId, menu, animations)
        } catch (error: ArcMenuMenuException) {
            plugin.logger.warning("[valuebox] 注册菜单 $menuId 失败（ArcMenuMenuException）: ${error.problems.joinToString("; ")}")
            return null
        } catch (error: RuntimeException) {
            plugin.logger.warning("[valuebox] 注册菜单 $menuId 失败（${error.javaClass.simpleName}）: ${error.message}")
            return null
        }
        menuRegistrations[uid] = reg
        // 点击区域只注册一次：回调按当前会话派发，避免复用注册后仍指向旧会话（旧会话已 dispose）。
        regionRegistrations.remove(uid)?.let { runCatching { it.unregister() } }
        val regionReg = runCatching {
            a.menus().registerRegionHandler(plugin, menuId, ValueBoxMenuMath.REGION_ID) { ctx ->
                sessions[ctx.player.uniqueId]?.handleRegion(ctx) ?: ArcMenuRegionResult.CONTINUE_YAML
            }
        }.onFailure {
            plugin.logger.warning("[valuebox] 注册点击区域 ${ValueBoxMenuMath.REGION_ID} 失败: ${it.message}")
        }.getOrNull()
        if (regionReg != null) regionRegistrations[uid] = regionReg
        plugin.logger.info("[valuebox] ${player.name} 已注册调值菜单 $menuId（每玩家仅一次，之后打开复用）")
        return reg
    }

    /** 释放某玩家的菜单 + 点击区域注册（退服 / 关闭 / ArcMenu 换实例时调用）。 */
    private fun releaseRegistration(uid: java.util.UUID) {
        menuRegistrations.remove(uid)?.let { runCatching { it.unregister() } }
        regionRegistrations.remove(uid)?.let { runCatching { it.unregister() } }
    }

    /** 释放全部注册（关闭插件 / ArcMenu 换实例时调用）。 */
    private fun releaseAllRegistrations() {
        menuRegistrations.keys.toList().forEach { releaseRegistration(it) }
    }

    @EventHandler
    fun onServiceRegister(event: org.bukkit.event.server.ServiceRegisterEvent) {
        if (event.provider.service != ArcMenuApi::class.java) return
        ensureApi()
    }

    @EventHandler
    fun onServiceUnregister(event: org.bukkit.event.server.ServiceUnregisterEvent) {
        if (event.provider.service != ArcMenuApi::class.java) return
        synchronized(bindLock) {
            handle = null
            api = null
        }
        // ArcMenu 卸载：其名下注册已失效，清掉本地缓存，待重新注册。
        releaseAllRegistrations()
    }

    @EventHandler
    fun onServerLoad(event: org.bukkit.event.server.ServerLoadEvent) {
        if (ensureApi() == null) owner?.logger?.warning("[valuebox] 服务器已加载完仍未取得 ArcMenuApi 服务：数值框只显示，无法调值")
    }

    fun shutdown() {
        sessions.values.toList().forEach { it.dispose() }
        sessions.clear()
        releaseAllRegistrations()
        synchronized(bindLock) {
            handle = null
            api = null
        }
        renderer.clearAll()
        ValueBoxStore.save()
    }

    /** 对准槽右键：打开调值菜单。取消事件，避免同时触发方块交互。 */
    @EventHandler(priority = EventPriority.LOW)
    fun onInteract(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.hand != EquipmentSlot.HAND) return
        val player = event.player
        val uid = player.uniqueId

        // ---- 路径 1：aimedSlot 为 null（旧代码在此静默 return，是「什么都不出现、无日志」的头号嫌疑）----
        val target = renderer.aimedSlot(player)
        if (target == null) {
            logAimedNull(player, event)
            return
        }
        event.isCancelled = true

        // ---- 路径 2：Dialog 主路径（Paper 原生滑杆）----
        // 先试 Dialog：它不依赖 ArcMenuApi（ArcMenu 未装/未就绪时也能调值），且不需要注册期路径校验。
        if (tryOpenDialog(player, target)) return

        val a = ensureApi() ?: run {
            MuCreatePlugin.plugin.logger.warning("[valuebox] ${player.name} 右键数值框（${target.machine} @${target.x},${target.y},${target.z}）：未取得 ArcMenuApi，无法打开调值界面")
            return
        }
        val plugin = owner ?: run {
            MuCreatePlugin.plugin.logger.warning("[valuebox] ${player.name} 右键数值框：owner 插件实例为空，无法打开")
            return
        }
        MuCreatePlugin.plugin.logger.info(
            "[valuebox] ${player.name} 命中数值框（machine=${target.machine} side=${target.side} @${target.x},${target.y},${target.z}），准备打开调值面板"
        )

        val now = System.currentTimeMillis()
        val activeNow = runCatching { a.sessions().current(player)?.id }.getOrNull()
            ?.let { if (it.startsWith(APP_ID)) APP_ID else it }
        val decision = decideDuplicateOpen(
            alreadyOpen = openPlayers.contains(uid),
            activeNow = activeNow,
            appId = APP_ID,
            sinceOpenedMillis = openedAt[uid] ?: 0L,
            nowMillis = now,
            graceMillis = OPEN_GRACE_MS,
        )
        when (decision) {
            DuplicateOpenAction.IGNORE -> {
                val since = openedAt[uid]
                MuCreatePlugin.plugin.logger.info(
                    "[valuebox] ${player.name} 忽略重复打开（已存在会话 active=$activeNow，" +
                        "距上次 ${if (since != null) now - since else -1}ms < 宽限 $OPEN_GRACE_MS ms）"
                )
                return
            }
            DuplicateOpenAction.CLEAR_STALE_AND_OPEN -> {
                MuCreatePlugin.plugin.logger.info(
                    "[valuebox] ${player.name} 清理残留会话后重开（active=$activeNow，openPlayers 残留已超过宽限期）"
                )
                // 关键：先把旧会话 dispose，释放它的菜单注册，否则再次 register 同一 id 会抛 "already registered"。
                sessions.remove(uid)?.dispose()
                openPlayers.remove(uid)
                openedAt.remove(uid)
            }
            DuplicateOpenAction.OPEN -> Unit
        }

        // 兜底：若 map 里仍残留同 UUID 的旧会话（例如状态不一致），先 dispose 旧会话再开新的。
        // 注意：注册改为「每玩家复用」（见 ensureRegistration），dispose() 不再解注册，所以这里不会破坏复用；
        // 旧会话的 ArcMenu 会话会因新 open（PUSH 历史）被顶替，其关闭事件随后由 token 校验忽略（不会误关新会话）。
        sessions[uid]?.dispose()

        // 打开前把指针模式切到 MOUSE（除非已是 MOUSE）：MOUSE 固定视野 + 画本地光标，面板才会钉在固定屏幕位置。
        val currentMode = runCatching { a.pointerMode(player) }.getOrNull()
        if (decidePointerModeSwitch(currentMode?.name) == PointerModeSwitch.FORCE_MOUSE && currentMode != null) {
            val switched = runCatching { a.setPointerMode(player, ArcMenuPointerMode.MOUSE) }.getOrDefault(false)
            if (switched) {
                forcedPointerMode[player.uniqueId] = currentMode
                MuCreatePlugin.plugin.logger.info("[valuebox] ${player.name} 指针模式 ${currentMode.name} → MOUSE（打开期间固定视野）")
            } else {
                MuCreatePlugin.plugin.logger.warning("[valuebox] ${player.name} 无法切换到 MOUSE 指针模式，面板可能仍随视角漂移")
            }
        }
        openPlayers.add(uid)
        openedAt[uid] = now
        val session = PanelSession(plugin, a, player, target)
        sessions[uid] = session
        val ok = session.open()
        MuCreatePlugin.plugin.logger.info("[valuebox] ${player.name} 调值会话 open() 返回 $ok（menuId=${session.menuId}）")
        if (!ok) {
            sessions.remove(uid)
            session.dispose()
        }
    }

    /**
     * Dialog 主路径：用 Paper 原生 `NumberRangeDialogInput`（游戏内滑杆）调转速。
     *
     * 返回 true 表示「已交给 Dialog 处理」，[onInteract] 不再走 ArcMenu。
     * 返回 false 表示当前环境不支持 Dialog（老版本 Paper / 无 adventure dialog 包 / 构建异常），
     * 调用方继续走 ArcMenu 降级路径 —— **ArcMenu 那套完整保留，不作废**。
     *
     * 线程：本方法由 `PlayerInteractEvent` 触发，已在玩家区域线程；回调（确认/取消）
     * 同样由 Paper 在该玩家区域线程触发，因此回调里写 `ValueBoxStore` 与重算传动网都安全。
     */
    private fun tryOpenDialog(player: org.bukkit.entity.Player, target: ValueBoxRenderer.Target): Boolean {
        if (!ValueBoxDialogMath.isDialogSupported(ValueBoxDialogMath::classPresent)) {
            MuCreatePlugin.plugin.logger.fine("[valuebox] 当前服务端不支持 Paper Dialog，回退 ArcMenu 调值面板")
            return false
        }
        val value = ValueBoxStore.get(target.world, target.x, target.y, target.z)
        val dialog = runCatching {
            ValueBoxDialogPanel.build(
                value = value,
                icon = resolvePanelIcon(target),
                onApply = { p, newValue -> applyFromDialog(p, target, value, newValue) },
                onCancel = { p ->
                    MuCreatePlugin.plugin.logger.info("[valuebox] ${p.name} Dialog 调值取消（保持 $value）")
                },
            )
        }.onFailure {
            MuCreatePlugin.plugin.logger.warning("[valuebox] 构建 Dialog 调值面板失败，回退 ArcMenu: ${it.message}")
        }.getOrNull() ?: return false

        val shown = runCatching { ValueBoxDialogPanel.show(player, dialog) }.getOrDefault(false)
        if (!shown) {
            MuCreatePlugin.plugin.logger.warning("[valuebox] 下发 Dialog 失败（服务端无 showDialog 实现），回退 ArcMenu 调值面板")
            return false
        }

        MuCreatePlugin.plugin.logger.info(
            "[valuebox] ${player.name} 打开 Dialog 调值面板（machine=${target.machine} " +
                "@${target.x},${target.y},${target.z} 当前值=$value）"
        )
        return true
    }

    /**
     * 确认 Dialog 调值：写回存储 + 重算传动网。
     *
     * 与 ArcMenu 路径的 `PanelSession.confirm()` 保持同一语义：
     * - 值没变 → 不写、不重算（避免无意义的全网重算）；
     * - 创造马达改的是**源转速** → 必须 `recomputeGearNetwork`，否则转速改了齿轮不跟。
     */
    private fun applyFromDialog(
        player: org.bukkit.entity.Player,
        target: ValueBoxRenderer.Target,
        oldValue: Int,
        newValue: Int,
    ) {
        if (!ValueBoxDialogMath.isChanged(oldValue, newValue)) {
            MuCreatePlugin.plugin.logger.info("[valuebox] ${player.name} Dialog 确认但数值未变（$oldValue），跳过重算")
            return
        }
        ValueBoxStore.set(target.world, target.x, target.y, target.z, newValue)
        MuCreatePlugin.plugin.logger.info(
            "[valuebox] ${player.name} Dialog 确认调值 $oldValue → $newValue（${target.machine} " +
                "@${target.x},${target.y},${target.z}）"
        )
        if (target.machine == ValueBoxMath.Machine.CREATIVE_MOTOR) {
            runCatching { MuCreatePlugin.registry.recomputeGearNetwork(target.world) }
                .onFailure { MuCreatePlugin.plugin.logger.warning("[valuebox] 重算传动网失败: ${it.message}") }
        }
    }

    /**
     * Dialog 面板图标：取该机器的 **CE 自定义物品**（模型指向 CE 托管材质）。
     *
     * 取不到（CE 未就绪 / 物品 id 改名）时返回 null —— Dialog 会省略图标 body，
     * 滑杆与按钮不受影响，不影响调值。
     *
     * 注意 CE 的 `Key` 是 `net.momirealms.craftengine.core.util.Key`，不是 adventure 的 Key
     * （与 [com.linmumua.mucreate.gear.OverSpeedDemolition] 等处同一写法）。
     */
    private fun resolvePanelIcon(target: ValueBoxRenderer.Target): org.bukkit.inventory.ItemStack? =
        runCatching {
            net.momirealms.craftengine.bukkit.api.CraftEngineItems
                .byId(net.momirealms.craftengine.core.util.Key.of("create", target.machine.ceId))
                ?.buildBukkitItem()
        }.getOrNull()

    /** 路径 1 的日志：区分「右键的确是调值机器方块但槽检测没命中（可疑）」与「右键的是无关方块（正常，降噪）」。 */
    private fun logAimedNull(player: org.bukkit.entity.Player, event: PlayerInteractEvent) {
        val clicked = event.clickedBlock
        val placed = clicked?.let { b ->
            runCatching { MuCreatePlugin.registry.gearAt(b.world.name, b.x, b.y, b.z) }.getOrNull()
        }
        val logger = MuCreatePlugin.plugin.logger
        val isValueBoxMachine = placed != null &&
            (placed.type == com.linmumua.mucreate.gear.GearType.CREATIVE_MOTOR ||
                placed.type == com.linmumua.mucreate.gear.GearType.ROTATION_SPEED_CONTROLLER)
        if (clicked != null && isValueBoxMachine) {
            // 只有「右键的确实是带数值框的机器（马达/调速器）」却没命中槽时才算可疑，避免右键普通齿轮也刷屏。
            // 带上瞄准面：放宽到整面命中之后，剩下的 null 基本都是「点在无槽的面」（出轴面 / 脚座面 /
            // 横放马达的底面 / 调速器上下两面），不打面名就没法在日志里区分是哪种。
            logger.warning(
                "[valuebox] ${player.name} 右键了调值机器方块 ${clicked.x},${clicked.y},${clicked.z}" +
                    "（type=${placed!!.type}，瞄准面=${event.blockFace}）但 renderer.aimedSlot=null：" +
                    "该面没有数值槽（出轴面 / 脚座面 / 调速器上下两面），本次不会打开调值面板"
            )
        } else if (clicked != null) {
            logger.fine("[valuebox] ${player.name} 右键非调值方块 ${clicked.x},${clicked.y},${clicked.z}，忽略")
        } else {
            logger.fine("[valuebox] ${player.name} aimedSlot=null 且 clickedBlock=null，忽略")
        }
    }

    @EventHandler
    fun onSessionClosed(event: ArcMenuSessionClosedEvent) {
        val session = sessions[event.player.uniqueId] ?: return
        if (event.session.id != session.menuId) return
        // 关键：menuId 是按玩家固定的，同一玩家先后多次打开会有多个 ArcMenu 会话共享同一 id。
        // 若某次「被后续打开顶替」的旧会话迟到的关闭事件到来，按 id 匹配会误关**当前**会话
        // （表现为「打开即关」）。用每会话唯一的 token 精确比对：token 不符的关闭事件直接忽略。
        if (decideSessionClose(session.sessionToken, event.session.token) == SessionCloseAction.IGNORE_STALE) {
            MuCreatePlugin.plugin.logger.fine(
                "[valuebox] ${event.player.name} 忽略旧会话关闭事件（session=${event.session.id}，" +
                    "token=${event.session.token} != 当前 ${session.sessionToken}）"
            )
            return
        }
        MuCreatePlugin.plugin.logger.info(
            "[valuebox] ${event.player.name} 调值会话被关闭（session=${event.session.id}，dirty=${session.dirty}）"
        )
        // 拖动中被外部关闭（退服 / 被别的菜单顶替）：已写入的预览值按确认处理，补一次重算。
        if (session.dirty) session.commit()
        session.dispose()
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        sessions[event.player.uniqueId]?.dispose()
        sessions.remove(event.player.uniqueId)
        openPlayers.remove(event.player.uniqueId)
        openedAt.remove(event.player.uniqueId)
        restorePointerMode(event.player)
        releaseRegistration(event.player.uniqueId)
        renderer.clear(event.player)
    }

    private fun restorePointerMode(player: org.bukkit.entity.Player) {
        val previous = forcedPointerMode.remove(player.uniqueId) ?: return
        runCatching { api?.setPointerMode(player, previous) }
        // 会话期间曾临时切到 MOUSE（ArcMenu 会生成相机 + 隐形马）。结束还原后，强制让着色器悬停 HUD
        // 重新下发 BossBar：BossBar 一旦被外部（换相机 / 菜单）从客户端移除，HudShaderRenderer 的缓存会
        // 误以为它还在而不再重发，导致「打开过调值面板后，护目镜着色器面板不回来」。这里重发一次即恢复。
        runCatching { com.linmumua.mucreate.hover.HoverTicker.resyncHud(player) }
    }

    /**
     * 一次调值会话：一个玩家的 ArcMenu 菜单 + 点击/拖动 + 会话 META 驱动的数值 / 滑块。
     *
     * 菜单 id = `[APP_ID]/<uuid>`，按玩家隔离。菜单定义与具体数值无关，只注册一次；数值与滑块位置都通过
     * 会话 META（`{meta:...}`）在渲染 / `api.refresh` 时解析。拖动只改写 META 并原地刷新对应节点，
     * **不再调用 `registration.update(...)`**，因此背景节点从打开到关闭保持不变、不会闪烁。
     */
    private class PanelSession(
        private val plugin: Plugin,
        private val api: ArcMenuApi,
        private val player: org.bukkit.entity.Player,
        private val target: ValueBoxRenderer.Target,
    ) {
        val menuId = menuIdFor(APP_ID, player.uniqueId)

        /** 打开时的值：取消时恢复到它。 */
        private val openedValue: Int =
            ValueBoxStore.get(target.world, target.x, target.y, target.z)

        var value: Int = openedValue
        var dirty: Boolean = false
        private var grabbing = false
        private var disposed = false
        /** 旋钮字形字符（运行时从 `api.resources().image(/valuebox/knob.png)` 取得；取不到则空 = 不显示旋钮）。 */
        private var knobGlyph: String = ValueBoxMenuMath.SLOT_BLANK
        /** 会话创建时刻：用于忽略打开面板那次右键被菜单重复收到（见 [ValueBoxMenuMath.OPEN_CLICK_GUARD_MS]）。 */
        private val createdAtMillis: Long = System.currentTimeMillis()

        /**
         * 本会话的 ArcMenu 会话 token（OPENED 时从 `outcome.session.token` 取得）。
         * 用于在 [onSessionClosed] 里精确区分「当前会话的关闭」与「被顶替的旧会话迟到的关闭」——
         * 同一玩家的多次打开共用同一 menuId，只能靠 token 区分，否则旧会话的关闭会误关新会话（打开即关）。
         */
        @Volatile
        var sessionToken: java.util.UUID? = null

        private var ticker: ScheduledTask? = null

        // ---------------------------------------------------------------- 生命周期

        fun open(): Boolean {
            if (!isValidMenuId(menuId)) {
                plugin.logger.warning("[valuebox] ${player.name} 菜单 id '$menuId' 不符合 ArcMenu 的 namespace:path 规则，跳过注册")
                return false
            }
            // 旋钮字形字符（取自 ArcMenu 索引，运行时 API；取不到则本次不显示旋钮，仅标题显示数值）。
            knobGlyph = resolveKnobGlyph()
            // 数值 / 滑块字形先写进会话 META —— 菜单定义本身与数值无关，只注册一次、打开到关闭不变。
            applyInitialMetas()
            // 复用每玩家注册（首开注册一次；之后直接复用，不再重新序列化/解析/注册整份菜单）。
            val reg = ensureRegistration(api, plugin, player) ?: return false
            val request = runCatching {
                api.menus().open(
                    plugin, player, menuId, emptyList<String>(), ArcMenuHistoryPolicy.PUSH,
                    java.util.function.Consumer<ArcMenuOpenOutcome> { outcome -> onOutcome(outcome) },
                )
            }.onFailure { plugin.logger.warning("[valuebox] 打开菜单 $menuId 异常: ${it.message}") }.getOrNull()
            if (request == null) {
                plugin.logger.warning("[valuebox] ${player.name} 菜单 $menuId 打开请求为 null（调用异常），本次放弃")
                return false
            }
            if (!request.isAccepted) {
                plugin.logger.warning("[valuebox] ${player.name} 菜单 $menuId 打开请求未被接受（requestId=${request.requestId}）")
                return false
            }
            plugin.logger.info("[valuebox] ${player.name} 已提交打开菜单 $menuId 请求（复用注册=${reg.isRegistered}，等待 outcome 回调）")
            startTicker()
            return true
        }

        private fun onOutcome(outcome: ArcMenuOpenOutcome) {
            if (disposed) {
                plugin.logger.fine("[valuebox] ${player.name} 菜单 $menuId outcome(${outcome.kind}) 到达但会话已释放，忽略")
                return
            }
            val action = decideOutcomeAction(outcome.kind.name)
            plugin.logger.info(
                "[valuebox] ${player.name} 菜单 $menuId 打开结果 kind=${outcome.kind} reason=${outcome.reason} " +
                    "hasSession=${outcome.session != null} action=$action"
            )
            when (action) {
                OutcomeAction.KEEP -> {
                    // OPENED：记下本次 ArcMenu 会话 token（供 onSessionClosed 精确匹配），数值/滑块来源已在
                    // open() 前写入会话 META；菜单定义与数值无关，这里无需再重建。
                    sessionToken = outcome.session?.token
                    plugin.logger.fine("[valuebox] ${player.name} 菜单 $menuId 已打开（token=$sessionToken，数值走会话 META，拖动不重建）")
                }
                OutcomeAction.CLEANUP -> {
                    // 非 OPENED 的所有 kind（REJECTED / SUPERSEDED / CANCELLED / TIMED_OUT / PLAYER_LEFT /
                    // OWNER_DISABLED / ROUTE_HANDLED / ERROR）都要记日志并清理，否则 openPlayers / 菜单注册会永久残留，
                    // 导致后续右键一直 IGNORE 或 register 抛 "already registered"。
                    plugin.logger.warning(
                        "[valuebox] ${player.name} 菜单 $menuId 未成功打开（kind=${outcome.kind}，reason=${outcome.reason}），清理会话与注册"
                    )
                    dispose()
                }
            }
        }

        private fun startTicker() {
            ticker = player.scheduler.runAtFixedRate(
                plugin,
                java.util.function.Consumer<ScheduledTask> { pollTick() },
                null,
                1L,
                1L,
            )
        }

        /** 抓取中每 tick 轮询指针画布坐标（菜单没有 onPointerMove）→ 换算数值 → 移动滑块。 */
        private fun pollTick() {
            if (disposed || !grabbing) return
            val p = runCatching { api.pointer(player) }.getOrNull() ?: return
            applyPointer(p.x, p.y)
        }

        // ---------------------------------------------------------------- 交互

        /**
         * 点击区域回调（由对象级、只注册一次的 region handler 动态派发到「当前会话」）。
         * 这样每玩家只注册一次点击区域，复用注册后也不会指向已释放的旧会话。
         */
        fun handleRegion(ctx: ArcMenuRegionContext): ArcMenuRegionResult {
            if (disposed || ctx.player.uniqueId != player.uniqueId) return ArcMenuRegionResult.CONTINUE_YAML
            val left = ctx.button == ArcMenuPointerButton.LEFT
            val right = ctx.button == ArcMenuPointerButton.RIGHT
            val sinceOpen = System.currentTimeMillis() - createdAtMillis
            when (ValueBoxMenuMath.dragAction(grabbing, left, right, sinceOpen)) {
                ValueBoxMenuMath.DragAction.BEGIN -> {
                    val p = ctx.point
                    if (p != null && ValueBoxMenuMath.onBoard(p.x, p.y)) {
                        grabbing = true
                        applyPointer(p.x, p.y)
                        plugin.logger.fine("[valuebox] ${player.name} 抓取开始（pointer=${p.x},${p.y}）")
                    }
                }
                ValueBoxMenuMath.DragAction.CONFIRM -> {
                    ctx.point?.let { applyPointer(it.x, it.y) }
                    plugin.logger.info("[valuebox] ${player.name} 左键确认，写回 $value（会话 $menuId）")
                    confirm()
                }
                ValueBoxMenuMath.DragAction.CANCEL -> {
                    plugin.logger.info("[valuebox] ${player.name} 右键取消，恢复原值 $openedValue（会话 $menuId）")
                    cancel()
                }
                ValueBoxMenuMath.DragAction.IGNORE -> Unit
            }
            return ArcMenuRegionResult.CONTINUE_YAML
        }

        private fun applyPointer(canvasX: Double, canvasY: Double) {
            val next = ValueBoxMenuMath.valueForPointer(canvasX, canvasY)
            if (next == value) return
            val old = value
            value = next
            ValueBoxStore.set(target.world, target.x, target.y, target.z, next)
            dirty = true
            refreshValue(old, next)
        }

        /**
         * 运行时取得旋钮字形字符。
         *
         * ArcMenu 把 images 目录的图片索引成字体 `arcmenu:images` 的字形（见 generated/.../font/images.json：
         * `/valuebox/knob.png` = U+E07E），`api.resources().image(path).getCharacter()` 返回该字形字符。
         * 取不到（图片未索引 / 未 `/arcmenu reload all`）时返回空串，记一次警告：调值仍可用，只是不显示旋钮。
         */
        private fun resolveKnobGlyph(): String {
            val ch = runCatching { api.resources().image(ValueBoxMenuMath.KNOB_IMAGE_SOURCE)?.character }.getOrNull()
            if (ch.isNullOrEmpty()) {
                plugin.logger.warning(
                    "[valuebox] ${player.name} 未取到旋钮字形（${ValueBoxMenuMath.KNOB_IMAGE_SOURCE} 可能未被 ArcMenu 索引，" +
                        "需 /arcmenu reload all）；本次调值不显示旋钮，仅标题显示数值"
                )
                return ValueBoxMenuMath.SLOT_BLANK
            }
            return ch
        }

        /** 打开时把数值 + 各滑块槽位字形（旋钮字形 / 空串）写入会话 META（菜单渲染时按 `{meta:...}` 占位符读取）。 */
        private fun applyInitialMetas() {
            runCatching {
                val state = api.state()
                state.set(player, ArcMenuStateScope.META, ValueBoxMenuMath.META_NUM, ValueBoxMenuMath.magnitude(value).toString())
                for ((slot, glyph) in ValueBoxMenuMath.initialSlotMetaValues(knobGlyph, value)) {
                    state.set(player, ArcMenuStateScope.META, ValueBoxMenuMath.slotMetaKey(slot), glyph)
                }
            }.onFailure { plugin.logger.warning("[valuebox] ${player.name} 初始化调值 META 失败: ${it.message}") }
        }

        /**
         * 拖动改值的**唯一**副作用：更新数值 META + 切换两个槽位字形的 META，再原地 `api.refresh` 对应节点。
         * **绝不调用 `registration.update(...)`** —— 菜单定义 / 背景节点从打开到关闭保持不变，不再闪烁。
         */
        private fun refreshValue(oldValue: Int, newValue: Int) {
            if (disposed) return
            val plan = ValueBoxMenuMath.dragPlan(oldValue, newValue)
            runCatching {
                val state = api.state()
                state.set(player, ArcMenuStateScope.META, ValueBoxMenuMath.META_NUM, plan.numberText)
                api.refresh(player, "title")
                plan.slotToHide?.let { slot ->
                    state.set(player, ArcMenuStateScope.META, ValueBoxMenuMath.slotMetaKey(slot), ValueBoxMenuMath.SLOT_BLANK)
                    api.refresh(player, ValueBoxMenuMath.slotNodeId(slot))
                }
                plan.slotToShow?.let { slot ->
                    state.set(player, ArcMenuStateScope.META, ValueBoxMenuMath.slotMetaKey(slot), knobGlyph)
                    api.refresh(player, ValueBoxMenuMath.slotNodeId(slot))
                }
            }.onFailure { plugin.logger.fine("[valuebox] 刷新调值滑块失败: ${it.message}") }
        }

        fun confirm() {
            if (dirty) commit()
            dirty = false
            grabbing = false
            runCatching { api.close(player) }
        }

        private fun cancel() {
            if (value != openedValue) {
                ValueBoxStore.set(target.world, target.x, target.y, target.z, openedValue)
                value = openedValue
            }
            dirty = false
            grabbing = false
            runCatching { api.close(player) }
        }

        /** 创造马达改的是源转速 → 重算传动网（recomputeGearNetwork 可在任意线程调用）。 */
        fun commit() {
            if (target.machine == ValueBoxMath.Machine.CREATIVE_MOTOR) {
                runCatching { MuCreatePlugin.registry.recomputeGearNetwork(target.world) }
                    .onFailure { plugin.logger.warning("[valuebox] 重算传动网失败: ${it.message}") }
            }
        }

        // ---------------------------------------------------------------- 清理

        /**
         * 结束本次会话。**不再解注册**（菜单/点击区域是每玩家复用，直到退服/关闭/换实例才释放）：
         * 只取消 ticker、清理会话 META、还原指针模式（并触发 HUD 重发）、从会话集合移除。
         * 这样下一次右键打开是「复用已注册菜单 + 直接 open」，不再重新序列化/解析/注册整份菜单。
         */
        fun dispose() {
            if (disposed) return
            disposed = true
            ticker?.cancel()
            ticker = null
            clearMetas()
            restorePointerMode(player)
            openPlayers.remove(player.uniqueId)
            openedAt.remove(player.uniqueId)
            sessions.remove(player.uniqueId, this)
        }

        /** 清理本会话写入的会话 META，避免残留。 */
        private fun clearMetas() {
            val state = runCatching { api.state() }.getOrNull() ?: return
            runCatching { state.remove(player, ArcMenuStateScope.META, ValueBoxMenuMath.META_NUM) }
            for (slot in 0 until ValueBoxMenuMath.SLOT_COUNT) {
                runCatching { state.remove(player, ArcMenuStateScope.META, ValueBoxMenuMath.slotMetaKey(slot)) }
            }
        }
    }
}

/** [ValueBoxFeature.ensureApi] 的绑定决策结果（纯数据，便于单测）。 */
internal enum class ApiBindAction {
    NO_OWNER, NO_SERVICE, REUSE, REGISTER, REBIND,
}

/**
 * 纯函数：根据 owner / 服务实例 / 缓存实例 / 绑定状态决定 `ensureApi` 应采取的动作。
 * - `currentService === cachedApi` 且 `hasHandle` → [ApiBindAction.REUSE]
 * - 无缓存实例 → [ApiBindAction.REGISTER]
 * - 实例不同 → [ApiBindAction.REBIND]
 * - 实例相同但绑定缺失 → [ApiBindAction.REGISTER]（补注册）
 */
internal fun decideApiBind(
    hasOwner: Boolean,
    currentService: Any?,
    cachedApi: Any?,
    hasHandle: Boolean,
): ApiBindAction = when {
    !hasOwner -> ApiBindAction.NO_OWNER
    currentService == null -> ApiBindAction.NO_SERVICE
    cachedApi == null -> ApiBindAction.REGISTER
    currentService !== cachedApi -> ApiBindAction.REBIND
    hasHandle -> ApiBindAction.REUSE
    else -> ApiBindAction.REGISTER
}

/** 纯函数：该玩家已有调值会话时，是否还要打开新会话。保留以便单测覆盖「防重复打开」。 */
internal fun shouldOpenApplication(alreadyOpen: Boolean): Boolean = !alreadyOpen

/** [decideDuplicateOpen] 的处置结果。 */
internal enum class DuplicateOpenAction { OPEN, IGNORE, CLEAR_STALE_AND_OPEN }

/**
 * 纯函数：一次右键到来时，该如何处置「可能已存在」的调值会话。
 * - 无会话 → [DuplicateOpenAction.OPEN]；
 * - 已是本应用（active == appId）→ [DuplicateOpenAction.IGNORE]；
 * - 没有记录到打开时间（`sinceOpenedMillis <= 0`，例如 openPlayers 有残留但 openedAt 丢了）→
 *   [DuplicateOpenAction.CLEAR_STALE_AND_OPEN]（**修复「永久卡住」**：旧逻辑用 `now` 兜底当 since，
 *   导致 `now - since == 0 < grace` 每次都被判 IGNORE，永远打不开）；
 * - 距上次占位不足 [graceMillis]（仍在打开）→ [DuplicateOpenAction.IGNORE]；
 * - 否则（过了宽限期且无本应用）→ [DuplicateOpenAction.CLEAR_STALE_AND_OPEN]。
 */
internal fun decideDuplicateOpen(
    alreadyOpen: Boolean,
    activeNow: String?,
    appId: String,
    sinceOpenedMillis: Long,
    nowMillis: Long,
    graceMillis: Long,
): DuplicateOpenAction = when {
    !alreadyOpen -> DuplicateOpenAction.OPEN
    activeNow == appId -> DuplicateOpenAction.IGNORE
    sinceOpenedMillis <= 0L -> DuplicateOpenAction.CLEAR_STALE_AND_OPEN
    nowMillis - sinceOpenedMillis < graceMillis -> DuplicateOpenAction.IGNORE
    else -> DuplicateOpenAction.CLEAR_STALE_AND_OPEN
}

/** [decidePointerModeSwitch] 的结果：是否需要把玩家临时切到 MOUSE 指针模式。 */
internal enum class PointerModeSwitch { NONE, FORCE_MOUSE }

/**
 * 纯函数：按当前指针模式名决定是否要临时切到 MOUSE。
 * - `MOUSE`（大小写不敏感）→ [PointerModeSwitch.NONE]
 * - `null`（拿不到）→ [PointerModeSwitch.NONE]（保守不动）
 * - `TOUCH` / `VISION` / 其它 → [PointerModeSwitch.FORCE_MOUSE]
 */
internal fun decidePointerModeSwitch(currentModeName: String?): PointerModeSwitch = when {
    currentModeName == null -> PointerModeSwitch.NONE
    currentModeName.equals("MOUSE", ignoreCase = true) -> PointerModeSwitch.NONE
    else -> PointerModeSwitch.FORCE_MOUSE
}

// ---------------------------------------------------------------- 菜单 id 与 outcome 分支（纯函数，便于单测）

/**
 * 每玩家菜单 id：`<appId>/<uuid>`（如 `mucreate:valuebox/550e8400-...`）。
 *
 * ArcMenu 反编译 `com.fentai.arcmenu.paper.wZ.o` 会对 id 做 trim + 小写后按 `namespace:path` 校验
 * （错误提示 `Registered menus must use namespace:path, such as myaddon:shop`）。本函数只负责拼接，
 * 是否合法由 [isValidMenuId] 校验。
 */
internal fun menuIdFor(appId: String, uuid: java.util.UUID): String = "$appId/$uuid"

/** ArcMenu 菜单 id 规则：`namespace:path`，小写，命名空间 `[a-z0-9_.-]+`，路径 `[a-z0-9_./-]+`。 */
private val MENU_ID_REGEX = Regex("^[a-z0-9_.-]+:[a-z0-9_./-]+$")

/** 校验菜单 id 是否符合 ArcMenu 的 `namespace:path` 规则。 */
internal fun isValidMenuId(id: String): Boolean = MENU_ID_REGEX.matches(id)

/** 一次 open outcome 的处置：只有真正打开（OPENED）才保留会话；其余一律清理。 */
internal enum class OutcomeAction { KEEP, CLEANUP }

/**
 * 纯函数：按 [com.fentai.arcmenu.api.ArcMenuOpenOutcomeKind] 的名字决定处置。
 *
 * 反编译证据：`ArcMenuOpenOutcomeKind` 共 9 个取值 —— OPENED / ROUTE_HANDLED / REJECTED / SUPERSEDED /
 * CANCELLED / TIMED_OUT / PLAYER_LEFT / OWNER_DISABLED / ERROR。旧实现只处理 OPENED / ERROR，
 * 其余 7 种静默吞掉会永久残留会话；这里改为「非 OPENED 一律 CLEANUP」，用 kind 名字做纯函数便于单测
 * （测试不依赖 ArcMenu jar，只喂字符串）。
 */
internal fun decideOutcomeAction(kindName: String?): OutcomeAction =
    if (kindName == "OPENED") OutcomeAction.KEEP else OutcomeAction.CLEANUP

// ---------------------------------------------------------------- 注册复用 / 会话关闭判定（纯函数，便于单测）

/** 打开菜单时该玩家注册的处置：[REUSE] 复用已有注册，[REGISTER] 需重新注册。 */
internal enum class RegistrationReuse { REUSE, REGISTER }

/**
 * 纯函数：是否复用该玩家已有的菜单注册。
 * - 有缓存且仍处于注册态 → [RegistrationReuse.REUSE]（不再重新序列化/解析/注册整份菜单）；
 * - 没有缓存 / 缓存已失效（ArcMenu reload 后 isRegistered=false）→ [RegistrationReuse.REGISTER]。
 */
internal fun decideRegistrationReuse(existingPresent: Boolean, existingRegistered: Boolean): RegistrationReuse =
    if (existingPresent && existingRegistered) RegistrationReuse.REUSE else RegistrationReuse.REGISTER

/** 一次 `ArcMenuSessionClosedEvent` 的处置：[HANDLE] 是当前会话的关闭（要清理），[IGNORE_STALE] 是旧会话迟到的关闭（忽略）。 */
internal enum class SessionCloseAction { HANDLE, IGNORE_STALE }

/**
 * 纯函数：用每会话唯一的 token 判定「这个关闭事件是不是当前会话的」。
 *
 * 同一玩家多次打开共用同一 menuId，只能靠 token 区分。若当前会话已记下 token 且与关闭事件的 token 不同，
 * 说明这是**被后续打开顶替的旧会话**迟到的关闭事件 —— 必须忽略，否则会误关当前会话（表现为「打开即关」）。
 * 当前会话尚未拿到 token（`currentToken == null`，例如还没收到 OPENED）时，保守按当前会话处理。
 */
internal fun decideSessionClose(currentToken: java.util.UUID?, closingToken: java.util.UUID?): SessionCloseAction =
    if (currentToken != null && closingToken != currentToken) SessionCloseAction.IGNORE_STALE else SessionCloseAction.HANDLE

