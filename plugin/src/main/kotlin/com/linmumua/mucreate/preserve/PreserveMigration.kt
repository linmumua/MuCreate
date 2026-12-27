package com.linmumua.mucreate.preserve

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Entity
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 旧 CE **家具**形态的保留家具 → 新形态的事务迁移。
 *
 * 两条去处：
 *
 * | 家族 | 迁移目标 |
 * |---|---|
 * | 座椅/工具箱/邮箱（48） | CE 载体方块（整格碰撞）+ 纯包视觉 |
 * | 桌布（19） | **没有方块**：只有托管层持久记录 + 纯包视觉（零碰撞） |
 *
 * ## 归属：只能来自本插件的持久记录，不能现场认领
 *
 * `create:black_seat` 是整个 `create` 命名空间共享的 id，任何插件/玩家摆的座椅都叫这个；
 * CE 的 `uuid()` 只证明"这是一件 CE 家具"，**不证明"它是本插件管的"**。
 *
 * 因此 [apply] 不接受调用方给的归属对象，而是自己从 [ClaimStore]（由 A12 提供的**持久**
 * 归属来源）取该格的 [Claim]，再与实体的 CE 证据逐字段比对：
 *
 * ```
 * claim = store.claimAt(world, x, y, z)   // 必须存在
 * claim.furnitureId == legacy.id
 * claim.rootUuid    == legacy.uuid
 * ```
 *
 * **未知历史 = 待授权**：没有 [ClaimStore] 记录就拒绝迁移，并且本类**不提供**任何
 * "扫描现场 `create:*` 家具并认领"的入口。扫描得到的是"此刻有什么"，不是"历史上归谁"，
 * 二者不能互相替代。要迁移请先提供清单。
 *
 * ## 顺序：预检 → 认领 → 放方块 → 成功后才删旧根
 *
 * 任何一步失败都不丢东西：
 *
 * | 步 | 失败后果 |
 * |---|---|
 * | 预检（CE 定义/变体/落点/载体可用） | 世界不变 |
 * | 认领（adoptLegacy：UUID 凭据 + 拒绝被他人认领） | 世界不变 |
 * | 放载体方块（回读校验） | 注销认领、回滚方块、旧家具原样保留 |
 * | 删旧根 | **回滚刚放的方块**，旧家具保留 |
 * | 发布视觉 | **回滚方块与记录**，并说明旧根可能已被删除（绝不谎报成功） |
 *
 * ## 一个必须记住的坑：adoptLegacy 会把记录标成 CRAFTENGINE
 *
 * [PacketFurnitureHost.adoptLegacy] 登记的记录 `visualSource = CRAFTENGINE`，
 * 而 [PreserveDisplay.publish] 遇到 CRAFTENGINE 会**拒绝**挂插件视觉（防两层模型）。
 * 迁移完成后旧根已经删掉、CE 不再发包，所以这里必须在删根成功之后
 * **先注销那条认领记录、再以 `PLUGIN_PACKET` 重新登记**，否则会出现
 * "迁移成功、世界里却什么都没有"的静默缺视觉。
 *
 * @author linmumua
 */
object PreserveMigration {

    /** 本模块在 [PacketFurnitureHost] 里的所有权标记。 */
    const val OWNER_TAG: String = PreserveDisplay.OWNER_TAG

    /**
     * 持久归属来源（由 A12 在升级流程中提供，本类只读）。
     *
     * 这是迁移**唯一**的授权来源。实现方应从真实持久化数据读取（托管层记录或管理员
     * 核对过的清单），**不得**用"现场扫到的实体 id + uuid 现造一条"来充数。
     */
    fun interface ClaimStore {

        /** @return `null` = 本插件从未登记过这一格（**不迁移**） */
        fun claimAt(world: String, x: Int, y: Int, z: Int): Claim?
    }

    /**
     * 一条持久归属记录。
     *
     * @param furnitureId 旧家具 id（不含命名空间），如 `black_seat`
     * @param rootUuid 旧家具根实体 UUID
     */
    data class Claim(val furnitureId: String, val rootUuid: UUID)

    /** 一次迁移的留痕（诊断与回滚依据）。 */
    data class Snapshot(
        val world: String,
        val x: Int,
        val y: Int,
        val z: Int,
        val legacyRootUuid: UUID,
        val furnitureId: String,
        val family: PreserveCatalog.Family,
        val carrierBlockId: String?,
        val committed: Boolean,
    )

    /** 迁移可行性。 */
    sealed interface Availability {
        data object Ready : Availability
        data class Unavailable(val reason: String) : Availability
    }

