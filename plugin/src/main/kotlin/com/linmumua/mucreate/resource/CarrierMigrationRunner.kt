package com.linmumua.mucreate.resource

import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.preserve.PreserveMigration
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Entity
import org.bukkit.plugin.Plugin
import java.util.logging.Logger

/**
 * 保留家具（座椅/工具箱/邮箱/桌布）旧存量的**迁移执行器**。
 *
 * 与 [SailMigrationRunner] 同一套结构（分批 + 区域派发 + 失败保留原物），
 * 但**独立记账**：帆与保留家具的存量互不拖累（A5 建议，我采纳）。
 *
 * 授权来源只有 [CarrierClaims]（托管层持久记录 ∪ 管理员清单），
 * **不做**现场扫描认领 —— 一次快照 ≠ 历史授权。
 *
 * 每格：
 * 1. 找该格的旧家具实体（CE `getLoadedFurnitureByMetaEntity`，只认 CE 自己的解析）；
 * 2. 实体 uuid 必须与归属记录的 `rootUuid` **完全一致**，否则拒绝（不是当初登记的那件）；
 * 3. 交给 [PreserveMigration.apply]（内部事务：预检 → 认领 → 放载体/视觉 → 成功才删旧根）；
 * 4. 只有 `Migrated`/`AlreadyConverted` 才 `markDone`；失败保留原物。
 *
 * @author linmumua
 */
object CarrierMigrationRunner {

    const val batchPerTick = 8

    data class Run(
        val attempted: Int,
        val migrated: Int,
        val failed: Int,
        val skippedUnloaded: Int,
        val skippedMismatch: Int,
        val failures: List<String>,
    ) {
        fun summary(): String =
            "保留家具迁移：尝试 $attempted，成功 $migrated，失败 $failed，" +
                "世界未加载跳过 $skippedUnloaded，UUID 不符拒绝 $skippedMismatch"
    }

    fun run(plugin: Plugin, logger: Logger, onDone: (Run) -> Unit = {}) {
        val claims = CarrierClaims.all()
        if (claims.isEmpty()) {
            logger.info(
                "[carrier-migrate] 没有可信的持久归属（托管记录或 ${CarrierClaims.FILE_NAME}），" +
                    "不做任何迁移（历史未知，兼容层必须保留）",
            )
            onDone(Run(0, 0, 0, 0, 0, emptyList()))
            return
        }
        Batch(
            plugin = plugin,
            logger = logger,
            onDone = onDone,
            queue = ArrayDeque(claims.filterNot { CarrierMigrationProgress.isDone(it.world, it.x, it.y, it.z) }),
        ).start()
    }

    /** 批次状态与推进（成员函数可互相引用）。 */
    private class Batch(
        private val plugin: Plugin,
        private val logger: Logger,
        private val onDone: (Run) -> Unit,
        private val queue: ArrayDeque<CarrierClaims.Entry>,
    ) {
        private var attempted = 0
        private var migrated = 0
        private var failed = 0
        private var skippedUnloaded = 0
        private var skippedMismatch = 0
        private val failures = ArrayList<String>()

        fun start() = drain()

        private fun finish() {
            CarrierMigrationProgress.save(plugin, logger)
            val run = Run(attempted, migrated, failed, skippedUnloaded, skippedMismatch, failures)
            logger.info("[carrier-migrate] ${run.summary()}")
            onDone(run)
        }

        private fun scheduleNext() {
            if (queue.isEmpty()) {
                finish()
                return
            }
            runCatching {
                Bukkit.getGlobalRegionScheduler().runDelayed(plugin, { _ -> drain() }, 1L)
            }.onFailure { finish() }
        }

        private fun drain() {
            var processed = 0
            while (queue.isNotEmpty() && processed < batchPerTick) {
                val entry = queue.removeFirst()
                val world: World? = runCatching { Bukkit.getWorld(entry.world) }.getOrNull()
                if (world == null) {
                    skippedUnloaded++
                    processed++
                    continue
                }
                val loc = Location(world, entry.x.toDouble(), entry.y.toDouble(), entry.z.toDouble())
                RegionDispatcher.runAtSmart(plugin, loc) {
                    attempted++
                    when (val result = migrateOne(world, entry, logger)) {
                        is Outcome.Migrated -> {
                            migrated++
                            CarrierMigrationProgress.markDone(entry.world, entry.x, entry.y, entry.z)
                        }
                        is Outcome.SkippedMismatch -> skippedMismatch++
                        is Outcome.Failed -> {
                            failed++
                            failures += "${entry.world}(${entry.x},${entry.y},${entry.z}): ${result.reason}"
                        }
                    }
                }
                processed++
            }
            scheduleNext()
        }
    }

    private sealed interface Outcome {
        data object Migrated : Outcome
        data object SkippedMismatch : Outcome
        data class Failed(val reason: String) : Outcome
    }

    private fun migrateOne(world: World, entry: CarrierClaims.Entry, logger: Logger): Outcome {
        val entity = findLegacyEntity(world, entry.x, entry.y, entry.z)
            ?: return Outcome.Failed("该格找不到旧家具实体（可能已被拆或未加载）")
        val legacy = com.linmumua.mucreate.virtual.PacketFurnitureHost.readLegacy(entity)
            ?: return Outcome.Failed("CE 未把该实体解析成家具（兼容定义未加载？）")
        if (legacy.uuid != entry.rootUuid) {
            // 这一格已不是当初登记的那一件：绝不迁移，避免拆掉别人的东西
            return Outcome.SkippedMismatch
        }
        if (legacy.id != entry.furnitureId) {
            return Outcome.Failed("实体 id=${legacy.id} 与清单 ${entry.furnitureId} 不符")
        }
        return when (val r = PreserveMigration.apply(world, entry.x, entry.y, entry.z, entity, CarrierClaims)) {
            is PreserveMigration.Result.Migrated -> Outcome.Migrated
            is PreserveMigration.Result.AlreadyConverted -> Outcome.Migrated
            is PreserveMigration.Result.Failed -> Outcome.Failed(r.reason)
        }
    }

    private fun findLegacyEntity(world: World, x: Int, y: Int, z: Int): Entity? {
        val center = Location(world, x + 0.5, y + 0.5, z + 0.5)
        for (e in runCatching { world.getNearbyEntities(center, 0.6, 0.6, 0.6) }.getOrDefault(emptyList())) {
            val furniture = runCatching {
                net.momirealms.craftengine.bukkit.api.CraftEngineFurniture.getLoadedFurnitureByMetaEntity(e)
            }.getOrNull() ?: continue
            val loc = runCatching { furniture.location() }.getOrNull() ?: continue
            if (loc.blockX == x && loc.blockY == y && loc.blockZ == z) return e
        }
        return null
    }
}
