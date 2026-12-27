package com.linmumua.mucreate.preview

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.placement.AimTrace
import com.linmumua.mucreate.placement.PlacementHelper
import com.linmumua.mucreate.placement.SurfaceOffset
import com.linmumua.mucreate.placement.toPlacementAim
import com.linmumua.mucreate.sail.SailPlacement
import com.linmumua.mucreate.sail.SailPose
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerItemHeldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 放置预览管理器（单例）。
 *
 * 需求口径与取舍：
 * 1. **只对 `create:*` 物品生效**：识别口径与 [com.linmumua.mucreate.listener.PlacementListener]
 *    完全一致（`minecraft:custom_data` 里的 `craftengine:id`，`item_model` 兜底）；
 * 2. **只对预览者可见**：只走发包虚拟实体（`visibleToNone()` + `visibleTo(player)`）。
 *    **没有真实实体兜底**：发包后端不可用时（[VirtualEntityHub.requireAvailable] 为 false）
 *    预览直接不出现并记录一次失败原因 —— 不生成真实 `ItemDisplay`（见 [spawn]）。
 *    虚拟实体在服务端**根本不存在**，因此 `/kill @e[type=item_display]` 打不到它、
 *    也不进实体追踪表；
 * 3. **瞄准即预览**：Bukkit 没有"准星指向变化"事件，`PlayerInteractEvent` 又只在
 *    真正右键的那一下触发（而那时 CE 已经把家具放下了，预览没有意义），
 *    所以采用与悬停面板/放置引导相同的**每 tick 射线检测**。右键仍会立即收起预览
 *    （见 [PlacementListener] 的调用），下一 tick 若仍瞄准会重新出现；
 *    注意收起发生在这条放置链**之后**，所以放置端读快照时它还在（见 [PreviewTarget] 的说明）；
 * 4. **不漂移**：实体位置恒为方块中心，缩放只改 scale、不动 translation
 *    （见 [PreviewEntity.transformation]）。
 *
 * ## 两类预览
 *
 * | 手持物 | 落点由谁算 | 渲染姿态 | 快照 |
 * |---|---|---|---|
 * | 传动元件（[PreviewEligibility.isTransmission]） | [PlacementHelper.resolve] | 格子中心 + 轴向旋转 | [PreviewTarget] |
 * | 帆（[PreviewEligibility.isSail]） | A4 的 [SailPlacement.resolve]（经 [PlacementHelper.resolveSail]） | 帆布面几何（[SailPose]） | [SailPreviewTarget] |
 *
 * 两条链路的**落点都是纯函数算出来的**，预览与放置调同一份；预览只负责"把它画出来"和
 * "把结果记成快照"。因此不存在"预览一套算法、放置另一套算法"的余地。
 *
 * ## 准入（见 [PreviewEligibility]）
 * - 只有**传动元件**与**帆**才预览；水车 / 飞轮 / 机器 / 仪表 / 外壳 / 其余家具一律不预览、
 *   不写快照，右键时放置端拿不到快照，回落到各自原有放置路径；
 * - 传动件的落点由 [PlacementHelper.resolve] 决定（与真实放置同一份纯函数，键为
 *   [com.linmumua.mucreate.gear.GearType.byId]），且必须通过 [PreviewEligibility.canPlace]
 *   （可替换 + [com.linmumua.mucreate.gear.PlacementRules.validate]）才显示 —— 放不下就不预览；
 * - 帆的落点由 [SailPlacement.resolve] 决定，"能不能放"就是它的结果本身
 *   （平面四邻全占 → [PlacementHelper.SailResolution.NoRoom]，目标被占 → `Occupied`），
 *   不另写一份复核口径。
 *
 * ## 快照（放置端复用）
 * 每 tick 都把「此刻正在显示的落点」整理成一份快照存下来（传动件 → [PreviewTarget]，
 * 帆 → [SailPreviewTarget]）；放置端右键时**优先**读它，
 * 而不是自己再做一次射线 + resolve。这样"预览在哪、就放到哪"是结构上成立的，
 * 不再依赖两次独立计算的输入恰好一致。
 * 快照有过期时间（[SNAPSHOT_TTL_MILLIS]）：过期即等同于"当前没有预览"，放置端回退到自己的射线。
 * 写入时机见 [apply]：**先确认预览实体真的显示出来了，才写快照**——
 * 因此"有快照"与"玩家眼前真有一份预览"是同一件事，不会是"玩家什么都没看见、右键却按那份落点放置"。
 *
 *
 * 性能：每个玩家至多一个预览实体；目标不变时每 tick 只写一次 transformation 与一份新的快照对象；
 * 目标变化时优先 teleport 复用，只有跨世界/实体失效才重建。
 *
 * ## 线程约定
 * - [tick] / [hide] / [purgeStale] / [shutdown] 都必须由**玩家（或目标格）所在区域线程**调用；
 *   [tick] 内部还会校验目标格是否属于当前区域，不属于就收起预览，避免跨区域 spawn/teleport 抛异常。
 * - [targetOf] 是唯一的只读跨线程入口：内部表是 `ConcurrentHashMap`、快照是不可变值对象，
 *   因此任意线程读都安全；但**使用**它的返回值（放置、写世界）仍必须在玩家所在区域线程上。
 *
 * @author linmumua
 */