    /** 迁移结果。 */
    sealed interface Result {
        data class Migrated(val snapshot: Snapshot) : Result

        /** 该格已经是新形态（有载体方块 / 已登记桌布）：不再迁移（幂等）。 */
        data object AlreadyConverted : Result

        /** 迁移失败，旧家具与目标格都没有被破坏（若已删根则会明确说明）。 */
        data class Failed(val reason: String) : Result
    }

    private val snapshots = CopyOnWriteArrayList<Snapshot>()

    /** 全部迁移留痕（诊断用）。 */
    fun snapshots(): List<Snapshot> = snapshots.toList()

    /**
     * 迁移可行性：CE **此刻**是否注册了该旧家具定义。
     *
     * 判据是运行期注册表（`CraftEngineFurniture.byId`），**不是**硬编码"某 id 不可用"。
     * A5 已把 48 条座椅类旧定义放进 `furniture/legacy_carrier_compat.yml`，
     * 正常加载后这里对它们为 Ready；文件缺失 / reload 未完成时才 Unavailable。
     *
     * **未加载区块不影响定义可用性**，它只影响能否枚举到实体。
     */
    fun availability(furnitureId: String): Availability {
        val bare = furnitureId.substringAfter(':')
        val definition = runCatching { CraftEngineFurniture.byId(Key.of(PreserveCatalog.NS, bare)) }.getOrNull()
        if (definition == null) {
            return Availability.Unavailable(
                "CE 运行期未注册旧家具 create:$bare。" +
                    "检查 furniture/legacy_carrier_compat.yml 是否存在并被 CE 加载（新装/升级后需一次 /ce reload）",
            )
        }
        return Availability.Ready
    }

