package com.linmumua.mucreate.machine

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.machine.basin.BasinStore
import com.linmumua.mucreate.machine.heat.BlazeBurnerStore
import com.linmumua.mucreate.machine.logistics.BPos
import com.linmumua.mucreate.machine.logistics.LogisticsStore
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import com.linmumua.mucreate.virtual.RotationVirtualSupport
import com.linmumua.mucreate.virtual.VirtualDisplay
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.concurrent.ConcurrentHashMap

/**
 * 五台机械件的**静态基座视觉**：纯包实体，独立所有权标记 `machine`。
 *
 * ## 为什么不能复用 `PreserveDisplay`
 *
 * `PreserveDisplay` 是"保留家具六类"的视觉层：它的 `targetOf` 走
 * `PreserveCatalog.familyOf`，而本批 5 台**刻意不进那六族** —— 一旦进了，
 * `BlockBehaviorListener.routeOf` 会把它们的放置整体接到 `PreserveCarrier`，
 * 机械业务就被 generic preserve 抢走（详见 [MachineCarrier] 的类注释）。
 * 所以这里是一套**独立**的发布器：同一条包链路、不同 ownerTag、不同身份判定。
 *
 * ## 身份判定只用两样东西
 *
 * 1. **原生 CE 方块 id**（`MachineCarrier.carrierIdAt`，世界事实）；
 * 2. **可信持久姿态**（`MachinePose.yawAt`，放置时写入）。
 *
 * 不扫世界找根、不认领旧家具 UUID、不删任何旧 CE 根 —— 旧存量换根迁移器**不在本批**，
 * 这里只服务"新放置已经是方块"的格子与新方块形态的恢复。
 *
 * ## 区块生命周期：卸载摘视觉、加载按身份复建
 *
 * | 事件 | 做什么 | **不做**什么 |
 * |---|---|---|
 * | 区块卸载 | `detachDisplays` + `remove()` 摘发包成员 | 不 `release` 记录、不删朝向、不动世界方块 |
 * | 区块加载 | 按 [identitiesIn]（PDC / logistics.yml 的身份账本）+ 原生 CE id 复建 | 不扫世界、读不到身份时**不删记录** |
 * | 世界卸载 | 由 `VirtualCleanupListener` 统一 `detachDisplays`（所有 owner 一起处理） | 不删记录 |
 *
 * 读不到 yaw（旧存档 / 写失败）时：**保留身份、跳过重建并告警**，绝不拿 0° 顶上 ——
 * 朝向错了实机上只表现为"机器反着装"，没有日志无法定位。
 *
 * @author linmumua
 */
object MachineBaseDisplay {

    /** 本模块在 [PacketFurnitureHost] 里的所有权标记。**不要**改成 `preserve`。 */
    const val OWNER_TAG: String = "machine"

    /** 已发布的句柄：`world|x|y|z` → 句柄。 */
    private val live = ConcurrentHashMap<String, VirtualDisplay>()

    /** 已告警过的"读不到朝向"格子，避免每 tick / 每次加载刷屏。 */
    private val warnedNoYaw = ConcurrentHashMap.newKeySet<String>()

    private fun keyOf(world: World, x: Int, y: Int, z: Int): String = "${world.uid}|$x|$y|$z"

    // ---------------------------------------------------------------- 发布