object PlacementPreview {

    /**
     * 准星射线最大距离（格）。**预览与放置共用这一个值**。
     *
     * 为什么必须单一来源：预览显示的落点与右键时放置端解算的落点必须是同一条射线的结果。
     * 历史上两边各写一个数（预览 8.0、放置 12.0），8~12 格之间就出现「预览早就消失、却能放下去」
     * 的错位；统一成一处常量后，这种口径漂移在结构上不再可能发生。
     *
     * 取 8.0：原版交互距离（生存 4.5 / 创造 5 格）远在它之内，多出的余量只用于台阶、
     * 雪层这类面外斜向瞄准，不会出现"看得见却够不着"。
     */
    const val AIM_DISTANCE = 8.0

    /**
     * 预览快照的存活时间（毫秒）。
     *
     * 预览每 tick（约 50ms）整份替换一次快照，因此"新鲜"等价于"上一两 tick 真的算过这个落点"。
     * 250ms = 5 tick：足以跨过一次普通调度抖动，又远短于玩家能在原地转开视线的时间；
     * 超过它就让放置端回退到自己的射线，绝不拿一份陈旧落点去写世界。
     */
    const val SNAPSHOT_TTL_MILLIS = 250L

    /** 展示实体可见距离系数；只对预览者可见，保持默认 1.0 即可。 */
    private const val VIEW_RANGE = 1.0f

    /**
     * 残留兜底回收时间（毫秒）。
     *
     * 正常路径是每 tick 刷新一次，目标一变就 hide/移动；这个阈值只用于
     * 「玩家所在区域线程卡住、tick 没有跑到」的异常场景，防止实体永久留在世界里。
     *
     * 为什么不取需求里的 100ms：呼吸动画本身周期 2 秒，100ms 的硬存活时间会让预览
     * 永远只能显示 2 帧、根本看不到动画。500ms（10 tick）足以跨过一次普通卡顿，
     * 又远短于"玩家已经走开却还留着预览"的可感知时长。
     */
    private const val STALE_MILLIS = 500L

    /** 玩家 UUID → 当前预览。每个玩家至多一条。 */
    private val previews = ConcurrentHashMap<UUID, PreviewEntity>()

    /**
     * 玩家 UUID → 最近一次算出的落点快照（只为传动件写入）。
     *
     * 拆成独立一张表而不是塞进 [PreviewEntity]：快照的寿命是"几百毫秒"，
     * 实体的寿命是"玩家一直瞄准"，两者生命周期不同（实体复用时快照也要每 tick 换新）。
     * 容器与值都线程安全（`ConcurrentHashMap` + 不可变 [PreviewTarget]），
     * 支撑 tick 线程写、放置事件线程读。
     */
    private val targets = ConcurrentHashMap<UUID, PreviewTarget>()

    /**
     * 玩家 UUID → 最近一次算出的**帆**落点快照（只为帆预览写入）。
     *
     * 与 [targets] 分开两张表而不是合成一个 sealed 值：帆与传动件是两条并列链路，
     * 合成一个类型会让每个读快照的地方都要 `when` 一次，而它们各自只关心自己那一种。
     * 线程约定与 [targets] 完全相同（容器与值都不可变，tick 线程写、右键线程读）。
     */
    private val sailTargets = ConcurrentHashMap<UUID, SailPreviewTarget>()

    /** 驱动任务。 */
    private var animationTask: PreviewAnimationTask? = null

    /** 插件实例；[start] 之前为 null。 */
    private var plugin: Plugin? = null

