package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.CeItemId
import com.linmumua.mucreate.machine.MachinePose
import com.linmumua.mucreate.message.LogisticsMessages
import com.linmumua.mucreate.virtual.DisplayHandle
import com.linmumua.mucreate.virtual.DisplayLook
import com.linmumua.mucreate.virtual.LogisticsVirtualSupport
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 机械臂取放点的世界可视化 + 编辑交互。
 *
 * ## 第十九轮改了什么（按实机问题修）
 *
 * 1. **一套状态机**：待选点不再由 `LogisticsListener.pendingArm` 单独保管，统一进
 *    [ArmPointSelectionStore]；本对象**读**同一份数据画框。所以「列表里已经是输出点、框还是蓝的」
 *    这类分叉在结构上不可能再出现。
 * 2. **右键两态循环**：未选 → TAKE（淡蓝）→ DEPOSIT（淡黄）→ TAKE，**没有第三下取消**；
 *    取消只由左键完成（官方 `ArmInteractionPointHandler` 口径）。
 * 3. **预选立即出框**：第一次右键之后立刻有私有框（不等 2 tick 轮询），切色也走同一次刷新。
 * 4. **左侧删除前移到破坏之前**：左键在 `PlayerInteractEvent` 的 LOWEST 就判定并取消；
 *    另外对**本次删掉的那一格**加一个 20 tick 的短时防护（[isShielded]），
 *    盖掉「客户端已经开始挖、服务端随后才到 `BlockDamageEvent`」的窗口。
 *    **不是**「手持机械臂就禁止拆方块」：防护只对刚被删点的格子、且只在短时间内有效。
 * 5. **框按真实模型范围**：世界 AABB 由 [ArmTargetBounds] 解析（真实 JSON `elements`，
 *    允许越过一格，不夹 0..16），本对象把 AABB 换算成 `Transformation.scale/translation`。
 *    **一个点一个实体**，不是每条边一个实体；解析不出来时**不画框、不伪造满格**，只播报一次。
 *
 * ## 私有可见性
 *
 * `privateTo = 本人`（虚拟实体先 `visibleToNone()` 再 `visibleTo(本人)`）：spawn 包与后续
 * metadata 包只发给这一个玩家，别人的客户端根本不知道它存在。
 *
 * ## 线程
 *
 * 全部实体读写都在**玩家所在区域线程**上（[tick] 由玩家调度器驱动）；点集合的增删只改
 * [ArmPointSelectionStore] / [LogisticsStore]，落盘由既有去抖保存负责。
 *
 * @author linmumua
 */
object ArmPointFeature : Listener {

    /** 每玩家一个会话（当前显示的点 + 实体）。 */
    private class Session(val player: Player) {
        val displays = HashMap<ArmPointMath.PointRef, DisplayHandle>()
        /** 当前应有框的点（待选 + 已登记）。 */
        var points: List<ArmPointMath.PointRef> = emptyList()
        /** 每个点的淡入年龄（tick）。 */
        val age = HashMap<ArmPointMath.PointRef, Int>()
        /** 正在淡出的实体（ref → 已淡出 tick 数）。 */
        val fading = HashMap<ArmPointMath.PointRef, Int>()
        /** 已算出几何的点（格 → 适配结果），**不每 tick 重新解析模型**。 */
        val fits = HashMap<BPos, ArmPointMath.BoxFit?>()
        /** 已经播报过「模型无法解析」的格子，避免每 tick 刷屏。 */
        val reported = HashSet<BPos>()
        /**
         * 已经播报过「边框物品取不到」的角色（[ArmPointSelection.Role]）。
         *
         * 与 [reported] 分开记：那是**这一格**的模型解析不出来，这是**整个边框资源**
         * （CE 物品 / `item_model` / 贴图）没就绪 —— 后者与格子无关，按角色各报一次即可。
         * 用角色而不是用格子，是为了避免「选了 20 格就刷 20 条一模一样的提示」。
         */
        val reportedItems = HashSet<ArmPointSelection.Role>()
        var arm: BPos? = null
        var refreshing = false
        /**
         * 几何缓存已失效（CE 资源重放 / 模型被换掉之后置位）。
         *
         * 用「标脏 + 在玩家自己的区域线程里清」而不是在命令线程直接清 [fits]：
         * [fits] 是普通 `HashMap`，由该玩家的区域线程读写，跨线程 `clear()` 是数据竞争。
         */
        var staleGeometry = false
    }