    /**
     * 迁移一格。需要**具体旧家具实体** + **持久归属来源**。
     *
     * 必须在拥有该格区域的线程上调用；线程不对直接失败且世界不变。
     */
    fun apply(world: World, x: Int, y: Int, z: Int, entity: Entity, store: ClaimStore): Result {
        val logger = MuCreatePlugin.plugin.logger
        val where = "${world.name}($x,$y,$z)"
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        if (!RegionDispatcher.ownsCurrentThread(loc)) {
            return Result.Failed("不在该格所属区域线程（Folia 下不能跨区写世界）")
        }
        val cell = PacketFurnitureHost.Cell.of(world, x, y, z)
        val block = world.getBlockAt(x, y, z)

        // ── 1. 幂等：真正迁完（记录已是 PLUGIN_PACKET）才直接返回
        //    只判 ownerTag 是不够的：上次在 adoptLegacy 之后、发布视觉之前中断时，
        //    这格会留下一条 ownerTag=preserve 但 visualSource=CRAFTENGINE 的记录。
        //    若把它当成"已迁移"，就会出现"世界里有记录、客户端什么都没画"的静默缺视觉。
        //    所以这里只认 PLUGIN_PACKET，其余情形继续往下走（可重入修复）。
        val existingRecord = PacketFurnitureHost.lookup(cell)
        if (existingRecord != null &&
            existingRecord.ownerTag == OWNER_TAG &&
            existingRecord.visualSource == PacketFurnitureHost.VisualSource.PLUGIN_PACKET
        ) {
            return Result.AlreadyConverted
        }
        val currentCarrier = PreserveCarrier.probeCarrierId(block)

        // ── 2. 持久归属必须先存在（唯一授权来源）
        val claim = store.claimAt(world.name, x, y, z)
            ?: return Result.Failed("该格没有本插件的持久归属记录，拒绝迁移（历史未知 = 待授权，不现场认领）")
        val family = PreserveCatalog.familyOf(claim.furnitureId)
            ?: return Result.Failed("归属记录 ${claim.furnitureId} 不属于保留家具六类，本模块不处理")
        val carrierId = PreserveCatalog.carrierBlockId(claim.furnitureId)
        if (carrierId != null && currentCarrier == carrierId) {
            // 方块已经是新形态：按已有记录做一次**幂等修复**（补上次中断留下的缺视觉）。
            // 走 REPAIR 而不是 NEW：这里本来就该有记录，NEW 会因"已有记录"而拒绝。
            val repairedEntry = PreserveCatalog.current.entry(claim.furnitureId.substringAfter(':'))
            val repairedRecord = PacketFurnitureHost.lookup(cell)
            if (repairedEntry != null && repairedRecord != null) {
                val repairedTarget = PreserveDisplay.targetOf(
                    repairedEntry,
                    repairedRecord.variant,
                    repairedRecord.pose.yaw,
                )
                if (repairedTarget != null) {
                    PreserveDisplay.publish(world, x, y, z, repairedTarget, PreserveDisplay.Mode.REPAIR)
                }
            }
            return Result.AlreadyConverted
        }

        // ── 3. CE 侧证据必须与持久归属逐字段一致
        val legacy = PacketFurnitureHost.readLegacy(entity)
            ?: return Result.Failed("CE 未认出该实体是家具（定义未加载，见 availability）")
        if (legacy.id != claim.furnitureId.substringAfter(':')) {
            return Result.Failed("实体 CE id=${legacy.id} 与归属记录 ${claim.furnitureId} 不符")
        }
        val uuid = legacy.uuid ?: return Result.Failed("读不到家具 uuid()，无所有权凭据")
        if (uuid != claim.rootUuid) {
            return Result.Failed("实体 uuid=$uuid 与归属记录 ${claim.rootUuid} 不符")
        }
        val furniture = runCatching { CraftEngineFurniture.getLoadedFurnitureByMetaEntity(entity) }.getOrNull()
            ?: return Result.Failed("CE 家具实例已失效")

        // ── 4. 变体与朝向：都取旧家具的**真实**值，不默认 ground、不默认 0°
        val variant = runCatching { furniture.currentVariant().name() }.getOrNull()
            ?: return Result.Failed("读不到旧家具变体名，拒绝默认成 ground")
        if (variant.lowercase() != "ground") {
            return Result.Failed("旧家具变体 '$variant' 不在本轮支持范围（仅 ground），保留原物")
        }
        // 旧家具的 yaw 必须继承：保留家具的物品规则是 rotation: four，
        // 丢掉朝向会让迁移后的座椅/桌布统一朝南，与玩家当初摆的方向不同。
        val legacyYaw = runCatching { furniture.location().yaw }.getOrNull()
            ?: return Result.Failed("读不到旧家具 yaw，拒绝默认成 0°（会丢失朝向）")
        val yaw = PreserveGeometry.quantizeYaw(legacyYaw)

        // ── 5. 可行性 + 落点预检（一个字都不改）
        val available = availability(claim.furnitureId)
        if (available is Availability.Unavailable) return Result.Failed(available.reason)
        val entry = PreserveCatalog.current.entry(claim.furnitureId.substringAfter(':'))
            ?: return Result.Failed("保留家具目录里没有 ${claim.furnitureId}（配置未加载或解析失败）")
        if (!runCatching { block.isReplaceable }.getOrDefault(false)) {
            return Result.Failed("目标格被 ${block.type} 占用，不覆盖")
        }
        if (carrierId != null) {
            val defined = runCatching { CraftEngineBlocks.byId(Key.of(PreserveCatalog.NS, carrierId.substringAfter(':'))) }
                .getOrNull() != null
            if (!defined) return Result.Failed("CE 未注册载体方块 $carrierId（blocks/carriers.yml 缺失该条目）")
        }

        // ── 6. 认领所有权（UUID 凭据；被别人认领过则拒绝）
        PacketFurnitureHost.adoptLegacy(
            entity = entity,
            cell = cell,
            furnitureId = legacy.id,
            variant = variant,
            pose = PacketFurnitureHost.Pose(yaw = yaw),
            ownerTag = OWNER_TAG,
        ) ?: return Result.Failed("认领失败：${PacketFurnitureHost.lastFailure ?: "未知原因"}")

        // ── 7. 放载体方块（桌布跳过：它零碰撞，不得拿方块偷换）
        var placedCarrier = false
        if (carrierId != null) {
            val ok = runCatching {
                CraftEngineBlocks.place(Location(world, x.toDouble(), y.toDouble(), z.toDouble()), Key.of(PreserveCatalog.NS, carrierId.substringAfter(':')), false)
            }.getOrDefault(false)
            if (!ok) {
                PacketFurnitureHost.release(cell, OWNER_TAG)
                return Result.Failed("载体方块放置失败（旧家具原样保留）")
            }
            placedCarrier = true
            val actual = PreserveCarrier.probeCarrierId(world.getBlockAt(x, y, z))
            if (actual != carrierId) {
                removeCarrierChecked(world, x, y, z, carrierId)
                PacketFurnitureHost.release(cell, OWNER_TAG)
                return Result.Failed("放载体后回读该格是 ${actual ?: "空"}，不是 $carrierId（已回滚，旧家具保留）")
            }
        }

        // ── 8. 删旧根；失败则回滚刚放的方块
        val destroyed = runCatching { furniture.destroy() }.isSuccess
        if (!destroyed) {
            if (placedCarrier) removeCarrierChecked(world, x, y, z, carrierId!!)
            PacketFurnitureHost.release(cell, OWNER_TAG)
            logger.warning("[preserve-migrate] $where 删除旧家具根失败，已回滚载体；旧家具保留")
            return Result.Failed("删除旧家具根失败，已回滚（旧家具保留）")
        }

        // ── 9. 回读：旧根必须确实不再是那件家具（返回值/异常都不能当证据）
        val leftover = PacketFurnitureHost.readLegacy(entity)
        if (leftover != null && leftover.uuid == uuid) {
            if (placedCarrier) removeCarrierChecked(world, x, y, z, carrierId!!)
            PacketFurnitureHost.release(cell, OWNER_TAG)
            logger.warning(
                "[preserve-migrate] $where 调用 destroy() 后回读该实体仍是家具 ${leftover.id}(uuid=$uuid)，已回滚载体",
            )
            return Result.Failed("回读旧家具仍在（destroy 未生效），已回滚载体")
        }

        // ── 10. 以 PLUGIN_PACKET 重新登记并发布视觉
        //     必须先注销刚才 adoptLegacy 留下的 CRAFTENGINE 记录：那条记录是"旧根仍归我"的证据，
        //     PreserveDisplay 会（正确地）拒绝把 CRAFTENGINE 当可覆盖的纯包视觉 —— 否则
        //     CE 还在发包时就会叠出两层模型。所以顺序只能是：删根 → 注销认领 → 纯包发布。
        val displayTarget = PreserveDisplay.targetOf(entry, variant, yaw)
        if (displayTarget == null) {
            if (placedCarrier && carrierId != null) removeCarrierChecked(world, x, y, z, carrierId)
            PacketFurnitureHost.release(cell, OWNER_TAG)
            logger.warning("[preserve-migrate] $where 变体 '$variant' 解析不出展示元素，已回滚载体")
            return Result.Failed("变体 '$variant' 没有可用的 item_display 元素，已回滚")
        }
        PacketFurnitureHost.release(cell, OWNER_TAG)
        if (!PreserveDisplay.publish(world, x, y, z, displayTarget, PreserveDisplay.Mode.NEW)) {
            if (placedCarrier && carrierId != null) removeCarrierChecked(world, x, y, z, carrierId)
            PacketFurnitureHost.release(cell, OWNER_TAG)
            logger.warning(
                "[preserve-migrate] $where 旧根已删除但视觉发布失败；载体已回滚。" +
                    "注意：旧家具根可能已被 destroy() 删除，该格需人工核对（不谎报迁移成功）",
            )
            return Result.Failed("视觉发布失败，载体已回滚；旧家具根可能已删除，需人工核对该格")
        }

        val snapshot = Snapshot(
            world = world.name,
            x = x, y = y, z = z,
            legacyRootUuid = uuid,
            furnitureId = claim.furnitureId,
            family = family,
            carrierBlockId = carrierId,
            committed = true,
        )
        snapshots += snapshot
        logger.info(
            "[preserve-migrate] $where ${claim.furnitureId}($variant) → " +
                (carrierId?.let { "载体 $it" } ?: "零碰撞桌布（无方块）") +
                "，旧根 $uuid 已删",
        )
        return Result.Migrated(snapshot)
    }