    /** 生命周期事件监听（退出/切物品/死亡/换世界时立即收起，不等下一 tick）。 */
    private val lifecycleListener = object : Listener {
        @EventHandler
        fun onQuit(event: PlayerQuitEvent) {
            firstSeen.remove(event.player.uniqueId)
            hide(event.player)
        }

        @EventHandler
        fun onItemHeld(event: PlayerItemHeldEvent) {
            // 切到副手/别的物品时，旧预览立刻消失；下一 tick 若新物品仍是 create 物品会重新出现
            hide(event.player)
        }

        @EventHandler
        fun onDeath(event: PlayerDeathEvent) {
            hide(event.player)
        }

        @EventHandler
        fun onChangedWorld(event: PlayerChangedWorldEvent) {
            hide(event.player)
        }
    }

    /**
     * 启动预览系统：注册生命周期监听 + 每 tick 驱动任务。
     *
     * 重复调用无副作用（方便 reload 场景）。
     */
    fun start(plugin: Plugin) {
        if (animationTask != null) return
        this.plugin = plugin
        Bukkit.getPluginManager().registerEvents(lifecycleListener, plugin)
        plugin.logger.info(
            "[preview] 生命周期监听已注册：" +
                "PlayerItemHeldEvent / PlayerQuitEvent / PlayerChangedWorldEvent / PlayerDeathEvent"
        )
        animationTask = PreviewAnimationTask(plugin).also { it.start() }
    }

    /** 插件停用时调用：先停任务，再清理全部实体。 */
    fun shutdown() {
        animationTask?.stop()
        animationTask = null
        val all = previews.values.toList()
        previews.clear()
        targets.clear()
        sailTargets.clear()
        all.forEach { removeEntity(it) }
        plugin = null
    }

    /**
     * 单个玩家的一趟预览更新：识别手持物 → 射线找落点 → 生成/复用/清理实体。
     *
     * 调用约定：必须在玩家所在区域线程上调用（由 [PreviewAnimationTask] 保证）。
     *
     * @param player 目标玩家
     * @param now    当前毫秒时刻（统一传入，保证同一 tick 内所有预览呼吸相位一致）
     */
    fun tick(player: Player, now: Long) {
        if (plugin == null) return
        if (!player.isOnline) {
            hide(player.uniqueId)
            return
        }
        if (player.gameMode == GameMode.SPECTATOR) {
            hide(player.uniqueId)
            return
        }

        val item = player.inventory.itemInMainHand
        val ceId = ceBlockId(item)
        // 只有传动元件与帆显示预览；其余 create 物品（水车 / 机器 / 外壳 / 家具）一律不预览、
        // 不写快照，右键时放置端拿不到快照，自然回落到各自原有的放置路径。
        if (ceId == null || (!PreviewEligibility.isTransmission(ceId) && !PreviewEligibility.isSail(ceId))) {
            hide(player.uniqueId)
            return
        }

        // 射线：与放置端共用 AIM_DISTANCE，忽略液体、跳过可穿透方块，
        // 并在已登记的家具格停下（非传动件家具在服务端是空气，只查方块会穿过去）
        val world = player.world
        val aim = AimTrace.aim(player, AIM_DISTANCE) { x, y, z ->
            MuCreatePlugin.isFurnitureCell(world.name, x, y, z)
        }
        if (aim == null) {
            hide(player.uniqueId)
            return
        }

        if (PreviewEligibility.isSail(ceId)) {
            tickSail(player, world, aim, ceId, item, now)
        } else {
            tickDrivetrain(player, world, aim, ceId, item, now)
        }
    }

    /**
     * 传动件预览：落点由 [PlacementHelper.resolve] 决定（与真实放置同一份规则），
     * 外观按格子中心 + 轴向旋转渲染（传动件已是 CE 托管的透明方块，外观由展示实体负责）。
     */
    private fun tickDrivetrain(
        player: Player,
        world: World,
        aim: AimTrace.Aim,
        ceId: String,
        item: ItemStack,
        now: Long,
    ) {
        val layers = aim.block?.let { SurfaceOffset.snowLayersAt(it) }
        val snapToSnow = layers != null && SurfaceOffset.shouldSnapToSnow(aim.face, true, layers)
        val target = PlacementHelper.resolve(
            heldCeId = ceId,
            aim = aim.toPlacementAim(snapToSnow),
            playerFacing = player.facing,
            cellAt = cellAt(world),
        )
        if (target == null) {
            hide(player.uniqueId)
            return
        }

        // 只有"真的能放下"才预览：与 BlockPlacement.placeAt 同口径（可替换 + 摆放规则）。
        // 不能放就收起并摘掉快照，右键时放置端回落到自己的路径，不会按一份必被拒绝的落点放置。
        val placeable = PreviewEligibility.canPlace(ceId, target, cellAt(world)) { x, y, z ->
            MuCreatePlugin.registry.gearAt(world.name, x, y, z)
        }
        if (!placeable) {
            hide(player.uniqueId)
            return
        }

        val next = target.toPreviewState(world.name, ceId)
        logFirstRecognition(player, ceId, aim, next, target.rule)
        apply(player, next, item, now, placement = target)
    }

