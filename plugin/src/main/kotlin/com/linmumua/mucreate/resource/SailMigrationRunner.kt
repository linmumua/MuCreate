package com.linmumua.mucreate.resource

import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.sail.SailMigration
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Entity
import org.bukkit.plugin.Plugin
import java.util.logging.Logger

/**
 * 旧帆迁移的**执行器**：按持久归属清单逐格迁移，分批派发到各区域线程。
 *
 * ## 授权来源
 *
 * 只吃 [SailClaims]（= 托管层持久记录 ∪ 管理员清单）。**没有归属就不动** ——
 * 这是与"扫到实体就当自己的"最根本的区别。
 *
 * ## 逐格流程（失败一律保留原物）
 *
 * 1. 找该格的旧家具实体（CE 的 `getLoadedFurnitureByMetaEntity`，只认 CE 自己的解析）；
 * 2. 实体 uuid 必须与归属记录里的 `rootUuid` **完全一致** —— 不一致说明这一格已经不是
 *    当初登记的那件（被拆了重放 / 被别人占了），**拒绝迁移**；
 * 3. 交给 [SailMigration.apply] 做完整事务（预检 → 认领 → 放方块 → 成功才删旧根）；
 * 4. 只有 `Migrated` 才 [SailMigrationGate.markDone]，失败保持原物并记入报告。
 *
 * ## 分批与线程
 *
 * 每格用 [RegionDispatcher.runAtSmart] 派发到它所属区域；每个 tick 最多处理
 * [batchPerTick] 格，避免一次 reload 把主线程压住。世界未加载的条目本轮跳过
 * （计入 `pendingUnloaded`，不算完成）。
 *
 * @author linmumua
 */
object SailMigrationRunner {

    /** 每个 tick 最多处理多少格。 */
    const val batchPerTick = 8

    /** 一轮执行的汇总。 */
    data class Run(
        val attempted: Int,
        val migrated: Int,
        val failed: Int,
        val skippedUnloaded: Int,
        val skippedMismatch: Int,
        val failures: List<String>,
    ) {
        fun summary(): String =
            "迁移执行：尝试 $attempted，成功 $migrated，失败 $failed，" +
                "世界未加载跳过 $skippedUnloaded，UUID 不符拒绝 $skippedMismatch"
    }

    /**
     * 执行一轮迁移（异步分批）。
     *
     * @param onDone 全部批次处理完后的回调（在最后一次派发的线程上执行）
     */
    fun run(
        plugin: Plugin,
        logger: Logger,
        onDone: (Run) -> Unit = {},
    ) {
        val claims = SailClaims.all()
        if (claims.isEmpty()) {
            logger.info("[sail-migrate] 没有持久归属清单，不做任何迁移（历史未知，兼容定义必须保留）")
            onDone(Run(0, 0, 0, 0, 0, emptyList()))
            return
        }
        // 用私有批次对象而不是局部函数：`drain` 与 `scheduleNext` 互相调用，
        // Kotlin 的局部函数不支持前向引用，必须提到成员级。
        Batch(
            plugin = plugin,
            logger = logger,
            onDone = onDone,
            queue = ArrayDeque(claims.filterNot { SailMigrationGate.isDone(it.world, it.x, it.y, it.z) }),
        ).start()
    }

    /** 一次迁移批次的状态与推进逻辑（成员函数之间可以互相引用）。 */
    private class Batch(
        private val plugin: Plugin,
        private val logger: Logger,
        private val onDone: (Run) -> Unit,
        private val queue: ArrayDeque<SailClaims.Entry>,
    ) {
        private var attempted = 0
        private var migrated = 0
        private var failed = 0
        private var skippedUnloaded = 0
        private var skippedMismatch = 0
        private val failures = ArrayList<String>()

        fun start() {
            drain()
        }

        private fun finish() {
            SailMigrationGate.saveProgress(plugin, logger)
            val run = Run(attempted, migrated, failed, skippedUnloaded, skippedMismatch, failures)
            logger.info("[sail-migrate] ${run.summary()}")
            onDone(run)
        }

        private fun scheduleNext() {
            if (queue.isEmpty()) {
                finish()
                return
            }
            // 下一 tick 继续（不占满主线程）。用 global region scheduler：
            // `Bukkit.getScheduler()` 在 Folia 上不可用，而这里只需要「延迟一 tick 的全局回调」。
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
                // 派发到该格所属区域；跨区时由 dispatcher 投递，结果在那边处理
                RegionDispatcher.runAtSmart(plugin, loc) {
                    attempted++
                    when (val result = migrateOne(world, entry, logger)) {
                        is Outcome.Migrated -> {
                            migrated++
                            SailMigrationGate.markDone(entry.world, entry.x, entry.y, entry.z)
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

    /**
     * 迁移一格。**任何失败都不动世界**（[SailMigration.apply] 内部保证事务性）。
     */
    private fun migrateOne(world: World, entry: SailClaims.Entry, logger: Logger): Outcome {
        val entity = findLegacyEntity(world, entry.x, entry.y, entry.z)
            ?: return Outcome.Failed("该格找不到旧帆家具实体（可能已被拆或未加载）")
        val legacy = com.linmumua.mucreate.virtual.PacketFurnitureHost.readLegacy(entity)
            ?: return Outcome.Failed("CE 未把该实体解析成家具（兼容定义未加载？）")
        if (legacy.uuid != entry.rootUuid) {
            // 这一格已经不是当初登记的那一件：绝不迁移（否则会拆掉别人的东西）
            return Outcome.SkippedMismatch
        }
        if (legacy.id != entry.furnitureId) {
            return Outcome.Failed("实体 id=${legacy.id} 与清单 ${entry.furnitureId} 不符")
        }
        // 归属只由 [SailClaims] 提供；A4 的 apply 自己从 ClaimStore 取，调用方无法伪造
        return when (val result = SailMigration.apply(world, entry.x, entry.y, entry.z, entity, SailClaims)) {
            is SailMigration.Result.Migrated -> Outcome.Migrated
            is SailMigration.Result.AlreadyConverted -> Outcome.Migrated
            is SailMigration.Result.Failed -> Outcome.Failed(result.reason)
        }
    }

    /** 该格的旧家具实体：只认 CE 自己的解析结果，不做外观/附近方块猜测。 */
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
