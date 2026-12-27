package com.linmumua.mucreate.placement

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import java.util.UUID

/**
 * 占格自愈：登记表说「这格有机械动力方块」，世界里却已经没有对应的 CE 方块 / 家具。
 *
 * 为什么需要：占格判定（[BlockPlacement.cellAt]、[FurniturePlacer.validate]、
 * `MuCreatePlugin.isFurnitureCell`、AimTrace 的家具命中）只看两张内存表：
 * 锚点表与 `loreProvider` 的「坐标 → CE id」。只要某条破坏路径没有发出 CE 事件
 * （爆炸、活塞、`CraftEngineBlocks.remove`/`furniture.destroy()` 等 API 移除、指令改方块），
 * 两张表就留下脏记录：原版方块照放（原版不看这两张表），机械动力方块却一直判「被占」。
 *
 * 判据保守：只有**区块实体已加载**时才下「没有家具」的结论，避免实体异步加载未完成时误删。
 *
 * 线程：[heal] 读方块与实体，必须在该格所属 region 线程上调用；不在则直接返回 false。
 *
 * @author linmumua
 */
object StaleCellHealer {

    /** 一格的探测结果（纯值，便于单测）。 */
    data class Probe(
        /** 锚点表或方块登记表里有这一格。 */
        val hasRecord: Boolean,
        /** 该格现在是 CE 方块。 */
        val customBlock: Boolean,
        /** 该格现在有 create 命名空间的 CE 家具（已排除正在放置的那一件）。 */
        val furniture: Boolean,
        /** 该区块的实体已加载（否则无法断言"没有家具"）。 */
        val entitiesLoaded: Boolean,
    )

    /** 有记录、但既没有 CE 方块也没有家具（且实体已加载可断言）→ 脏记录。 */
    fun isStale(p: Probe): Boolean = p.hasRecord && !p.customBlock && !p.furniture && p.entitiesLoaded

    /** 纯流程：探测 → 判脏 → 清理。返回是否清理过。 */
    fun healIfStale(probe: () -> Probe, cleanup: () -> Unit): Boolean {
        if (!isStale(probe())) return false
        cleanup()
        return true
    }

    /** 该格是否有任一登记（锚点或方块登记）。可在任意线程调用（只读并发容器）。 */
    fun hasRecord(world: String, x: Int, y: Int, z: Int): Boolean =
        MuCreatePlugin.registry.hasAnchorAt(world, x, y, z) ||
            MuCreatePlugin.loreProvider.idAt(world, x, y, z) != null

    /**
     * 世界侧自愈：脏则走与正常破坏同一条清理链（外壳 / 旋转层 / 登记 / 锚点 + 重算）。
     *
     * @param ignoreFurniture 正在放置的家具 uuid（FurniturePlaceEvent 时它已落地，不能算作"原占用者"）
     * @return 是否清理了脏记录
     */
    fun heal(world: World, x: Int, y: Int, z: Int, reason: String, ignoreFurniture: UUID? = null): Boolean {
        val name = world.name
        if (!hasRecord(name, x, y, z)) return false
        val center = Location(world, x + 0.5, y + 0.5, z + 0.5)
        if (!RegionDispatcher.ownsCurrentThread(center)) return false
        val healed = healIfStale(
            probe = { probe(world, x, y, z, ignoreFurniture) },
            cleanup = {
                BlockPlacement.unregister(name, x, y, z)
                com.linmumua.mucreate.valuebox.ValueBoxStore.remove(name, x, y, z)
            },
        )
        if (healed) {
            MuCreatePlugin.plugin.logger.warning(
                "[heal] $name($x,$y,$z) 有登记但已无 CE 方块/家具（$reason），已清除脏记录，该格可重新放置",
            )
        }
        return healed
    }

