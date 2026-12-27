package com.linmumua.mucreate.sail

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import com.linmumua.mucreate.virtual.RotationVirtualSupport
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.concurrent.ConcurrentHashMap

/**
 * 帆的**静态包视觉**：一格帆在没有被风车装配时该显示什么。
 *
 * ## 为什么必须有这一层
 *
 * 载体的每次 appearance 在 `blocks/carriers.yml` 里都带 `transparent: true` ——
 * 那是"**清空原版模型**"，不是"方块本身不可见却照常渲染"。效果是 CE 本体**不画任何几何**：
 * 服务端只提供薄板碰撞（六个 `iron_trapdoor` 固定状态的 AABB），客户端没有可画的模型。
 * 视觉完全由插件发包。没有本类，玩家放下一片帆会得到
 * 「能站、能挡、看不见」的空气板，而且**不报任何错**。
 *
 * ## 一份视觉 = 一份包
 *
 * 16 色与帆框共用同一组六个固定状态，CE 侧模型恒为空，所以**不存在**"CE 画一层、
 * 我们再画一层"的重叠；每个帆格恰好只有一个展示实体。下面的
 * [PacketFurnitureHost.declaresCraftEngineVisual] 判的是"这格是否被别的模块（CE 自己的
 * 家具/传送带等）认领"，仍然必须保留 —— 那是所有权互斥，不是防重复模型。
 *
 * ## 姿态只有一份
 *
 * 全部变换来自 [SailPose]（唯一权威）。预览（A7）与风车（A3）必须调同一个入口，
 * 不允许各自再推一套 —— 两套生产姿态的分歧只会在实机上暴露成"预览对、放下错"。
 *
 * ## 所有权：不覆盖别人，只摘自己
 *
 * 托管层（[PacketFurnitureHost]）是按格共享的：CE 自己发包的格、传送带（A2）的格
 * 都可能在同一张表里。所以：
 *
 * - [publish] 先判 [PacketFurnitureHost.declaresCraftEngineVisual]（CE 已画则**不碰**），
 *   再判现存记录的 `ownerTag` 是否是自己；然后用 `expectedOwnerTag` 走带守卫的登记，
 *   **不靠"登记覆盖后再让 addDisplay 失败"来兜底**；
 * - [retract] 只 `release(cell, expectOwnerTag = "sail")`，只移除本记录里的成员。
 *
 * ## 区块生命周期
 *
 * - 卸载：[retractChunk] 摘掉该区块的展示实体，但**不动持久身份** —— 身份是世界里的
 *   CE 方块（id + `normal` 属性），不在本类里存任何"帆数据"，所以卸载不会丢东西；
 * - 加载：[restoreChunk] 按**真实 CE id + normal** 重新 probe 后复建，缓存过期就修缓存；
 * - 两者都只在拥有该区块的线程上做；[restoreAt] 供命令等非区域线程调用时自动派发。
 *
 * @author linmumua
 */
object SailDisplay {

    /** 在 [PacketFurnitureHost] 里的所有权标记。 */
    const val OWNER_TAG: String = "sail"

    /** 已发布的静态帆：`world|x|y|z` → 句柄。 */
    private val live = ConcurrentHashMap<String, VirtualDisplay>()

    private fun key(world: String, x: Int, y: Int, z: Int): String = "$world|$x|$y|$z"

    // ---------------------------------------------------------------- 姿态

    /** 该格该帆的展示姿态（委托 [SailPose]，保留此别名便于调用方按格取用）。 */
    fun poseFor(x: Int, y: Int, z: Int, normal: SailNormal): SailPose.Pose = SailPose.of(normal)

    // ---------------------------------------------------------------- 发布 / 摘除