    private val sessions = ConcurrentHashMap<UUID, Session>()

    @Volatile
    private var plugin: Plugin? = null

    fun install(plugin: Plugin) {
        this.plugin = plugin
        // 模型包围盒解析的来源：CE 已释放目录优先、jar 兜底。
        // ⚠ `/mucreate reload` **不会**重装物流模块（它只重放 CE 资源 + 重建锚点驱动），
        // 所以那条命令必须显式调 [reloadBounds]，否则在线玩家的框会一直按旧模型尺寸画。
        runCatching { installBounds(plugin) }
        runCatching { org.bukkit.Bukkit.getPluginManager().registerEvents(this, plugin) }
        val task = Runnable {
            for (player in org.bukkit.Bukkit.getOnlinePlayers()) {
                runCatching {
                    if (com.linmumua.mucreate.listener.RegionDispatcher.isFolia) {
                        player.scheduler.run(plugin, { _ -> runCatching { tick(player) } }, null)
                    } else {
                        tick(player)
                    }
                }
            }
        }
        taskHandle = if (com.linmumua.mucreate.listener.RegionDispatcher.isFolia) {
            org.bukkit.Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ -> task.run() }, PERIOD, PERIOD)
        } else {
            org.bukkit.Bukkit.getScheduler().runTaskTimer(plugin, task, PERIOD, PERIOD)
        }
    }

    /**
     * 重装模型包围盒来源，并让**在线会话**的几何缓存失效。
     *
     * 为什么需要它：`/mucreate reload` 会重放 CE 资源（`CraftEngineResources.release`）但
     * **不会**重装物流模块，所以 `ArmTargetBounds` 的索引与每个会话里已算好的 AABB 都是旧的 ——
     * 框会一直按旧模型尺寸画，直到点集变化或玩家重连。这条命令体里调一次即可。
     *
     * 只做两件事：重装来源（内部已清模型缓存与索引）+ 给每个会话标脏；
     * **不清 ticker、不重复注册监听**（`install()` 里 `registerEvents` 对同一个 Listener 对象
     * 再调一次会让 Bukkit 派发两遍，左键会删两次点）。
     *
     * @return true = 来源重装成功（false 时调用方应回显失败，不要伪成功）
     */
    fun reloadBounds(): Boolean {
        val p = plugin ?: return false
        val ok = runCatching { installBounds(p) }.isSuccess
        // 几何缓存由各玩家自己的区域线程清（见 Session.staleGeometry 的说明）
        sessions.values.forEach { it.staleGeometry = true }
        return ok
    }

    /** 装模型包围盒来源：CE 已释放目录优先、jar 兜底。 */
    private fun installBounds(plugin: Plugin) {
        val released = com.linmumua.mucreate.resource.CraftEngineResources.targetDir(plugin)
        ArmTargetBounds.installFor(released) { path ->
            plugin.getResource("craftengine/create/$path")?.use { it.readBytes().decodeToString() }
        }
    }

    fun shutdown() {
        runCatching {
            when (val t = taskHandle) {
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> t.cancel()
                is org.bukkit.scheduler.BukkitTask -> t.cancel()
            }
        }
        taskHandle = null
        sessions.values.toList().forEach { dispose(it) }
        sessions.clear()
        // 会话表是全局单例：reload 走 shutdown + install，不在这里清就会把旧的待选点带进新一局
        ArmPointSelectionStore.clearAll()
        plugin = null
    }

    @Volatile
    private var taskHandle: Any? = null

    /** 刷新周期（tick）。取放点只是标记，2 tick 足够跟手；预选另有立即刷新。 */
    private const val PERIOD = 2L

    // ---------------------------------------------------------------- 显示 / 隐藏

    /**
     * 玩家手持机械臂物品时刷新取放点显示（幂等）。
     *
     * 松开 / 换物品即把实体收掉，但**待选会话不清**：玩家换成别的物品再换回来，
     * 之前选好的点还在（只有成功放置、退出登录、换世界才清）。
     */
    fun tick(player: Player) {
        val p = plugin ?: return
        // **无条件**按当前世界收敛待选会话：手持机械臂时换世界同样要清，
        // 否则旧世界的 pos 会在新世界被 spawn 成「幽灵框」（只在未持臂分支清是漏的）。
        ArmPointSelectionStore.keepWorld(player.uniqueId, player.world.name)
        if (CeItemId.of(player.inventory.itemInMainHand) != LogisticsListener.MECHANICAL_ARM) {
            sessions.remove(player.uniqueId)?.let { dispose(it) }
            return
        }
        val session = sessions.getOrPut(player.uniqueId) { Session(player) }
        if (session.refreshing) return
        session.refreshing = true
        try {
            refresh(p, session)
        } finally {
            session.refreshing = false
        }
    }

    /** 玩家下线：移除全部私有实体。 */
    fun hide(player: Player) {
        sessions.remove(player.uniqueId)?.let { dispose(it) }
    }

    /** 会话清理（退出登录 / 换世界 / 停用）：实体与待选状态一起收。 */
    fun clearSession(player: Player) {
        hide(player)
        ArmPointSelectionStore.clear(player.uniqueId)
    }

    private fun dispose(session: Session) {
        session.displays.values.forEach { runCatching { it.remove() } }
        session.displays.clear()
        session.age.clear()
        session.fading.clear()
        session.fits.clear()
        session.reported.clear()
        // 与 reported 一起清：会话被 dispose 后重新 getOrPut 是新的一轮，
        // 资源若仍未就绪应重新提示一次（否则玩家永远等不到这条原因）
        session.reportedItems.clear()
        session.points = emptyList()
        session.arm = null
    }

    // ---------------------------------------------------------------- 刷新

    private fun refresh(plugin: Plugin, session: Session) {
        val player = session.player
        val world = player.world
        val here = BPos(world.name, player.location.blockX, player.location.blockY, player.location.blockZ)

        // CE 资源被重放 / 模型换掉之后，旧 AABB 必须作废（由本玩家的区域线程清，避免跨线程改 HashMap）
        if (session.staleGeometry) {
            session.staleGeometry = false
            session.fits.clear()
            session.reported.clear()
            // 资源刚被重放：若物品仍取不到，允许再提示一次（这是「reload 之后到底好没好」的唯一反馈）
            session.reportedItems.clear()
        }

        // 找范围内最近的一台已登记机械臂（已登记点只显示这一台的，避免远处一堆框）
        val arm = LogisticsStore.arms.keys
            .asSequence()
            .filter { it.world == world.name }
            .filter { ArmPointMath.inRange(here, it, RANGE) }
            .minByOrNull { it.distSq(here) }
        val registered = arm?.let { LogisticsStore.arms[it] }?.let { ArmPointMath.pointsOf(it) }.orEmpty()

        // 待选点：与右键循环读同一份数据（ArmPointSelectionStore）。
        // **只取当前世界**：换世界后旧 pos 属于别的世界，拿它 spawn 会在新世界生成幽灵框。
        // （tick 已无条件 keepWorld 清库，这里再过滤一次是展示侧的独立保险。）
        val pending = ArmPointSelection.refsOf(
            ArmPointSelection.picksIn(ArmPointSelectionStore.picksOf(player.uniqueId), world.name),
        )

        val wanted = (pending + registered).distinct()

        if (arm != session.arm || wanted != session.points) {
            session.arm = arm
            for (ref in session.displays.keys.toList()) {
                if (ref !in wanted) session.fading.putIfAbsent(ref, 0)
            }
            session.points = wanted
        }
        // 几何缓存只保留还在显示（或正在淡出）的点
        session.fits.keys.retainAll((wanted.map { it.pos } + session.displays.keys.map { it.pos }).toSet())

        // 生成缺失的实体
        for (ref in wanted) {
            if (session.displays.containsKey(ref) || session.fading.containsKey(ref)) continue
            val fit = fitOf(session, world, ref) ?: continue
            val display = spawn(plugin, player, session, ref, fit) ?: continue
            session.displays[ref] = display
            session.age[ref] = 0
            session.fading.remove(ref)
        }

        // 更新缩放（淡入 / 淡出）与几何
        for ((ref, display) in session.displays.entries.toList()) {
            if (!display.isValid) {
                session.displays.remove(ref)
                session.age.remove(ref)
                // 淡出中途失效也要清掉标记，否则这个 ref 永远进不了「生成缺失实体」分支
                session.fading.remove(ref)
                continue
            }
            val fadeOut = session.fading[ref]
            if (fadeOut != null) {
                val next = fadeOut + 1
                if (ArmPointMath.fadeOutDone(next)) {
                    runCatching { display.remove() }
                    session.displays.remove(ref)
                    session.age.remove(ref)
                    session.fading.remove(ref)
                    continue
                }
                session.fading[ref] = next
                applyFit(display, session.fits[ref.pos], ArmPointMath.scaleAt(next, fadingOut = true))
            } else {
                val fit = session.fits[ref.pos] ?: fitOf(session, world, ref) ?: continue
                val age = (session.age[ref] ?: 0) + PERIOD.toInt()
                session.age[ref] = age.coerceAtMost(ArmPointMath.FADE_TICKS * 4)
                applyFit(display, fit, ArmPointMath.scaleAt(age, fadingOut = false))
            }
        }
    }

    /** 只改 scale/translation：虚拟实体按分量做差异检测，值没变不会发包。 */
    private fun applyFit(display: DisplayHandle, fit: ArmPointMath.BoxFit?, k: Double) {
        if (fit == null) return
        val f = fit.scaled(k)
        val t = display.transformation
        val translation = Vector3f(f.translationX.toFloat(), f.translationY.toFloat(), f.translationZ.toFloat())
        val scale = Vector3f(f.scaleX.toFloat(), f.scaleY.toFloat(), f.scaleZ.toFloat())
        if (t.translation.equals(translation) && t.scale.equals(scale)) return
        display.transformation = Transformation(translation, t.leftRotation, scale, t.rightRotation)
    }

    /**
     * 生成一个取放点边框（**一个点一个实体**）。
     *
     * 实体原点取**格中心**（[ArmPointMath.originX] 等）：几何变化只改 scale/translation，
     * 不产生 teleport 包，也就不会每帧抖动。
     *
     * ## 失败必须说话（第二十一轮）
     *
     * 边框物品取不到时**不画框、不伪造满格**，但**不许静默**：以前这里直接 `return null`，
     * 调用方 `continue`，于是「CE 资源没释放 / `item_model` 没生成 / CE 还没 reload」
     * 这一整类失败在实机上的表现就是「右键了，什么也没有，也没有任何提示」。
     * 现在按**角色**播报一次（[Session.reportedItems]），并写一条控制台警告。
     */
    private fun spawn(
        plugin: Plugin,
        player: Player,
        session: Session,
        ref: ArmPointMath.PointRef,
        fit: ArmPointMath.BoxFit,
    ): DisplayHandle? {
        val item = textureItem(ref.input) ?: run {
            reportItemMissing(plugin, session, ref)
            return null
        }
        val world = player.world
        val loc = Location(world, ArmPointMath.originX(ref.pos), ArmPointMath.originY(ref.pos), ArmPointMath.originZ(ref.pos))
        val start = fit.scaled(ArmPointMath.POP_FROM)
        val look = DisplayLook(
            itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE,
            billboard = Display.Billboard.FIXED,
            viewRange = RANGE.toFloat(),
            interpolationDuration = 1,
            interpolationDelay = 0,
            teleportDuration = 0,
            transformation = Transformation(
                Vector3f(
                    start.translationX.toFloat(),
                    start.translationY.toFloat(),
                    start.translationZ.toFloat(),
                ),
                Quaternionf(),
                Vector3f(start.scaleX.toFloat(), start.scaleY.toFloat(), start.scaleZ.toFloat()),
                Quaternionf(),
            ),
            visibleToAll = false,
            privateTo = player.uniqueId,
        )
        return LogisticsVirtualSupport.spawn(world, loc, item, look) {
            plugin.logger.fine("[armpoint] 生成取放点实体失败: ${it.javaClass.simpleName}: ${it.message}")
        }?.also { handle ->
            // 真实实体退路已移除（real 恒为 null），这里保留只为兼容既有调用形态
            handle.real?.let { d ->
                runCatching { player.showEntity(plugin, d) }.onFailure { runCatching { d.remove() } }
            }
        }
    }

    /** 取放点边框物品：CE 物品 `create:armmode_point_input` / `_output`（TAKE 淡蓝 / DEPOSIT 淡黄）。 */
    private fun textureItem(input: Boolean): ItemStack? {
        val id = ArmPointMath.itemOf(input)
        return runCatching {
            net.momirealms.craftengine.bukkit.api.CraftEngineItems
                .byId(net.momirealms.craftengine.core.util.Key.of("create", id))?.buildBukkitItem()
        }.getOrNull()
    }

    /**
     * 「边框物品取不到」的**一次性**播报（每个会话、每个角色各一次）。
     *
     * 触发面：CE 资源没释放 / `create:armmode_point_*` 没注册 / 物品 `item_model`
     * 还没生成（CE 未 reload）/ CE 缺席。这几种情况在玩家侧的观感完全一样（点了没框），
     * 所以文案只说「边框资源没就绪」，控制台警告才带具体 id 与排查方向。
     *
     * 只报一次是硬要求：这条路径每 [PERIOD] tick 会重新尝试 spawn，每 tick 播报会把
     * 动作栏刷成常驻噪音（并且会和选点反馈抢屏）。
     */
    private fun reportItemMissing(plugin: Plugin, session: Session, ref: ArmPointMath.PointRef) {
        val role = ArmPointMath.roleOf(ref)
        if (!session.reportedItems.add(role)) return
        val id = ArmPointMath.itemOf(ref.input)
        plugin.logger.warning(
            "[armpoint] 取放点边框物品取不到：create:$id（角色 $role）。" +
                "请确认 CraftEngine 已加载本插件释放的 create 包并已 reload，" +
                "且该物品的 model 指向 create:block/armmode/point_${if (ref.input) "input" else "output"}。",
        )
        LogisticsMessages.actionBar(
            session.player,
            LogisticsMessages.Source.OPERATION,
            LogisticsMessages.frameResourceMissing(targetName(ref.pos)),
        )
    }

    // ---------------------------------------------------------------- 目标几何

    /**
     * 该格的真实模型 AABB → 展示变换（带会话缓存）。
     *
     * 解析不出来时：**不画框、不拿碰撞或满格顶上**，只在动作栏播报一次（[LogisticsMessages.boundsUnknown]）。
     */
    private fun fitOf(session: Session, world: World, ref: ArmPointMath.PointRef): ArmPointMath.BoxFit? {
        val pos = ref.pos
        if (session.fits.containsKey(pos)) return session.fits[pos]
        val fit = when (val result = boundsOf(world, pos)) {
            is ArmTargetBounds.Result.Known -> {
                val b = result.world
                ArmPointMath.fit(
                    ArmPointMath.Box(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ),
                    pos,
                )
            }
            is ArmTargetBounds.Result.Unknown -> {
                if (session.reported.add(pos)) {
                    plugin?.logger?.warning(
                        "[armpoint] 取放点无法解析模型范围: ${pos.encode()} ${result.reason} ${result.detail}",
                    )
                    LogisticsMessages.actionBar(
                        session.player,
                        LogisticsMessages.Source.OPERATION,
                        LogisticsMessages.boundsUnknown(targetName(pos)),
                    )
                }
                null
            }
        }
        session.fits[pos] = fit
        return fit
    }

    /** 该格的目标模型规格 → [ArmTargetBounds] 查询（本对象对 bounds 组的**唯一**依赖点）。 */
    private fun boundsOf(world: World, pos: BPos): ArmTargetBounds.Result {
        val kind = LogisticsStore.kindAt(pos)
        val brass = LogisticsStore.funnels[pos]?.brass == true

        // 物流件（CE 载体/furniture）：朝向仍取持久记录，**不**动 NONE / Ry180 那套换算。
        if (kind != null) {
            val yaw = runCatching { MachinePose.yawAt(world, pos.x, pos.y, pos.z, kind) }.getOrNull()
            val spec = ArmPointMath.specFor(kind, brass, yaw)
                ?: return ArmTargetBounds.Result.Unknown(
                    ArmTargetBounds.Reason.NO_MODEL_PATH,
                    "该格没有可解析的目标身份: ${pos.encode()}",
                )
            return query(spec, pos)
        }

        // 原版方块：**同一份** blockData 里取 id（Material）、朝向（facing）与箱子类型（TYPE）。
        // 跨区读会抛（Folia），因此先判归属；读不到就如实 Unknown，**不猜** 0° / 单箱。
        if (!LogisticsWorld.owned(world, pos.x, pos.z)) {
            return ArmTargetBounds.Result.Unknown(
                ArmTargetBounds.Reason.NO_MODEL_PATH,
                "该格不在当前区域（或区块未加载），无法读取方块数据: ${pos.encode()}",
            )
        }
        val data = runCatching { world.getBlockAt(pos.x, pos.y, pos.z).blockData }.getOrNull()
            ?: return ArmTargetBounds.Result.Unknown(
                ArmTargetBounds.Reason.NO_MODEL_PATH,
                "无法读取该格方块数据: ${pos.encode()}",
            )
        val blockId = runCatching { data.material.key.toString() }.getOrNull()
            ?: return ArmTargetBounds.Result.Unknown(
                ArmTargetBounds.Reason.NO_MODEL_PATH,
                "无法读取该格方块类型: ${pos.encode()}",
            )
        // 箱子把朝向 / 双箱信息放在方块数据里，只有这一条路径能拿到
        val chest = data as? org.bukkit.block.data.type.Chest
        val spec = ArmPointMath.specForVanilla(blockId, chest?.facing ?: (data as? org.bukkit.block.data.Directional)?.facing, chest?.type)
            ?: return ArmTargetBounds.Result.Unknown(
                ArmTargetBounds.Reason.NO_MODEL_PATH,
                "目标 $blockId 的朝向/箱子类型无法确定（不猜 0°/单箱）: ${pos.encode()}",
            )
        return query(spec, pos)
    }

    /** 目标规格 → bounds 查询（`chestDouble` 必须透传，否则双箱会套单箱几何）。 */
    private fun query(spec: ArmPointMath.TargetSpec, pos: BPos): ArmTargetBounds.Result =
        ArmTargetBounds.of(
            ArmTargetBounds.Target(
                ceId = spec.ceId,
                x = pos.x,
                y = pos.y,
                z = pos.z,
                yawDegrees = spec.yawDegrees,
                variant = spec.variant,
                render = if (spec.blockModel) {
                    ArmTargetBounds.Render.BLOCK_MODEL
                } else {
                    ArmTargetBounds.Render.FURNITURE_DISPLAY
                },
                chestDouble = spec.chestDouble,
            ),
        )

    // ---------------------------------------------------------------- 交互

    /**
     * 预选一个格子（右键）：交给统一状态机循环一次，并**立即**刷新私有框与颜色。
     *
     * 循环口径：未选 → TAKE（淡蓝）→ DEPOSIT（淡黄）→ TAKE（**不取消**）。
     */
    fun cyclePendingAt(player: Player, world: World, pos: BPos) {
        val state = ArmPointSelectionStore.click(player.uniqueId, pos, player.ticksLived.toLong())
        val role = state.roleOf(pos) ?: return
        onSelectionChanged(player)
        val mini = when (role) {
            ArmPointSelection.Role.TAKE -> LogisticsMessages.pointTake(targetName(pos))
            ArmPointSelection.Role.DEPOSIT -> LogisticsMessages.pointDeposit(targetName(pos))
        }
        LogisticsMessages.actionBar(player, LogisticsMessages.Source.OPERATION, mini)
    }

    /** 选点状态变化后的立即刷新（不等 2 tick 轮询，保证「第一次右键立刻有框」）。 */
    fun onSelectionChanged(player: Player) {
        val p = plugin ?: return
        if (CeItemId.of(player.inventory.itemInMainHand) != LogisticsListener.MECHANICAL_ARM) return
        val session = sessions.getOrPut(player.uniqueId) { Session(player) }
        if (session.refreshing) return
        session.refreshing = true
        try {
            refresh(p, session)
        } finally {
            session.refreshing = false
        }
    }

    /**
     * 右键一个**已登记**的取放点：切换它的角色（TAKE ↔ DEPOSIT）并持久化。
     *
     * 与待选点共用同一套两态口径；同一格同时登记成输入与输出时（旧存档），按「输入优先挪走」。
     *
     * @return true = 已接管这次右键（调用方应取消事件）
     */
    fun toggleRegisteredAt(player: Player, world: World, pos: BPos): Boolean {
        val arm = ArmPointMath.armOwning(LogisticsStore.arms, pos) ?: return false
        val targets = LogisticsStore.arms[arm] ?: return false
        val wasInput = pos in targets.inputs
        if (!wasInput && pos !in targets.outputs) return false
        val next = if (wasInput) {
            targets.copy(inputs = targets.inputs - pos, outputs = targets.outputs + pos)
        } else {
            targets.copy(outputs = targets.outputs - pos, inputs = targets.inputs + pos)
        }
        LogisticsStore.arms[arm] = next
        // 状态机里的下标已失效，重置（手里的物品保留）
        LogisticsModule.resetArm(arm)
        LogisticsStore.markDirty()
        val role = if (wasInput) ArmPointSelection.Role.DEPOSIT else ArmPointSelection.Role.TAKE
        // 不改 session.points：让下一次 refresh 自己发现点集变了，
        // 旧颜色的实体淡出、新颜色的实体弹入（手动改会让淡出分支不触发，同格留两片边框）
        onSelectionChanged(player)
        val mini = when (role) {
            ArmPointSelection.Role.TAKE -> LogisticsMessages.pointTake(targetName(pos))
            ArmPointSelection.Role.DEPOSIT -> LogisticsMessages.pointDeposit(targetName(pos))
        }
        LogisticsMessages.actionBar(player, LogisticsMessages.Source.OPERATION, mini)
        return true
    }

    /**
     * 左键一个格子：删掉它的**待选状态**和/或**已登记状态**并持久化。
     *
     * 两条来源一次判定：同一格既是待选又是已登记时一并清掉（玩家瞄的是那一格，分不出哪一片框）。
     * 只有确实删掉了东西才返回 true —— 调用方据此取消 `PlayerInteractEvent`，**不影响**
     * 其它方块（以及没被选中的同一格）的正常拆除。
     */
    fun deletePointAt(player: Player, world: World, pos: BPos): Boolean {
        if (CeItemId.of(player.inventory.itemInMainHand) != LogisticsListener.MECHANICAL_ARM) return false

        // 待选点
        var removedPendingRole: ArmPointSelection.Role? = null
        val pendingRole = ArmPointSelectionStore.of(player.uniqueId).roleOf(pos)
        if (pendingRole != null && ArmPointSelectionStore.remove(player.uniqueId, pos)) {
            removedPendingRole = pendingRole
        }

        // 已登记点
        var removedRegisteredRole: ArmPointSelection.Role? = null
        val arm = ArmPointMath.armOwning(LogisticsStore.arms, pos)
        if (arm != null) {
            val targets = LogisticsStore.arms[arm]
            if (targets != null) {
                val role = when {
                    pos in targets.inputs -> ArmPointSelection.Role.TAKE
                    pos in targets.outputs -> ArmPointSelection.Role.DEPOSIT
                    else -> null
                }
                if (role != null) {
                    val next = targets.copy(
                        inputs = targets.inputs.filter { it != pos },
                        outputs = targets.outputs.filter { it != pos },
                    )
                    if (next != targets) {
                        LogisticsStore.arms[arm] = next
                        LogisticsModule.resetArm(arm)
                        LogisticsStore.markDirty()
                        removedRegisteredRole = role
                    }
                }
            }
        }

        val role = removedRegisteredRole ?: removedPendingRole ?: return false
        onSelectionChanged(player)
        LogisticsMessages.actionBar(
            player,
            LogisticsMessages.Source.OPERATION,
            LogisticsMessages.pointRemoved(role == ArmPointSelection.Role.TAKE, targetName(pos)),
        )
        return true
    }

    // ---------------------------------------------------------------- 左键拦截（早于破坏）

    /**
     * 左键方块：删点 + **取消这次交互**。
     *
     * 优先级 LOWEST：在 Folia 26.3 的事件派发顺序里，`PlayerInteractEvent` 的左键取消
     * **早于**创造模式的 destroy 与生存模式的 damage 起点（字节码已核），所以取消这一处
     * 就足以阻止本次破坏 —— 不需要再挂全局 `BlockDamageEvent` / `BlockBreakEvent` 拦截
     * （那种拦截会波及正常拆块，属于本轮明确不要的行为）。
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    fun onLeftClick(event: PlayerInteractEvent) {
        if (event.action != Action.LEFT_CLICK_BLOCK) return
        if (event.hand != org.bukkit.inventory.EquipmentSlot.HAND) return
        if (event.isCancelled) return
        val block = event.clickedBlock ?: return
        val hit = BPos(block.world.name, block.x, block.y, block.z)
        if (deletePointAt(event.player, block.world, hit)) event.isCancelled = true
    }

    // ---------------------------------------------------------------- 生命周期

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        clearSession(event.player)
    }

    /** 作用范围（格）：与原版机械臂范围一致。 */
    const val RANGE = LogisticsWorld.ARM_RANGE

    /** 取放点边框的 CE 物品 id（模型见 `items/components.yml`，与 [ArmPointMath] 同源）。 */
    const val POINT_INPUT_ITEM = ArmPointMath.POINT_INPUT_ITEM
    const val POINT_OUTPUT_ITEM = ArmPointMath.POINT_OUTPUT_ITEM

    /** 目标格的中文名：置物台 / 传送带 / 漏斗 / 溜槽 / 容器。 */
    fun targetName(p: BPos): String = when (LogisticsStore.kindAt(p)) {
        "depot" -> "置物台"
        "belt" -> "传送带"
        "funnel" -> "漏斗"
        "chute" -> "溜槽"
        else -> "容器"
    }
}
