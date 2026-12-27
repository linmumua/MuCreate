package com.linmumua.mucreate.preserve

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import com.linmumua.mucreate.virtual.RotationVirtualSupport
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * 保留家具的**纯包视觉**：网格里没有实体、也没有可见方块时的模型来源。
 *
 * ## 视觉来源只有一份
 *
 * - 托管层按格共享：CE 自己发包的格、别的模块的格一律**不碰**（再挂一份就是两层模型互相闪）；
 * - 登记走带守卫的 `register(..., expectedOwnerTag = OWNER_TAG)` 并**校验返回记录的 ownerTag**
 *   —— `register` 归属不符时**不返回 null**，只判空会把别人的格当自己登记成功。
 *
 * ## 两种写入模式（这是本轮修的关键区分）
 *
 * | 模式 | 允许条件 | 用途 |
 * |---|---|---|
 * | [Mode.NEW] | 该格**没有任何** Host 记录，且没有 CE 发包 | 玩家放置：绝不覆盖已有家具 |
 * | [Mode.REPAIR] | 该格记录属于本模块**且** `visualSource == PLUGIN_PACKET` | 区块加载复建、迁移收尾 |
 *
 * **`REPAIR` 也拒绝 `CRAFTENGINE` 记录**：那是 `adoptLegacy` 留下的"旧根仍归我"的证据，
 * CE 此刻可能还在发包。把它当可覆盖会同时造成两层模型与"所有权被悄悄改写成纯包"。
 * 迁移流程必须先删根、再显式 `release` 那条认领记录，之后才允许 `REPAIR`。
 *
 * ## 姿态完整来自配置（不是硬编码，也不是只听 translation）
 *
 * [PreserveCatalog.Element] 的 `position`（实体在格内偏移）、`translation`（模型相对实体原点）、
 * `scale`、`rotation` 全部被消费，另加整体朝向 `yaw`（物品规则 `rotation: four`）。
 * 只有"解析出来的强类型字段"才算被消费 —— 只把原映射塞进 `raw` 不算。
 *
 * ## 配置初始姿态后才发布
 *
 * [RotationVirtualSupport.createChunkBoundItem] 的 `configure` 在首次下发**之前**执行
 * （与 `world.spawn` 的 consumer 同语义），所以变换写完才发包，客户端不会先看到一帧初始态。
 *
 * ## 后端不可用 = 明确失败
 *
 * 纯包后端不可用时返回 `false` 并告警，**不回退真实 `ItemDisplay`**。
 *
 * @author linmumua
 */
object PreserveDisplay {

    /** 在 [PacketFurnitureHost] 里的所有权标记。 */
    const val OWNER_TAG: String = "preserve"

    /** 交互路由键前缀（监听器按 `preserve.<family>` 分派）。 */
    const val KEY_PREFIX: String = "preserve"

    /** 写入模式。 */
    enum class Mode {
        /** 玩家放置：该格必须完全空闲。 */
        NEW,

        /** 幂等修复：区块复建 / 迁移收尾。只允许覆盖本模块的纯包记录。 */
        REPAIR,
    }

    /**
     * 一次发布所需的**真实**姿态上下文。
     *
     * 刻意做成一个对象而不是散参数：`variant`/`yaw`/`element` 三者共同决定模型位置，
     * 少传一个就会静默退回"地面家具"的形态（墙挂、吊顶、四向朝向全错）。
     */
    data class Target(
        val entry: PreserveCatalog.Entry,
        /** 真实变体（来自配置或旧家具的 `currentVariant()`），**不默认 ground**。 */
        val variant: PreserveCatalog.Variant,
        /** 整体朝向（度）。 */
        val yaw: Float,
        /** 该变体里要渲染的元素（`item_display`）。 */
        val element: PreserveCatalog.Element,
        /** 家族。 */
        val family: PreserveCatalog.Family,
    )

    /** 已发布的展示实体：`world|x|y|z` → 句柄。 */
    private val live = ConcurrentHashMap<String, VirtualDisplay>()

    /** 已经告警过的"配置带 rotation"格子，避免刷屏。 */
    private val warnedRotation = ConcurrentHashMap.newKeySet<String>()

    private fun key(world: String, x: Int, y: Int, z: Int): String = "$world|$x|$y|$z"