    /**
     * 发布（或刷新）一格帆的静态视觉。
     *
     * 重复调用安全：已有存活成员时只更新变换，不重建实体。
     *
     * @return `false` = 未发布（CE 自己画 / 记录属他人 / 包后端不可用 / 物品取不到）。
     *         调用方**不要**把 false 当成"已发布"。
     */
    fun publish(world: World, sail: SailState): Boolean {
        val k = key(world.name, sail.x, sail.y, sail.z)
        val cell = PacketFurnitureHost.Cell.of(world, sail.x, sail.y, sail.z)

        // 1) CE 自己发包的格：再挂一份就是两层模型互相闪
        if (PacketFurnitureHost.declaresCraftEngineVisual(cell)) return false
        // 2) 该格记录属于别的模块（传送带等）：不覆盖、不争抢
        val existing = PacketFurnitureHost.lookup(cell)
        if (existing != null && existing.ownerTag != OWNER_TAG) return false

        val pose = SailPose.of(sail.normal)

        // 已有存活成员：只刷新变换与位置
        live[k]?.takeIf { it.isValid }?.let { current ->
            applyPose(current, pose)
            current.teleport(SailPose.entityLocation(world, sail.x, sail.y, sail.z))
            return true
        }

        val item = displayItem(sail.identity) ?: return false

        // 3) 带所有权守卫的登记：expectOwnerTag 只在"已有记录"时生效，
        //    返回的若仍不是本 owner，说明被别人抢先，直接放弃（不覆盖）
        val box = SailGeometry.plateBox(sail.normal)
        val record = PacketFurnitureHost.register(
            cell = cell,
            furnitureId = sail.identity.ceId,
            variant = sail.normal.ceValue,
            pose = PacketFurnitureHost.Pose(yaw = SailGeometry.modelYawDegrees(sail.normal).toFloat()),
            collision = listOf(
                PacketFurnitureHost.Box(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ),
            ),
            ownerTag = OWNER_TAG,
            expectedOwnerTag = OWNER_TAG,
        )
        if (record.ownerTag != OWNER_TAG) return false

        val display = RotationVirtualSupport.createChunkBoundItem(
            world,
            SailPose.entityLocation(world, sail.x, sail.y, sail.z),
            item,
            "sail",
        ) {
            itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
            billboard = Display.Billboard.FIXED
            interpolationDuration = 0
            teleportDuration = 0
            applyPose(this, pose)
        }
        if (display == null) {
            // 后端不可用：撤掉刚登记的记录，避免"有记录没视觉"的假托管
            PacketFurnitureHost.release(cell, OWNER_TAG)
            MuCreatePlugin.plugin.logger.warning(
                "[sail] ${world.name}(${sail.x},${sail.y},${sail.z}) 的静态帆视觉发布失败：" +
                    "${VirtualEntityHub.unavailableReason ?: "包后端不可用"}",
            )
            return false
        }
        if (!PacketFurnitureHost.addDisplay(cell, display)) {
            runCatching { display.remove() }
            PacketFurnitureHost.release(cell, OWNER_TAG)
            return false
        }
        live[k] = display
        return true
    }

    /**
     * 摘掉一格帆的静态视觉。
     *
     * 只 `release(cell, expectOwnerTag = OWNER_TAG)`：记录属于别人时托管层拒绝，
     * 本类不会误拆传送带/CE 的成员。
     */
    fun retract(world: World, x: Int, y: Int, z: Int): Boolean {
        val k = key(world.name, x, y, z)
        val own = live.remove(k)
        val cell = PacketFurnitureHost.Cell.of(world, x, y, z)
        val released = PacketFurnitureHost.release(cell, OWNER_TAG)
        var removed = false
        for (display in released) {
            if (runCatching { display.remove() }.isSuccess) removed = true
        }
        // 记录已不在表里（例如已被 release 过）时，自己的句柄仍要清掉
        if (own != null && released.none { it === own }) {
            if (runCatching { own.remove() }.isSuccess) removed = true
        }
        return removed
    }

    // ---------------------------------------------------------------- 区块生命周期

    /**
     * 区块卸载：摘掉该区块的静态帆显示，**保留持久身份**。
     *
     * 身份是世界里的 CE 方块（id + `normal`），本类不存帆数据，所以这里只删展示实体
     * 与内存句柄；[SailRegistry] 的缓存条目刻意**保留**，下次加载不必重新 probe。
     *
     * 必须在拥有该区块的线程上调用（区块事件本身就是）。线程不对则不动并告警。
     */
    fun retractChunk(world: World, chunkX: Int, chunkZ: Int): Int {
        if (!ownsChunkThread(world, chunkX, chunkZ)) {
            MuCreatePlugin.plugin.logger.warning(
                "[sail] retractChunk ${world.name}($chunkX,$chunkZ) 不在该区块所属线程，跳过（区块卸载本应已在区域线程）",
            )
            return 0
        }
        var n = 0
        for (k in live.keys.filter { it.startsWith("${world.name}|") }) {
            val parts = k.split('|')
            if (parts.size != 4) continue
            val x = parts[1].toIntOrNull() ?: continue
            val y = parts[2].toIntOrNull() ?: continue
            val z = parts[3].toIntOrNull() ?: continue
            if ((x shr 4) != chunkX || (z shr 4) != chunkZ) continue
            if (retract(world, x, y, z)) n++
        }
        return n
    }

