package com.linmumua.mucreate.machine.world

import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.TrackerRegistry
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 世界交互类机器的运行时：钻头 / 锯 / 鼓风机 / 机械手。
 *
 * ## 线程口径（Folia）
 * - 全局定时器（Folia：GlobalRegionScheduler；Paper：主线程）只读锚点快照（写时复制列表，线程安全），
 *   过滤出已加载区块里的机器，再按机器坐标 [RegionDispatcher.runAt] 派发到拥有该格的区域线程；
 * - 方块读写与实体操作都在区域线程内完成；进度表用 [ConcurrentHashMap]，因为不同区域线程会并发写。
 * - 鼓风机：实体按**机器所在区域**处理，并逐个用 `Bukkit.isOwnedByCurrentRegion(entity)` 过滤。
 *   限制：风程跨过 Folia 区域边界时，边界另一侧的实体本轮不受风（区域通常远大于 20 格，实际很少遇到）。
 *
 * ## 转速
 * 量级优先取 [TrackerRegistry.currentRpm]（只对最近重算的世界有效），否则由
 * [TrackerRegistry.appliedMultiplierOf] × `SPIN_CLIP_RPM` 反推；方向取倍率符号（负 = 反转）。
 *
 * @author linmumua
 */
object WorldMachines {

    /** 钻头 / 锯 / 机械手的推进周期（tick）。 */
    private const val WORK_PERIOD = 5L

    /** 鼓风机推动周期（tick）。 */
    private const val FAN_PERIOD = 2L

    private var plugin: Plugin? = null
    private var registry: TrackerRegistry? = null
    private val tasks = mutableListOf<Any>()

    /** 钻/锯进度：机器坐标 → (目标格, 累计 tick)。目标格变了就重新计时。 */
    private data class BreakProgress(val target: Triple<Int, Int, Int>, val ticks: Int)

    private val breaking = ConcurrentHashMap<String, BreakProgress>()

    /** 机械手累计 tick。 */
    private val deployerTicks = ConcurrentHashMap<String, Int>()

    /** 机械手手部上次成功下发的伸出量（格）；去重用，避免停转时每 5 tick 重复发包。 */
    private val deployerHandSent = ConcurrentHashMap<String, Float>()

    /** 停转收回的插值时长（tick）。 */
    private const val DEPLOYER_RETRACT_TICKS = 10

    /** 上一轮看到的机械手（世界, x, y, z），用于发现被拆掉的机械手并吐出存货。 */
    @Volatile
    private var knownDeployers: Set<WorldPos> = emptySet()

    /** 鼓风机加工进度：掉落物 UUID → (当前介质+原物料的累计 tick, 最近一次被风吹到的全局轮次)。 */
    private val smelting = ConcurrentHashMap<UUID, Pair<FanProcessing.Progress, Long>>()

    @Volatile
    private var round = 0L

    data class WorldPos(val world: String, val x: Int, val y: Int, val z: Int)

    fun install(plugin: Plugin, registry: TrackerRegistry) {
        if (this.plugin != null) return
        this.plugin = plugin
        this.registry = registry
        tasks += repeat(plugin, WORK_PERIOD) { workTick() }
        tasks += repeat(plugin, FAN_PERIOD) { fanTick() }
    }

    fun shutdown() {
        tasks.forEach { handle ->
            runCatching {
                when (handle) {
                    is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> handle.cancel()
                    is org.bukkit.scheduler.BukkitTask -> handle.cancel()
                }
            }
        }
        tasks.clear()
        breaking.clear()
        deployerTicks.clear()
        deployerHandSent.clear()
        smelting.clear()
        knownDeployers = emptySet()
        plugin = null
        registry = null
    }