    /**
     * 从配置解析出一个 [Target]；无法确定变体时返回 `null`（**不默认成 ground**）。
     *
     * @param variantName 显式变体名；`null` 时仅在"该家具只有一个变体"时采用它
     */
    fun targetOf(
        entry: PreserveCatalog.Entry,
        variantName: String?,
        yaw: Float,
    ): Target? {
        val family = PreserveCatalog.familyOf(entry.id) ?: return null
        val variant = if (variantName != null) {
            entry.variant(variantName) ?: return null
        } else {
            // 只有一个变体才敢用它；多变体必须由调用方指名，否则会静默落到某个变体上
            entry.soleVariant() ?: return null
        }
        val element = variant.elements.firstOrNull { it.type == "item_display" } ?: return null
        return Target(entry = entry, variant = variant, yaw = yaw, element = element, family = family)
    }

    // ---------------------------------------------------------------- 发布 / 摘除

    /**
     * 发布一格的保留家具视觉，并按 [mode] 在托管层登记/刷新归属。
     *
     * @return `false` = 未发布（配置取不到、CE 自己发包、格位不属于本模块、模式不允许、后端不可用）。
     *         **调用方不得把 false 当成已发布**。
     */
    fun publish(world: World, x: Int, y: Int, z: Int, target: Target, mode: Mode = Mode.NEW): Boolean {
        val logger = MuCreatePlugin.plugin.logger
        val where = "${world.name}($x,$y,$z)"
        val id = target.entry.id
        val cell = PacketFurnitureHost.Cell.of(world, x, y, z)
        val existing = PacketFurnitureHost.lookup(cell)

        // 1) CE 自己发包的格：再挂一份就是两层模型（含 adoptLegacy 留下的旧根记录）
        if (PacketFurnitureHost.declaresCraftEngineVisual(cell)) return false

        // 2) 归属与模式判定
        when (mode) {
            Mode.NEW -> if (existing != null) {
                // 玩家放置不允许覆盖任何已有登记（含本模块自己的）：
                // 覆盖会让上一件的视觉句柄与掉落归属一起丢失
                return false
            }
            Mode.REPAIR -> {
                val own = existing ?: return false
                if (own.ownerTag != OWNER_TAG) return false
            }
        }

        warnOnUnverifiedRotation(logger, where, id, target.element)

        val collision = PreserveGeometry.collisionOf(target.family, target.variant)
        val interaction = PacketFurnitureHost.Interaction(
            hitbox = PreserveGeometry.clickBoxOf(target.variant),
            key = keyOf(id),
        )
        val pose = PacketFurnitureHost.Pose(yaw = target.yaw)
        val transformation = PreserveGeometry.transformationOf(target.element, target.yaw)
        val location = PreserveGeometry.entityLocation(world, x, y, z, target.element, target.yaw)

        // 3) 存活句柄优先：只刷新，不重建。
        //    必须先于 register —— register 会新建记录、其 displays 为空，
        //    旧句柄就此从记录脱落，之后 release 拿不到，包实体永远留在客户端。
        val handleKey = key(world.name, x, y, z)
        val current = live[handleKey]?.takeIf { it.isValid }
        if (current != null && existing != null) {
            PacketFurnitureHost.updatePose(cell, pose)
            PacketFurnitureHost.updateCollision(cell, collision)
            PacketFurnitureHost.updateInteraction(cell, interaction)
            current.transformation = transformation
            current.teleport(location)
            return true
        }
        // 3b) 有存活句柄但**没有**登记记录（记录被别处 release/丢弃过）：
        //     这条句柄已经不再被任何记录引用，若直接走到下面 `live[key] = display`，
        //     旧句柄既不会进 record.displays、也不会被 remove —— 包实体将永久残留在客户端。
        //     所以必须先显式回收，再继续新建。
        if (current != null) {
            live.remove(handleKey)
            runCatching { current.remove() }
            logger.warning(
                "[preserve] $where 的 $id 存在未被记录引用的旧视觉句柄，已回收后重建" +
                    "（说明该格记录曾被外部释放，请核对是否有其他模块在同格释放过记录）",
            )
        } else {
            // 句柄存在但已失效（实体被外部移除）：同样清掉，避免后续 release 拿到死句柄
            live.remove(handleKey)
        }

        // 4) 带所有权守卫的登记，并校验返回记录确实属于本模块
        val record = PacketFurnitureHost.register(
            cell = cell,
            furnitureId = id,
            variant = target.variant.name,
            pose = pose,
            collision = collision,
            interaction = interaction,
            ownerTag = OWNER_TAG,
            expectedOwnerTag = OWNER_TAG,
        )
        if (record.ownerTag != OWNER_TAG) return false

        val item = displayItem(target.element.item ?: target.entry.settingsItem ?: id) ?: run {
            logger.warning("[preserve] $where 的 $id 取不到 CE 物品，无法发布视觉")
            releaseIfOwned(cell, mode, existing)
            return false
        }

        val display = RotationVirtualSupport.createChunkBoundItem(world, location, item, OWNER_TAG) {
            itemDisplayTransform = itemTransformOf(target.element.displayTransform)
            billboard = billboardOf(target.element.billboard)
            interpolationDuration = 0
            teleportDuration = 0
            target.element.shadowRadius?.let { shadowRadius = it }
            target.element.shadowStrength?.let { shadowStrength = it }
            this.transformation = transformation
        }
        if (display == null) {
            releaseIfOwned(cell, mode, existing)
            logger.warning(
                "[preserve] $where 的 $id 视觉发布失败（纯包后端不可用，不回退真实展示实体）：" +
                    "${VirtualEntityHub.unavailableReason ?: "未知原因"}",
            )
            return false
        }
        if (!PacketFurnitureHost.addDisplay(cell, display)) {
            runCatching { display.remove() }
            releaseIfOwned(cell, mode, existing)
            return false
        }
        // 到这里 live[handleKey] 一定已被清空（上面两条分支各清一次），
        // 所以这行不会覆盖任何仍然存活的旧句柄。
        live[handleKey] = display
        return true
    }