    /**
     * 幂等发布一格的基座视觉。
     *
     * @return `false` = 未发布。**调用方不得把 false 当成已发布**（同 `PreserveDisplay.publish` 口径）。
     *         明确拒绝的三种情形：不属于本批 / CE 旧根仍在发包（再挂一份就是两层模型）/ 该格归别的模块。
     */
    fun ensure(world: World, x: Int, y: Int, z: Int, bare: String, yawDegrees: Float): Boolean {
        val base = MachineCarrier.baseOf(bare) ?: return false
        val cell = PacketFurnitureHost.Cell.of(world, x, y, z)
        val logger = runCatching { MuCreatePlugin.plugin.logger }.getOrNull()

        // 0) 世界事实必须是本批载体方块。这条守卫是 fail-closed 的：
        //    过渡期若该格还挂着旧 CE 家具根（世界里是空气）、或已被换成别的方块，
        //    基座视觉一律不画 —— 否则就是"旧根一层 + 包实体一层"的两层模型。
        val block = runCatching { world.getBlockAt(x, y, z) }.getOrNull() ?: return false
        if (MachineCarrier.machineIdOf(MachineCarrier.carrierIdAt(block)) != bare) return false

        // 1) CE 自己还在发包（旧家具根）：本批不做换根迁移，绝不叠第二层
        if (PacketFurnitureHost.declaresCraftEngineVisual(cell)) return false

        // 2) 该格若已被别的模块登记（传送带 / 帆 / preserve），不抢
        val existing = PacketFurnitureHost.lookup(cell)
        if (existing != null && existing.ownerTag != OWNER_TAG) return false

        val key = keyOf(world, x, y, z)
        // 名字**不能**叫 `transformation`：配置 lambda 是 `VirtualDisplay.() -> Unit`，
        // 里面写 `transformation = …` 时同名局部 val 会遮蔽 receiver 的 `var transformation`，
        // 编译期直接报 "val cannot be reassigned"。这里显式区分成 targetTransform。
        val targetTransform = transformationOf(base, yawDegrees)
        val pose = PacketFurnitureHost.Pose(yaw = yawDegrees)

        // 3) 存活句柄优先：只刷新，不重建（重建会丢 interpolation / 让客户端闪一帧）
        val current = live[key]?.takeIf { it.isValid }
        if (current != null && existing != null) {
            PacketFurnitureHost.updatePose(cell, pose)
            current.transformation = targetTransform
            return true
        }
        // 3b) 句柄还在但记录没了 / 句柄已失效：先回收，避免包实体永久残留
        if (current != null) {
            live.remove(key)
            runCatching { current.remove() }
        }

        val item = displayItem(base.itemId) ?: run {
            logger?.warning("[machine] $bare 取不到 CE 物品 ${base.itemId}，无法发布基座视觉")
            return false
        }

        // 4) 登记：ownerTag 与 expectedOwnerTag 都是本模块（不覆盖他人）
        val record = PacketFurnitureHost.register(
            cell = cell,
            furnitureId = bare,
            variant = null,
            pose = pose,
            collision = emptyList(),
            // 交互路由留空：这 5 台的右键由各模块自己在 CustomBlockInteractEvent 上处理，
            // 这里编一个假路由只会让后来人以为"基座键有业务消费者"。
            interaction = PacketFurnitureHost.Interaction(null, null),
            visualSource = PacketFurnitureHost.VisualSource.PLUGIN_PACKET,
            ownerTag = OWNER_TAG,
            expectedOwnerTag = OWNER_TAG,
        )
        if (record.ownerTag != OWNER_TAG) return false

        val display = RotationVirtualSupport.createChunkBoundItem(
            // 锚点必须取格底中心（[MachineCarrier.anchorLocation]）：CE 家具元素的原点在
            // 格的底中心，而本批的 translation.y 是照 CE 配置抄来的。用方块中心会
            // 把整台底座抬高半格（动力臂铜板会因此压进 ArmAnimator 的底座关节）。
            world, MachineCarrier.anchorLocation(world, x, y, z), item, OWNER_TAG,
        ) {
            itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
            billboard = Display.Billboard.FIXED
            interpolationDuration = 0
            teleportDuration = 0
            // 左侧是 receiver（VirtualDisplay）的属性，右侧是上面的局部（已改名，不会遮蔽）
            transformation = targetTransform
            // 燃烧室：旧配置 brightness 锁 15/15，否则夜里整台被环境光压暗
            base.lightLevel?.let { level -> brightness = Display.Brightness(level, level) }
        }
        if (display == null) {
            logger?.warning("[machine] $bare 基座视觉发布失败（纯包后端不可用，不回退真实展示实体）")
            releaseIfNewlyRegistered(cell, existing)
            return false
        }
        if (!PacketFurnitureHost.addDisplay(cell, display)) {
            runCatching { display.remove() }
            releaseIfNewlyRegistered(cell, existing)
            return false
        }
        live[key] = display
        return true
    }

    /**
     * 拆除一格基座视觉（破坏路径）。
     *
     * 只 `release(cell, OWNER_TAG)`：记录属于别人时托管层拒绝且不改动。
     */
    fun retract(world: World, x: Int, y: Int, z: Int): Boolean {
        val key = keyOf(world, x, y, z)
        val own = live.remove(key)
        val cell = PacketFurnitureHost.Cell.of(world, x, y, z)
        val released = PacketFurnitureHost.release(cell, OWNER_TAG)
        var removed = false
        for (display in released) {
            if (runCatching { display.remove() }.isSuccess) removed = true
        }
        if (own != null && released.none { it === own }) {
            if (runCatching { own.remove() }.isSuccess) removed = true
        }
        return removed
    }

    // ---------------------------------------------------------------- 区块生命周期

