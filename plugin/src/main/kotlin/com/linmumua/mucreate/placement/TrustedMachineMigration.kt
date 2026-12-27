package com.linmumua.mucreate.placement

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.listener.FurnitureMigrationListener
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockState
import org.bukkit.entity.Entity
import java.util.UUID
import kotlin.math.abs

/** 八个由 Host UUID 凭据授权的旧传动家具迁移。 */
internal object TrustedMachineMigration {

    internal val IDS = setOf(
        "crushing_wheel", "flywheel", "gantry_shaft", "turntable",
        "water_wheel", "millstone", "mechanical_press", "mechanical_mixer",
    )

    /**
     * 每件**当前原生块能保真表示**的变体集合。
     *
     * 原生方块只有一层 `non_tintable_leaves` 状态，没有变体 / 朝向属性，外壳姿态只能由
     * `BlockPlacement.casingOrientation` 从锚点 clip + 轴 + casingYaw 反推，因此：
     * - 贯通件（TL 等）轴 Y 只能落到地面、轴 X/Z 只能落到贴墙 —— **ceiling 反推不出来**，
     *   写进来就等于把挂顶件静默改成地面朝向，所以不列；
     * - 轴固定件（turntable / millstone / mixer）与按玩家朝向取轴的 press 恒为地面。
     *
     * 家具侧配置里存在 ground/wall/ceiling 三变体并不代表迁移后能保住：能保住才列。
     */
    private val VARIANTS = mapOf(
        "crushing_wheel" to setOf("ground", "wall"),
        "flywheel" to setOf("ground", "wall"),
        "gantry_shaft" to setOf("ground", "wall"),
        "turntable" to setOf("ground"),
        "water_wheel" to setOf("ground", "wall"),
        "millstone" to setOf("ground"),
        "mechanical_press" to setOf("ground"),
        "mechanical_mixer" to setOf("ground"),
    )

    internal fun isTarget(id: String): Boolean = id in IDS

    /**
     * 该格是否归当前线程所有（Folia 才需要）。
     *
     * **默认 false 不放行**：Folia 下 `world.getEntity` / 读方块在异区未必抛异常，
     * 只是返回空或错误实体，所以必须先按区块归属判定，再决定要不要访问。
     */
    private fun ownsCell(world: World, x: Int, z: Int): Boolean {
        if (!RegionDispatcher.isFolia) return true
        if (!world.isChunkLoaded(x shr 4, z shr 4)) return false
        return runCatching { Bukkit.isOwnedByCurrentRegion(world, x shr 4, z shr 4) }.getOrDefault(false)
    }

    /** 该实体是否归当前线程所有；取不到证据一律视为不归我（不放行）。 */
    private fun ownsEntity(entity: Entity): Boolean =
        if (!RegionDispatcher.isFolia) true else runCatching { Bukkit.isOwnedByCurrentRegion(entity) }.getOrDefault(false)

    internal fun hostProof(
        id: String,
        recordId: String?,
        owner: String?,
        rootUuid: UUID?,
        rootKind: PacketFurnitureHost.RootKind?,
        visual: PacketFurnitureHost.VisualSource?,
        cellMatches: Boolean,
        mappedCellMatches: Boolean,
        mappedOwnerMatches: Boolean,
    ): Boolean = id in IDS && recordId == id && owner == "${FurnitureMigrationListener.OWNER_PREFIX}$id" &&
        rootUuid != null && rootKind == PacketFurnitureHost.RootKind.REAL_ENTITY &&
        visual == PacketFurnitureHost.VisualSource.CRAFTENGINE && cellMatches &&
        mappedCellMatches && mappedOwnerMatches

    internal fun legacyProof(
        id: String,
        expectedUuid: UUID,
        legacyId: String?,
        legacyUuid: UUID?,
        locationMatches: Boolean,
    ): Boolean = legacyId == id && legacyUuid == expectedUuid && locationMatches

    internal fun sameNativeId(id: String, actual: String?): Boolean = actual == "create:$id"

