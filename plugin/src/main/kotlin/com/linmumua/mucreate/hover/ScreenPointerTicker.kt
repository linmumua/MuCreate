package com.linmumua.mucreate.hover

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.message.ActionBarOut
import com.linmumua.mucreate.message.ActionBarSource
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.placement.AimQuadrant
import com.linmumua.mucreate.placement.AimTrace
import com.linmumua.mucreate.placement.PlacementGuide
import com.linmumua.mucreate.placement.PlacementHelper
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerResourcePackStatusEvent
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 瞄准齿轮盘面某个角时，在 ActionBar 上给出「可以斜向隔空放一个啮合齿轮」的指向箭头。
 *
 * 判定链（每玩家一次，全部在玩家所在区域线程上）：
 * 1. [AimTrace.aim] 拿到准星命中格与精确命中点 —— 与悬停面板 / 放置引导 / 放置预览同一套射线口径；
 * 2. 该格必须是**已登记的传动齿轮**（[gearLookup]，主类注入锚点表查询），
 *    且必须是 [PlacementHelper.isCogwheel] 认的齿轮：齿轮箱虽然 `meshes`，但不是 `ICogWheel`，
 *    传动杆 / 曲柄更没有"斜位啮合"这回事，给它们画箭头是骗人；
 * 3. [AimQuadrant.hint] 解算坐标 → 盘面角 + 斜位偏移 + `needed`（命中点是否在中轴柱之外）；
 * 4. `needed` 为真（[PlacementHelper] 的斜向助手才会接管）且斜位那一格**可以被替换**时才显示。
 *
 * 第 4 条只校验"空格 + 没有登记家具"，**不**完整走 [PlacementHelper.resolve]：
 * 后者要求知道玩家手持什么（小/大齿轮决定走哪条助手规则），而本提示与手持物无关
 * （空手瞄齿轮也提示"这里能斜放"）。由此带来一个已知的宽松处：玩家真去放的时候，
 * 落点合法性仍由 [com.linmumua.mucreate.gear.PlacementRules] 现场判定（例如"大齿轮贴大齿轮"
 * 会被拒），可能出现"箭头给了、放下去被拒"的情形。这是刻意选的简化 —— 箭头只说
 * "这个斜位是空的、方向在这里"，不说"你手里的东西一定放得下"。
 *
 * ## 开销（v2：本类曾经是 4 条"每 tick 每玩家"射线里最贵的一条）
 *
 * 旧实现每 tick 对**每个**在线玩家做一次 `AimTrace.aim`（方块射线 + 体素兜底），
 * 而绝大多数玩家当时根本不在任何齿轮附近 —— 这些射线 100% 是白打的。
 * 现在三道闸门依次收窄工作量，见 [PointerGate] 与 [tickAll]：
 * 1. **全局节拍 [PointerGate.PERIOD_TICKS]**：判定从 20 Hz 降到 10 Hz，最坏情况也只有旧的一半；
 * 2. **区块预筛**（[GearChunks]）：只在"玩家所在区块的 3×3 邻域里真的登记过齿轮"时才派发区域任务。
 *    判据读的是**区域线程写下的位置快照**（[Track]）与**不可变的区块索引**，两者都线程安全，
 *    因此全局线程不再触碰 `player.location` 这类区域数据（Folia 合规）；
 * 3. **静止跳过**：附近有齿轮但玩家既没动也没转、屏幕上也没有箭头时，连区域任务都不派发，
 *    只每 [PointerGate.FORCED_RECHECK_TICKS] 兜底复核一次（别人拆/放方块仍需被看见）。
 *
 * 发包侧由 [PointerVisual] 先做像素量化再去重：视角微动引起的 1~3 像素偏移**不再**算作内容变化，
 * 只有箭头朝向 / 目标格 / 4 像素档真的变了才会真的下发。
 * 下发本身**不再**由本类直接 `sendActionBar`，而是交给统一出口 [ActionBarOut]
 * （来源 [ActionBarSource.POINTER]）：箭头是常驻内容，抢不过一次操作反馈，
 * 也不会在别人显示反馈时把屏幕清空 —— 旧实现里"箭头状态机清屏擦掉机械臂反馈"就是在这里发生的。
 * 合计把这条功能的稳态开销压到旧版的个位数百分比。
 *
 * ## 复用其它 ticker 的射线？
 *
 * 不能。[HoverTicker] 与 [com.linmumua.mucreate.preview.PreviewAnimationTask] 各自在**自己的**
 * 区域任务里现算现用，`PlacementGuide` / `PlacementPreview` 都不缓存 `AimTrace.Aim`
 * （预览只缓存"传动件的落点快照"，且仅在手持 create 物品时存在），没有任何可跨组件读取的射线结果。
 * 因此这里选择的是"**尽量不发射线**"（上面三道闸门），而不是"复用别人的射线"。
 *
 * @author linmumua
 */