    /**
     * 回滚载体方块：**回读为准**，且只回滚仍是目标载体的格。
     *
     * 回滚失败必须明确告警（留下一格透明方块等于留下"看不见但能站的障碍"），
     * 不能当作已回滚。
     */
    private fun removeCarrierChecked(world: World, x: Int, y: Int, z: Int, carrierId: String): Boolean {
        val logger = MuCreatePlugin.plugin.logger
        val block = world.getBlockAt(x, y, z)
        if (PreserveCarrier.probeCarrierId(block) != carrierId) return true
        runCatching { CraftEngineBlocks.remove(block) }
        val leftover = PreserveCarrier.probeCarrierId(world.getBlockAt(x, y, z))
        if (leftover != null) {
            logger.warning("[preserve-migrate] ${world.name}($x,$y,$z) 回滚载体失败：该格仍是 create:$leftover，需人工核对")
            return false
        }
        return true
    }

    /** 停用/重载：清空留痕。 */
    fun clear() {
        snapshots.clear()
    }

    /** 管理员可核查的一行摘要。 */
    fun statusLine(): String {
        val committed = snapshots.count { it.committed }
        val byFamily = snapshots.groupBy { it.family }.map { (f, list) -> "${f.suffix}=${list.size}" }
        return "保留家具迁移：留痕 ${snapshots.size} 条（已提交 $committed）" +
            if (byFamily.isEmpty()) "" else "，按家族 ${byFamily.joinToString(" ")}"
    }
}