    /**
     * 失败收尾时**只清本次新建的记录**。
     *
     * [Mode.NEW] 下 `register` 一定是本次写入的 → 可以清；
     * [Mode.REPAIR] 下记录本来就在 → 清掉会把已有归属一起毁掉，所以只允许清"重建时新登记的"，
     * 这里保守取"仅 NEW 模式清"，宁可留一条空记录也不毁已有归属。
     */
    private fun releaseIfOwned(cell: PacketFurnitureHost.Cell, mode: Mode, existingBefore: PacketFurnitureHost.Record?) {
        if (mode == Mode.NEW && existingBefore == null) {
            PacketFurnitureHost.release(cell, OWNER_TAG)
        }
    }

    /**
     * **真正拆除**一格：摘掉视觉**并删除 Host 记录**。
     *
     * 只 `release(cell, expectOwnerTag = OWNER_TAG)`：记录属于别人时托管层**拒绝且不改动**。
     *
     * ## 只在"家具真的不存在了"时调用（拆除 / 记录过期清理）
     *
     * 对零碰撞装饰（桌布/窗/栅栏），世界里没有方块也没有实体，这条记录就是**唯一身份**；
     * 删掉它就等于把家具抹掉，且 `export()` 不会再导出、重启也无法复建。
     *
     * **区块卸载绝对不能用它** —— 卸载只摘视觉句柄，用 [retractChunk]（保留记录）。
     * 这条区分是 P4-B1 的修复点：早前 `retractChunk` 复用了本方法，导致
     * "区块卸载 → 记录被删 → 正常关服后家具永久丢失"。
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
        if (own != null && released.none { it === own }) {
            if (runCatching { own.remove() }.isSuccess) removed = true
        }
        return removed
    }

    // ---------------------------------------------------------------- 区块生命周期

    /**
     * 区块卸载：摘掉该区块的**纯包视觉句柄**，**绝不动持久身份**。
     *
     * ## 为什么不能复用 [retract]（P4-B1 缺陷修复）
     *
     * [retract] 是**真正拆除**用的：它调 `PacketFurnitureHost.release(cell, OWNER_TAG)`，
     * 会把这条记录从 `byCell` 里删掉 —— 那是本模块**唯一**的持久身份来源
     * （桌布/窗/栅栏世界里没有方块、没有实体，身份只存在这条记录里）。
     *
     * 区块卸载若走 `retract`，后果是：卸载 → 记录被删 → [restoreChunk] 再也找不到它
     * → **正常关服重启后这 36 件零碰撞家具永久消失**，且不会有任何报错。
     *
     * ## 为什么遍历以 **Host 记录**为准，而不是只遍历 [live] 键
     *
     * `live` 只是"我手里有句柄"的本地缓存，它**可能比 Host 少**：
     * 例如 `addDisplay` 成功但进程在写 [live] 之前中断、或别处 `release` 过记录后
     * 又用 `REPAIR` 重建 —— 这时 Host 的 `record.displays` 里有成员，而 `live` 里没有键。
     * 只遍历 `live` 会把这些成员**永远留在客户端**（区块卸载后它们不会再被任何人摘）。
     *
     * 所以这里以 `records()` 为权威：每条本 owner 的纯包记录都调
     * [PacketFurnitureHost.detachDisplays]（一次性摘下该格**全部**成员、只清集合不删记录），
     * 再逐个 `remove()`。
     *
     * ## 为什么还要单独处理 `live`
     *
     * `detachDisplays` 只返回**记录里登记过**的句柄；而 `live` 里可能有一个
     * **不在返回列表**的 own 句柄（记录被 REPAIR 重建过、旧句柄没进新记录的 `displays`）。
     * `VirtualDisplay.remove()` 是幂等的，但**幂等不等于可以漏摘** —— 漏摘就会留下残影。
     * 因此每个格位都要额外把 `live` 里的句柄独占取出并摘掉。
     *
     * 最后再扫一遍 `live` 里**该区块但 Host 已无记录**的孤儿句柄（历史遗留 / 外部释放），
     * 纯视觉释放、不涉及任何记录操作。
     *
     * 去重按**引用相等**（[java.util.IdentityHashMap]）：同一个句柄最多 `remove()` 一次。
     *
     * @return 摘掉的视觉句柄数（不是"删除的家具数"；记录一条都没删）
     */
    fun retractChunk(world: World, chunkX: Int, chunkZ: Int): Int {
        if (!ownsChunkThread(world, chunkX, chunkZ)) {
            MuCreatePlugin.plugin.logger.warning(
                "[preserve] retractChunk ${world.name}($chunkX,$chunkZ) 不在该区块所属线程，跳过",
            )
            return 0
        }
        val worldId = world.uid
        val handled = java.util.IdentityHashMap<VirtualDisplay, Boolean>()
        var n = 0

        fun detachOnce(display: VirtualDisplay, where: String) {
            if (handled.put(display, true) != null) return
            if (!runCatching { display.remove() }.isSuccess) {
                MuCreatePlugin.plugin.logger.warning(
                    "[preserve] $where 的视觉句柄在区块卸载时摘除失败；" +
                        "记录已保留，区块重新加载会按记录复建",
                )
            }
            n++
        }

        // 1) 以 Host 记录为准：不漏「Host 有成员但 live 缺句柄」
        for (record in PacketFurnitureHost.records()) {
            if (record.ownerTag != OWNER_TAG) continue
            // CE 自己发包的记录不归我们摘（它没有插件视觉成员，摘了也没意义且可能误判）
            if (record.visualSource != PacketFurnitureHost.VisualSource.PLUGIN_PACKET) continue
            if (record.cell.worldId != worldId) continue
            if (record.cell.chunkX != chunkX || record.cell.chunkZ != chunkZ) continue
            val cell = record.cell
            val where = "${world.name}(${cell.x},${cell.y},${cell.z})"

            // 一次摘下该格全部成员（只清 displays 集合，记录/位置/归属/持久字段全保留）
            for (display in PacketFurnitureHost.detachDisplays(cell, OWNER_TAG)) {
                detachOnce(display, where)
            }
            // 该格在 live 里的句柄：即使不在上面的返回列表里也必须摘（幂等 ≠ 可漏摘）
            val own = live.remove(key(world.name, cell.x, cell.y, cell.z))
            if (own != null) detachOnce(own, where)
        }

        // 2) live 里该区块、但 Host 已无记录的孤儿句柄：纯视觉释放
        for (k in live.keys.filter { it.startsWith("${world.name}|") }) {
            val parts = k.split('|')
            if (parts.size != 4) continue
            val x = parts[1].toIntOrNull() ?: continue
            val y = parts[2].toIntOrNull() ?: continue
            val z = parts[3].toIntOrNull() ?: continue
            if ((x shr 4) != chunkX || (z shr 4) != chunkZ) continue
            val orphan = live.remove(k) ?: continue
            detachOnce(orphan, "${world.name}($x,$y,$z)")
        }
        return n
    }