    private fun repeat(plugin: Plugin, period: Long, body: () -> Unit): Any {
        val r = Runnable { runCatching(body).onFailure { plugin.logger.warning("[world-machine] ${it.message}") } }
        return if (RegionDispatcher.isFolia) {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ -> r.run() }, period, period)
        } else {
            Bukkit.getScheduler().runTaskTimer(plugin, r, period, period)
        }
    }

    // ---------------------------------------------------------------- 调度

    /** 已加载区块中的某类机器（只取宿主槽位，挂载曲柄不算）。 */
    private fun machines(types: Set<GearType>): List<Pair<AnimationAnchor, GearType>> {
        val reg = registry ?: return emptyList()
        return reg.snapshot().mapNotNull { a ->
            if (a.mounted) return@mapNotNull null
            val type = GearType.byModelId(a.modelId) ?: return@mapNotNull null
            if (type in types) a to type else null
        }
    }

    private fun loadedLocation(a: AnimationAnchor): Location? {
        val world = Bukkit.getWorld(a.world) ?: return null
        if (!world.isChunkLoaded(a.x shr 4, a.z shr 4)) return null
        return Location(world, a.x.toDouble(), a.y.toDouble(), a.z.toDouble())
    }

    private fun key(a: AnimationAnchor) = "${a.world}:${a.x}:${a.y}:${a.z}"

    /**
     * 目标格是否已加载且归当前线程所有。
     * Folia 下前方格可能落在相邻区域：跨区读写方块会抛异常，这种格本轮直接跳过。
     */
    private fun ownedLoaded(world: World, x: Int, z: Int): Boolean {
        if (!world.isChunkLoaded(x shr 4, z shr 4)) return false
        if (!RegionDispatcher.isFolia) return true
        return runCatching { Bukkit.isOwnedByCurrentRegion(world, x shr 4, z shr 4) }.getOrDefault(false)
    }

    /** 带方向的转速：正 = 正转，负 = 反转；停转 / 过载 / 卡死为 0。 */
    private fun signedRpm(reg: TrackerRegistry, a: AnimationAnchor): Double {
        val m = reg.appliedMultiplierOf(a)
        if (m != null && m == 0f) return 0.0
        val magnitude = reg.currentRpm(a.world, a.x, a.y, a.z)
            ?: m?.let { abs(it) * GearKinematics.SPIN_CLIP_RPM }
            ?: 0.0
        return if (m != null && m < 0f) -magnitude else magnitude
    }

    private fun workTick() {
        val p = plugin ?: return
        val reg = registry ?: return
        val list = machines(setOf(GearType.MECHANICAL_DRILL, GearType.MECHANICAL_SAW, GearType.DEPLOYER))
        val alive = HashSet<String>()
        val deployers = HashSet<WorldPos>()
        for ((a, type) in list) {
            alive += key(a)
            if (type == GearType.DEPLOYER) deployers += WorldPos(a.world, a.x, a.y, a.z)
            val loc = loadedLocation(a) ?: continue
            RegionDispatcher.runAt(p, loc, Runnable {
                runCatching {
                    if (!loc.world.isChunkLoaded(a.x shr 4, a.z shr 4)) return@runCatching
                    when (type) {
                        GearType.DEPLOYER -> tickDeployer(reg, a, loc.world)
                        else -> tickBreaker(reg, a, type, loc.world)
                    }
                }.onFailure { p.logger.warning("[world-machine] ${type.id}@${key(a)}: ${it.message}") }
            })
        }
        breaking.keys.retainAll(alive)
        deployerTicks.keys.retainAll(alive)
        deployerHandSent.keys.retainAll(alive)
        dropRemovedDeployers(p, deployers)
    }

    /** 上一轮还在、这一轮消失且区块仍加载的机械手 = 被拆掉：在原位吐出存货（区块卸载导致的消失不处理）。 */
    private fun dropRemovedDeployers(p: Plugin, now: Set<WorldPos>) {
        val gone = knownDeployers - now
        knownDeployers = now
        for (pos in gone) {
            val world = Bukkit.getWorld(pos.world) ?: continue
            if (!world.isChunkLoaded(pos.x shr 4, pos.z shr 4)) continue
            val loc = Location(world, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
            RegionDispatcher.runAt(p, loc, Runnable {
                if (!world.isChunkLoaded(pos.x shr 4, pos.z shr 4)) return@Runnable
                val stack = WorldDeployerStore.take(world, pos.x, pos.y, pos.z) ?: return@Runnable
                world.dropItemNaturally(loc, stack)
            })
        }
    }

    // ---------------------------------------------------------------- 钻头 / 锯

    private fun tickBreaker(reg: TrackerRegistry, a: AnimationAnchor, type: GearType, world: World) {
        val k = key(a)
        val rpm = signedRpm(reg, a)
        val front = WorldMachineMath.frontOf(GearType.shaftDirOfClip(a.clip))
        if (!WorldMachineMath.isRunning(rpm) || front == null) { breaking.remove(k); return }
        val t = WorldMachineMath.targetCell(a.x, a.y, a.z, front)
        // 前方是本插件的机器（CE 家具不是原版方块，但碰撞格可能是屏障）：不动
        if (reg.hostAnchorAt(a.world, t.first, t.second, t.third) != null) { breaking.remove(k); return }
        if (!ownsCell(world, t)) { breaking.remove(k); return }
        val block = world.getBlockAt(t.first, t.second, t.third)
        val name = block.type.name
        val hardness = block.type.hardness
        val ok = when (type) {
            GearType.MECHANICAL_SAW -> WorldMachineMath.canSaw(name) &&
                WorldMachineMath.canDrill(name, block.type.isAir, block.isLiquid, hardness)
            else -> WorldMachineMath.canDrill(name, block.type.isAir, block.isLiquid, hardness)
        }
        if (!ok) { breaking.remove(k); return }
        val prev = breaking[k]
        val ticks = (if (prev != null && prev.target == t) prev.ticks else 0) + WORK_PERIOD.toInt()
        if (ticks >= WorldMachineMath.breakTicks(hardness, rpm)) {
            breaking.remove(k)
            block.breakNaturally()
        } else {
            breaking[k] = BreakProgress(t, ticks)
        }
    }

    // ---------------------------------------------------------------- 机械手

    private fun tickDeployer(reg: TrackerRegistry, a: AnimationAnchor, world: World) {
        val k = key(a)
        val rpm = signedRpm(reg, a)
        val front = WorldMachineMath.frontOf(GearType.shaftDirOfClip(a.clip))
        if (!WorldMachineMath.isRunning(rpm) || front == null) {
            deployerTicks.remove(k)
            // 停转：手 + 杆插值回收回位（只在与上次已发不同时发一次）
            if (front != null) sendDeployerHand(a, k, front, 0f, DEPLOYER_RETRACT_TICKS)
            return
        }
        val ticks = (deployerTicks[k] ?: 0) + WORK_PERIOD.toInt()
        val cycle = WorldMachineMath.deployerCycleTicks(rpm)
        val stack = WorldDeployerStore.peek(world, a.x, a.y, a.z)
        val t = WorldMachineMath.targetCell(a.x, a.y, a.z, front)
        // 伸缩动画：周期端点（动作那一刻）完全伸出，半周期处收回（Create EXPANDING → RETRACTING）
        val reach = if (ownsCell(world, t) && world.getBlockAt(t.first, t.second, t.third).let { it.type.isAir || it.isReplaceable })
            DeployerHandMotion.REACH_FREE else DeployerHandMotion.REACH_BLOCKED
        val pose = if (stack != null) DeployerHandMotion.POSE_HOLDING else DeployerHandMotion.POSE_POINTING
        val progress = DeployerHandMotion.cycleProgress(ticks, cycle)
        sendDeployerHand(a, k, front, DeployerHandMotion.handOffset(progress, reach, pose), WORK_PERIOD.toInt())
        if (ticks < cycle) { deployerTicks[k] = ticks; return }
        deployerTicks[k] = 0
        if (stack == null) return
        if (reg.hostAnchorAt(a.world, t.first, t.second, t.third) != null) return
        if (!ownsCell(world, t)) return
        val block = world.getBlockAt(t.first, t.second, t.third)

        // ① 物品涂抹（item application，产出机壳）：手持 andesite_alloy / copper_ingot / brass_ingot
        //    涂在去皮原木 / 木头上 → 对应机壳 CE 方块。逐条对齐 Create item_application（见 MachineDeploy）。
        val applied = MachineDeploy.match(block.type.name, com.linmumua.mucreate.gear.CeItemId.of(stack), stack.type.name)
        if (applied != null) {
            // 只在 CE 放置成功时扣手持物品；失败则保持原样（不吞物品、不吞方块）
            val placed = runCatching {
                net.momirealms.craftengine.bukkit.api.CraftEngineBlocks.place(
                    Location(world, t.first.toDouble(), t.second.toDouble(), t.third.toDouble()),
                    net.momirealms.craftengine.core.util.Key.of("create", applied), true,
                )
            }.getOrDefault(false)
            if (placed) {
                stack.amount -= 1
                WorldDeployerStore.put(world, a.x, a.y, a.z, if (stack.amount <= 0) null else stack)
            }
            return
        }

        // ② 放置方块（原有行为）
        if (!stack.type.isBlock || stack.type.isAir) return
        if (!(block.type.isAir || block.isReplaceable)) return
        block.setType(stack.type, true)
        stack.amount -= 1
        WorldDeployerStore.put(world, a.x, a.y, a.z, if (stack.amount <= 0) null else stack)
    }

    /**
     * 把机械手静态层（手 + 杆）沿 FACING 平移到 [offset] 格（区域线程内调用）。
     * 与上次成功下发值相同时不发包；静态层尚未生成时不记账，下轮重试。
     */
    private fun sendDeployerHand(a: AnimationAnchor, k: String, front: Triple<Int, Int, Int>, offset: Float, interpolationTicks: Int) {
        if (deployerHandSent[k] == offset) return
        val (dx, dy, dz) = DeployerHandMotion.offsetVector(front, offset)
        val ok = runCatching {
            com.linmumua.mucreate.rotation.display.SpinLayerTicker.applyDeployerHandOffset(a, dx, dy, dz, interpolationTicks)
        }.getOrDefault(false)
        if (ok) deployerHandSent[k] = offset else deployerHandSent.remove(k)
    }

    // ---------------------------------------------------------------- 鼓风机

    private fun fanTick() {
        val p = plugin ?: return
        val reg = registry ?: return
        val r = ++round
        for ((a, _) in machines(setOf(GearType.ENCASED_FAN))) {
            val loc = loadedLocation(a) ?: continue
            RegionDispatcher.runAt(p, loc, Runnable {
                runCatching {
                    if (!loc.world.isChunkLoaded(a.x shr 4, a.z shr 4)) return@runCatching
                    tickFan(reg, a, loc.world, r)
                }.onFailure { p.logger.warning("[world-machine] encased_fan@${key(a)}: ${it.message}") }
            })
        }
        // 超过 2 秒没被任何风扇吹到的掉落物，熔炼进度作废
        smelting.entries.removeIf { r - it.value.second > 20 }
    }

    private fun tickFan(reg: TrackerRegistry, a: AnimationAnchor, world: World, r: Long) {
        val rpm = signedRpm(reg, a)
        val front = WorldMachineMath.frontOf(GearType.shaftDirOfClip(a.clip)) ?: return
        val max = WorldMachineMath.fanMaxDistance(rpm)
        if (max <= 0) return
        // 正转推风（介质属性随气流往远端带），反转拉风（随气流往近端带）。
        // 整根风柱按 Create `AirCurrent.rebuild` 切成介质区间：介质前后的区间类型不同，
        // 不能只认「离风机最近的那个介质」——反转时那是优先级错的一端。
        val pushing = rpm > 0
        val mediums = ArrayList<FanProcessing.Kind?>(max)
        val reach = WorldMachineMath.fanReach(max) { i ->
            val c = WorldMachineMath.targetCell(a.x, a.y, a.z, front, i)
            if (!ownsCell(world, c)) return@fanReach false
            if (reg.hostAnchorAt(a.world, c.first, c.second, c.third) != null) return@fanReach false
            val b = world.getBlockAt(c.first, c.second, c.third)
            val open = passable(b)
            // 只记录真正被风穿过的格子，mediums[0] 对应第 1 格
            if (open) mediums.add(FanProcessing.kindOfMedium(b.type.name))
            open
        }
        if (reach <= 0) return
        val segments = FanProcessing.segments(reach, pushing) { i -> mediums.getOrNull(i - 1) }
        val near = WorldMachineMath.targetCell(a.x, a.y, a.z, front, 1)
        val far = WorldMachineMath.targetCell(a.x, a.y, a.z, front, reach)
        val box = BoundingBox(
            minOf(near.first, far.first).toDouble(), minOf(near.second, far.second).toDouble(),
            minOf(near.third, far.third).toDouble(),
            maxOf(near.first, far.first) + 1.0, maxOf(near.second, far.second) + 1.0,
            maxOf(near.third, far.third) + 1.0,
        )
        // 正转推、反转吸
        val sign = if (rpm < 0) -1.0 else 1.0
        val dir = Vector(front.first.toDouble(), front.second.toDouble(), front.third.toDouble())
        val origin = Vector(a.x + 0.5, a.y + 0.5, a.z + 0.5)
        for (e in world.getNearbyEntities(box)) {
            if (!runCatching { Bukkit.isOwnedByCurrentRegion(e) }.getOrDefault(true)) continue
            if (e is Player && (e.gameMode == GameMode.SPECTATOR || e.isFlying)) continue
            val dist = e.location.toVector().subtract(origin).dot(dir)
            val acc = WorldMachineMath.fanAcceleration(rpm, dist, reach)
            e.velocity = e.velocity.add(dir.clone().multiply(acc * sign))
            // 实体所在区间的介质类型。offset 是「距风扇工作面（外表面）」的格数：
            // 风柱坐标 [0, reach] 对应第 1..reach 格的完整区间，所以要从风机中心距减 0.5。
            // 没有介质的区间返回 null：物品还没被风"带上"属性，不得提前加工。
            val kind = FanProcessing.kindAt(segments, pushing, dist - 0.5, reach.toDouble())
            if (kind != null && e is Item) processFan(e, kind, r)
        }
    }

    /**
     * 目标格已加载且归当前线程所有。Folia 下跨区域读方块会抛异常，
     * 所以机器正好贴在区域边界时，边界另一侧的格子视为"不可作业 / 挡风"。
     */
    private fun ownsCell(world: World, c: Triple<Int, Int, Int>): Boolean {
        if (!world.isChunkLoaded(c.first shr 4, c.third shr 4)) return false
        if (!RegionDispatcher.isFolia) return true
        return runCatching { Bukkit.isOwnedByCurrentRegion(world, c.first shr 4, c.third shr 4) }.getOrDefault(false)
    }

    /** 风可穿过：空气、可穿过的方块（草、火、按钮等）、液体。 */
    private fun passable(b: Block): Boolean = b.type.isAir || b.isPassable || b.isLiquid

    /**
     * 风流加工一个掉落物：按介质类型把物品换成产物（洗涤/烟熏/缠魂/熔炼）。
     *
     * 计时口径与熔炼一致：在同一段介质里连续吹够 [WorldMachineMath.FAN_SMELT_TICKS] 才生效；
     * 中途离开风场超过 2 秒（见 [fanTick] 的清理）、**换了介质**、或换成无配方物品都会重新计时 / 不扣料。
     * 产物通过「整份替换 ItemStack」落地，**绝不丢不复制**（无配方时原样保留）。
     */
    private fun processFan(item: Item, kind: FanProcessing.Kind, r: Long) {
        val stack = item.itemStack
        val result = FanProcessing.transform(kind, stack.type.name)?.let { Material.matchMaterial(it) } ?: return
        val progress = FanProcessing.advance(
            smelting[item.uniqueId]?.first, kind, stack.type.name, FAN_PERIOD.toInt(),
        )
        if (progress.ticks < WorldMachineMath.FAN_SMELT_TICKS) {
            smelting[item.uniqueId] = progress to r
            return
        }
        smelting.remove(item.uniqueId)
        item.itemStack = org.bukkit.inventory.ItemStack(result, stack.amount)
    }
}