    /**
     * 区块卸载：**只摘视觉成员**，保留记录（身份/姿态不丢）。
     *
     * 与 `PreserveDisplay.retractChunk` 的做法不同是刻意的：那个实现会 `release` 记录，
     * 而本模块的恢复链**不依赖 Host 记录**（它读 PDC / logistics.yml 的身份账本），
     * 但保留记录仍是更低风险的语义 —— 卸载只是"客户端暂时看不见"。
     */
    fun detachChunk(world: World, chunkX: Int, chunkZ: Int): Int {
        var n = 0
        val prefix = "${world.uid}|"
        for (key in live.keys.filter { it.startsWith(prefix) }) {
            val parts = key.split('|')
            if (parts.size != 4) continue
            val x = parts[1].toIntOrNull() ?: continue
            val z = parts[3].toIntOrNull() ?: continue
            if ((x shr 4) != chunkX || (z shr 4) != chunkZ) continue
            val y = parts[2].toIntOrNull() ?: continue
            live.remove(key)
            val cell = PacketFurnitureHost.Cell.of(world, x, y, z)
            PacketFurnitureHost.detachDisplays(cell, OWNER_TAG).forEach { d ->
                runCatching { d.remove() }
            }
            n++
        }
        return n
    }

    /**
     * 区块加载：按**身份账本 + 原生 CE id** 复建该区块的基座视觉。
     *
     * 身份账本（[identitiesIn]）：
     * - basin → `BasinStore.positionsIn`（PDC 键 `basin_*`）
     * - blaze_burner → `BlazeBurnerStore.positionsIn`（PDC 键 `burner_*`）
     * - chute / depot / mechanical_arm → `logistics.yml` 的 `chutes` / `depots` / `arms`
     *
     * 三道闸门（任一不过都**只是跳过**，不删任何记录）：
     * 1. 该格方块必须是本批载体（原生 CE id 相符）；
     * 2. 该格必须有可信朝向；
     * 3. 该格没有别的模块登记。
     */
    fun restoreChunk(world: World, chunkX: Int, chunkZ: Int): Int {
        val logger = runCatching { MuCreatePlugin.plugin.logger }.getOrNull()
        var n = 0
        for (identity in identitiesIn(world, chunkX, chunkZ)) {
            val (x, y, z, bare) = identity
            val block = world.getBlockAt(x, y, z)
            val actual = MachineCarrier.machineIdOf(MachineCarrier.carrierIdAt(block))
            if (actual != bare) {
                // 世界事实不是本批载体：可能是旧家具根还在、也可能这格已经被拆。
                // **不删记录**（账本归业务模块管），只跳过。
                continue
            }
            val yaw = MachinePose.yawAt(world, x, y, z, bare)
            if (yaw == null) {
                if (warnedNoYaw.add("${world.uid}|$x|$y|$z|$bare")) {
                    logger?.warning(
                        "[machine] ${world.name}($x,$y,$z) 的 $bare 没有持久朝向，跳过基座复建" +
                            "（保留身份，不按 0° 猜）",
                    )
                }
                continue
            }
            if (ensure(world, x, y, z, bare, yaw)) n++
        }
        return n
    }

    /**
     * 启动兜底：只对**已加载区块**里的已登记身份复建。
     *
     * 为什么需要：插件启用时已经在线的区块不会补发 `ChunkLoadEvent`，
     * 没有这一步，重启后主城/出生点附近的机械件会一直没有基座模型。
     * 这**不是世界扫描**：枚举的是各模块自己的身份账本（内存表 + 本模块的 PDC 键），
     * 与 `BlazeBurnerDisplay.rebuildLoaded` 同范式。
     *
     * @return 已派发复建任务的区块数（复建本身在各区块的区域线程上异步执行，
     *         所以不是"已复建的格数"——不要把它当成功率用）
     */
    fun restoreLoaded(plugin: Plugin): Int {
        var scheduledChunks = 0
        runCatching {
            for (world in plugin.server.worlds) {
                for (chunk in world.loadedChunks) {
                    val anchor = Location(world, (chunk.x shl 4) + 0.5, 0.0, (chunk.z shl 4) + 0.5)
                    RegionDispatcher.runAt(plugin, anchor) {
                        runCatching { restoreChunk(world, chunk.x, chunk.z) }
                    }
                    scheduledChunks++
                }
            }
        }.onFailure {
            runCatching { plugin.logger }.getOrNull()
                ?.warning("[machine] 启动兜底复建基座视觉失败: ${it.message}")
        }
        return scheduledChunks
    }