    /**
     * 帆预览：落点由 A4 的 [SailPlacement.resolve]（经 [PlacementHelper.resolveSail]）决定，
     * 姿态由 [SailPose] 按模型帆布元素的位置解出。
     *
     * ## 被点的帆优先读「真实 CE 身份 + normal」
     *
     * 判据只走 [SailPlacement.viewOf] → [com.linmumua.mucreate.sail.SailCarrier.probe]：
     * 它先用形状做廉价早退，再从 CE 方块状态读出 `create:<color>_sail` 身份与 `normal` 属性。
     * **不看原版 `iron_trapdoor` 的状态认领帆** —— 六个固定载体状态是"哪些原版状态被我们占用"的
     * 实现细节，玩家的普通活版门可能恰好共用一个形状，凭形状认领会把它当成帆。
     * 因此"这一格是不是帆"的最终判据是 CE 身份，形状只是快速筛。
     *
     * ## 跨 Folia 区域
     *
     * [SailPlacement.viewOf] 要读方块，**只能在拥有该格的区域线程上读**。所以：
     * 1. 进本方法先校验被点格属于当前区域，不属于就收起预览（不在错误线程读世界）；
     * 2. 四邻格的查询回调 [sailCellView] 逐个格再校验一次，跨区的格**按 `Blocked` 处理**；
     * 3. 本条链路自始至终不写世界、不扣物品 —— 预览只读。
     *
     * 边界上"少看到一个可放格"是刻意接受的降级（与传动件预览一致：下一 tick 玩家挪动后自然恢复）。
     * 反过来若在错误线程读世界，抛的是 `IllegalStateException`，会被 `runCatching` 吞成
     * "这一格不可放"，错误照样发生却查不出原因 —— 所以这里选择"明确不读"。
     */
    private fun tickSail(
        player: Player,
        world: World,
        aim: AimTrace.Aim,
        ceId: String,
        item: ItemStack,
        now: Long,
    ) {
        if (!RegionDispatcher.ownsCurrentThread(locationOf(world, aim.x, aim.y, aim.z))) {
            hide(player.uniqueId)
            return
        }

        val click = PlacementHelper.sailClick(aim.toPlacementAim())
        val resolution = PlacementHelper.resolveSail(ceId, click, sailCellView(world))
        val target = (resolution as? PlacementHelper.SailResolution.Placed)?.target ?: run {
            // NoRoom / Occupied / NotFacing / NotSail 都不显示预览，也不写快照：
            // 玩家右键时放置端会重新解算并给出同一结论（同一份纯函数），不会放到别处。
            hide(player.uniqueId)
            return
        }

        val next = target.toPreviewState(world.name)
        logFirstSail(player, ceId, aim, target)
        apply(
            player, next, item, now,
            sail = SailPreviewTarget(
                world = world.name,
                x = target.x, y = target.y, z = target.z,
                ceId = target.identity.ceId,
                normal = target.normal,
                timestamp = now,
            ),
        )
    }

    /**
     * 帆的候选格查询：**只读**，且绝不跨区读。
     *
     * 三档判据，顺序固定：
     * 1. 当前线程不拥有该格 → [SailPlacement.CellView.Blocked]（不读，见 [tickSail]）；
     * 2. 该格是已登记的**非方块家具**（服务端那格是空气）→ `Blocked`：帆放不进去；
     * 3. 其余交给 [SailPlacement.viewOf]：先按 CE 身份认帆（`Sail`），再看可替换（`Free` / `Blocked`）。
     */
    private fun sailCellView(world: World): (Int, Int, Int) -> SailPlacement.CellView = { x, y, z ->
        when {
            !RegionDispatcher.ownsCurrentThread(locationOf(world, x, y, z)) -> SailPlacement.CellView.Blocked
            MuCreatePlugin.isFurnitureCell(world.name, x, y, z) -> SailPlacement.CellView.Blocked
            else -> SailPlacement.viewOf(world.getBlockAt(x, y, z))
        }
    }