    private fun probe(world: World, x: Int, y: Int, z: Int, ignoreFurniture: UUID?): Probe {
        val cx = x shr 4
        val cz = z shr 4
        val loaded = world.isChunkLoaded(cx, cz) &&
            runCatching { world.getChunkAt(cx, cz).isEntitiesLoaded }.getOrDefault(false)
        val custom = runCatching { CraftEngineBlocks.isCustomBlock(world.getBlockAt(x, y, z)) }.getOrDefault(true)
        val furniture = if (custom || !loaded) false else hasFurnitureAt(world, x, y, z, ignoreFurniture)
        return Probe(hasRecord = true, customBlock = custom, furniture = furniture, entitiesLoaded = loaded)
    }

    /**
     * 该格是否有 create 家具。原点可能落在相邻格的面上（贴墙 / 挂顶），
     * 所以按 [FurniturePlacementPlan.placedFrom] 反推格子，与放置登记同口径。
     *
     * **跨 region 安全（关键）**：查询半径 1.5 格会覆盖到相邻格，相邻格所在区块可能属于
     * 另一个 region、或实体尚未加载 —— 此时 `getNearbyEntities` 在 Folia 下可能**返回空而不抛异常**，
     * 直接用它下"没有家具"的结论会把还活着的家具误删（占格残留修复的经典事故）。
     * 因此查询前先确认「目标格 + 相邻候选格」所在区块都满足：已加载、实体已加载、且由当前线程拥有；
     * 任一不满足即无法断言"没有家具"，按"有家具"处理（宁可不清，绝不误删）。
     * 读取失败同样按"有家具"处理。
     */
    private fun hasFurnitureAt(world: World, x: Int, y: Int, z: Int, ignore: UUID?): Boolean {
        // 1.5 格查询范围换算到方块：覆盖 [x-1, x+2] × [z-1, z+2]，可能跨 1 个区块边界
        if (!nearbyChunksQueryable(world, x, z)) return true
        return runCatching {
            val center = Location(world, x + 0.5, y + 0.5, z + 0.5)
            world.getNearbyEntities(center, 1.5, 1.5, 1.5).any { e ->
                val f = CraftEngineFurniture.getLoadedFurnitureByMetaEntity(e) ?: return@any false
                if (ignore != null && f.uuid() == ignore) return@any false
                if (f.id().namespace() != "create") return@any false
                val loc = f.location()
                val variant = runCatching { f.currentVariant().name() }.getOrNull()
                // 变体名不在 ground / wall / ceiling 内时 placedFrom 会退回地面反推，可能算错格。
                // 这种情况下无法可靠判断它是否占着目标格，按"可能占着"处理（不清），避免误删。
                if (!FurniturePlacementPlan.isKnownVariant(variant)) return@any true
                val p = FurniturePlacementPlan.placedFrom(variant!!, loc.x, loc.y, loc.z, loc.yaw)
                p.cellX == x && p.cellY == y && p.cellZ == z
            }
        }.getOrDefault(true)
    }

    /** 目标格 + 相邻候选格所在区块是否都能安全查询实体（已加载 / 实体已加载 / 归当前线程）。 */
    private fun nearbyChunksQueryable(world: World, x: Int, z: Int): Boolean {
        val minCx = (x - 1) shr 4
        val maxCx = (x + 2) shr 4
        val minCz = (z - 1) shr 4
        val maxCz = (z + 2) shr 4
        for (cx in minCx..maxCx) {
            for (cz in minCz..maxCz) {
                if (!chunkQueryable(world, cx, cz)) return false
            }
        }
        return true
    }

    private fun chunkQueryable(world: World, cx: Int, cz: Int): Boolean {
        if (!world.isChunkLoaded(cx, cz)) return false
        val entitiesLoaded = runCatching { world.getChunkAt(cx, cz).isEntitiesLoaded }.getOrDefault(false)
        if (!entitiesLoaded) return false
        // Folia：区块必须归当前线程所有，否则 getNearbyEntities 可能跨 region 返回空而不报错
        return runCatching { Bukkit.isOwnedByCurrentRegion(world, cx, cz) }.getOrDefault(false)
    }
}
