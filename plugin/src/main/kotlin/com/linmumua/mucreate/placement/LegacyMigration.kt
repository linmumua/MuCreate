package com.linmumua.mucreate.placement

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.AnimationAnchor
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Location
import org.bukkit.World
import java.util.concurrent.atomic.AtomicInteger

/**
 * 旧数据迁移：传动件从 CE 家具改成 CE 方块后，把 anchors.yml 里已有的传动件锚点转成方块。
 *
 * 只迁移**已加载区块**里的宿主锚点（`/mucreate migrate` 可多次执行）：八件可信旧家具走独立严格流程，
 * 其余 id 沿用以下旧流程：
 * 1. 删掉该格附近 id 相同的旧 CE 家具（实体）；
 * 2. 该格可替换时用 `CraftEngineBlocks.place` 放上同 id 的 CE 方块；
 * 3. 锚点 yOffset 归零（方块是整格，高度由 locationOf 的 +0.5 统一处理），外壳按锚点重建。
 *
 * 吸附曲柄（mounted）不迁移：它没有自己的方块格，仍由曲柄吸附路径负责。
 *
 * @author linmumua
 */
object LegacyMigration {

    /** 单个锚点的迁移动作（纯函数结果，便于单测）。 */
    enum class Action {
        /** 不是传动件 / 是吸附曲柄：不动。 */
        SKIP,

        /** 该格已经是 CE 方块：只校正锚点（yOffset 归零）。 */
        FIX_ANCHOR,

        /** 拆旧家具（如有）并放 CE 方块。 */
        PLACE_BLOCK,

        /** 该格被别的方块占了：放不了，报给管理员。 */
        BLOCKED,
    }

    /**
     * @param partId 锚点对应的传动件 ceId；不是传动件为 null
     * @param isCustomBlock 该格现在是否已经是 CE 方块
     * @param replaceable 该格（拆掉旧家具后）原版方块是否可替换
     */
    fun plan(a: AnimationAnchor, partId: String?, isCustomBlock: Boolean, replaceable: Boolean): Action = when {
        a.mounted || partId == null -> Action.SKIP
        isCustomBlock -> Action.FIX_ANCHOR
        replaceable -> Action.PLACE_BLOCK
        else -> Action.BLOCKED
    }

    data class Report(val placed: Int, val fixed: Int, val blocked: Int, val skipped: Int, val unloaded: Int)

    /**
     * 执行迁移。每个锚点派发到它所在 region 线程；[done] 在全部派发后、最后一个任务完成时回调。
     */
    fun run(done: (Report) -> Unit) = run(onlyMachines = false, done = done)

    /**
     * 只迁移八件**可信旧传动家具**（[TrustedMachineMigration.IDS]）。
     *
     * 与 [run] 的唯一区别是候选锚点集合：其余 id 的旧近邻删根分支不会被触发。
     * 供 `/mucreate machinemigrate` 使用，`/mucreate migrate` 行为不变。
     */
    fun runMachines(done: (Report) -> Unit) = run(onlyMachines = true, done = done)