    /** 方块格最小角坐标 → 该格原点位置（只用于区域归属判断，不读世界）。 */
    private fun locationOf(world: World, x: Int, y: Int, z: Int): Location =
        Location(world, x.toDouble(), y.toDouble(), z.toDouble())

    /**
     * 落点已算好之后的公共收尾：区域校验 → 让预览实体显示出来 → **确认显示成功之后**才写快照。
     *
     * ## 为什么快照必须写在"确认可见"之后
     * [spawn] 在发包后端不可用时返回 false，[PreviewEntity.show] 的失败也只被 `runCatching` 吞掉
     * （一次展示失败不该打断玩家操作），所以"tick 跑完了"完全不代表"玩家看得见"。若先写快照再 spawn，
     * 就会出现**快照新鲜、玩家眼前却什么都没有**的状态，此时右键仍会按那份落点放置 ——
     * 正是"预览在哪、就放到哪"的反向错位（"我什么都没看见，东西却放到那里了"）。
     *
     * 因此本方法的顺序是：显示 → 判可见 → 写快照。本轮没能让玩家看见预览时，
     * 旧快照必须**摘掉**而不是留着：一份"看不见的落点"比回退到放置端自己的射线更糟，
     * 因为它看起来有权威。
     *
     * 快照里存的 [PreviewState] 就是喂给实体的那个 `next` 实例，两者不各留一份拷贝 ——
     * "快照坐标 == 渲染坐标"由同一个对象保证，而不是靠两处计算碰巧一致。
     *
     * @param placement 传动件的放置助手解算结果。只有传了它才写 [PreviewTarget] 快照，
     *                  供放置端复用；家具预览传 null（它不经过 [PlacementHelper.resolve]）
     * @param sail      帆的落点。只有传了它才写 [SailPreviewTarget] 快照；
     *                  两种快照互斥写（同一玩家同一 tick 只可能走一条链路）
     */
    private fun apply(
        player: Player,
        next: PreviewState,
        item: ItemStack,
        now: Long,
        placement: PlacementHelper.PlacementTarget? = null,
        sail: SailPreviewTarget? = null,
    ) {
        val owner = plugin ?: return
        val location = next.location() ?: run {
            hide(player.uniqueId)
            return
        }

        // Folia：目标格必须属于当前区域，否则 spawn/teleport 会抛跨区异常。
        // 区域边界上偶尔不显示是可以接受的降级（下一 tick 玩家挪动后自然恢复）。
        if (!RegionDispatcher.ownsCurrentThread(location)) {
            hide(player.uniqueId)
            return
        }

        val visible = ensureVisible(player, owner, next, item, location, now)
        if (!visible) {
            // 没有可见预览就不许有快照：两类快照都摘掉，免得被放置端读到一份"看不见的落点"。
            targets.remove(player.uniqueId)
            sailTargets.remove(player.uniqueId)
            return
        }

        // 每 tick 覆盖一次（即使目标没变），这样"快照新鲜"就等价于
        // "上一两 tick 真的算过它、并且当时真的显示在玩家眼前"。
        // 只写本链路对应的那一种：家具预览（既无 placement 也无 sail）两种都不写。
        if (placement != null) {
            targets[player.uniqueId] = PreviewTarget(next, placement, now)
        } else {
            targets.remove(player.uniqueId)
        }
        if (sail != null) {
            sailTargets[player.uniqueId] = sail
        } else {
            sailTargets.remove(player.uniqueId)
        }
    }

    /**
     * 保证玩家此刻有一个**已经对他 `showEntity` 成功**的预览实体在显示 [next]。
     *
     * 返回值就是"玩家眼睛能不能看见"，也是 [apply] 写快照的唯一判据：
     * - [PreviewEntity.shown] 只在 `showEntity` 成功后置位；spawn 失败或 show 失败时保持 false，
     *   于是本轮返回 false、快照被摘掉，下一 tick 重试；
     * - 实体在别的区域或已失效（区块卸载）时，先按**记录坐标**派发删除再重建，不复用死实体。
     *
     * @return true 表示预览此刻确实显示在该玩家眼前
     */
    private fun ensureVisible(
        player: Player,
        owner: Plugin,
        next: PreviewState,
        item: ItemStack,
        location: Location,
        now: Long,
    ): Boolean {
        val current = previews[player.uniqueId]
        if (current != null) {
            // 旧实体若在别的区域/已失效：先按**记录坐标**派发删除，再走新建。
            // 不能在这里直接读 display.location（跨区读会抛异常）。
            if (!RegionDispatcher.ownsCurrentThread(current.location) || !current.isAlive()) {
                previews.remove(player.uniqueId, current)
                removeEntity(current)
            } else if (current.matches(next)) {
                // 目标没变：只推进呼吸动画，不碰位置与物品
                current.touch(now)
                current.animate(now)
                if (!current.shown) current.show(player, owner)
                return current.shown
            } else if (current.state.world == next.world) {
                // 同世界不同格/不同朝向：就地移动 + 换模型
                current.moveTo(next, item, now)
                current.touch(now)
                current.animate(now)
                // 上一轮 show 失败过也要补发一次，与目标没变的分支同口径：
                // 否则"实体一直都在、却始终没发给他"会让快照永远写不进去。
                if (!current.shown) current.show(player, owner)
                return current.shown
            } else {
                previews.remove(player.uniqueId, current)
                removeEntity(current)
            }
        }

        return spawn(player, next, item, location, now)
    }