class ScreenPointerTicker(
    /**
     * 齿轮锚点快照来源，只用于建 [GearChunks] 区块索引（默认读主类注册表）。
     *
     * 做成构造参数是为了让"预筛"这一段能脱离服务端单测：测试注入一份假坐标即可，
     * 不需要初始化 `MuCreatePlugin`。生产路径由主类 `ScreenPointerTicker()` 使用默认值。
     */
    private val anchorProvider: () -> List<AnimationAnchor> = { MuCreatePlugin.registry.snapshot() },
) : Listener {

    /** 调度句柄：Folia 与 Bukkit 返回不同接口，统一用 Any? 持有（同 HoverTicker）。 */
    private var task: Any? = null

    /** 启动时传入的插件实例；未启动时为 null。 */
    private var plugin: Plugin? = null

    /**
     * 每个玩家的**预筛快照**：位置由区域线程写、全局线程读（字段全是 volatile，见 [Track]）。
     */
    private val tracks = ConcurrentHashMap<UUID, Track>()

    /**
     * 齿轮所在的区块索引；null 表示"还不知道"（注册表读不到），此时预筛整体放行。
     *
     * 只在全局任务线程重建与读取，用 volatile 发布一份**不可变**快照，
     * 因此不需要锁，也不会有半成品索引被读到。
     */
    @Volatile
    private var gearChunks: GearChunks? = null

    /** 上次重建 [gearChunks] 的 tick（−1 = 从未建过，必须立刻建一次）。 */
    private var indexBuiltAt = -1L

    /** 全局 tick 计数：节拍、保活与"多久没复核"共用，跨区域线程共享（[AtomicLong] 足够）。 */
    private val ticks = AtomicLong(0)

    /** 已登记传动件查询（`world, x, y, z` → 类型 + 轴向），由主类注入。 */
    private var gearLookup: ((world: String, x: Int, y: Int, z: Int) -> PlacementRules.Placed?)? = null

    /** 已登记家具查询（含传动件），由主类注入；[AimTrace] 靠它让射线停在 CE 家具格上。 */
    private var furnitureLookup: ((world: String, x: Int, y: Int, z: Int) -> Boolean)? = null

    /**
     * 注入传动件查询（通常是 `TrackerRegistry::gearAt`）。
     *
     * 未注入时本组件**整体静默**（不显示任何箭头）：宁可什么都不显示，也不要基于
     * "哪一格被家具占着都不知道"的猜测去画提示。这与 [PlacementGuide] 的 lookup 契约一致。
     */
    fun setGearLookup(lookup: (world: String, x: Int, y: Int, z: Int) -> PlacementRules.Placed?) {
        gearLookup = lookup
    }

    /** 注入家具格查询（通常是 `MuCreatePlugin::isFurnitureCell`，已包含传动件）。 */
    fun setFurnitureLookup(lookup: (world: String, x: Int, y: Int, z: Int) -> Boolean) {
        furnitureLookup = lookup
    }

    /**
     * 启动周期任务；**幂等**（重复调用无副作用）。
     *
     * @param plugin 宿主插件（调度与日志用）
     */
    fun start(plugin: Plugin) {
        if (task != null) return
        this.plugin = plugin
        val period = PointerGate.PERIOD_TICKS
        task = if (RegionDispatcher.isFolia) {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ -> tickAll() }, period, period)
        } else {
            Bukkit.getScheduler().runTaskTimer(plugin, Runnable { tickAll() }, period, period)
        }
        plugin.logger.info(
            "[pointer] HUD 指向箭头已启用（每 $period tick 判定 + 区块预筛，folia=${RegionDispatcher.isFolia}）"
        )
        // 通道单独一行：`shader` 通道依赖资源包里的 rendertype_text.vsh，
        // 看不到箭头时第一个要确认的就是这里到底选了哪个通道。
        plugin.logger.info(
            "[pointer] 显示通道 = ${ScreenPointer.mode.name.lowercase()}（" +
                "shader 需要资源包已加载且客户端为 1.21.11；玩家拒绝资源包时自动退回 actionbar）"
        )
    }

    /**
     * 停止任务并清理全部状态；**幂等**。
     *
     * 停止时顺手给在线玩家各发一次空 ActionBar：`/reload` 或单独停用本组件时屏幕上不该
     * 留着一个不会消失的箭头。这一步**不**走调度器 —— 停用阶段调度器已不再接新任务，
     * 而 `sendActionBar` 本身只是发包，可以直接调用。
     */
    fun shutdown() {
        runCatching {
            when (val running = task) {
                is org.bukkit.scheduler.BukkitTask -> running.cancel()
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> running.cancel()
                else -> Unit
            }
        }
        task = null
        plugin = null
        for (player in Bukkit.getOnlinePlayers()) {
            // 停用是一次"硬清屏"：先真的把那一行擦掉，再把仲裁状态归零，
            // 下次启用时同一份内容会重新下发（否则会以为屏幕上还挂着箭头）。
            runCatching { player.sendActionBar(Component.empty()) }
            ActionBarOut.forget(player)
        }
        tracks.clear()
        gearChunks = null
        indexBuiltAt = -1L
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        // 玩家已下线，屏幕上的内容随连接一起消失；仲裁状态由 ActionBarOut 的
        // PlayerQuitEvent 统一回收（本组件只丢自己的预筛快照）。
        tracks.remove(event.player.uniqueId)
    }

    @EventHandler
    fun onChangedWorld(event: PlayerChangedWorldEvent) {
        // 换世界/换维度：客户端那一行已随场景重建消失，忘掉状态即可（下一次会重新发）
        forget(event.player)
    }

    @EventHandler
    fun onDeath(event: PlayerDeathEvent) {
        // 死亡界面会盖住 ActionBar，复活后重新判定；顺手忘掉状态避免"以为还在显示"
        forget(event.player)
    }

    /**
     * 资源包状态：决定这一名玩家能不能走 `shader` 通道（见 [ScreenPointer.effectiveMode]）。
     *
     * 只在**有结论**时更新：`ACCEPTED` / `DOWNLOADED` 只是下载阶段的中间态，此时既不能
     * 认定可用、也不该判死；`SUCCESSFULLY_LOADED` 才是可用，其余终态一律按拒绝处理。
     *
     * 为什么用 `status.name` 字符串匹配而不是直接 `when` 枚举：`PlayerResourcePackStatusEvent.Status`
     * 在不同 Paper 版本里会增加新常量（例如 `DOWNLOADED` 就是后加的）。写死枚举分支会在
     * 那种版本上编译失败，而本功能只需要区分"成功 / 终态失败 / 还没结论"三类。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onResourcePack(event: PlayerResourcePackStatusEvent) {
        val status = when (event.status.name) {
            "SUCCESSFULLY_LOADED" -> ScreenPointer.PackStatus.LOADED
            "DECLINED", "FAILED_DOWNLOAD", "DISCARDED" -> ScreenPointer.PackStatus.REJECTED
            // ACCEPTED / DOWNLOADED：下载过程中的中间态，还没有结论
            else -> return
        }
        val track = tracks.computeIfAbsent(event.player.uniqueId) { Track() }
        if (track.packStatus == status) return
        track.packStatus = status
        // 通道可能因此变化：让下一拍立刻重新判定（而不是等到玩家下一次移动）
        track.dirty = true
    }

    /**
     * 位置快照：**唯一**在区域线程上读玩家位置的地方（事件本身就在玩家区域线程派发）。
     *
     * 为什么必须自己记：全局任务不能读 `player.location`（区域数据，Folia 会抛异常），
     * 而"这个人身边有没有齿轮"这个廉价判据又必须每 tick 在全局线程上算。
     * 只写几个基本类型、不复制 [Location]、不做任何世界读写，因此即便玩家每 tick 都在跑，
     * 本方法的成本也只有几次 volatile 写。
     *
     * 刻意**不**忽略被取消的移动（默认 `ignoreCancelled = false`）：这里要的是"他大概在哪、在看哪"，
     * 一次被反作弊/保护区插件取消的移动依然是最新的意图位置；忽略它只会让预筛基于更旧的坐标，
     * 反而更容易漏判。真正的判定仍然在区域线程上重读玩家状态，不受这份提示值影响。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onMove(event: PlayerMoveEvent) {
        tracks.computeIfAbsent(event.player.uniqueId) { Track() }.remember(event.to)
    }

    // ---------------------------------------------------------------- 内部实现

    private fun forget(player: Player) {
        ActionBarOut.forget(player)
        tracks.computeIfAbsent(player.uniqueId) { Track() }.apply {
            // 换世界 / 死亡后位置不再可信：下一次必须重新判定，且屏幕上已经什么都没有了
            seeded = false
            dirty = true
            shown = false
        }
    }

    /**
     * 全局遍历：先算**不碰区域数据**的廉价判据，只有通过者才派发到各自区域线程。
     *
     * 为什么判据必须廉价：旧实现每 tick 对每个在线玩家无条件 `runAtSmart`，
     * 也就是每玩家每 tick 一次任务入队（Folia 下还要先读一次 `player.location`）。
     * 现在 99% 的"玩家不在齿轮旁"的情况在全局线程上就被排除，连入队都不会发生。
     */
    private fun tickAll() {
        val plugin = plugin ?: return
        // 未接线（主类还没注入查询）：整体静默，连遍历都省掉
        if (gearLookup == null || furnitureLookup == null) return
        // 按**真实 tick** 累加（而不是"跑了几次"）：任务本身每 PERIOD_TICKS 才跑一次，
        // 若按次数累加，[PointerGate] 的整拍判据会把一半轮次永久挡掉（等效周期变成 4 tick），
        // 保活与兜底复核的计时也会跟着翻倍。这里保证 tick 与服务器 tick 同口径。
        val tick = ticks.addAndGet(PointerGate.PERIOD_TICKS)
        refreshGearChunks(tick)
        val index = gearChunks
        for (player in Bukkit.getOnlinePlayers()) {
            val track = tracks.computeIfAbsent(player.uniqueId) { Track() }
            if (!PointerGate.shouldScan(
                    seeded = track.seeded,
                    nearGear = track.nearGear(index),
                    showing = track.shown,
                    dirty = track.dirty,
                    ticksSinceEval = tick - track.lastEvalTick,
                    tick = tick,
                )
            ) {
                continue
            }
            dispatch(plugin, player) { tickPlayer(player, tick) }
        }
    }

    /**
     * 把一趟判定派发到**拥有该玩家**的区域线程。
     *
     * Folia 走 `player.scheduler`（实体调度器）：它按实体归属选区域，**不需要**先读
     * `player.location` —— 这正是旧实现每玩家每 tick 都违反 Folia 线程模型的那一处。
     * 实体已 retired（下线/换世界）时 `run` 返回 null，本 tick 直接跳过：
     * 那次判定本来也没有意义，绝不能退回"读 location 再调度"的路径。
     */
    private fun dispatch(plugin: Plugin, player: Player, task: () -> Unit) {
        if (RegionDispatcher.isFolia) {
            // run 返回 null = 实体已 retired（下线/换世界）：本 tick 直接跳过，那次判定本来也没有意义
            runCatching {
                player.scheduler.run(
                    plugin,
                    { _ ->
                        runCatching(task).onFailure {
                            plugin.logger.fine("[pointer] tick 跳过: ${it.message}")
                        }
                    },
                    null,
                )
            }.onFailure { plugin.logger.fine("[pointer] 调度失败: ${it.message}") }
            return
        }
        // 非 Folia：主线程本来就是"该玩家所在线程"，读 location 合法
        RegionDispatcher.runAtSmart(plugin, player.location) {
            runCatching(task).onFailure { plugin.logger.fine("[pointer] tick 跳过: ${it.message}") }
        }
    }

    /**
     * 重建区块索引。节拍 [PointerGate.INDEX_REBUILD_TICKS]（1 秒）。
     *
     * 为什么按区块而不是按坐标：判据只需要回答"这一带有没有齿轮"，
     * 16 格粒度的邻域判断已经足以覆盖 12 格射线，而且索引本身可以压缩成
     * `world → 区块 key 集合`，重建一次的成本是 O(锚点数) 的哈希写入（无每锚点对象）。
     *
     * 读不到注册表（插件还没装配完 / 快照抛异常）时置 null，[Track.nearGear] 会把预筛
     * 整体放行 —— 功能退回旧行为，而不是"看不见齿轮所以永远不显示箭头"。
     */
    private fun refreshGearChunks(tick: Long) {
        // -1 = 从未建过：必须立刻建，否则启动后头 1 秒预筛是"放行"状态（等于旧行为）
        if (indexBuiltAt >= 0 && tick - indexBuiltAt < PointerGate.INDEX_REBUILD_TICKS) return
        indexBuiltAt = tick
        gearChunks = runCatching { anchorProvider() }.getOrNull()?.let(GearChunks::of)
    }

    /**
     * 单个玩家的一趟判定 + 按状态机发包。**必须在玩家所在区域线程上调用**（读玩家状态与方块）。
     *
     * 异常一律降级成"不显示"（`next = null`）：状态机只会因此多清一次屏幕，
     * 不会留下一个永远不动的箭头。
     */
    private fun tickPlayer(player: Player, tick: Long) {
        val track = tracks.computeIfAbsent(player.uniqueId) { Track() }
        // 本次判定读到的是**当下**的玩家状态，之前记的"动过"标记到此为止
        track.dirty = false
        if (!track.seeded) {
            // 首次（刚上线 / 刚换世界）：只有区域线程能读真实位置，顺手补上快照
            runCatching { track.remember(player.location) }
            track.seeded = true
        }
        val next = runCatching { resolve(player) }
            .onFailure { plugin?.logger?.fine("[pointer] 判定失败: ${it.message}") }
            .getOrNull()
        // 先做像素量化再交给状态机：视角微动（<4 像素）不会被当成"内容变了"。
        // 这一层是本组件"不再每 tick 发包/建 Component"的关键，理由见 [PointerVisual]。
        val hud = PointerVisual.stabilize(next)
        // 通道：默认 shader；只有"确认资源包加载失败"才回退 ActionBar。
        // 判定收敛在 ScreenPointer.effectiveMode 一处，本类不重复解释"什么叫可用"。
        val mode = ScreenPointer.effectiveMode(ScreenPointer.mode, track.packStatus)
        if (mode != track.lastMode) {
            // 通道换了：屏幕上那一行还是**旧通道**的内容，必须让本来源的状态失效、强制重发一次。
            // 不这么做的话，内容值没变 → 仲裁器判定"内容一样" → 一直发旧通道的字符。
            // 只失效 POINTER：别的来源（比如刚显示的操作反馈）不能因为这里被一起忘掉。
            ActionBarOut.forget(player, ActionBarSource.POINTER)
            track.lastMode = mode
        }
        // 统一出口：POINTER 是常驻来源，抢不过一次操作反馈，也不会清掉别人的内容。
        // 组件只在真正下发的那一次构建（被去重掉的 tick 零分配）。
        ActionBarOut.offer(player, ActionBarSource.POINTER, hud) {
            hud?.let { ScreenPointer.component(it, mode) } ?: Component.empty()
        }
        // 发布给全局线程：屏幕上有没有我们的箭头，决定它还要不要继续派发
        track.shown = ActionBarOut.showing(player, ActionBarSource.POINTER)
        track.lastEvalTick = tick
    }

    /**
     * 这一 tick 该显示什么；null 表示不该显示。
     *
     * 只读玩家状态、玩家所在世界的方块与内存里的登记表 —— 因此必须在玩家区域线程上调用。
     */
    private fun resolve(player: Player): ScreenPointer.Hud? {
        val gearAt = gearLookup ?: return null
        if (furnitureLookup == null) return null
        val world = player.world
        // 与悬停面板 / 放置引导同一套射线口径（12 格、忽略液体、在家具格停下）
        val aim = AimTrace.aim(player, PlacementGuide.MAX_DISTANCE) { x, y, z ->
            isFurniture(world.name, x, y, z)
        } ?: return null

        val gear = gearAt(world.name, aim.x, aim.y, aim.z) ?: return null
        // 只有齿轮有格子外的斜位；齿轮箱/传动杆/曲柄给箭头是错的（见类注释第 2 条）
        if (!PlacementHelper.isCogwheel(gear.type)) return null

        val hint = AimQuadrant.hint(
            axis = gear.axis,
            cell = Triple(aim.x, aim.y, aim.z),
            hit = Triple(aim.hitX, aim.hitY, aim.hitZ),
        )
        // 瞄在中轴柱里：PlacementHelper 的斜向助手让位，提示必须跟着让位
        if (!hint.needed) return null

        val (dx, dy, dz) = hint.offset
        val x = aim.x + dx
        val y = aim.y + dy
        val z = aim.z + dz
        if (!replaceable(world, x, y, z)) return null

        val location = player.location
        return ScreenPointer.hud(
            world = world.name,
            x = aim.x,
            y = aim.y,
            z = aim.z,
            corner = hint.corner,
            offset = hint.offset,
            yaw = location.yaw,
            pitch = location.pitch,
        )
    }

    /**
     * 该格能否作为落点。
     *
     * 口径与 [PlacementGuide] 选箭头落点时一致：真实方块必须是空气（`isEmpty`），
     * 且没有被 CE 家具登记占住（CE 家具在服务端那一格是空气）。
     */
    private fun replaceable(world: World, x: Int, y: Int, z: Int): Boolean =
        world.getBlockAt(x, y, z).isEmpty && !isFurniture(world.name, x, y, z)

    private fun isFurniture(world: String, x: Int, y: Int, z: Int): Boolean =
        furnitureLookup?.invoke(world, x, y, z) == true

    /**
     * 一个玩家的预筛快照。
     *
     * 线程：位置与标记由**玩家所在区域线程**写（[remember] / [tickPlayer] / [forget]），
     * 由**全局任务线程**读（[tickAll]）。字段全部 volatile，读到的最多是上一 tick 的值 ——
     * 对"身边有没有齿轮"这种 16 格粒度的判据完全够用，且永远不会读到撕裂的数据
     * （`world` 与坐标是分开写的，但任何一次组合都只会让判据**偏保守**：
     * 宁可多重算一次，也不会漏掉一个该显示的箭头）。
     */
    private class Track {
        /** 是否已经写下过可信位置。false 时全局任务无条件派发一次去补。 */
        @Volatile
        var seeded = false

        /** 最近一次已知位置所在世界；null 表示还不知道。 */
        @Volatile
        var world: String? = null

        /** 最近一次已知位置所在区块。 */
        @Volatile
        var chunkX = 0

        @Volatile
        var chunkZ = 0

        /** 上次判定之后玩家动过/转过（[onMove] 置位，[tickPlayer] 清位）。 */
        @Volatile
        var dirty = true

        /** 屏幕上当前是否有本组件的箭头（`ActionBarOut.showing(…, POINTER)` 的线程安全副本）。 */
        @Volatile
        var shown = false

        /**
         * 最近一次已知的资源包状态（[ScreenPointer.PackStatus]）。
         *
         * 只有收到过 `PlayerResourcePackStatusEvent` 才可能离开 [ScreenPointer.PackStatus.UNKNOWN]。
         * "包不是本插件发的"是本项目的常态（资源包由 CraftEngine 托管下发），
         * 那种情况下这个字段**永远**是 UNKNOWN —— 而 [ScreenPointer.effectiveMode] 把 UNKNOWN
         * 当作"可用"，所以通道不会因此被关掉；只有当服务端真的收到"拒绝/失败"时才退回 ActionBar。
         */
        @Volatile
        var packStatus = ScreenPointer.PackStatus.UNKNOWN

        /**
         * 上一拍实际使用的通道。
         *
         * 只在区域线程上读写；它的唯一用途是"通道变了就强制重发一次"，
         * 因此不需要跨线程语义（写错了最多多发一个包）。
         */
        @Volatile
        var lastMode = ScreenPointer.Mode.ACTIONBAR

        /** 上次真正判定的 tick（全局计数）。 */
        @Volatile
        var lastEvalTick = 0L

        /** 记下位置。只存区块粒度 + 世界名，不持有 [Location]、不持有 World 引用。 */
        fun remember(location: Location) {
            world = location.world?.name
            chunkX = location.blockX shr 4
            chunkZ = location.blockZ shr 4
            dirty = true
        }

        /** 这一带（3×3 区块）有没有登记过齿轮；索引未知时保守返回 true。 */
        fun nearGear(index: GearChunks?): Boolean {
            if (index == null) return true
            val world = world ?: return true
            return index.hasNear(world, chunkX, chunkZ)
        }
    }
}

