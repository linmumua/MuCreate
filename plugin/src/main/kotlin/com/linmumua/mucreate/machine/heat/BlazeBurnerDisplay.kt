package com.linmumua.mucreate.machine.heat

import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.machine.MachineCarrier
import com.linmumua.mucreate.machine.MachinePose
import com.linmumua.mucreate.machine.MachineCarrier.machineIdOf
import com.linmumua.mucreate.machine.basin.BasinStore
import com.linmumua.mucreate.rotation.display.CasingDisplay
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.bukkit.api.event.CustomBlockBreakEvent
import net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent
import net.momirealms.craftengine.bukkit.api.event.CustomBlockPlaceEvent
import net.momirealms.craftengine.bukkit.api.event.FurnitureBreakEvent
import net.momirealms.craftengine.bukkit.api.event.FurnitureInteractEvent
import net.momirealms.craftengine.bukkit.api.event.FurniturePlaceEvent
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger
import kotlin.math.atan2
import kotlin.math.sin

/**
 * 烈焰人燃烧室的**运行期外观**：一只随加热等级切换模型的小烈焰人展示实体。
 *
 * ## 为什么 CE 侧不能做
 *
 * CE 家具变体是放置期属性，`heat_level` 是放置后的方块状态；CraftEngine 的
 * `item_display` 元素只能在放置时确定 item / 模型，不能随燃料变化。所以 CE 只负责
 * 静态的「笼子 + campfire 火焰」（`create:blaze_campfire`），小烈焰人由本类驱动。
 *
 * ## 模型与数值口径（Create 6.0.10 反编译）
 *
 * - 模型：`AllPartialModels.BLAZE_INERT / BLAZE_IDLE / BLAZE_ACTIVE / BLAZE_SUPER /
 *   BLAZE_SUPER_ACTIVE`，对应资源包里的
 *   `create:block/blaze_burner/blaze/{inert,idle,active,super,super_active}.json`；
 * - `BlazeBurnerRenderer.getBlazeModel`（BlazeBurnerRenderer.java:173-181）：
 *   SEETHING → super / super_active；≥FADING → idle / active（active 还要求块上方有盆且 ≥KINDLED）；
 *   其余（SMOULDERING）→ inert；
 * - `BlazeBurnerRenderer.renderShared`（同文件 97-171 行）：
 *   `animation = headAnimation * 0.175`（`renderSafe` 71 行），
 *   `headY = offset - animation * 0.75`（105 行），`translate(0, headY, 0)`（112 行），
 *   然后 `rotateCentered(horizontalAngle, Direction.UP)`（183-185 行）；
 *   `offsetMult = heatLevel.isAtLeast(FADING) ? 64 : 16`（101 行）；
 *   `offset = sin((renderTick / 16) % 2π) / offsetMult`（102 行）。
 * - `BlazeBurnerBlockEntity`（同文件 70 行）初始 `headAngle =
 *   (AngleHelper.horizontalAngle(facing) + 180) % 360`；有盆时朝该角度，无盆时朝最近玩家。
 *
 * 本类用 ItemDisplay 复刻这些数值：模型仍按方块像素坐标（0..16 = 1 格）渲染，
 * 实体放在 `block 原点 + (0.5, 0.5, 0.5)`，`Transformation.translation.y = headY`、
 * `leftRotation = rotationY(horizontalAngle)`、`scale = 1`（原版渲染器没有缩放小烈焰人）。
 *
 * ## 零真实兜底
 *
 * 该展示实体**只走**发包虚拟实体（服务端不存在实体，`/kill` 打不到、不占实体追踪表）。
 * 发包后端不可用时燃烧室就不显示小烈焰人（记 warning），**不再回退真实 `ItemDisplay`**。
 *
 * 锚点为什么是 0.5 而不是笼子的 0.53125：ItemDisplay 把方块模型画在实体原点的
 * `-0.5..+0.5` 立方体里（模型 y=8 像素 ↔ 实体原点），所以「模型 y=0 平面落在方块底面」
 * 对应 0.5。笼子是 0.53125，只是因为它的包围盒比方块底面还低 0.5 像素
 * （`translation.y = (8 - minY) / 16`，(8-(-0.5))/16 = 0.53125）；而小烈焰人的几何是
 * 6..14 像素、本来就落在方块内部，照 0.53125 放会整体高 1 像素（0.03125 格）。
 *
 * ## 线程
 *
 * 所有生成 / 移除 / 变换写入都经 [RegionDispatcher] 派发到拥有该区块的 region 线程；
 * 全局 ticker 只遍历内存里的快照，不直接碰世界数据。区块加载 / 卸载由
 * [BurnerChunkListener] 的同类事件补建 / 清理（本类注册在它之后，保证 restamp 已执行）。
 *
 * @author linmumua
 */