    /**
     * 区块加载：按**真实 CE id + normal** 复建该区块的静态帆。
     *
     * 不信任缓存：每格都 [SailCarrier.probe] 一次，方块已经不是帆（被拆/被替换）就
     * 清缓存并摘显示；法线被改过则修缓存后按新法线复建。
     *
     * 必须在拥有该区块的线程上调用。
     */
    fun restoreChunk(world: World, chunkX: Int, chunkZ: Int): Int {
        if (!ownsChunkThread(world, chunkX, chunkZ)) {
            MuCreatePlugin.plugin.logger.warning(
                "[sail] restoreChunk ${world.name}($chunkX,$chunkZ) 不在该区块所属线程，跳过（区块加载本应已在区域线程）",
            )
            return 0
        }
        var n = 0
        for (cached in SailRegistry.all(world.name)) {
            if ((cached.x shr 4) != chunkX || (cached.z shr 4) != chunkZ) continue
            val actual = SailCarrier.probe(world.getBlockAt(cached.x, cached.y, cached.z))
            if (actual == null) {
                // 方块已不是帆：缓存过期，顺手把残留显示摘掉
                SailRegistry.forget(world.name, cached.x, cached.y, cached.z)
                retract(world, cached.x, cached.y, cached.z)
                continue
            }
            // 法线可能被改过（例如将来支持扳手换向）：以真实方块为准
            SailRegistry.remember(world.name, actual)
            if (publish(world, actual)) n++
        }
        return n
    }

    /**
     * 单格恢复入口（命令 / 非区域线程可用）。
     *
     * 会派发到拥有该格的线程再执行；不信任缓存，按真实 CE 方块复建。
     */
    fun restoreAt(world: World, x: Int, y: Int, z: Int): Boolean {
        val loc = SailPose.entityLocation(world, x, y, z)
        if (!RegionDispatcher.ownsCurrentThread(loc)) {
            RegionDispatcher.runAtSmart(MuCreatePlugin.plugin, loc) { restoreNow(world, x, y, z) }
            return true
        }
        return restoreNow(world, x, y, z)
    }

    private fun restoreNow(world: World, x: Int, y: Int, z: Int): Boolean {
        val actual = SailCarrier.probe(world.getBlockAt(x, y, z)) ?: run {
            SailRegistry.forget(world.name, x, y, z)
            retract(world, x, y, z)
            return false
        }
        SailRegistry.remember(world.name, actual)
        return publish(world, actual)
    }

    /** 摘掉某个世界的全部静态帆视觉（世界卸载）。 */
    fun clearWorld(world: World): Int {
        val prefix = "${world.name}|"
        var n = 0
        for (k in live.keys.filter { it.startsWith(prefix) }) {
            val parts = k.split('|')
            if (parts.size != 4) continue
            val x = parts[1].toIntOrNull() ?: continue
            val y = parts[2].toIntOrNull() ?: continue
            val z = parts[3].toIntOrNull() ?: continue
            if (retract(world, x, y, z)) n++
        }
        return n
    }

    /** 当前已发布的静态帆数量（诊断）。 */
    fun size(): Int = live.size

    /** 停用：清空句柄（展示实体由 [PacketFurnitureHost.clear] 统一释放）。 */
    fun clear() {
        live.clear()
    }

    // ---------------------------------------------------------------- 内部

    private fun ownsChunkThread(world: World, chunkX: Int, chunkZ: Int): Boolean =
        RegionDispatcher.ownsCurrentThread(org.bukkit.Location(world, (chunkX shl 4) + 8.0, 0.0, (chunkZ shl 4) + 8.0))

    /**
     * 把 [SailPose] 的姿态写进一个虚拟展示实体。
     *
     * 用 `Transformation` 而不是矩阵：`VirtualDisplay.transformation` 的 setter 会深拷贝
     * 成不可变快照并按分量去重（见其 KDoc），矩阵写法会绕过这层。
     */
    private fun applyPose(display: VirtualDisplay, pose: SailPose.Pose) {
        display.transformation = Transformation(
            Vector3f(pose.translation),
            Quaternionf(pose.rotation),
            Vector3f(1f, 1f, 1f),
            Quaternionf(),
        )
    }

    /**
     * 把 CE 物品变成「展示实体能渲染出模型」的副本。
     *
     * 与 `CasingDisplay.displayItem` 逐字同一写法：CE 开着 `client-bound-model`，
     * 服务端物品里只有 `custom_data`，模型组件由 CE 在发给客户端的**物品包**里补；
     * 展示实体的物品走实体 metadata，不经过 CE 改写。所以必须显式写
     * `minecraft:item_model = create:<ceId>`，否则帆会渲染成一张没有模型的纸。
     */
    internal fun displayItem(identity: SailIdentity): ItemStack? {
        val base = runCatching {
            CraftEngineItems.byId(Key.of("create", identity.ceId))?.buildBukkitItem()
        }.getOrNull() ?: return null
        if (base.type.isAir) return null
        return base.clone().also {
            it.amount = 1
            val meta = it.itemMeta ?: return@also
            meta.itemModel = org.bukkit.NamespacedKey("create", identity.ceId)
            it.itemMeta = meta
        }
    }
}