    /**
     * 区块加载：按**托管层记录**复建该区块的视觉（幂等修复入口）。
     *
     * 只处理 `ownerTag == preserve` **且** `visualSource == PLUGIN_PACKET` 的记录：
     * `CRAFTENGINE` 记录意味着旧根可能还在由 CE 发包，不能当纯包家具复建。
     *
     * ## 世界事实是三态，不是布尔（P4-B2）
     *
     * 早前这里是 `if (!stillPresent(...)) retract(...)`，而 `stillPresent` 用
     * `probeCarrierId(block) == carrierId` 判定 —— **probe 返回 null 时表达式为 false**，
     * 于是"CE 暂不可判定"被当成"已失效"，`retract` 把 Host 记录删掉。
     * 对 48 件载体家具来说记录就是唯一身份，CE 一次 reload 期间的区块加载就能把它们抹掉。
     *
     * 现在按 [Presence] 三态处理，见各分支注释。
     */
    fun restoreChunk(world: World, chunkX: Int, chunkZ: Int, catalog: PreserveCatalog.Catalog): Int {
        if (!ownsChunkThread(world, chunkX, chunkZ)) {
            MuCreatePlugin.plugin.logger.warning(
                "[preserve] restoreChunk ${world.name}($chunkX,$chunkZ) 不在该区块所属线程，跳过",
            )
            return 0
        }
        val worldId = world.uid
        var n = 0
        var unknown = 0
        for (record in PacketFurnitureHost.records()) {
            if (record.ownerTag != OWNER_TAG) continue
            if (record.visualSource != PacketFurnitureHost.VisualSource.PLUGIN_PACKET) continue
            if (record.cell.worldId != worldId) continue
            if (record.cell.chunkX != chunkX || record.cell.chunkZ != chunkZ) continue
            val entry = catalog.entry(record.furnitureId)
            if (entry == null) {
                // 配置里已经没有这件：不猜模型，摘掉残留视觉与记录（既有语义，未扩改）
                retract(world, record.cell.x, record.cell.y, record.cell.z)
                continue
            }
            val target = targetOf(entry, record.variant, record.pose.yaw)
            if (target == null) {
                // 变体取不到（配置改过 / 记录里的变体名已不存在）：不猜形态，摘掉残留（既有语义，未扩改）
                retract(world, record.cell.x, record.cell.y, record.cell.z)
                continue
            }
            when (actionFor(presenceOf(world, record, entry))) {
                // 确认已失效（CE 明确说是另一个 id / 该格被实体方块占住）：清理
                PresenceAction.CLEAR -> retract(world, record.cell.x, record.cell.y, record.cell.z)
                // 证据不足（CE 未就绪 / 探测抛异常 / 读方块异常）：
                // **保留 Host 记录、owner、pose 与 export**，只跳过本次 publish。
                // 绝不 retract/release —— 删掉唯一身份是不可逆的，宁可这一轮少画一格。
                PresenceAction.KEEP -> unknown++
                PresenceAction.REPUBLISH ->
                    if (publish(world, record.cell.x, record.cell.y, record.cell.z, target, Mode.REPAIR)) n++
            }
        }
        if (unknown > 0) {
            // 用 fine：区块加载很频繁，UNKNOWN 期间每区块刷一条 info 会淹没日志；
            // 但必须留痕，否则"家具没画出来"会变成无线索问题。
            MuCreatePlugin.plugin.logger.fine(
                "[preserve] ${world.name}($chunkX,$chunkZ) 有 $unknown 格无法判定世界事实" +
                    "（CE 未就绪或读取异常），已保留记录并跳过复建，待后续证据明确后再处理",
            )
        }
        return n
    }