object BlazeBurnerDisplay : Listener {

    private const val BURNER_ID = "blaze_burner"
    private const val POSE_PREFIX = "burner_display_pose_"

    /** 模型 y=0 平面落在方块底面：ItemDisplay 的模型空间是 -0.5..+0.5，故 0.5。 */
    const val WORLD_TRANSLATION_Y: Float = 0.5f

    /** ticker 周期：20 tick = 1 秒；燃料以秒级变化，没必要每 tick 写 PDC。 */
    private const val PERIOD_TICKS = 20L

    private class BurnerDisplay(
        val key: String,
        private val plugin: Plugin,
        private val logger: Logger,
        val world: World,
        val x: Int,
        val y: Int,
        val z: Int,
        @Volatile var baseY: Double,
        @Volatile var baseYaw: Float,
    ) {

        /** 实体位置副本：Folia 下不能读 `entity.location`（跨区读会抛异常）。 */
        @Volatile
        var location: Location = locationOf(world, x, baseY, z)
            private set

        /**
         * 发包实现的虚拟实体。本类是**纯发包**视觉：ProtocolLib / NMS 不可用时
         * 该燃烧室的小烈焰人就不显示（明确记 warning），**不再回退真实 `ItemDisplay`**。
         */
        @Volatile
        var virtual: VirtualDisplay? = null
            private set

        @Volatile
        private var removed = false

        @Volatile
        private var dead = false

        private var spawnFailures = 0
        private var currentModelId: String? = null
        private var headAnimation = 0f
        private var yaw = baseYaw

        val isDead: Boolean get() = removed || dead

        fun updatePose(newBaseY: Double, newYaw: Float) {
            if (baseY == newBaseY && baseYaw == newYaw) return
            baseY = newBaseY
            baseYaw = newYaw
            location = locationOf(world, x, newBaseY, z)
        }

        fun remove() {
            if (removed) return
            removed = true
            // 虚拟实体：remove() 本身线程安全（只给已下发的玩家发销毁包），不需要再派发到区域线程
            virtual?.let { v ->
                virtual = null
                runCatching { v.remove() }
            }
        }

        /** 在拥有该区块的 region 线程上推进一帧。 */
        fun tick() {
            if (removed || dead) return
            // 区块卸载竞态：ticker 的全局快照可能比 ChunkUnloadEvent 晚一帧；不能在这里
            // 通过 getChunkAt 重新加载已卸载区块（会破坏 Folia 的区域归属）。
            if (!world.isChunkLoaded(x shr 4, z shr 4)) {
                remove()
                return
            }
            val state = BlazeBurnerStore.stateAt(world, x, y, z)
            if (state == null) {
                remove()
                return
            }
            val level = state.heatLevel()
            if (level == HeatLevel.NONE) {
                remove()
                return
            }
            val blockAbove = BasinStore.exists(world, x, y + 1, z)
            val modelId = modelIdFor(level, blockAbove) ?: run {
                remove()
                return
            }

            if (currentModelId != modelId) {
                val stack = displayStack(modelId)
                if (stack == null) {
                    // CE 尚未完成物品注册（例如首次 /ce reload 前）：下一轮再试。
                    return
                }
                currentModelId = modelId
                virtual?.itemStack = stack
            }

            val active = level.ordinal >= HeatLevel.FADING.ordinal && blockAbove
            // 原版是每 tick 追一次（LerpedFloat.Chaser）；本 ticker 每 20 tick 才跑一帧，
            // 用同样的 0.25 会让动画滞后数秒，所以这里直接落到目标值（差异 ≤0.13 格）。
            headAnimation = if (active) 1f else 0f
            val offsetMult = if (level.ordinal >= HeatLevel.FADING.ordinal) 64.0f else 16.0f
            val renderTick = world.gameTime.toFloat()
            val offset = sin((renderTick / 16.0f) % (Math.PI.toFloat() * 2f)) / offsetMult
            // 原版：animation = headAnimation * 0.175（BlazeBurnerRenderer.renderSafe:71），
            // headY = offset - animation * 0.75（renderShared:105）。不能把 0..1 的
            // headAnimation 直接乘 0.75，否则会多下沉 0.62 格。
            val animation = headAnimation * 0.175f
            val headY = offset - animation * 0.75f

            // 有盆时朝家具正面（CE 的 ground yaw），否则缓慢转向最近玩家。
            val targetYaw = if (active) baseYaw else nearestPlayerYaw()
            yaw = lerpAngle(yaw, targetYaw, 0.8f)

            val display = virtual
            if (display == null) {
                spawnNow()
                return
            }
            val transformation = Transformation(
                Vector3f(0f, headY, 0f),
                Quaternionf().rotationY(Math.toRadians(yaw.toDouble()).toFloat()),
                Vector3f(1f, 1f, 1f),
                Quaternionf(),
            )
            // 只在分量真的变化时才发包（见 VirtualTransformDiff）
            display.transformation = transformation
        }

        private fun nearestPlayerYaw(): Float {
            val center = Location(world, x + 0.5, baseY + WORLD_TRANSLATION_Y, z + 0.5)
            val nearest = runCatching {
                world.players.minByOrNull { it.location.distanceSquared(center) }
            }.getOrNull() ?: return baseYaw
            val dx = nearest.location.x - (x + 0.5)
            val dz = nearest.location.z - (z + 0.5)
            if (dx * dx + dz * dz < 1.0E-6) return baseYaw
            return Math.toDegrees(atan2(-dx, dz)).toFloat()
        }

        private fun spawnNow() {
            if (removed || dead || virtual != null) return
            if (spawnFailures >= MAX_SPAWN_ATTEMPTS) {
                dead = true
                return
            }
            val stack = displayStack(currentModelId ?: "blaze_display_inert") ?: return
            // 唯一路径：纯发包虚拟实体。后端不可用就是失败，没有真实实体降级分支。
            if (!VirtualEntityHub.requireAvailable("blaze-burner")) {
                spawnFailures++
                if (spawnFailures >= MAX_SPAWN_ATTEMPTS) {
                    dead = true
                    logger.warning(
                        "[blaze-display] $key 无法创建发包实体，已放弃（该燃烧室不显示小烈焰人）：" +
                            (VirtualEntityHub.unavailableReason ?: "未知"),
                    )
                }
                return
            }
            val created = runCatching {
                VirtualDisplay.item(world, location, stack) {
                    itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
                    billboard = Display.Billboard.FIXED
                    viewRange = 1.0f
                    brightness = CasingDisplay.FULL_BRIGHT
                    interpolationDuration = PERIOD_TICKS.toInt()
                    interpolationDelay = 0
                    teleportDuration = 0
                    // 等价 isVisibleByDefault = true
                    visibleToAll()
                    // 表现某个方块格：区块卸载后由 hub 摘除
                    boundToChunk()
                    transformation = Transformation(
                        Vector3f(0f, 0f, 0f),
                        Quaternionf().rotationY(Math.toRadians(baseYaw.toDouble()).toFloat()),
                        Vector3f(1f, 1f, 1f),
                        Quaternionf(),
                    )
                    label = "blaze-burner:$key"
                }
            }.getOrNull()
            if (created != null) {
                virtual = created
                return
            }
            spawnFailures++
            if (spawnFailures >= MAX_SPAWN_ATTEMPTS) {
                dead = true
                logger.warning(
                    "[blaze-display] $key 连续 $MAX_SPAWN_ATTEMPTS 次无法创建发包实体，已放弃：" +
                        (VirtualEntityHub.unavailableReason ?: "未知"),
                )
            } else {
                logger.fine("[blaze-display] $key 发包实体创建失败($spawnFailures)：${VirtualEntityHub.unavailableReason ?: "未知"}")
            }
        }

        private fun displayStack(modelId: String): ItemStack? {
            val item = runCatching {
                CraftEngineItems.byId(Key.of("create", modelId))?.buildBukkitItem()
            }.getOrNull() ?: return null
            return CasingDisplay.displayItem(item, modelId)
        }

        override fun toString(): String = "BlazeBurnerDisplay($key)"
    }