    /**
     * "这一格是什么"的查询回调：给 [PlacementHelper.resolve] 用。
     *
     * `replaceable` 要三重确认：没有家具登记、没有传动件登记、方块本身可替换。
     * 读方块用 runCatching 兜住 Folia 的跨区域读取异常（读不到就按"不可替换"处理，
     * 于是不会把预览指向一个自己不能写的位置）。
     */
    private fun cellAt(world: World): (x: Int, y: Int, z: Int) -> PlacementHelper.Cell = { x, y, z ->
        val lore = MuCreatePlugin.loreProvider.idAt(world.name, x, y, z)
        val gear = MuCreatePlugin.registry.gearAt(world.name, x, y, z)
        PlacementHelper.Cell(
            ceId = lore?.removePrefix("create:"),
            gear = gear,
            replaceable = lore == null && gear == null &&
                runCatching { world.getBlockAt(x, y, z).isReplaceable }.getOrDefault(false),
        )
    }

    /**
     * 收起某玩家的预览。
     *
     * 线程安全：可在任意线程调用；实体的 remove 会派发到它**生成时记录的坐标**
     * 所在区域（不能在别的区域读实体位置）。
     */
    fun hide(player: Player) = hide(player.uniqueId)

    /** 按 UUID 收起（退出事件等场景）。快照随之作废——没有预览就没有可复用的落点。 */
    fun hide(playerId: UUID) {
        targets.remove(playerId)
        sailTargets.remove(playerId)
        val entity = previews.remove(playerId) ?: return
        removeEntity(entity)
    }

    /** 当前是否有预览（诊断/命令用）。 */
    fun hasPreview(playerId: UUID): Boolean = previews.containsKey(playerId)

    /**
     * 取某玩家**此刻预览正在显示的落点**，供放置端直接复用。
     *
     * 语义："这一份落点是上一两 tick 真正算过、并且此刻正显示在他眼前的"。
     * 后半句由 [apply] 保证：快照只在该玩家**已成功收到预览实体**之后才写入，
     * 显示失败时当场摘掉。因此"有快照"与"玩家眼睛里有这份预览"是同一件事。
     * 只要返回非 null，放置端就不该再自己算一遍 —— 否则两边算法各自演化，
     * 又会回到"预览在这、放到那"的老问题。
     *
     * 线程约定：
     * - 本方法本身可在**任意线程**调用（内部是 `ConcurrentHashMap` + 不可变 [PreviewTarget]）；
     * - 但返回值的**使用**必须在玩家所在区域线程上：放置要写世界，
     *   Folia 下跨区域写会抛异常。实际上唯一的调用方
     *   [com.linmumua.mucreate.listener.CustomBlockListener] 就在 CE 的方块事件里，
     *   已处于该区域线程。
     *
     * 失效情形（任一成立即返回 null）：没有预览 / 预览是家具（不写快照）/
     * 快照超过 [SNAPSHOT_TTL_MILLIS]。过期项会顺手清掉，避免下次还读到同一份旧值。
     *
     * @param playerId 玩家 UUID
     * @param now      当前毫秒时刻（与传给 [tick] 的时钟同源，通常是 `System.currentTimeMillis()`）
     * @return 新鲜可用的落点快照；不可用时返回 null
     */
    fun targetOf(playerId: UUID, now: Long): PreviewTarget? {
        val snapshot = targets[playerId] ?: return null
        if (snapshot.isFresh(now, SNAPSHOT_TTL_MILLIS)) return snapshot
        // 条件式移除：防止踩掉另一线程刚写入的新快照
        targets.remove(playerId, snapshot)
        return null
    }