    /**
     * 世界里这一格**是否还应该是这件家具**：三态判定。
     *
     * 只读世界与 CE 记录，不改任何状态；判定逻辑本身在 [classifyCarrierPresence] /
     * [classifyZeroCollisionPresence] 两个纯函数里（可离线逐条测试）。
     *
     * 读不出证据时一律 [Presence.UNKNOWN]：**证据不足不是"已失效"**。
     */
    private fun presenceOf(
        world: World,
        record: PacketFurnitureHost.Record,
        entry: PreserveCatalog.Entry,
    ): Presence {
        // 家族判不出（目录与记录不一致）：不猜，保留身份
        val family = PreserveCatalog.familyOf(entry.id) ?: return Presence.UNKNOWN
        // 读方块本身也可能抛（世界正在卸载/区块未就绪/实现异常）。
        // 若不包起来，异常会冲出 presenceOf、打断整个区块的恢复循环 ——
        // 那与本函数的契约（"读不出证据 → 该格 UNKNOWN"）不符，也会让后面所有格都恢复不了。
        val block = runCatching { world.getBlockAt(record.cell.x, record.cell.y, record.cell.z) }
            .getOrNull()
        if (block == null) return Presence.UNKNOWN
        if (family.zeroCollision) {
            // 零碰撞装饰（桌布/窗/栅栏）：维持"该格仍可替换"这条既有判据，
            // 但**读取异常必须算 UNKNOWN** —— 抛异常说明读不出事实，不能当成"被占了"。
            val replaceable = runCatching { block.isReplaceable }.getOrNull()
            return presenceFromRead(replaceable) { classifyZeroCollisionPresence(it) }
        }
        val carrierId = PreserveCatalog.carrierBlockId(entry.id) ?: return Presence.UNKNOWN
        // probeCarrierId 把"CE 未就绪/异常"和"不是 CE 方块"都压成 null，无法区分；
        // 这里把异常也收敛成 null，再交给纯函数判成 UNKNOWN（保守）。
        val probed = runCatching { PreserveCarrier.probeCarrierId(block) }.getOrNull()
        return presenceFromRead(probed) { classifyCarrierPresence(carrierId, it) }
    }