    private val displays = ConcurrentHashMap<String, BurnerDisplay>()
    private val warnedNoPose = ConcurrentHashMap.newKeySet<String>()
    private var plugin: Plugin? = null
    private var logger: Logger? = null
    private var task: Any? = null
    private var installed = false

    /** 当前跟踪的燃烧室数量（诊断 / 测试）。 */
    val trackedCount: Int get() = displays.size

    fun install(plugin: Plugin) {
        if (installed) return
        installed = true
        this.plugin = plugin
        this.logger = plugin.logger
        plugin.server.pluginManager.registerEvents(this, plugin)

        task = if (RegionDispatcher.isFolia) {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ -> tickAll() }, PERIOD_TICKS, PERIOD_TICKS)
        } else {
            Bukkit.getScheduler().runTaskTimer(plugin, Runnable { tickAll() }, PERIOD_TICKS, PERIOD_TICKS)
        }
        // 启动时已加载的区块：补建一次。区块事件可能早于插件注册，必须有这个兜底。
        rebuildLoaded()
    }

    fun shutdown() {
        runCatching {
            when (val t = task) {
                is org.bukkit.scheduler.BukkitTask -> t.cancel()
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> t.cancel()
            }
        }
        task = null
        runCatching { HandlerList.unregisterAll(this) }
        displays.values.forEach { it.remove() }
        displays.clear()
        plugin = null
        logger = null
        installed = false
    }

    /**
     * 重建 / 刷新一格燃烧室的展示实体（重复调用幂等）。
     *
     * 目前只有 [onInteract] 用它：放置由 [onPlace]、区块加载由 [onChunkLoad]、
     * 启动兜底由 [rebuildLoaded] 各自走 [ensure]。加热状态的变化不靠这里，
     * 由 [tickAll] 每秒重读一次 [BlazeBurnerStore]。
     */
    fun refresh(world: World, x: Int, y: Int, z: Int) {
        if (!installed) return
        val pose = poseFor(world, x, y, z) ?: return
        ensure(world, x, y, z, pose.first, pose.second)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlace(event: FurniturePlaceEvent) {
        val id = ceIdOf(runCatching { event.furniture().id() }.getOrNull()) ?: return
        if (id != BURNER_ID) return
        val loc = runCatching { event.furniture().location() }.getOrElse { event.location() }
        val world = loc.world ?: return
        BlazeBurnerStore.mark(world, loc.blockX, loc.blockY, loc.blockZ)
        writePose(world, loc.blockX, loc.blockY, loc.blockZ, loc.y, loc.yaw)
        ensure(world, loc.blockX, loc.blockY, loc.blockZ, loc.y, loc.yaw)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    fun onInteract(event: FurnitureInteractEvent) {
        val id = ceIdOf(runCatching { event.furniture().id() }.getOrNull()) ?: return
        if (id != BURNER_ID) return
        val loc = event.location()
        val world = loc.world ?: return
        refresh(world, loc.blockX, loc.blockY, loc.blockZ)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBreak(event: FurnitureBreakEvent) {
        val id = ceIdOf(runCatching { event.furniture().id() }.getOrNull()) ?: return
        if (id != BURNER_ID) return
        val loc = event.location()
        val world = loc.world ?: return
        removeAt(world, loc.blockX, loc.blockY, loc.blockZ)
        clearPose(world, loc.blockX, loc.blockY, loc.blockZ)
    }

    // ------------------------------------------------------------ 新载体方块（本批）

    /**
     * 新放置：燃烧室基座由 `MachineBaseDisplay` 画，本类只负责**小烈焰人**：
     * 记姿态（基座 Y + 持久朝向）并出生展示实体。
     *
     * 朝向取自 `MachinePose`（由 `BasinMachines` 的放置监听先写入）；读不到时用本次放置的
     * 玩家朝向现算 —— 两者都是"真实来源"，不是默认 0°。
     * `BlazeBurnerStore.mark` 幂等（已存在则保留燃料），与 `BasinMachines` 重复调用无副作用；
     * 保留它是为了让本类**不依赖** `BasinMachines` 是否已先跑（注册顺序可以变）。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockPlaced(event: CustomBlockPlaceEvent) {
        val bare = machineIdOf(event.customBlock().id().asString()) ?: return
        if (bare != BURNER_ID) return
        val loc = event.location()
        val world = loc.world ?: return
        val x = loc.blockX
        val y = loc.blockY
        val z = loc.blockZ
        BlazeBurnerStore.mark(world, x, y, z)
        val yaw = MachinePose.yawAt(world, x, y, z, bare)
            ?: MachineCarrier.groundYaw(event.player().location.yaw)
        writePose(world, x, y, z, y.toDouble(), yaw)
        ensure(world, x, y, z, y.toDouble(), yaw)
    }

    /**
     * 右键：加热状态可能刚变（投了燃料），按当前姿态重建/刷新小烈焰人。
     *
     * ## 为什么这里也 `ignoreCancelled = true`
     *
     * 历史上这里写的是 `false`，依赖"被 BasinMachines 取消后仍能收到事件"来刷新。
     * 那条路径本身就是**自相矛盾**的：取消的语义是"这事别再有人处理了"，用取消后的
     * 事件继续做业务，等于绕过了保护插件（领地拒绝右键时也会照刷）。
     *
     * 现在改成尊重取消，并由**真正消费的那一方**显式刷新：
     * `BasinMachines.FurnitureListener.onBlockInteract` 在投燃料成功（`interactBurner` 返回 true）
     * 后直接调 [refresh]。于是：
     * - 投料成功 → 由 BasinMachines 显式刷新（本条监听被跳过也无妨）；
     * - 未投料（空手 / 不可燃）→ 事件没被取消，本条正常执行，同样刷新；
     * - 被保护插件取消 → 两条都不动，**这正是要的**。
     *
     * CE 侧语义已实读：`CustomBlockInteractEvent` 是标准 `Cancellable`，`ItemEventListener`
     * 在 `new` 之后立即 `fireAndCheckCancel`，构造器不预取消 —— 所以跳过只会发生在"别人已取消"。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockInteract(event: CustomBlockInteractEvent) {
        if (event.isCancelled) return
        if (event.action() != CustomBlockInteractEvent.Action.RIGHT_CLICK) return
        val bare = machineIdOf(event.customBlock().id().asString()) ?: return
        if (bare != BURNER_ID) return
        val loc = event.location()
        val world = loc.world ?: return
        refresh(world, loc.blockX, loc.blockY, loc.blockZ)
    }

    /** 拆载体方块：移除小烈焰人 + 清姿态（基座视觉与朝向由 `BasinMachines` 的拆除监听清）。 */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockBroken(event: CustomBlockBreakEvent) {
        val bare = machineIdOf(event.customBlock().id().asString()) ?: return
        if (bare != BURNER_ID) return
        val loc = event.location()
        val world = loc.world ?: return
        removeAt(world, loc.blockX, loc.blockY, loc.blockZ)
        clearPose(world, loc.blockX, loc.blockY, loc.blockZ)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkLoad(event: ChunkLoadEvent) {
        if (!installed) return
        val chunk = event.chunk
        BlazeBurnerStore.positionsIn(chunk).forEach { (x, y, z) ->
            val pose = poseFor(chunk.world, x, y, z) ?: return@forEach
            ensure(chunk.world, x, y, z, pose.first, pose.second)
        }
    }

    /**
     * 一格的姿态；读不到时**分辨新旧形态**再决定回退。
     *
     * - 新方块载体（本轮五台之一）：读不到姿态就**跳过并告警**，绝不按 0° 画一个反装的小烈焰人；
     * - 旧 CE 家具：保持原口径（`(y, 0f)`），不改旧存量行为。
     */
    private fun poseFor(world: World, x: Int, y: Int, z: Int): Pair<Double, Float>? {
        readPose(world, x, y, z)?.let { return it }
        val block = runCatching { world.getBlockAt(x, y, z) }.getOrNull() ?: return null
        val isMachineCarrier = MachineCarrier.machineIdOf(MachineCarrier.carrierIdAt(block)) != null
        if (!isMachineCarrier) return y.toDouble() to 0f
        if (warnedNoPose.add("${world.uid}|$x|$y|$z")) {
            logger?.warning("[blaze] ${world.name}($x,$y,$z) 的燃烧室没有持久姿态，跳过小烈焰人复建（保留身份）")
        }
        return null
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkUnload(event: ChunkUnloadEvent) {
        removeChunk(event.chunk)
    }

    // ------------------------------------------------------------------ 纯逻辑（可单测）

    /**
     * 与 `BlazeBurnerRenderer.getBlazeModel`（BlazeBurnerRenderer.java:173-181）同口径。
     *
     * @param blockAbove 方块上方是否有工作盆 / 流体罐（Create 的 `isValidBlockAbove`）
     */
    fun modelIdFor(level: HeatLevel, blockAbove: Boolean): String? = when {
        level == HeatLevel.NONE -> null
        level.ordinal < HeatLevel.FADING.ordinal -> "blaze_display_inert"
        level.ordinal >= HeatLevel.SEETHING.ordinal ->
            if (blockAbove) "blaze_display_super_active" else "blaze_display_super"
        else ->
            if (blockAbove && level.ordinal >= HeatLevel.KINDLED.ordinal) "blaze_display_active" else "blaze_display_idle"
    }

    // ------------------------------------------------------------------ 内部

    private fun tickAll() {
        val plugin = plugin ?: return
        displays.values.forEach { d ->
            if (d.isDead) return@forEach
            RegionDispatcher.runAtSmart(plugin, d.location) { runCatching { d.tick() } }
        }
    }

    private fun ensure(world: World, x: Int, y: Int, z: Int, baseY: Double, yaw: Float): BurnerDisplay? {
        if (!installed) return null
        val p = plugin ?: return null
        val l = logger ?: return null
        val key = keyOf(world, x, y, z)
        val display = displays.compute(key) { _, existing ->
            if (existing != null && !existing.isDead) {
                existing.updatePose(baseY, yaw)
                existing
            } else {
                BurnerDisplay(key, p, l, world, x, y, z, baseY, yaw)
            }
        } ?: return null
        // 首次生成也通过 region thread 排队；重复调用由 spawnNow 的 entity != null 幂等保护。
        RegionDispatcher.runAtSmart(p, display.location) { runCatching { display.tick() } }
        return display
    }

    private fun removeAt(world: World, x: Int, y: Int, z: Int) {
        displays.remove(keyOf(world, x, y, z))?.remove()
    }

    private fun removeChunk(chunk: Chunk) {
        val world = chunk.world
        val cx = chunk.x
        val cz = chunk.z
        displays.values.filter { it.world === world && (it.x shr 4) == cx && (it.z shr 4) == cz }
            .forEach { it.remove() }
        displays.entries.removeIf { (_, d) -> d.world === world && (d.x shr 4) == cx && (d.z shr 4) == cz }
    }

    private fun rebuildLoaded() {
        val p = plugin ?: return
        runCatching {
            Bukkit.getWorlds().forEach { world ->
                world.loadedChunks.forEach { chunk ->
                    val anchor = Location(world, (chunk.x shl 4) + 0.5, 0.0, (chunk.z shl 4) + 0.5)
                    RegionDispatcher.runAt(p, anchor) {
                        BlazeBurnerStore.positionsIn(chunk).forEach { (x, y, z) ->
                            val pose = poseFor(world, x, y, z) ?: return@forEach
                            ensure(world, x, y, z, pose.first, pose.second)
                        }
                    }
                }
            }
        }
    }

    private fun keyOf(world: World, x: Int, y: Int, z: Int): String =
        "${world.uid}|$x|$y|$z"

    private fun ceIdOf(key: Key?): String? =
        key?.takeIf { it.namespace() == "create" }?.value()

    private fun poseKey(x: Int, y: Int, z: Int) =
        NamespacedKey("mucreate", "$POSE_PREFIX${x}_${y}_${z}".replace('-', 'n'))

    private fun pdcOf(world: World, x: Int, z: Int) =
        world.getChunkAt(x shr 4, z shr 4).persistentDataContainer

    private fun writePose(world: World, x: Int, y: Int, z: Int, baseY: Double, yaw: Float) {
        runCatching {
            pdcOf(world, x, z).set(
                poseKey(x, y, z),
                PersistentDataType.LONG_ARRAY,
                longArrayOf(baseY.toRawBits(), yaw.toDouble().toRawBits()),
            )
        }
    }

    private fun readPose(world: World, x: Int, y: Int, z: Int): Pair<Double, Float>? = runCatching {
        val raw = pdcOf(world, x, z).get(poseKey(x, y, z), PersistentDataType.LONG_ARRAY) ?: return null
        if (raw.size < 2) return null
        Double.fromBits(raw[0]) to Double.fromBits(raw[1]).toFloat()
    }.getOrNull()

    private fun clearPose(world: World, x: Int, y: Int, z: Int) {
        runCatching { pdcOf(world, x, z).remove(poseKey(x, y, z)) }
    }

    private fun locationOf(world: World, x: Int, baseY: Double, z: Int): Location =
        // yaw 恒为 0：模型朝向完全由 Transformation.leftRotation 控制，避免实体 yaw
        // 与变换旋转叠加成双倍角度（CasingDisplay 用实体 yaw 承载 CE 元素的基础朝向，
        // 这里的 ItemDisplay 是插件自建实体，没有 CE 元素基础朝向，必须只留一条旋转链路）。
        Location(world, x + 0.5, baseY + WORLD_TRANSLATION_Y, z + 0.5, 0f, 0f)

    private fun lerpAngle(current: Float, target: Float, factor: Float): Float {
        var diff = (target - current + 540f) % 360f - 180f
        if (diff < -180f) diff += 360f
        return (current + diff * factor).let { ((it % 360f) + 360f) % 360f }
    }

    private const val MAX_SPAWN_ATTEMPTS = 5
}