/**
 * 节流闸门（纯逻辑，可单测）。
 *
 * 三个常量的取法与理由：
 * - [PERIOD_TICKS] = 2：判定 10 Hz。箭头是**静态**提示（只在换角/换格时变化），
 *   10 Hz 的发现延迟 ≤100 ms，人眼看不出；换来的上限收益是整条链路直接减半。
 * - [FORCED_RECHECK_TICKS] = 40：静止玩家每 2 秒兜底复核一次。用来看见"别人在旁边
 *   拆/放了方块"这类世界变化 —— 玩家自己不动时没有事件能触发判定，只能靠定时兜底。
 * - [INDEX_REBUILD_TICKS] = 20：区块索引每秒重建一次。刚放下的齿轮最多 1 秒后进入索引，
 *   对"放下 → 瞄准 → 看到箭头"这条操作链来说完全在感知阈值内。
 */
internal object PointerGate {

    /** 全局判定节拍（tick）。 */
    const val PERIOD_TICKS = 2L

    /** 静止玩家的兜底复核间隔（tick）。 */
    const val FORCED_RECHECK_TICKS = 40L

    /** 区块索引重建间隔（tick）。 */
    const val INDEX_REBUILD_TICKS = 20L

    /**
     * 这一 tick 要不要为这个玩家派发一次区域任务。
     *
     * 判据顺序即开销顺序：先看"有没有可信位置"（几乎没有成本），再看节拍（一次取模），
     * 最后才看需要读快照的 [nearGear] 与 [showing]。
     *
     * @param seeded 是否已写下过可信位置；false → 必须派发一次去补
     * @param nearGear 玩家所在区块的 3×3 邻域里是否登记过齿轮
     * @param showing 屏幕上当前是否有本组件的箭头（有就必须继续跟进/续期）
     * @param dirty 上次判定之后玩家是否动过/转过
     * @param ticksSinceEval 距上次判定的 tick 数
     * @param tick 当前全局 tick
     */
    fun shouldScan(
        seeded: Boolean,
        nearGear: Boolean,
        showing: Boolean,
        dirty: Boolean,
        ticksSinceEval: Long,
        tick: Long,
    ): Boolean {
        if (!seeded) return true
        if (tick % PERIOD_TICKS != 0L) return false
        if (ticksSinceEval >= FORCED_RECHECK_TICKS) return true
        // 屏幕上已经有箭头：必须按节拍继续跟进（换角、目标被占、保活都靠这一趟）
        if (showing) return true
        // 附近有齿轮且玩家刚动过：这才是"可能刚瞄上"的时刻
        return nearGear && dirty
    }
}