    /**
     * 旧家具的**业务格**是否就是锚点格。
     *
     * 贴墙件的原点在被点击面的中心（x / z 落在格边界上）、挂顶件的原点在格顶，
     * 直接拿 `location.blockX/Y/Z` 取整会落到邻格或上一层，把 UUID 正确的非地面件误判成错格。
     * 因此这里用与放置、破碎清理完全相同的反推口径 [FurniturePlacementPlan.placedFrom]。
     */
    internal fun legacyCellMatches(
        anchor: AnimationAnchor,
        variant: String?,
        x: Double,
        y: Double,
        z: Double,
        yaw: Float,
    ): Boolean {
        val known = variant ?: return false
        if (!FurniturePlacementPlan.isKnownVariant(known)) return false
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !yaw.isFinite()) return false
        val placed = FurniturePlacementPlan.placedFrom(known, x, y, z, yaw)
        return Triple(placed.cellX, placed.cellY, placed.cellZ) == Triple(anchor.x, anchor.y, anchor.z)
    }

    /** 已销毁根的重跑只接受同 id 原生块、原 lore、原锚点和可回推姿态同时成立。 */
    internal fun canResume(
        id: String,
        variant: String?,
        actualBlockId: String?,
        loreId: String?,
        anchorMatches: Boolean,
    ): Boolean = sameNativeId(id, actualBlockId) && loreId == "create:$id" && anchorMatches &&
        variant != null && variant in VARIANTS[id].orEmpty()

    /** 以家具真实姿态反推锚点；当前原生块不支持的姿态一律拒绝。 */
    internal fun nativeAnchorFor(
        id: String,
        anchor: AnimationAnchor,
        variant: String?,
        x: Double,
        y: Double,
        z: Double,
        yaw: Float,
        pitch: Float,
    ): AnimationAnchor? {
        if (id !in IDS || BlockPlacement.ceIdOf(anchor) != id) return null
        if (variant == null || variant !in VARIANTS[id].orEmpty()) return null
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !yaw.isFinite() || !pitch.isFinite()) return null
        if (abs(pitch).toDouble() > POSE_EPSILON || !sameYaw(yaw, FurniturePlacementPlan.snapYaw(yaw))) return null
        val type = GearType.byId(id) ?: return null
        val placed = FurniturePlacementPlan.placedFrom(variant, x, y, z, yaw)
        if (Triple(placed.cellX, placed.cellY, placed.cellZ) != Triple(anchor.x, anchor.y, anchor.z)) return null
        if (abs(placed.yOffset - anchor.yOffset) > POSE_EPSILON) return null

        val centerX = anchor.x + 0.5
        val centerZ = anchor.z + 0.5
        val expectedX = if (variant == FurniturePlacementPlan.WALL) centerX - placed.face.modX * 0.5 else centerX
        val expectedY = when (variant) {
            FurniturePlacementPlan.WALL -> anchor.y + 0.5 + placed.yOffset
            FurniturePlacementPlan.CEILING -> anchor.y + 1.0 + placed.yOffset
            else -> anchor.y + placed.yOffset
        }
        val expectedZ = if (variant == FurniturePlacementPlan.WALL) centerZ - placed.face.modZ * 0.5 else centerZ
        if (!near(x, expectedX) || !near(y, expectedY) || !near(z, expectedZ)) return null

        val orientation = FurniturePlacementPlan.orientation(type, placed.face, placed.playerFacing)
        val axis = if (type.fixedShaftDir != null) GearAxis.Y else orientation.axis
        if (anchor.axis != axis || anchor.clip != orientation.clip) return null
        val (nativeVariant, nativeYaw) = BlockPlacement.casingOrientation(id, anchor.clip, anchor.axis, null, yaw)
        if (nativeVariant != variant || !sameYaw(nativeYaw, yaw)) return null
        return anchor.copy(casingYaw = FurniturePlacementPlan.snapYaw(yaw))
    }

    internal fun anchorRepresentsVariant(id: String, variant: String?, anchor: AnimationAnchor): Boolean {
        if (id !in IDS || variant == null || variant !in VARIANTS[id].orEmpty() ||
            BlockPlacement.ceIdOf(anchor) != id
        ) return false
        if (anchor.casingYaw == null || !clipAxisMatches(anchor)) return false
        val (nativeVariant, nativeYaw) = BlockPlacement.casingOrientation(
            id, anchor.clip, anchor.axis, null, anchor.casingYaw,
        )
        return nativeVariant == variant && sameYaw(nativeYaw, anchor.casingYaw)
    }

    fun migrate(world: World, anchor: AnimationAnchor, id: String): LegacyMigration.Action {
        val logger = MuCreatePlugin.plugin.logger
        val where = "${world.name}(${anchor.x},${anchor.y},${anchor.z})"
        fun blocked(reason: String): LegacyMigration.Action {
            logger.warning("[migrate] $where create:$id 拒绝迁移：$reason")
            return LegacyMigration.Action.BLOCKED
        }

        val cell = PacketFurnitureHost.Cell.of(world, anchor.x, anchor.y, anchor.z)
        // 整段迁移都要读方块 / 实体：先确认本格归当前线程，否则一步都不做（Folia 不跨区写 / 读）。
        if (!ownsCell(world, anchor.x, anchor.z)) {
            return blocked("目标格不在当前区域线程（跨区域），请在拥有该区块的区域重跑")
        }
        val located = locateTrusted(world, anchor, id, cell)
        val found = located.record ?: return blocked(located.reason ?: "缺少可信 Host 记录")

        // 只读预检先做完：方块身份 / 业务登记 / 可替换。任一不过就直接拒迁，
        // 此时**还没动过 Host 记录**（历史 raw 格归位刻意放在这些检查之后，拒迁即零副作用）。
        val block = world.getBlockAt(anchor.x, anchor.y, anchor.z)
        val identity = blockIdentity(block) ?: return blocked("无法读取目标格 CE 方块身份")
        val targetBlockId = "create:$id"
        val alreadyNative = sameNativeId(id, identity.id)
        if (identity.custom && !alreadyNative) return blocked("该格已有其他或未知 CE 方块 ${identity.id ?: "（身份未知）"}")
        val oldLore = MuCreatePlugin.loreProvider.idAt(world.name, anchor.x, anchor.y, anchor.z)
        if (oldLore != null && oldLore != targetBlockId) return blocked("该格已有冲突的业务方块登记 $oldLore")
        if (alreadyNative && oldLore != targetBlockId) return blocked("同 id 原生方块缺少对应业务登记，不能认作本次迁移结果")
        if (!alreadyNative && !runCatching { block.isReplaceable }.getOrDefault(false)) {
            return blocked("该格被 ${block.type} 占用")
        }

        // 历史版本按 raw 原点格登记过 Host：必须先用 rootUUID 精确回验业务格，再归位到锚点格。
        val record = if (located.from == null) found else {
            relocateToBusinessCell(cell, found) ?: return blocked("历史 raw 格记录归位失败；请核查日志中的凭据恢复结果")
        }
        val uuid = record.rootUuid
        val owner = "${FurnitureMigrationListener.OWNER_PREFIX}$id"
        if (!hostProof(
                id, record.furnitureId, record.ownerTag, uuid, record.rootKind, record.visualSource,
                record.cell == cell,
                uuid != null && PacketFurnitureHost.cellOfRoot(uuid) == cell,
                uuid != null && PacketFurnitureHost.ownerOfRoot(uuid) == owner,
            )
        ) return blocked("Host 的格位、id、owner 或 root UUID 证据不完整")
        if (record.displays.isNotEmpty()) return blocked("Host 仍挂有插件展示实体，拒绝在补账时丢失成员")
        val rootUuid = uuid ?: return blocked("Host 缺少旧根 UUID")
        if (MuCreatePlugin.registry.hostAnchorAt(world.name, anchor.x, anchor.y, anchor.z) != anchor) {
            return blocked("当前业务锚点已变化或不匹配")
        }

        val rootLookup = runCatching { world.getEntity(rootUuid) }
        if (rootLookup.isFailure) return blocked("旧根读取失败（可能不在当前区域），请在该区块加载/回到本区域后重跑")
        val legacyEntity = rootLookup.getOrNull()
        // 异区实体不归本线程时一律拒迁（保留全部状态），绝不在别人的区域上读 CE / 销毁。
        if (legacyEntity != null && !ownsEntity(legacyEntity)) {
            return blocked("旧根不在当前区域（跨区域），请在拥有该实体所在区块的区域重跑")
        }
        val legacyFurniture = if (legacyEntity == null) null else {
            runCatching { CraftEngineFurniture.getLoadedFurnitureByMetaEntity(legacyEntity) }.getOrNull()
                ?: return blocked("Host 指向的根实体不是可读取的 CE 家具")
        }
        val legacy = if (legacyEntity == null) null else {
            PacketFurnitureHost.readLegacy(legacyEntity) ?: return blocked("无法读取 Host 指向的旧家具根")
        }
        val legacyVariant: String?
        val nativeAnchor: AnimationAnchor
        if (legacyEntity != null) {
            val furniture = legacyFurniture ?: return blocked("Host 根缺少 CE 家具实例")
            val legacyData = legacy ?: return blocked("Host 根缺少 CE 家具身份")
            val furnitureId = runCatching { furniture.id() }.getOrNull()
                ?: return blocked("旧家具 id 不可读")
            val location = legacyData.location ?: return blocked("旧家具位置不可读")
            val variant = runCatching { furniture.currentVariant().name() }.getOrNull()
                ?: return blocked("旧家具变体不可读")
            // 贴墙 / 挂顶家具的原点在格面或格顶，`blockX/Y/Z` 会落到邻格；必须以 placedFrom 还原业务格。
            val locationMatches = location.world?.uid == world.uid &&
                legacyCellMatches(anchor, variant, location.x, location.y, location.z, location.yaw)
            if (furnitureId.namespace() != "create" ||
                !legacyProof(id, rootUuid, legacyData.id, legacyData.uuid, locationMatches) ||
                furnitureId.value() != id
            ) return blocked("Host 根的实际 UUID、create:id 或格位不匹配")
            if (record.variant != variant) return blocked("Host 变体与旧家具实际变体不一致")
            legacyVariant = variant
            nativeAnchor = nativeAnchorFor(
                id, anchor, variant, location.x, location.y, location.z, location.yaw, location.pitch,
            ) ?: return blocked("旧家具变体或实际姿态不能由当前锚点/原生方块无损表示")
        } else {
            if (!alreadyNative ||
                !canResume(
                    id, record.variant, identity.id, oldLore,
                    anchorRepresentsVariant(id, record.variant, anchor),
                )
            ) return blocked("旧根已不存在，但没有可核验的同 id 原生迁移结果")
            legacyVariant = record.variant
            nativeAnchor = anchor
        }

        val originalState: BlockState? = if (alreadyNative) null else block.state
        val originalData = if (alreadyNative) null else block.blockData.clone()
        var placedHere = false
        if (!alreadyNative) {
            val placed = runCatching {
                CraftEngineBlocks.place(
                    Location(world, anchor.x.toDouble(), anchor.y.toDouble(), anchor.z.toDouble()),
                    Key.of("create", id), false,
                )
            }.getOrDefault(false)
            val afterPlace = blockIdentity(world.getBlockAt(anchor.x, anchor.y, anchor.z))
            if (!placed || afterPlace == null || !sameNativeId(id, afterPlace.id)) {
                if (afterPlace != null && sameNativeId(id, afterPlace.id)) {
                    rollbackOrWarn(world, anchor, id, originalState!!, originalData!!, oldLore)
                }
                return blocked("CE 原生方块放置失败或回读身份不符；旧根和 Host 保留")
            }
            placedHere = true
        }

        if (!registerNative(world, nativeAnchor, id)) {
            if (placedHere) rollbackOrWarn(world, anchor, id, originalState!!, originalData!!, oldLore)
            return blocked("新方块业务锚点/姿态登记未通过回读")
        }

        if (legacyEntity != null) {
            val latest = runCatching { world.getEntity(rootUuid) }.getOrNull() ?: return postDestroyFailure(
                world, anchor, id, nativeAnchor, record, "销毁前旧根已不可读（或已消失），状态不确定",
            )
            if (!ownsEntity(latest)) return postDestroyFailure(
                world, anchor, id, nativeAnchor, record, "销毁前旧根已不在当前区域，状态不确定",
            )
            val reread = PacketFurnitureHost.readLegacy(latest)
            val location = reread?.location
            val latestFurniture = runCatching {
                CraftEngineFurniture.getLoadedFurnitureByMetaEntity(latest)
            }.getOrNull()
            val latestId = runCatching { latestFurniture?.id() }.getOrNull()
            val latestVariant = runCatching { latestFurniture?.currentVariant()?.name() }.getOrNull()
            // 与预检同一口径：贴墙 WEST/NORTH 的原点在 tx+1 / tz+1，raw 取整会落到邻格。
            val stillInCell = location != null && location.world?.uid == world.uid &&
                legacyCellMatches(anchor, latestVariant, location.x, location.y, location.z, location.yaw)
            val stillOwned = reread != null && reread.id == id && reread.uuid == rootUuid &&
                latestId != null && latestId.namespace() == "create" && latestId.value() == id &&
                latestVariant == legacyVariant && stillInCell
            val currentHost = PacketFurnitureHost.lookup(cell)
            val hostStillOwned = currentHost != null && sameRecord(currentHost, record) &&
                PacketFurnitureHost.cellOfRoot(rootUuid) == cell && PacketFurnitureHost.ownerOfRoot(rootUuid) == owner
            if (!stillOwned || !hostStillOwned) {
                if (placedHere) rollbackOrWarn(world, anchor, id, originalState!!, originalData!!, oldLore)
                restoreHostOrWarn(record)
                restoreBusiness(world, anchor, oldLore)
                return blocked("销毁前 Host 或旧根凭据发生变化")
            }
            val toDestroy = latestFurniture ?: return postDestroyFailure(
                world, anchor, id, nativeAnchor, record, "销毁前旧家具实例不可读，状态不确定",
            )
            runCatching { toDestroy.destroy() }
            val afterLookup = runCatching { world.getEntity(rootUuid) }
            if (afterLookup.isFailure) return postDestroyFailure(
                world, anchor, id, nativeAnchor, record, "销毁后旧根读取失败，无法确认是否已消失",
            )
            val after = afterLookup.getOrNull()
            // 销毁后旧根还在、但落在别人的区域：状态不可判定，按部分失败收尾（保留新目标与 Host，不谎报成功）
            if (after != null && !ownsEntity(after)) return postDestroyFailure(
                world, anchor, id, nativeAnchor, record, "销毁后旧根不在当前区域，无法确认是否已消失",
            )
            if (after != null) {
                val check = PacketFurnitureHost.readLegacy(after)
                if (check != null && check.uuid == rootUuid && check.id == id) {
                    val rolledBack = placedHere &&
                        rollbackOrWarn(world, anchor, id, originalState!!, originalData!!, oldLore)
                    restoreHostOrWarn(record)
                    if (rolledBack) restoreBusiness(world, anchor, oldLore)
                    else registerNative(world, nativeAnchor, id)
                    return blocked("CE destroy 后旧根仍存在；已回滚新方块并尽力恢复凭据")
                }
                restoreHostOrWarn(record)
                val afterId = blockIdentity(world.getBlockAt(anchor.x, anchor.y, anchor.z))?.id
                restoreBusiness(world, anchor, if (sameNativeId(id, afterId)) targetBlockId else oldLore)
                return blocked("CE destroy 后无法确认旧根消失；保留当前方块并尽力恢复 Host 供重跑")
            }
        }

        // FurnitureBreak 回调可能同步清掉 Host、lore 和锚点；销毁成功后按捕获凭据补回业务锚点。
        if (!sameNativeId(id, blockIdentity(world.getBlockAt(anchor.x, anchor.y, anchor.z))?.id)) {
            restoreHostOrWarn(record)
            return blocked("旧根已消失，但目标格已不是同 id 原生方块；尽力保留 Host，不改写登记")
        }
        if (!registerNative(world, nativeAnchor, id)) {
            restoreHostOrWarn(record)
            return blocked("旧根已消失，但新方块业务锚点/姿态回读失败；尽力保留 Host 供重跑")
        }
        val current = PacketFurnitureHost.lookup(cell)
        if (current != null && (!sameRecord(current, record) ||
                PacketFurnitureHost.cellOfRoot(rootUuid) != cell || PacketFurnitureHost.ownerOfRoot(rootUuid) != owner)
        ) {
            return blocked("旧根已消失，但 Host 格位现由其他记录占用；未释放他人记录")
        }
        if (current != null) PacketFurnitureHost.release(cell, owner)
        if (PacketFurnitureHost.lookup(cell) != null) {
            return blocked("旧根已消失，但 Host 记录未能释放")
        }
        logger.info("[migrate] $where create:$id 已按可信 root UUID 完成旧家具迁移")
        return if (placedHere) LegacyMigration.Action.PLACE_BLOCK else LegacyMigration.Action.FIX_ANCHOR
    }

    /** 可信记录的定位结果：[from] 非空表示该记录登记在历史 raw 格上，需要归位。 */
    private data class Located(
        val record: PacketFurnitureHost.Record?,
        val from: PacketFurnitureHost.Cell?,
        val reason: String?,
    )

    /**
     * 只用**可信 Host 记录 + Host 自己的 rootUUID** 定位这件旧家具。
     *
     * 1. 锚点格已有记录：只接受同 owner、同 id 的那条（别人的记录一律拒，不覆盖）；
     * 2. 锚点格没有记录：遍历本世界已登记记录，挑同 owner / 同 id / 有真实根 UUID 的候选，
     *    再用 `world.getEntity(rootUuid)` + `readLegacy` 精确回验 uuid、create:id、世界，
     *    并以 [legacyCellMatches] 证明它的**业务格**就是本锚点格 —— 这是历史 raw 格记录的唯一恢复路径。
     *
     * 不扫近邻实体、不按坐标认领；根实体读不到（未加载 / 跨区域）时只拒迁并保留，不跨区访问。
     */
    private fun locateTrusted(
        world: World,
        anchor: AnimationAnchor,
        id: String,
        cell: PacketFurnitureHost.Cell,
    ): Located {
        val owner = "${FurnitureMigrationListener.OWNER_PREFIX}$id"
        val direct = PacketFurnitureHost.lookup(cell)
        if (direct != null) {
            if (direct.furnitureId != id || direct.ownerTag != owner) {
                return Located(null, null, "格位已由 ${direct.ownerTag} 登记，拒绝覆盖")
            }
            return Located(direct, null, null)
        }
        var unreadable = false
        for (candidate in PacketFurnitureHost.records()) {
            if (candidate.cell == cell || candidate.cell.worldId != world.uid) continue
            if (candidate.furnitureId != id || candidate.ownerTag != owner) continue
            val uuid = candidate.rootUuid ?: continue
            if (candidate.rootKind != PacketFurnitureHost.RootKind.REAL_ENTITY) continue
            if (PacketFurnitureHost.ownerOfRoot(uuid) != owner) continue
            // 先按记录格所在区块判归属，再取实体；取到实体后还要判实体归属，两级都过才读 CE。
            if (!ownsCell(world, candidate.cell.x, candidate.cell.z)) { unreadable = true; continue }
            val entity = runCatching { world.getEntity(uuid) }.getOrNull()
            if (entity == null) { unreadable = true; continue }
            if (!ownsEntity(entity)) { unreadable = true; continue }
            val legacy = PacketFurnitureHost.readLegacy(entity)
            if (legacy == null) { unreadable = true; continue }
            val location = legacy.location
            if (location == null) { unreadable = true; continue }
            val variant = runCatching {
                CraftEngineFurniture.getLoadedFurnitureByMetaEntity(entity)?.currentVariant()?.name()
            }.getOrNull() ?: continue
            if (legacy.uuid != uuid || legacy.id != id || location.world?.uid != world.uid) continue
            if (!legacyCellMatches(anchor, variant, location.x, location.y, location.z, location.yaw)) continue
            return Located(candidate, candidate.cell, null)
        }
        val reason = if (unreadable) {
            "可信记录的旧根当前不可读取（可能未加载或跨区域），加载该区块后重跑"
        } else {
            "缺少可信 Host 记录"
        }
        return Located(null, null, reason)
    }

    /**
     * 把历史 raw 格上的可信记录归位到业务格。
     *
     * 顺序保证「先有目标、再删旧」：目标格必须空；先登记新格并挂上同一 rootUUID，
     * 再释放旧格（`release` 会摘掉这两张映射，所以之后必须重新 `observeRealRoot`），
     * 最后回读三件事都成立才算成功。任一步失败就恢复旧格记录并告警，不返回成功。
     */
    private fun relocateToBusinessCell(
        cell: PacketFurnitureHost.Cell,
        record: PacketFurnitureHost.Record,
    ): PacketFurnitureHost.Record? {
        val logger = MuCreatePlugin.plugin.logger
        val uuid = record.rootUuid ?: return null
        val owner = record.ownerTag
        if (record.displays.isNotEmpty()) {
            logger.warning("[migrate] ${record.cell} 的记录仍挂有展示实体，拒绝在归位时丢失成员")
            return null
        }
        if (PacketFurnitureHost.lookup(cell) != null) {
            logger.warning("[migrate] $cell 已有登记，拒绝用 ${record.cell} 的记录覆盖")
            return null
        }
        PacketFurnitureHost.register(
            cell = cell,
            furnitureId = record.furnitureId,
            variant = record.variant,
            pose = record.pose,
            collision = record.collision,
            interaction = record.interaction,
            visualSource = record.visualSource,
            ownerTag = owner,
        )
        val hooked = PacketFurnitureHost.observeRealRoot(cell, uuid, owner)
        if (hooked) PacketFurnitureHost.release(record.cell, owner)
        val moved = hooked && PacketFurnitureHost.observeRealRoot(cell, uuid, owner) &&
            PacketFurnitureHost.lookup(cell) != null && PacketFurnitureHost.lookup(record.cell) == null &&
            PacketFurnitureHost.cellOfRoot(uuid) == cell && PacketFurnitureHost.ownerOfRoot(uuid) == owner
        if (moved) {
            logger.info("[migrate] ${record.cell} 的历史 raw 格记录已归位到业务格 $cell（root $uuid 未变）")
            return PacketFurnitureHost.lookup(cell)
        }
        // 归位失败：把记录写回原格（同一 rootUUID），已建立的新格记录一并释放，避免同根两份
        PacketFurnitureHost.release(cell, owner)
        PacketFurnitureHost.register(
            cell = record.cell,
            furnitureId = record.furnitureId,
            variant = record.variant,
            pose = record.pose,
            collision = record.collision,
            interaction = record.interaction,
            visualSource = record.visualSource,
            ownerTag = owner,
        )
        val restored = PacketFurnitureHost.observeRealRoot(record.cell, uuid, owner) &&
            PacketFurnitureHost.lookup(cell) == null
        logger.warning(
            "[migrate] ${record.cell} → $cell 归位失败${if (restored) "（原记录已写回原格）" else "（原记录也未能写回，需人工核对）"}" +
                "：${PacketFurnitureHost.lastFailure ?: "未知原因"}",
        )
        return null
    }

    private data class BlockIdentity(val custom: Boolean, val id: String?)

    private fun blockIdentity(block: Block): BlockIdentity? {
        val custom = runCatching { CraftEngineBlocks.isCustomBlock(block) }.getOrNull() ?: return null
        if (!custom) return BlockIdentity(false, null)
        val state = runCatching { CraftEngineBlocks.getCustomBlockState(block) }.getOrNull() ?: return null
        val key = runCatching { state.owner().value().id() }.getOrNull() ?: return null
        return BlockIdentity(true, "${key.namespace()}:${key.value()}")
    }

    private fun registerNative(world: World, anchor: AnimationAnchor, id: String): Boolean {
        val registry = MuCreatePlugin.registry
        MuCreatePlugin.loreProvider.register(world.name, anchor.x, anchor.y, anchor.z, "create:$id")
        val accepted = registry.add(anchor)
        BlockPlacement.respawnCasings(world, listOf(anchor))
        return accepted && registry.contains(anchor) &&
            registry.hostAnchorAt(world.name, anchor.x, anchor.y, anchor.z) == anchor &&
            MuCreatePlugin.loreProvider.idAt(world.name, anchor.x, anchor.y, anchor.z) == "create:$id"
    }

    private fun rollbackOrWarn(
        world: World,
        anchor: AnimationAnchor,
        id: String,
        originalState: BlockState,
        originalData: org.bukkit.block.data.BlockData,
        originalLore: String?,
    ): Boolean {
        val restored = rollbackNewBlock(world, anchor, id, originalState, originalData, originalLore)
        if (!restored) {
            MuCreatePlugin.plugin.logger.warning(
                "[migrate] ${world.name}(${anchor.x},${anchor.y},${anchor.z}) create:$id 回滚未能完成；保留当前方块与凭据供人工核对",
            )
        }
        return restored
    }

    private fun rollbackNewBlock(
        world: World,
        anchor: AnimationAnchor,
        id: String,
        originalState: BlockState,
        originalData: org.bukkit.block.data.BlockData,
        originalLore: String?,
    ): Boolean {
        val block = world.getBlockAt(anchor.x, anchor.y, anchor.z)
        val beforeRemove = blockIdentity(block) ?: return false
        if (sameNativeId(id, beforeRemove.id)) runCatching { CraftEngineBlocks.remove(block, false) }
        val afterRemove = blockIdentity(block) ?: return false
        if (afterRemove.custom) return false
        val restored = runCatching { originalState.update(true, false) }.getOrDefault(false)
        if (!restored || block.type != originalState.type || block.blockData != originalData) return false
        return restoreBusiness(world, anchor, originalLore)
    }

    private fun restoreBusiness(world: World, anchor: AnimationAnchor, loreId: String?): Boolean {
        val registry = MuCreatePlugin.registry
        val current = registry.hostAnchorAt(world.name, anchor.x, anchor.y, anchor.z)
        if (current != null && current != anchor && BlockPlacement.ceIdOf(current) != BlockPlacement.ceIdOf(anchor)) {
            return false
        }
        MuCreatePlugin.loreProvider.unregister(world.name, anchor.x, anchor.y, anchor.z)
        loreId?.let { MuCreatePlugin.loreProvider.register(world.name, anchor.x, anchor.y, anchor.z, it) }
        val accepted = registry.add(anchor)
        BlockPlacement.respawnCasings(world, listOf(anchor))
        return accepted && registry.contains(anchor) &&
            registry.hostAnchorAt(world.name, anchor.x, anchor.y, anchor.z) == anchor &&
            MuCreatePlugin.loreProvider.idAt(world.name, anchor.x, anchor.y, anchor.z) == loreId
    }

    private fun postDestroyFailure(
        world: World,
        anchor: AnimationAnchor,
        id: String,
        nativeAnchor: AnimationAnchor,
        record: PacketFurnitureHost.Record,
        reason: String,
    ): LegacyMigration.Action {
        restoreHostOrWarn(record)
        if (sameNativeId(id, blockIdentity(world.getBlockAt(anchor.x, anchor.y, anchor.z))?.id)) {
            registerNative(world, nativeAnchor, id)
        }
        MuCreatePlugin.plugin.logger.warning(
            "[migrate] ${world.name}(${anchor.x},${anchor.y},${anchor.z}) create:$id 部分失败：$reason；未删除新目标",
        )
        return LegacyMigration.Action.BLOCKED
    }

    /** 尽力恢复 Host 记录；失败必须显式告警（不能写“已恢复”）。 */
    private fun restoreHostOrWarn(record: PacketFurnitureHost.Record): Boolean {
        if (restoreHost(record)) return true
        MuCreatePlugin.plugin.logger.warning(
            "[migrate] ${record.cell} 的 Host 记录尽力恢复失败：${PacketFurnitureHost.lastFailure ?: "未知原因"}",
        )
        return false
    }

    private fun restoreHost(record: PacketFurnitureHost.Record): Boolean {
        val cell = record.cell
        val uuid = record.rootUuid ?: return false
        val current = PacketFurnitureHost.lookup(cell)
        if (current != null) return sameRecord(current, record) &&
            PacketFurnitureHost.cellOfRoot(uuid) == cell && PacketFurnitureHost.ownerOfRoot(uuid) == record.ownerTag
        val restored = PacketFurnitureHost.register(
            cell = record.cell,
            furnitureId = record.furnitureId,
            variant = record.variant,
            pose = record.pose,
            collision = record.collision,
            interaction = record.interaction,
            visualSource = record.visualSource,
            ownerTag = record.ownerTag,
        )
        return restored.ownerTag == record.ownerTag &&
            PacketFurnitureHost.observeRealRoot(cell, uuid, record.ownerTag) &&
            PacketFurnitureHost.lookup(cell)?.let { sameRecord(it, record) } == true
    }

    private fun sameRecord(current: PacketFurnitureHost.Record, expected: PacketFurnitureHost.Record): Boolean =
        current.cell == expected.cell && current.furnitureId == expected.furnitureId &&
            current.variant == expected.variant && current.pose == expected.pose &&
            current.collision == expected.collision && current.interaction == expected.interaction &&
            current.visualSource == expected.visualSource && current.ownerTag == expected.ownerTag &&
            current.rootUuid == expected.rootUuid && current.displays == expected.displays &&
            current.rootKind == PacketFurnitureHost.RootKind.REAL_ENTITY

    private fun clipAxisMatches(anchor: AnimationAnchor): Boolean {
        val axis = when (anchor.clip) {
            "spin", "spin_up" -> GearAxis.Y
            "spin_x", "spin_neg_x" -> GearAxis.X
            "spin_z", "spin_neg_z" -> GearAxis.Z
            else -> return false
        }
        return axis == anchor.axis
    }

    private fun near(a: Double, b: Double): Boolean = abs(a - b) <= POSE_EPSILON

    private fun sameYaw(a: Float, b: Float): Boolean {
        if (!a.isFinite() || !b.isFinite()) return false
        val delta = ((a - b + 540f) % 360f) - 180f
        return abs(delta).toDouble() <= POSE_EPSILON
    }

    private const val POSE_EPSILON = 0.01
}