    // ---------------------------------------------------------------- 诊断

    fun size(): Int = live.size

    fun clear() {
        live.clear()
        warnedRotation.clear()
    }

    // ---------------------------------------------------------------- 世界事实三态

    /**
     * 一格保留家具在世界上**是否仍然存在**。
     *
     * 三态而不是布尔，因为"读不出证据"和"确认已失效"是两件事：
     * 前者删记录会造成不可逆的身份丢失（P4-B2），后者才是正常清理。
     */
    enum class Presence {
        /** 确认仍在（CE 明确说该格就是这件载体方块 / 零碰撞装饰的格仍可替换）。→ 复建视觉 */
        PRESENT,

        /** 确认已失效（CE 明确说是**另一个** CE 方块 / 该格被实体方块占住）。→ 清理记录 */
        ABSENT,

        /** 证据不足（CE 未就绪、探测抛异常、读方块异常、目录与记录不一致）。→ **保留记录、跳过复建** */
        UNKNOWN,
    }

    /**
     * 载体家具（座椅/工具箱/邮箱）的存在性判定 —— **纯函数**，可离线逐条测。
     *
     * @param expectedCarrierId 记录声称的载体方块 id（`create:<id>`）
     * @param probedId `probeCarrierId` 的结果；`null` 表示"CE 未认出该格是自定义方块"
     *        —— 但这**同时**包含"CE 还没就绪/探测抛异常"，两者无法区分
     */
    fun classifyCarrierPresence(expectedCarrierId: String, probedId: String?): Presence = when {
        // null：可能是"玩家换成了原版方块"，也可能是"CE 未就绪/异常"。
        // 二者无法区分，按最保守的 UNKNOWN 处理：保留身份，等后续确定证据。
        // **不**去猜"CE 就绪 API"来补这个区分（父级明确禁止）。
        // 这一支必须放在最前面：expectedCarrierId 恒非空，但把 null 先摘出来
        // 能让"null 绝不等于 PRESENT/ABSENT"这件事在代码里一眼可见。
        probedId == null -> Presence.UNKNOWN
        // 非空且等于期望 id：CE 明确确认
        probedId == expectedCarrierId -> Presence.PRESENT
        // 非空但不同：CE 明确说这格是**另一个** CE 方块 → 我们那件确实没了
        else -> Presence.ABSENT
    }

    /**
     * 零碰撞装饰（桌布/窗/栅栏）的存在性判定 —— **纯函数**。
     *
     * 沿用既有判据"该格仍可替换"（它们放置时必占空气格），只把**读取异常**单独分出来：
     * 读不出 `isReplaceable` 不等于"被占了"，不能据此删掉唯一身份。
     *
     * @param replaceable `block.isReplaceable` 的结果；`null` = 读取抛异常/取不到
     */
    fun classifyZeroCollisionPresence(replaceable: Boolean?): Presence = when (replaceable) {
        true -> Presence.PRESENT
        false -> Presence.ABSENT
        null -> Presence.UNKNOWN
    }

    /** 三态对应的**处置动作**（纯函数，把"该不该删记录"这件事从世界读取里分离出来）。 */
    enum class PresenceAction {
        /** 复建视觉。 */
        REPUBLISH,

        /** 清理记录与视觉（确认失效）。 */
        CLEAR,

        /** **什么都不做**：保留记录、跳过复建、绝不 release/retract。 */
        KEEP,
    }

    /**
     * 三态 → 处置动作 —— **纯函数**。
     *
     * 这张表是 P4-B2 的核心不变量，刻意单独抽出来：
     * - [Presence.UNKNOWN] **只能**映射到 [PresenceAction.KEEP]；
     * - 只有 [Presence.ABSENT]（确认失效）才允许 [PresenceAction.CLEAR]。
     *
     * 把它抽成纯函数而不是写在 `restoreChunk` 的分支里，是为了让"证据不足不得删身份"
     * 这条规则能被离线用例逐条钉死 —— 否则只能靠读 `restoreChunk` 的代码来相信它。
     */
    fun actionFor(presence: Presence): PresenceAction = when (presence) {
        Presence.PRESENT -> PresenceAction.REPUBLISH
        Presence.ABSENT -> PresenceAction.CLEAR
        Presence.UNKNOWN -> PresenceAction.KEEP
    }

