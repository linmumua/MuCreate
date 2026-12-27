package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.TrackerRegistry
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Item
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Vector
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 物流四件（传送带 / 置物台 / 机械臂 / 漏斗+溜槽）的运行时入口。
 *
 * ## 调度（Folia）
 * 一个全局定时器（[PERIOD] tick）只读登记表快照，按**区块**把本轮要处理的设备分组，
 * 每个区块只派发一个区域任务（[RegionDispatcher.runAt]），同区块的传送带物品、置物台、漏斗、溜槽、机械臂
 * 在同一任务里批量处理；不为单个物品建任务。未加载区块在全局线程上直接跳过，不会拉起区块。
 * 传送带按起点格所在区块派发；跨区域的格本轮跳过（其上的物品由所在区域的那一段……见下），
 * 末端交接到另一区域时用 [LogisticsWorld.runAt] 切到目标区域线程。
 *
 * @author linmumua
 */
object LogisticsModule {

    /**
     * 全局轮询周期（tick）。
     *
     * **由 [ArmAnimator.STEP_TICKS] 派生**，不写字面量：机械臂的视觉采样与插值都挂在这条轮询上，
     * 采样周期必须等于插值长度。若两处各自硬编码，将来改 `STEP_TICKS` 会出现
     * `STEP_TICKS > PERIOD` 重复下发同一姿态（浪费包）、`STEP_TICKS < PERIOD` 掉帧（台阶）。
     * 两者都是编译期常量，`toInt()` 仍是常量表达式。
     */
    const val PERIOD = ArmAnimator.STEP_TICKS.toInt()

    /** 漏斗两次搬运的间隔（Create `defaultExtractionTimer` = 8）。 */
    const val FUNNEL_COOLDOWN = 8

    /** 溜槽内物品下落速度（Create `ChuteBlockEntity.getItemMotion` 无风扇时 = -4/20 格/tick）。 */
    const val CHUTE_SPEED = 0.2

    /** 溜槽每次从上方容器抽取的数量（Create `getExtractionAmount` = 16）。 */
    const val CHUTE_EXTRACT = 16

    const val CHUTE_PREFIX = "chute"


    @Volatile
    var plugin: Plugin? = null
        private set
    private var registry: TrackerRegistry? = null
    private var task: Any? = null

    private val arms = ConcurrentHashMap<BPos, ArmCycle<ItemStack>>()
    private val funnelTicks = ConcurrentHashMap<BPos, Int>()
    private val chuteTicks = ConcurrentHashMap<BPos, Int>()

    /** 每条带上次下发的滚动档位（belt.id → state），只在变化时切家具变体。 */
    private val beltStates = ConcurrentHashMap<String, String>()

    /** 传送带增删后重算所在世界的传动网（两端连边变了）。须在拥有 [at] 的区域线程或可调度处调用。 */
    fun onBeltsChanged(belt: Belt, at: Location) {
        beltStates.remove(belt.id)
        val p = plugin ?: return
        val reg = registry ?: return
        val world = at.world?.name ?: return
        RegionDispatcher.runAtSmart(p, at, Runnable { runCatching { reg.recomputeGearNetwork(world) } })
    }