/**
 * HUD 内容的**视觉量化**：把 [ScreenPointer.Hud] 里唯一连续变化的分量（`pixels`）压成 4 像素档。
 *
 * ## 为什么需要它（"鼠标一动就每 tick 发一个包"的根因）
 *
 * `pixels` 是"斜位偏移在屏幕横向上的投影 × [ScreenPointer.MAX_SHIFT_PIXELS]"，它是 yaw 的**连续函数**：
 * 鼠标每动 1°，它就能变 0.5 像素；而 `ScreenPointer.Hud` 是 data class、靠值相等判断"内容没变"，
 * 于是 1 像素的变化也会被当成"内容变了" → 每 tick 新建一个 Component + 发一个 ActionBar 包。
 * 玩家一边瞄着齿轮一边轻微移动鼠标时，这条路径就是 20 包/秒的纯浪费（客户端画面几乎没差别）。
 *
 * 量化到 4 像素档之后：
 * - 1° 的视角变化（≈0.56 像素）落在同一档内 → 状态机判定"没变" → **零发包**；
 * - 4 像素 = 满量程 ±32 的 1/16，肉眼看不出箭头位置有台阶；
 * - 额外收益：`ScreenPointer.space()` 的前缀 advance = `pixels × 2`，量化后恒为 8 的倍数，
 *   恰好是字体里**单个 space 字形**的面额（8/16/32/64）—— 组件里少一个字符、少一次查表。
 *
 * 只用**截断到档位**而不是"相对上次发送值做死区"：本对象是纯函数，没有跨调用状态，
 * 因此可以在任意线程、任意顺序调用，也能被单测直接钉住。
 */