    /**
     * **来源读取失败的统一收敛** —— 纯函数，可离线测。
     *
     * `presenceOf` 里三处世界读取（取方块、`isReplaceable`、CE 探测）都可能抛异常。
     * 它们一律先收敛成 `null`，再由本函数判成 [Presence.UNKNOWN]：
     *
     * | 读取结果 | 判定 |
     * |---|---|
     * | 读到值 | 交给 [decider] 按真实证据判 |
     * | 抛异常 / 取不到（`null`） | **UNKNOWN**（保留记录、跳过复建、不删身份） |
     *
     * 抽出来是为了让"读取失败绝不等于失效"这条护栏有**可离线验证的落点**，
     * 而不是只在 `presenceOf` 的 `runCatching` 里靠读代码相信它。
     *
     * @param raw 读取结果；`null` 表示读取抛异常或取不到
     * @param decider 读到值时使用的三态判定（例如 [classifyZeroCollisionPresence]）
     */
    fun <T> presenceFromRead(raw: T?, decider: (T) -> Presence): Presence =
        if (raw == null) Presence.UNKNOWN else decider(raw)

    /**
     * **世界卸载**：摘掉该世界全部纯包视觉句柄，**保留所有 Host 记录与持久身份**。
     *
     * ## 为什么需要这个入口（与 [retractChunk] 同根问题）
     *
     * `VirtualCleanupListener.onWorldUnload` 早前调 `PacketFurnitureHost.releaseWorld(world)`，
     * 那会**删除该世界全部记录**。对零碰撞装饰（桌布/窗/栅栏）来说记录就是唯一身份：
     * 世界卸载（`/reload`、多世界切换）后若再 `save`，这些记录已不在 → 重启永久丢失。
     *
     * ## 线程与副作用（刻意保守）
     *
     * 世界卸载时**不校验区域线程**：此刻世界正在卸载，按区块判定归属线程没有意义，
     * 而且这里**不写任何方块、不重建任何东西**，只 `remove()` 客户端包实体。
     *
     * **绝不**在这里删记录、也绝不 `register`/`publish`（那才是"跨线程重建"）。
     *
     * @return 摘掉的视觉句柄数
     */
    fun retractWorldVisuals(world: World): Int {
        val worldId = world.uid
        val handled = java.util.IdentityHashMap<VirtualDisplay, Boolean>()
        var n = 0

        fun detachOnce(display: VirtualDisplay, where: String) {
            if (handled.put(display, true) != null) return
            if (!runCatching { display.remove() }.isSuccess) {
                MuCreatePlugin.plugin.logger.warning(
                    "[preserve] $where 的视觉句柄在世界卸载时摘除失败；记录已保留，世界重新加载会按记录复建",
                )
            }
            n++
        }

        // 1) 以 Host 记录为准（不漏 live 缺句柄的记录）
        for (record in PacketFurnitureHost.records()) {
            if (record.ownerTag != OWNER_TAG) continue
            if (record.visualSource != PacketFurnitureHost.VisualSource.PLUGIN_PACKET) continue
            if (record.cell.worldId != worldId) continue
            val cell = record.cell
            val where = "${world.name}(${cell.x},${cell.y},${cell.z})"
            for (display in PacketFurnitureHost.detachDisplays(cell, OWNER_TAG)) {
                detachOnce(display, where)
            }
            val own = live.remove(key(world.name, cell.x, cell.y, cell.z))
            if (own != null) detachOnce(own, where)
        }

        // 2) 该世界在 live 里但 Host 已无记录的孤儿句柄：纯视觉释放
        for (k in live.keys.filter { it.startsWith("${world.name}|") }) {
            val orphan = live.remove(k) ?: continue
            detachOnce(orphan, world.name)
        }
        return n
    }

    // ---------------------------------------------------------------- 内部

    private fun ownsChunkThread(world: World, chunkX: Int, chunkZ: Int): Boolean =
        RegionDispatcher.ownsCurrentThread(Location(world, (chunkX shl 4) + 8.0, 0.0, (chunkZ shl 4) + 8.0))