    /**
     * 取某玩家**此刻预览正在显示的帆落点**，供帆放置端（A12 的 PlaceByPreview）复用。
     *
     * 语义与 [targetOf] 逐条相同：返回非 null 就代表"这份落点是上一两 tick 真算过、
     * 并且此刻正显示在他眼前"。线程约定也一样：本方法可在任意线程调用，
     * 但**使用**返回值（写世界 / 扣物品）必须在玩家所在区域线程上。
     *
     * 与 [targetOf] 分两个入口而不是一个可空联合类型：帆的成果物是
     * 「格 + 身份 + 法线」（[SailPreviewTarget]），传动件是「格 + 轴 + clip + 点击面」
     * （[PreviewTarget]），调用方永远只需要其中一种。
     *
     * @param playerId 玩家 UUID
     * @param now      当前毫秒时刻（与传给 [tick] 的时钟同源）
     * @return 新鲜可用的帆落点快照；不可用时返回 null
     */
    fun sailTargetOf(playerId: UUID, now: Long): SailPreviewTarget? {
        val snapshot = sailTargets[playerId] ?: return null
        if (snapshot.isFresh(now, SNAPSHOT_TTL_MILLIS)) return snapshot
        sailTargets.remove(playerId, snapshot)
        return null
    }

    /**
     * 回收超过 [STALE_MILLIS] 没被刷新过的预览，以及没有对应实体的孤儿快照。
     *
     * 只读 [PreviewEntity.lastRefreshMillis]（volatile）与生成时记录的坐标，
     * 不碰任何实体字段，所以可以从全局调度线程安全调用；
     * 真正的 remove 仍由 [removeEntity] 派发到记录坐标所在区域。
     *
     * 第二段针对 [targets]：spawn / `showEntity` 长期失败时 [previews] 里没有可回收的条目
     * （或条目不可见、[apply] 已经摘掉快照），孤儿快照只能等下次 `hide` 或 [targetOf] 才被清掉。
     * 判据与 [targetOf] 完全相同（超过 [SNAPSHOT_TTL_MILLIS] 即等同于"当前没有预览"），
     * 所以这里不会清掉任何仍在被刷新的快照。
     */
    fun purgeStale(now: Long) {
        for (entry in previews.entries) {
            val entity = entry.value
            if (now - entity.lastRefreshMillis <= STALE_MILLIS) continue
            if (previews.remove(entry.key, entity)) {
                targets.remove(entry.key)
                sailTargets.remove(entry.key)
                removeEntity(entity)
            }
        }
        for (entry in targets.entries) {
            if (entry.value.isFresh(now, SNAPSHOT_TTL_MILLIS)) continue
            // 条件式移除：防止踩掉另一线程刚写入的新快照
            targets.remove(entry.key, entry.value)
        }
        for (entry in sailTargets.entries) {
            if (entry.value.isFresh(now, SNAPSHOT_TTL_MILLIS)) continue
            sailTargets.remove(entry.key, entry.value)
        }
    }

    // ---------------------------------------------------------------- 内部实现