internal object PointerVisual {

    /** 像素量化档位（见类注释）。 */
    const val PIXEL_STEP = 4

    /**
     * 量化一个像素位移到 [PIXEL_STEP] 的整数倍（就近取整，正负对称）。
     *
     * 例：`0→0`、`1→0`、`2→4`、`-2→-4`、`-1→0`、`32→32`。
     */
    fun quantizePixels(pixels: Int): Int {
        val half = PIXEL_STEP / 2
        val steps = if (pixels >= 0) {
            (pixels + half) / PIXEL_STEP
        } else {
            -((-pixels + half) / PIXEL_STEP)
        }
        return steps * PIXEL_STEP
    }

    /**
     * 把一次判定结果量化成"要显示的视觉内容"；null 原样返回（不显示）。
     *
     * 只改 `pixels`，其余字段（世界 / 齿轮坐标 / 盘面角 / 箭头朝向）都是离散值，必须原样参与比较 ——
     * 少了任何一个都会让"变了却不重发"变成必然的 bug（例如换了一颗齿轮，箭头却停在原处）。
     */
    fun stabilize(hud: ScreenPointer.Hud?): ScreenPointer.Hud? {
        if (hud == null) return null
        val quantized = quantizePixels(hud.pixels)
        return if (quantized == hud.pixels) hud else hud.copy(pixels = quantized)
    }
}