    /**
     * 该家族记录的**交互路由标记**（`preserve.seat` / `preserve.table_cloth` …）。
     *
     * ## 它现在只是标记，**没有任何业务消费者**（请勿据此认为"已实现点击业务"）
     *
     * 本模块的点击**已经**由真实入口完成，不依赖这个键：
     * - 48 件有载体方块：点击走真实方块事件，由 [PreserveCarrier.clickAt] 判归属；
     * - 19 件桌布：没有方块没有实体，点击走 [PreserveCarrier.rayClick] 射线命中。
     *
     * 之所以仍然写进记录，只为了两件事：诊断时能一眼看出这格是哪个家族、
     * 以及将来若真有家族专属交互时有个稳定的键可用。
     *
     * **刻意不做**：不去 `interactionKeyAt` 上编一条"处理 preserve 键"的空业务 ——
     * 那会让人以为座椅能坐、工具箱能存，而这两者在本项目里本来就是空实现
     * （`SeatBehavior` / `StorageBehavior` 的 KDoc 写明未实现）。本轮也不虚构它们。
     */
    fun keyOf(id: String): String {
        val family = PreserveCatalog.familyOf(id)
        return if (family == null) KEY_PREFIX else "$KEY_PREFIX.${family.suffix}"
    }

    /**
     * CE 物品 → 展示实体能渲染出模型的副本（显式补 `item_model`）。
     *
     * 与 `SailDisplay.displayItem` 同一写法：CE 开着 `client-bound-model`，服务端物品里只有
     * `custom_data`，模型组件由 CE 在**物品包**里补；展示实体的物品走实体 metadata，
     * 不经过 CE 改写，所以必须显式写 `item_model`，否则模型渲染不出来。
     */
    internal fun displayItem(ceId: String): ItemStack? {
        val bare = ceId.substringAfter(':')
        val base = runCatching { CraftEngineItems.byId(Key.of(PreserveCatalog.NS, bare))?.buildBukkitItem() }
            .getOrNull() ?: return null
        if (base.type.isAir) return null
        return base.clone().also {
            it.amount = 1
            val meta = it.itemMeta ?: return@also
            meta.itemModel = NamespacedKey(PreserveCatalog.NS, bare)
            it.itemMeta = meta
        }
    }

    /** `display_transform` 字符串 → Bukkit 枚举（未知按 `none`）。 */
    internal fun itemTransformOf(text: String?): ItemDisplay.ItemDisplayTransform =
        when (text?.trim()?.lowercase() ?: "none") {
            "thirdperson_lefthand", "thirdperson_left" -> ItemDisplay.ItemDisplayTransform.THIRDPERSON_LEFTHAND
            "thirdperson_righthand", "thirdperson_right" -> ItemDisplay.ItemDisplayTransform.THIRDPERSON_RIGHTHAND
            "firstperson_lefthand", "firstperson_left" -> ItemDisplay.ItemDisplayTransform.FIRSTPERSON_LEFTHAND
            "firstperson_righthand", "firstperson_right" -> ItemDisplay.ItemDisplayTransform.FIRSTPERSON_RIGHTHAND
            "head" -> ItemDisplay.ItemDisplayTransform.HEAD
            "gui" -> ItemDisplay.ItemDisplayTransform.GUI
            "ground" -> ItemDisplay.ItemDisplayTransform.GROUND
            "fixed" -> ItemDisplay.ItemDisplayTransform.FIXED
            else -> ItemDisplay.ItemDisplayTransform.NONE
        }

    /** `billboard` 字符串 → Bukkit 枚举（未知按 `fixed`）。 */
    internal fun billboardOf(text: String?): Display.Billboard = when (text?.trim()?.lowercase()) {
        "vertical" -> Display.Billboard.VERTICAL
        "horizontal" -> Display.Billboard.HORIZONTAL
        "center" -> Display.Billboard.CENTER
        else -> Display.Billboard.FIXED
    }

    /**
     * 配置里带 `rotation` 时告警一次。
     *
     * 本批次 67 件都没有 `rotation`，[PreserveGeometry.rotationOf] 的轴序/符号
     * 因此**没有被任何真实配置验证过**。一旦某件配上它，必须先回 CE 源码核对。
     */
    private fun warnOnUnverifiedRotation(
        logger: Logger,
        where: String,
        id: String,
        element: PreserveCatalog.Element,
    ) {
        if (element.rotation == null) return
        if (!warnedRotation.add("$where|$id")) return
        logger.warning(
            "[preserve] $where 的 $id 元素带 rotation=${element.rotation}；" +
                "本轮 67 件都不带该字段，轴序与符号未经真实配置验证，请回 CE 源码核对后再依赖",
        )
    }
}