    /**
     * 生成预览实体（**只走发包路径**）。
     *
     * 关键点：
     * - **只对预览者可见**：虚拟实体先 `visibleToNone()` 再 `visibleTo(player)`，
     *   其余玩家从未收到它；
     * - **没有真实实体兜底**：发包后端不可用时先 [VirtualEntityHub.requireAvailable] 打一条
     *   带原因的失败日志并返回 `false`，预览就是不出现。不生成真实 `ItemDisplay`：
     *   那会让"本插件所属真实展示实体为零"这条目标在预览链路上破一个口，
     *   而且失败原因会被"反正还能看见"掩盖掉；
     * - `ItemDisplayTransform.NONE`：按模型原始比例渲染。CE 的物品模型是方块模型，
     *   默认的 FIXED 会套用模型 json 里给物品展示框准备的 0.5 缩放/90° 旋转，
     *   预览会变成半尺寸且躺倒；NONE 才是"世界里的方块"比例（帆的模型同理，
     *   它的 `display.fixed` 同样带 `-90°X` 与 0.5 缩放，见 [SailPose]）；
     * - **先设完整姿态再发布**：`configure` 在 `VirtualEntityHub.attach`（首次下发）之前跑完，
     *   所以客户端收到的第一帧就带着最终物品、朝向与平移 —— 不会先闪一帧"物品在原点、
     *   帆布在格子中间"的中间态。帆的平移尤其要紧：它的锚点是帆布面而不是格子中心。
     *
     * @return true 表示实体已生成**并且**已下发给该玩家（他此刻真的看得见）
     */
    private fun spawn(
        player: Player,
        state: PreviewState,
        item: ItemStack,
        location: Location,
        now: Long,
    ): Boolean {
        val owner = plugin ?: return false
        val world = location.world ?: return false
        if (!VirtualEntityHub.requireAvailable("preview")) return false

        val initialScale = PreviewAnimation.scaleAt(now)
        val displayItem = PreviewEntity.asDisplayItem(item, state.ceId)

        val virtual = VirtualDisplay.item(world, location, displayItem) {
            itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
            viewRange = VIEW_RANGE
            // 全亮：预览常在阴影/洞穴里看，不照亮会黑成一团
            brightness = Display.Brightness(15, 15)
            // 1 tick 插值：每 tick 都会写新 scale，客户端插值一格，呼吸更顺滑
            interpolationDuration = 1
            teleportDuration = 0
            transformation = Transformation(
                state.translation(),
                state.rotation(),
                Vector3f(initialScale, initialScale, initialScale),
                Quaternionf(),
            )
            // 顺序不能反：默认可见性是 All，而 visibleTo 对 All 是幂等的（会直接返回）。
            // 必须先收成 None，再单独加预览者，才能得到"只对本人可见"。
            visibleToNone()
            visibleTo(player)
            label = "preview:${player.name}"
        } ?: run {
            // requireAvailable 已经打过日志；这里返回 false 让 callers 摘掉快照，
            // 世界与物品栏一个字节都没动。
            return false
        }

        val entity = PreviewEntity(player.uniqueId, virtual, state, location)
        entity.touch(now)
        previews.put(player.uniqueId, entity)?.let { old -> removeEntity(old) }
        entity.show(player, owner)
        return entity.shown
    }

    /**
     * 销毁实体：按记录坐标派发到对应区域线程。
     *
     * 即使虚拟实体在服务端不存在，销毁时仍要按 spawn 时记录的坐标派发：
     * 收尾包里带着实体位置，而"按当前线程乱发一份定位到旧区域的销毁包"在 Folia 下
     * 会跨区操作。异常一旦被吞掉，实体就永久泄漏了。
     */
    private fun removeEntity(entity: PreviewEntity) {
        val owner = plugin ?: return
        val at = entity.location.clone()
        runCatching {
            RegionDispatcher.runAtSmart(owner, at) { entity.remove() }
        }.onFailure {
            PreviewAnimationTask.warnOnce(owner, "[preview] 清理预览失败: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /** 每个玩家第一次被识别到的帆（只打一次 info，避免每 tick 刷屏）。 */
    private fun logFirstSail(
        player: Player,
        ceId: String,
        aim: AimTrace.Aim,
        target: PlacementHelper.SailTarget,
    ) {
        // 与传动件共用 firstSeen，但键加前缀：两种链路各自只打一次，互不覆盖。
        if (firstSeen.put(player.uniqueId, "sail:$ceId") == "sail:$ceId") return
        plugin?.logger?.info(
            "[preview] ${player.name} 手持 create:$ceId → 帆落点 ${target.x},${target.y},${target.z}" +
                "（瞄准 ${aim.x},${aim.y},${aim.z} 面 ${aim.face}，规则 ${target.rule}，" +
                "法线 ${SailPose.describe(target.normal)}）",
        )
    }

    /** 每个玩家第一次被识别到的 create 物品（只打一次 info，避免每 tick 刷屏）。 */
    private val firstSeen = ConcurrentHashMap<UUID, String>()

    private fun logFirstRecognition(
        player: Player,
        ceId: String,
        aim: AimTrace.Aim,
        state: PreviewState,
        rule: PlacementHelper.Rule?,
    ) {
        if (firstSeen.put(player.uniqueId, ceId) == ceId) return
        plugin?.logger?.info(
            "[preview] ${player.name} 手持 create:$ceId → 落点 ${state.x},${state.y},${state.z}" +
                "（瞄准 ${if (aim.furniture) "家具" else "方块"} ${aim.x},${aim.y},${aim.z} 面 ${aim.face}，" +
                "轴 ${state.axis}，规则 ${rule ?: "CE 家具姿态"}）",
        )
    }

    /** 取 CE 物品的原始身份（不含命名空间）；口径见 [com.linmumua.mucreate.gear.CeItemId]。 */
    fun ceBlockId(item: ItemStack?): String? = com.linmumua.mucreate.gear.CeItemId.of(item)
}