    private fun run(onlyMachines: Boolean, done: (Report) -> Unit) {
        val registry = MuCreatePlugin.registry
        val anchors = registry.snapshot()
        val placed = AtomicInteger()
        val fixed = AtomicInteger()
        val blocked = AtomicInteger()
        val skipped = AtomicInteger()
        var unloaded = 0
        val targets = ArrayList<Pair<World, AnimationAnchor>>()
        for (a in anchors) {
            if (onlyMachines && !isMachineTarget(a)) { skipped.incrementAndGet(); continue }
            val world = org.bukkit.Bukkit.getWorld(a.world)
            if (world == null || !world.isChunkLoaded(a.x shr 4, a.z shr 4)) { unloaded++; continue }
            targets += world to a
        }
        if (targets.isEmpty()) {
            done(Report(0, 0, 0, skipped.get(), unloaded))
            return
        }
        val remaining = AtomicInteger(targets.size)
        for ((world, a) in targets) {
            val center = Location(world, a.x + 0.5, a.y + 0.5, a.z + 0.5)
            RegionDispatcher.runAtSmart(MuCreatePlugin.plugin, center) {
                try {
                    when (migrateOne(world, a)) {
                        Action.PLACE_BLOCK -> placed.incrementAndGet()
                        Action.FIX_ANCHOR -> fixed.incrementAndGet()
                        Action.BLOCKED -> blocked.incrementAndGet()
                        Action.SKIP -> skipped.incrementAndGet()
                    }
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        done(Report(placed.get(), fixed.get(), blocked.get(), skipped.get(), unloaded))
                    }
                }
            }
        }
    }

    /** 该锚点是否是八件可信迁移的目标（`machinemigrate` 的候选筛选口径）。 */
    private fun isMachineTarget(a: AnimationAnchor): Boolean {
        if (a.mounted) return false
        val partId = BlockPlacement.ceIdOf(a) ?: return false
        return TrustedMachineMigration.isTarget(partId)
    }

    /** 在锚点所在 region 线程上迁移一个锚点。 */
    private fun migrateOne(world: World, a: AnimationAnchor): Action {
        val logger = MuCreatePlugin.plugin.logger
        val partId = BlockPlacement.ceIdOf(a)
        if (partId != null && TrustedMachineMigration.isTarget(partId)) {
            return if (a.mounted) Action.SKIP else TrustedMachineMigration.migrate(world, a, partId)
        }
        val block = world.getBlockAt(a.x, a.y, a.z)
        val isCustom = runCatching { CraftEngineBlocks.isCustomBlock(block) }.getOrDefault(false)
        if (partId != null && !isCustom && !a.mounted) removeLegacyFurniture(world, a, partId)
        val action = plan(a, partId, isCustom, runCatching { block.isReplaceable }.getOrDefault(false))
        when (action) {
            Action.PLACE_BLOCK -> {
                val ok = runCatching {
                    CraftEngineBlocks.place(Location(world, a.x.toDouble(), a.y.toDouble(), a.z.toDouble()), Key.of("create", partId!!), false)
                }.getOrDefault(false)
                if (!ok) {
                    logger.warning("[migrate] CE 放置方块 create:$partId 失败：${a.label}")
                    return Action.BLOCKED
                }
                reanchor(world, a, partId!!)
            }
            Action.FIX_ANCHOR -> reanchor(world, a, partId!!)
            Action.BLOCKED -> logger.warning("[migrate] 该格被 ${block.type} 占用，无法转成方块：${a.label}")
            Action.SKIP -> Unit
        }
        return action
    }

    /** 删掉锚点格附近同 id 的旧 CE 家具实体。 */
    private fun removeLegacyFurniture(world: World, a: AnimationAnchor, partId: String) {
        val center = Location(world, a.x + 0.5, a.y + 0.5, a.z + 0.5)
        for (e in world.getNearbyEntities(center, 0.75, 0.75, 0.75)) {
            val furniture = runCatching { CraftEngineFurniture.getLoadedFurnitureByMetaEntity(e) }.getOrNull() ?: continue
            val id = runCatching { furniture.id() }.getOrNull() ?: continue
            if (id.namespace() == "create" && id.value() == partId) runCatching { furniture.destroy() }
        }
    }

    /** 锚点 yOffset 归零（同槽位 add 会替换旧记录）并登记方块身份、重建外壳。 */
    private fun reanchor(world: World, a: AnimationAnchor, partId: String) {
        MuCreatePlugin.loreProvider.register(world.name, a.x, a.y, a.z, "create:$partId")
        if (a.yOffset != 0.0) MuCreatePlugin.registry.add(a.copy(yOffset = 0.0))
        BlockPlacement.respawnCasings(world, listOf(a))
    }
}