    fun install(plugin: Plugin, registry: TrackerRegistry) {
        if (this.plugin != null) return
        this.plugin = plugin
        this.registry = registry
        LogisticsStore.load(plugin)
        // 传送带两端传动杆接入传动网（1:1 同向），相连的带经共用传动杆连成同一分量；
        // 中段插了传动杆（create:shaft）的带，按「A → 中段… → B」串成一条链，轴本身也就进了传动网。
        registry.extraLinks = { world ->
            BeltMath.beltLinks(world, LogisticsStore.belts.values) { w, x, y, z ->
                registry.gearAt(w, x, y, z)?.takeIf { it.type == GearType.SHAFT }?.axis
            }
        }
        // 已存档的带：注入连边后每个世界补算一次（registry 可能已在注入前算过）
        LogisticsStore.belts.values.distinctBy { it.world }.forEach { b ->
            Bukkit.getWorld(b.world)?.let { w -> onBeltsChanged(b, b.startPos.center(w)) }
        }
        val r = Runnable { runCatching { tick() }.onFailure { plugin.logger.warning("[logistics] ${it.message}") } }
        task = if (RegionDispatcher.isFolia) {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ -> r.run() }, PERIOD.toLong(), PERIOD.toLong())
        } else {
            Bukkit.getScheduler().runTaskTimer(plugin, r, PERIOD.toLong(), PERIOD.toLong())
        }
        Bukkit.getPluginManager().registerEvents(LogisticsListener(), plugin)
        // 机械臂「分配方法」界面（ArcMenu 代码注册菜单）：与物流模块同生命周期装配，
        // 这样不必再改 MuCreatePlugin 的装配表。
        ArmModeFeature.install(plugin)
        ArmAnimator.install(plugin)
        ArmPointFeature.install(plugin)
    }

    fun shutdown() {
        runCatching {
            when (val t = task) {
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> t.cancel()
                is org.bukkit.scheduler.BukkitTask -> t.cancel()
            }
        }
        task = null
        runCatching { ArmModeFeature.shutdown() }
        runCatching { ArmPointFeature.shutdown() }
        LogisticsStore.save()
        LogisticsWorld.clearDisplays()
        ArmAnimator.clear()
        // 采样状态与 ArmAnimator 成对清空（顺序与 ArmAnimator 一致）
        ArmVisualSampler.clear()
        BeltItems.shutdown()
        // 碰撞载体层必须跟带一起收：BeltItems 先摘视觉/运行时，BeltCollision 再清载体登记与
        // 退款闸门（否则 reload 后旧带的「已退过连接器」记录残留，下一次拆除不再退连接器）。
        // 注：A2 已在 BeltItems.shutdown() 内部调用过同一个方法；这里显式再调一次是为了让
        // 「停用顺序」在本模块可见，且 shutdown() 只清两张表、天然幂等。
        runCatching { BeltCollision.shutdown() }
        arms.clear(); funnelTicks.clear(); chuteTicks.clear(); beltStates.clear()
        registry?.extraLinks = { emptyList() }
        LogisticsStore.clear()
        plugin = null
        registry = null
    }

    // ---------------------------------------------------------------- 对外查询

    /** 机械臂是否已分配了取放点（供悬停面板替换"没有目标"判据）。没有登记该机械臂返回 false。 */
    fun hasTargets(location: Location): Boolean {
        val w = location.world ?: return false
        val t = LogisticsStore.arms[BPos(w.name, location.blockX, location.blockY, location.blockZ)] ?: return false
        return !t.isEmpty
    }

    /** 该格是否为置物台（供冲压机等判断下方加工位）。 */
    fun isDepot(world: World, x: Int, y: Int, z: Int): Boolean = BPos(world.name, x, y, z) in LogisticsStore.depots

    /** 置物台上的物品（只读副本）；不是置物台或为空返回 null。须在拥有该格的区域线程调用。 */
    fun depotItem(world: World, x: Int, y: Int, z: Int): ItemStack? {
        val p = BPos(world.name, x, y, z)
        if (p !in LogisticsStore.depots) return null
        return LogisticsWorld.depotItem(world, p)?.clone()
    }

    /** 替换置物台上的物品（加工产物写回用；null 清空）。不是置物台返回 false。须在拥有该格的区域线程调用。 */
    fun setDepotItem(world: World, x: Int, y: Int, z: Int, stack: ItemStack?): Boolean {
        val p = BPos(world.name, x, y, z)
        if (p !in LogisticsStore.depots) return false
        LogisticsWorld.setDepotItem(world, p, stack)
        return true
    }

    // ---------------------------------------------------------------- 调度

    private class ChunkBatch {
        val belts = ArrayList<Belt>()
        val depots = ArrayList<BPos>()
        val funnels = ArrayList<BPos>()
        val chutes = ArrayList<BPos>()
        val arms = ArrayList<BPos>()
    }

    private data class ChunkKey(val world: String, val cx: Int, val cz: Int)

    private fun tick() {
        val p = plugin ?: return
        val reg = registry ?: return
        val batches = HashMap<ChunkKey, ChunkBatch>()
        fun of(pos: BPos) = batches.getOrPut(ChunkKey(pos.world, pos.chunkX, pos.chunkZ)) { ChunkBatch() }
        LogisticsStore.belts.values.forEach { of(it.startPos).belts += it }
        LogisticsStore.depots.forEach { of(it).depots += it }
        LogisticsStore.funnels.keys.forEach { of(it).funnels += it }
        LogisticsStore.chutes.forEach { of(it).chutes += it }
        LogisticsStore.arms.keys.forEach { of(it).arms += it }
        for ((key, batch) in batches) {
            val world = Bukkit.getWorld(key.world) ?: continue
            if (!world.isChunkLoaded(key.cx, key.cz)) continue
            val loc = Location(world, key.cx * 16 + 8.0, 64.0, key.cz * 16 + 8.0)
            RegionDispatcher.runAt(p, loc, Runnable {
                if (!world.isChunkLoaded(key.cx, key.cz)) return@Runnable
                batch.belts.forEach { b -> guard("belt") { tickBelt(p, reg, world, b) } }
                batch.depots.forEach { d ->
                    // 先吸附台面附近的掉落物（含玩家按 Q 丢出的），再同步展示实体，
                    // 这样丢到台上的物品当轮就"摆上去"，不会先当掉落物滚一段。
                    guard("depot") {
                        LogisticsWorld.absorbDepotDrops(world, d)
                        LogisticsWorld.refreshDepotDisplay(world, d)
                    }
                }
                batch.funnels.forEach { f -> guard("funnel") { tickFunnel(world, f) } }
                batch.chutes.forEach { c -> guard("chute") { tickChute(world, c) } }
                batch.arms.forEach { a -> guard("arm") { tickArm(reg, world, a) } }
            })
        }
        // 清掉已拆除设备的内存状态
        arms.keys.retainAll(LogisticsStore.arms.keys)
        funnelTicks.keys.retainAll(LogisticsStore.funnels.keys)
        chuteTicks.keys.retainAll(LogisticsStore.chutes)
        beltStates.keys.retainAll(LogisticsStore.belts.keys)
        BeltItems.retain(LogisticsStore.belts.keys)
    }

    private inline fun guard(what: String, body: () -> Unit) {
        runCatching(body).onFailure { plugin?.logger?.warning("[logistics] $what: ${it.message}") }
    }

    // ---------------------------------------------------------------- 传送带

    /** 带的带符号转速：取起点轴，起点停转时取终点轴。 */
    fun beltRpm(reg: TrackerRegistry, belt: Belt): Double {
        val s = belt.startPos
        val e = belt.endPos
        val a = LogisticsWorld.signedRpm(reg, s.world, s.x, s.y, s.z)
        return if (a != 0.0) a else LogisticsWorld.signedRpm(reg, e.world, e.x, e.y, e.z)
    }

    private fun tickBelt(p: Plugin, reg: TrackerRegistry, world: World, belt: Belt) {
        val rpm = beltRpm(reg, belt)
        // 带体视觉（部位 + 滚动档位）已全部由纯包视觉负责：[BeltItems.tick] 内部按 rpm
        // 调 [BeltVisuals.sync]，这里**不再**去遍历 CE 家具改变体（那条路径已随
        // furniture/belt.yml 退役而失效，留着只会每 tick 空扫实体）。
        BeltItems.tick(p, world, belt, rpm) { beltRpm(reg, it) }
    }

    /**
     * 让某条带下一轮重新下发全部格子的视觉（滚动档位没变也会刷）。
     *
     * 为什么需要单独一个入口：中段插/拆传动杆只改变该格的**部位**（middle ↔ middle_shaft），
     * 不改变滚动档位。[BeltVisuals.sync] 按「部位+档位」早退，所以不显式清缓存的话，
     * 包环既换不上也下不来。
     */
    internal fun invalidateBeltScroll(beltId: String) {
        beltStates.remove(beltId)
    }

    /** 往置物台或吸入式漏斗交付，返回余量。 */
    internal fun deliver(world: World, target: BPos, stack: ItemStack): ItemStack? {
        if (target in LogisticsStore.depots) return LogisticsWorld.insertDepot(world, target, stack)
        val f = LogisticsStore.funnels[target] ?: return stack
        val inv = funnelInventory(world, target, f) ?: return stack
        return LogisticsWorld.insert(inv, stack)
    }

    // ---------------------------------------------------------------- 漏斗

    /** 漏斗背后的容器格 = 漏斗格 - 正面。 */
    private fun funnelBack(p: BPos, f: FunnelInfo) = p.offset(-f.frontX, 0, -f.frontZ)

    private fun funnelInventory(world: World, p: BPos, f: FunnelInfo) =
        funnelBack(p, f).let { b -> if (LogisticsWorld.owned(world, b.x, b.z)) LogisticsWorld.inventoryAt(world, b.x, b.y, b.z) else null }

    private fun tickFunnel(world: World, pos: BPos) {
        val f = LogisticsStore.funnels[pos] ?: return
        val t = (funnelTicks[pos] ?: 0) + PERIOD
        if (t < FUNNEL_COOLDOWN) { funnelTicks[pos] = t; return }
        funnelTicks[pos] = 0
        val inv = funnelInventory(world, pos, f) ?: return
        val front = pos.offset(f.frontX, 0, f.frontZ)
        when (f.mode) {
            FunnelMode.PUSH -> {
                if (!LogisticsWorld.owned(world, front.x, front.z)) return
                // Create 6.0.10 `FunnelBlockEntity.getAmountToExtract()`：普通漏斗吐出时
                // `supportsAmountOnFilter()` 为真，过滤槽不生效（安山）→ 1 个/次；黄铜有过滤槽，
                // 取 `getAmountFromFilter()` 的默认计数 → 最多 64 个/次。见 [FunnelLogic]。
                val max = FunnelLogic.extractAmount(f.brass)
                val slot = LogisticsWorld.firstStack(inv)
                if (slot < 0) return
                val sample = inv.getItem(slot) ?: return
                when {
                    front in LogisticsStore.depots -> {
                        if (!LogisticsWorld.canInsertDepot(world, front, sample)) return
                        val out = LogisticsWorld.extract(inv, max) ?: return
                        LogisticsWorld.insertDepot(world, front, out)?.let { LogisticsWorld.insert(inv, it) }
                    }
                    LogisticsStore.beltAt(front) != null -> {
                        if (!BeltItems.canAccept(world, front, sample)) return
                        val out = LogisticsWorld.extract(inv, max) ?: return
                        // 堆叠口径：只交进带内已接受的量，其余原样放回来源容器（不丢）
                        val moved = BeltItems.insert(world, front, out)
                        if (moved < out.amount) {
                            LogisticsWorld.insert(inv, out.clone().also { it.amount = out.amount - moved })
                        }
                    }
                }
            }
            FunnelMode.PULL -> {
                // 吸入：置物台上的物品 + 漏斗格 / 正面格里的掉落物（含传送带上路过的）
                if (front in LogisticsStore.depots && LogisticsWorld.owned(world, front.x, front.z)) {
                    val item = LogisticsWorld.depotItem(world, front)
                    if (item != null && LogisticsWorld.canInsert(inv, item)) {
                        LogisticsWorld.setDepotItem(world, front, LogisticsWorld.insert(inv, item))
                    }
                }
                // 正面是传送带：吸走该格上的带内物品（物品不再是掉落物实体）
                if (LogisticsStore.beltAt(front) != null && LogisticsWorld.owned(world, front.x, front.z)) {
                    val sample = BeltItems.peek(world, front)
                    if (sample != null && LogisticsWorld.canInsert(inv, sample)) {
                        for (got in BeltItems.take(world, front, 1)) {
                            // 容器放不下的部分放回带内；带内也放不下就掉在带上（绝不静默丢弃）
                            LogisticsWorld.insert(inv, got)?.let { rest ->
                                val back = BeltItems.insert(world, front, rest)
                                if (back < rest.amount) {
                                    LogisticsWorld.drop(world, front, rest.clone().also { it.amount = rest.amount - back })
                                }
                            }
                        }
                    }
                }
                for (cell in listOf(pos, front)) {
                    if (!LogisticsWorld.owned(world, cell.x, cell.z)) continue
                    for (e in LogisticsWorld.itemsIn(world, LogisticsWorld.cellBox(cell))) {
                        val rest = LogisticsWorld.insert(inv, e.itemStack)
                        if (rest == null) e.remove() else e.itemStack = rest
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 溜槽

    private fun tickChute(world: World, pos: BPos) {
        val held = LogisticsStore.peekItem(world, CHUTE_PREFIX, pos.x, pos.y, pos.z)
        if (held == null) {
            chuteTicks[pos] = 0
            pullIntoChute(world, pos)
            return
        }
        // 每下落一格需要 1 / 0.2 = 5 tick
        val t = (chuteTicks[pos] ?: 0) + PERIOD
        if (t < (1.0 / CHUTE_SPEED).toInt()) { chuteTicks[pos] = t; return }
        chuteTicks[pos] = 0
        val below = pos.offset(0, -1, 0)
        if (!LogisticsWorld.owned(world, below.x, below.z)) return
        val rest: ItemStack? = when (ChuteLogic.sinkFor(belowKind(world, below))) {
            ChuteLogic.Sink.TO_CHUTE -> {
                if (LogisticsStore.peekItem(world, CHUTE_PREFIX, below.x, below.y, below.z) != null) held
                else { LogisticsStore.putItem(world, CHUTE_PREFIX, below.x, below.y, below.z, held); null }
            }
            ChuteLogic.Sink.TO_DEPOT -> LogisticsWorld.insertDepot(world, below, held)
            ChuteLogic.Sink.TO_BELT -> {
                // 堆叠口径：进带一部分就把余量留在溜槽里继续等，下次再送
                val moved = BeltItems.insert(world, below, held)
                if (moved <= 0) held else if (moved >= held.amount) null else held.clone().also { it.amount = held.amount - moved }
            }
            // 容器在判定与插入之间被拆掉时宁可不吐：留在槽里，绝不掉出去
            ChuteLogic.Sink.TO_CONTAINER ->
                LogisticsWorld.inventoryAt(world, below.x, below.y, below.z)?.let { LogisticsWorld.insert(it, held) } ?: held
            // 原版 `handleDownwardOutput` 返回 false 的那一支：下方是实心块（或朝下的漏斗）→ 物品留在槽里等，
            // 掉出去只会在方块内部生成实体、被顶出或卡进缝里，看起来像「溜槽往外吐」而不是「堵住了」。
            ChuteLogic.Sink.HOLD -> held
            ChuteLogic.Sink.DROP -> {
                // 下方是空气 / 非实心：从溜槽底部掉出
                world.dropItem(Location(world, pos.x + 0.5, pos.y - 0.2, pos.z + 0.5), held) { it.velocity = Vector(0.0, -CHUTE_SPEED, 0.0) }
                null
            }
        }
        LogisticsStore.putItem(world, CHUTE_PREFIX, pos.x, pos.y, pos.z, rest)
    }

    /**
     * 溜槽下方一格的类型，喂给 [ChuteLogic.sinkFor]。
     *
     * 顺序与判定口径照原版 `ChuteBlockEntity.handleDownwardOutput`：先看能不能塞（容器），
     * 再看下一节溜槽，最后才判断「被堵住」还是「可以掉出去」。置物台与传送带是本插件的
     * 对应物（原版分别是 `DepotBehaviour` / `TransportedItemStackHandlerBehaviour`）。
     */
    private fun belowKind(world: World, below: BPos): ChuteLogic.Below = when {
        below in LogisticsStore.chutes -> ChuteLogic.Below.CHUTE
        below in LogisticsStore.depots -> ChuteLogic.Below.DEPOT
        LogisticsStore.beltAt(below) != null -> ChuteLogic.Below.BELT
        LogisticsWorld.inventoryAt(world, below.x, below.y, below.z) != null -> ChuteLogic.Below.CONTAINER
        // 原版 `Block.canSupportRigidBlock(level, pos)`：实心块 → 物品留在槽里，不许掉出去
        world.getBlockAt(below.x, below.y, below.z).type.isSolid -> ChuteLogic.Below.SOLID
        else -> ChuteLogic.Below.OPEN
    }

    /** 空溜槽进料：上方容器抽 16 个，否则吸进本格 / 上方格的掉落物。上方是溜槽时由上面那节往下推。 */
    private fun pullIntoChute(world: World, pos: BPos) {
        val above = pos.offset(0, 1, 0)
        if (above in LogisticsStore.chutes) return
        LogisticsWorld.inventoryAt(world, above.x, above.y, above.z)?.let { inv ->
            LogisticsWorld.extract(inv, CHUTE_EXTRACT)?.let {
                LogisticsStore.putItem(world, CHUTE_PREFIX, pos.x, pos.y, pos.z, it)
                return
            }
        }
        val box = LogisticsWorld.cellBox(pos, 2.0)
        val e = LogisticsWorld.itemsIn(world, box).firstOrNull() ?: return
        LogisticsStore.putItem(world, CHUTE_PREFIX, pos.x, pos.y, pos.z, e.itemStack.clone())
        e.remove()
    }

    // ---------------------------------------------------------------- 机械臂

    /** 机械臂转速：机械臂自己不在传动表里，取正下方那格传动件（原版机械臂底座接轴）。 */
    fun armRpm(reg: TrackerRegistry, pos: BPos): Double =
        ARM_DRIVE_OFFSETS.asSequence()
            .map { (dx, dy, dz) -> LogisticsWorld.signedRpm(reg, pos.world, pos.x + dx, pos.y + dy, pos.z + dz) }
            .firstOrNull { it != 0.0 } ?: 0.0

    /**
     * 机械臂找动力的邻格顺序：正下方优先（原版底座接轴），其次四个水平邻格与上方。
     * 兜底的理由：机械臂是家具，玩家常把轴/齿轮贴在侧面，只查正下方时整台臂永远 0 RPM。
     */
    internal val ARM_DRIVE_OFFSETS: List<Triple<Int, Int, Int>> = listOf(
        Triple(0, -1, 0), Triple(1, 0, 0), Triple(-1, 0, 0), Triple(0, 0, 1), Triple(0, 0, -1), Triple(0, 1, 0),
    )

    private fun tickArm(reg: TrackerRegistry, world: World, pos: BPos) {
        val targets = LogisticsStore.arms[pos] ?: return
        if (targets.isEmpty) {
            // 没配取放点：手臂按转速平滑收回静止，但**齿轮照转** —— 原版 ARM_COG 由
            // KineticBlockEntityRenderer 按传动网转速连续自转，跟有没有目标无关。
            // 姿态推进/收回/齿轮角全部交给采样器：调用方不再自己算 cog 或 previous 姿态。
            val rpm = armRpm(reg, pos)
            ArmVisualSampler.updateIdle(plugin ?: return, world, pos, rpm)
            return
        }
        val rpm = armRpm(reg, pos)
        val cycle = arms.getOrPut(pos) {
            ArmCycle<ItemStack>().also {
                it.restoreHeld(LogisticsStore.peekItem(world, LogisticsWorld.ARM_PREFIX, pos.x, pos.y, pos.z))
                it.mode = targets.mode
            }
        }
        cycle.mode = targets.mode
        val inputs = targets.inputs.map { ArmPoints.of(world, it) }
        val outputs = targets.outputs.map { ArmPoints.of(world, it) }
        if (cycle.tick(rpm, inputs, outputs, PERIOD)) {
            LogisticsStore.putItem(world, LogisticsWorld.ARM_PREFIX, pos.x, pos.y, pos.z, cycle.held)
        }
        // 视觉整组提交：采样器算好自洽的 pose + cogAngle，交给 ArmAnimator 一帧提交五件。
        // 传的是**逻辑侧**的 targets.inputs/outputs（BPos 列表），不是上面 ArmPoints 化的 inputs/outputs。
        ArmVisualSampler.update(plugin ?: return, world, pos, cycle, targets.inputs, targets.outputs, rpm)
    }

    /**
     * 机械臂被拆：清内存状态并返回手里的物品（调用方掉落）。
     *
     * 采样状态必须与 [ArmAnimator] 成对清除：残留会让重建后的第一帧把
     * 「上一台臂的末尾姿态」当成新段起点，表现为重建即跳角。
     */
    fun removeArm(world: World, pos: BPos): ItemStack? {
        arms.remove(pos)
        ArmVisualSampler.remove(pos)
        ArmAnimator.remove(pos)
        LogisticsStore.arms.remove(pos)
        LogisticsStore.markDirty()
        return LogisticsStore.peekItem(world, LogisticsWorld.ARM_PREFIX, pos.x, pos.y, pos.z).also {
            LogisticsStore.putItem(world, LogisticsWorld.ARM_PREFIX, pos.x, pos.y, pos.z, null)
        }
    }

    /**
     * 机械臂目标改变后重置状态机（手里的物品保留）。
     *
     * **刻意不调 [ArmVisualSampler.remove]**：保留采样状态，视觉才能从当前连续姿态接着走。
     * 掉了状态会让首帧从 REST 起插 —— 正是「硬回 REST」那类跳变；目标变更由段号差异在下一帧自动重锚。
     */
    fun resetArm(pos: BPos) {
        arms.remove(pos)
    }

    /** 溜槽被拆：返回其中物品。 */
    fun removeChute(world: World, pos: BPos): ItemStack? {
        chuteTicks.remove(pos)
        LogisticsStore.chutes.remove(pos)
        LogisticsStore.markDirty()
        return LogisticsStore.peekItem(world, CHUTE_PREFIX, pos.x, pos.y, pos.z).also {
            LogisticsStore.putItem(world, CHUTE_PREFIX, pos.x, pos.y, pos.z, null)
        }
    }

    /** 漏斗背后容器（机械臂把漏斗当取放点时用）。 */
    internal fun funnelInventoryAt(world: World, p: BPos) =
        LogisticsStore.funnels[p]?.let { funnelInventory(world, p, it) }
}