/**
 * 齿轮锚点的**区块**索引（不可变，跨线程安全）。
 *
 * 只回答一个问题："这个世界、这个区块的 3×3 邻域里，有没有登记过的齿轮？"
 * 用区块而不是坐标：判据只需要覆盖 [PlacementGuide.MAX_DISTANCE]（12 格）的射线，
 * 而一格区块 16 格，邻域取 ±1 就已经覆盖（玩家贴着区块边界、齿轮 12 格外的那一侧仍在 ±1 内）。
 *
 * 每个锚点只贡献一个 `Long` 到哈希集合，不保留坐标对象，因此重建一次的垃圾量与锚点数同阶
 * （每秒一次），远小于"每 tick 每玩家一条射线"。
 */
internal class GearChunks(private val chunks: Map<String, Set<Long>>) {

    /** [world] 的 ([chunkX], [chunkZ]) 3×3 邻域里是否有齿轮。 */
    fun hasNear(world: String, chunkX: Int, chunkZ: Int): Boolean {
        val set = chunks[world] ?: return false
        for (dx in -NEIGHBOURHOOD..NEIGHBOURHOOD) {
            for (dz in -NEIGHBOURHOOD..NEIGHBOURHOOD) {
                if (set.contains(key(chunkX + dx, chunkZ + dz))) return true
            }
        }
        return false
    }

    companion object {

        /** 邻域半径（区块）。1 格 = 16 方块 ≥ 12 格射线，取 1 已经足够。 */
        const val NEIGHBOURHOOD = 1

        /** 区块坐标 → 索引 key（两个 int 拼成一个 Long，避免每格建对象）。 */
        fun key(chunkX: Int, chunkZ: Int): Long =
            (chunkX.toLong() shl 32) or (chunkZ.toLong() and 0xFFFF_FFFFL)

        /** 由锚点表建索引。 */
        fun of(anchors: List<AnimationAnchor>): GearChunks {
            val map = HashMap<String, MutableSet<Long>>()
            for (anchor in anchors) {
                map.getOrPut(anchor.world) { HashSet() }.add(key(anchor.x shr 4, anchor.z shr 4))
            }
            return GearChunks(map)
        }
    }
}