    /** 停用：清句柄（记录由 `PacketFurnitureHost.clear()` 统一清）。 */
    fun clear() {
        live.clear()
        warnedNoYaw.clear()
    }

    fun size(): Int = live.size

    // ---------------------------------------------------------------- 身份账本

    /** 一条待复建身份：`x, y, z, bareId`。 */
    private data class Identity(val x: Int, val y: Int, val z: Int, val bare: String)

    private fun identitiesIn(world: World, chunkX: Int, chunkZ: Int): List<Identity> {
        val out = ArrayList<Identity>(8)
        val chunk = runCatching { world.getChunkAt(chunkX, chunkZ) }.getOrNull() ?: return out

        // 1) 区块 PDC 账本（basin / blaze_burner）
        runCatching {
            BasinStore.positionsIn(chunk).forEach { (x, y, z) ->
                out += Identity(x, y, z, MachineCarrier.BASIN)
            }
        }
        runCatching {
            BlazeBurnerStore.positionsIn(chunk).forEach { (x, y, z) ->
                out += Identity(x, y, z, MachineCarrier.BLAZE_BURNER)
            }
        }

        // 2) logistics.yml 账本（chute / depot / mechanical_arm）
        val worldName = world.name
        fun inChunk(p: BPos) = p.world == worldName && p.chunkX == chunkX && p.chunkZ == chunkZ
        LogisticsStore.chutes.filter(::inChunk).forEach { out += Identity(it.x, it.y, it.z, MachineCarrier.CHUTE) }
        LogisticsStore.depots.filter(::inChunk).forEach { out += Identity(it.x, it.y, it.z, MachineCarrier.DEPOT) }
        LogisticsStore.arms.keys.filter(::inChunk)
            .forEach { out += Identity(it.x, it.y, it.z, MachineCarrier.MECHANICAL_ARM) }
        return out
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 失败收尾时只清"本次新建"的记录。
     *
     * 进入 [ensure] 时若该格已有本模块记录（`existing != null`），说明是幂等修复，
     * 清掉会把已有身份一起毁掉 —— 所以只在新登记时 release。
     */
    private fun releaseIfNewlyRegistered(cell: PacketFurnitureHost.Cell, existingBefore: PacketFurnitureHost.Record?) {
        if (existingBefore == null) PacketFurnitureHost.release(cell, OWNER_TAG)
    }

    /**
     * 基座姿态：`translation.y` 取配置原值，`leftRotation = Ry(-yaw)`。
     *
     * 锚点（实体位置）由 [MachineCarrier.anchorLocation] 决定：X/Z 在方块水平中心、
     * Y 在格底面。两者必须成对使用 —— 这些 `translation.y` 是照 CE 家具配置抄的，
     * 换成方块中心就会让整台底座抬高半格（见 [MachineCarrier.ANCHOR_Y]）。
     *
     * 口径与 `PreserveGeometry.transformationOf` 一致（`leftRotation` 用 **负** yaw：
     * 项目 yaw 是俯视顺时针，而 joml 的 `rotationY` 是标准数学正方向）。
     * 本批 5 台元素都**没有** `rotation` 字段，所以这里不需要元素自身旋转的复合。
     */
    private fun transformationOf(base: MachineCarrier.Base, yawDegrees: Float): Transformation {
        val leftRotation = Quaternionf().rotationY(Math.toRadians(-yawDegrees.toDouble()).toFloat())
        return Transformation(
            Vector3f(0f, base.translationY.toFloat(), 0f),
            leftRotation,
            Vector3f(1f, 1f, 1f),
            Quaternionf(),
        )
    }

    /**
     * CE 物品 → 展示实体能渲染出模型的副本（显式补 `item_model`）。
     *
     * 与 `PreserveDisplay.displayItem` / `SailDisplay.displayItem` 同一写法：CE 开着
     * `client-bound-model`，服务端物品里只有 `custom_data`，模型组件由 CE 在**物品包**里补；
     * 展示实体的物品走实体 metadata，不经 CE 改写，所以必须显式写 `item_model`。
     */
    private fun displayItem(ceId: String): ItemStack? {
        val bare = ceId.substringAfter(':')
        val base = runCatching { CraftEngineItems.byId(Key.of(MachineCarrier.NS, bare))?.buildBukkitItem() }
            .getOrNull() ?: return null
        if (base.type.isAir) return null
        return base.clone().also {
            it.amount = 1
            val meta = it.itemMeta ?: return@also
            meta.itemModel = NamespacedKey(MachineCarrier.NS, bare)
            it.itemMeta = meta
        }
    }
}
