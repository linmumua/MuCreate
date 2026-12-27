package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.machine.MachineCarrier
import com.linmumua.mucreate.virtual.DisplayHandle
import com.linmumua.mucreate.virtual.DisplayLook
import com.linmumua.mucreate.virtual.LogisticsVirtualSupport
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.entity.Item
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.floor

/**
 * 传送带上的物品（带内库存 + 平躺展示）与站在带上的实体运送。
 *
 * - 掉到带面上的掉落物被收进 [BeltInventory]，实体移除，改由一个平躺的展示实体呈现
 *   （**只走发包虚拟实体**，后端不可用时这次视觉失败，不生成真实 [ItemDisplay] 兜底）；
 * - 物品按 Create `BeltInventory.tick` 推进，到端头交给下一条带 / 置物台 / 吸入漏斗，前方是实心方块则停住，否则弹出成掉落物；
 * - 带上生物按 [BeltEntityMotion] 送走，玩家单独走 [BeltPlayerMotion]（只叠沿轴有限增量，
 *   不拉中、不顶掉跳跃、不钳带速），潜行玩家不动；
 * - 库存存在起点格所在区块 PDC，起点区块卸载时保存并清掉展示实体。
 *
 * 带体本身的视觉与每格的真实碰撞不在这里：[BeltVisuals] 负责「部位 + 档位」的纯包展示，
 * [BeltCollision] 负责每格 1×1×1 透明方块载体与「载体 ↔ 传动杆」事务互换。
 * 本类每收尾一次 tick 就顺手核对这两件事（视觉同步 + 碰撞自愈），
 * 这样拆轴/外力打断留下的空洞会在后续轮次补回来，而不是永远留一格没有碰撞的带。
 *
 * 线程：所有函数都要求在拥有起点格（以及整条带所有格）的区域线程调用；整条带不全归当前线程时本轮物品不动。
 *
 * ## 加工接口（给压机等机器用）
 * 机器注册 [Processor]；物品经过 / 锁在某格中心时依次询问，第一个非 [BeltStep.Pass] 的答复生效：
 * [BeltStep.Hold] 锁在格中心等待，[BeltStep.Replace] 换成产物（空表 = 消耗）。回调在该带的区域线程上同步执行。
 *
 * @author linmumua
 */
object BeltItems {

    /** 带上加工器。[cell] 是物品所在传送带格（Create 压机在 cell.y + 2）。 */
    fun interface Processor {
        fun process(world: World, cell: BPos, entry: BeltEntry<ItemStack>): BeltStep<ItemStack>
    }

    private val processors = CopyOnWriteArrayList<Processor>()

    fun registerProcessor(p: Processor) { processors.addIfAbsent(p) }
    fun unregisterProcessor(p: Processor) { processors.remove(p) }

    /** 站在地面上时速度每 tick 乘 0.6 × 0.91；两 tick 一推，按此补偿让平均速度等于公式值。 */
    private const val GROUND_COMPENSATION = 2.0 / (1.0 + 0.546)

    /** 无物品时也每隔这么多轮保存一次位置（2 tick × 10 = 1 秒）。 */
    private const val SAVE_EVERY = 10

    /**
     * 每隔这么多轮核对一次碰撞载体（2 tick × 40 = 4 秒）。
     *
     * 为什么不是每轮：核对要逐格读方块状态，每轮都读会把「只算库存」的 tick 变成方块扫描。
     * 为什么要有：拆轴、爆炸、活塞留下的空格如果不补，玩家会站到「能穿过去的传送带」上，
     * 而这种状态不会自己恢复 —— 宁可 4 秒一次自愈，也不留永久空洞。
     */
    private const val COLLISION_CHECK_EVERY = 40

    private const val ITEM_SCALE = 0.5f

    private class Runtime(val belt: Belt, val inv: BeltInventory<ItemStack>) {
        val displays = IdentityHashMap<BeltEntry<ItemStack>, DisplayHandle>()
        val shownStack = IdentityHashMap<BeltEntry<ItemStack>, ItemStack>()
        var saveIn = 0
        var dirty = false
    }

    private val runtimes = ConcurrentHashMap<String, Runtime>()

    // ---------------------------------------------------------------- 对外

    /** 整条带都已加载且归当前线程。 */
    fun allOwned(world: World, belt: Belt): Boolean = belt.cells.all { LogisticsWorld.owned(world, it.x, it.z) }

    /** 该格（必须是传送带格）现在能否放入一件物品。 */
    fun canInsert(world: World, cell: BPos): Boolean {
        val belt = LogisticsStore.beltAt(cell) ?: return false
        if (!allOwned(world, belt)) return false
        val idx = BeltCoords.indexOf(belt.line, cell.local).takeIf { it >= 0 } ?: return false
        return runtime(world, belt).inv.canInsert(idx + 0.5)
    }

    /** 该格是否还能再吃进 [stack] 的**一部分**：空位可新建条目，或有同种未堆满的条目。 */
    fun canAccept(world: World, cell: BPos, stack: ItemStack): Boolean {
        val belt = LogisticsStore.beltAt(cell) ?: return false
        if (!allOwned(world, belt)) return false
        val idx = BeltCoords.indexOf(belt.line, cell.local).takeIf { it >= 0 } ?: return false
        val inv = runtime(world, belt).inv
        val cap = BeltStacking.capOf(stack.maxStackSize)
        val same = inv.entries().any {
            floor(it.pos).toInt() == idx && it.stack.isSimilar(stack) && it.stack.amount < cap
        }
        return same || inv.canInsert(idx + 0.5)
    }

    /**
     * 往该格中心放物品（漏斗吐出 / 溜槽 / 机械臂）。
     *
     * 同格同种且没堆满时**并进已有条目**（条目不叠、条目内数量可堆到 maxStackSize）。
     *
     * @return 实际进入带内的数量；0 = 完全放不下。调用方用 `stack.amount - 返回值` 得到
     *         「放不下的余量」，必须留在来源（漏斗原槽 / 溜槽 / 机械臂手里），不许丢。
     */
    fun insert(world: World, cell: BPos, stack: ItemStack): Int {
        val belt = LogisticsStore.beltAt(cell) ?: return 0
        if (!allOwned(world, belt)) return 0
        val idx = BeltCoords.indexOf(belt.line, cell.local).takeIf { it >= 0 } ?: return 0
        if (stack.amount <= 0) return 0
        val rt = runtime(world, belt)
        val cap = BeltStacking.capOf(stack.maxStackSize)
        val moved = rt.inv.insertMerged(
            stack.clone(), stack.amount, idx + 0.5, angle = randomAngle(), cap = cap,
            amountOf = { it.amount },
            setAmount = { s, n -> s.amount = n },
            sameKind = { a, b -> a.isSimilar(b) },
        )
        if (moved <= 0) return 0
        rt.dirty = true
        sync(world, rt)
        return moved
    }

    /** 该格上的物品（只读副本，供加工器 / 悬停显示）。 */
    fun itemsAt(world: World, cell: BPos): List<ItemStack> {
        val belt = LogisticsStore.beltAt(cell) ?: return emptyList()
        if (!allOwned(world, belt)) return emptyList()
        val idx = BeltCoords.indexOf(belt.line, cell.local).takeIf { it >= 0 } ?: return emptyList()
        return runtime(world, belt).inv.entries().filter { floor(it.pos).toInt() == idx }.map { it.stack.clone() }
    }

    fun peek(world: World, cell: BPos): ItemStack? = itemsAt(world, cell).firstOrNull()

    /** 取走该格上的物品（玩家空手右键取整格；机械臂 max = 1 件）。 */
    fun take(world: World, cell: BPos, max: Int = Int.MAX_VALUE): List<ItemStack> {
        val belt = LogisticsStore.beltAt(cell) ?: return emptyList()
        if (!allOwned(world, belt)) return emptyList()
        val idx = BeltCoords.indexOf(belt.line, cell.local).takeIf { it >= 0 } ?: return emptyList()
        val rt = runtime(world, belt)
        val got = rt.inv.takeNear(idx + 0.5, 0.5, max)
        if (got.isEmpty()) return emptyList()
        rt.dirty = true
        sync(world, rt)
        return got.map { it.stack }
    }

    /** 带被拆：物品全部掉落，清展示与存档。须在起点格区域线程调用。 */
    fun dropAll(world: World, belt: Belt) {
        val rt = runtimes.remove(belt.id) ?: Runtime(belt, load(world, belt))
        removeDisplays(rt)
        // 带体视觉先摘（否则拆完方块还会留一层带面），再拆碰撞载体。
        BeltVisuals.detach(world, belt)
        for (e in rt.inv.clear()) {
            val (dx, dz) = BeltCoords.offsetOf(belt.line, e.pos, e.side)
            val s = belt.line.start
            world.dropItem(Location(world, s.x + 0.5 + dx, s.y + BeltMath.SURFACE_Y + 0.1, s.z + 0.5 + dz), e.stack)
        }
        clearSaved(world, belt)
        val report = BeltCollision.teardown(world, belt, runCatching { MuCreatePlugin.plugin }.getOrNull())
        if (!report.ok) {
            runCatching { MuCreatePlugin.plugin.logger.warning("[belt] 拆带后清理碰撞载体未全部成功：${report.failure}") }
        }
    }

    /** 区块卸载：起点在此的带保存后丢掉运行时；其它带只移除落在此区块的展示实体。 */
    fun onChunkUnload(world: World, cx: Int, cz: Int) {
        BeltVisuals.onChunkUnload(world, cx, cz)
        for (rt in runtimes.values) {
            if (rt.belt.world != world.name) continue
            val start = rt.belt.startPos
            if (start.chunkX == cx && start.chunkZ == cz) {
                synchronized(rt) { save(world, rt); removeDisplays(rt) }
                runtimes.remove(rt.belt.id, rt)
            } else if (rt.belt.cells.any { it.chunkX == cx && it.chunkZ == cz }) {
                synchronized(rt) {
                    val gone = rt.displays.filterValues { d ->
                        val l = d.location
                        (l.blockX shr 4) == cx && (l.blockZ shr 4) == cz
                    }.keys
                    gone.forEach { k -> rt.displays.remove(k)?.let { runCatching { it.remove() } }; rt.shownStack.remove(k) }
                }
            }
        }
    }

    /** 插件关闭：展示实体全部移除；非 Folia 主线程可直接落盘，Folia 依赖最近一次周期保存（≤ 1 秒前）。 */
    fun shutdown() {
        for (rt in runtimes.values) {
            synchronized(rt) {
                if (!RegionDispatcher.isFolia) Bukkit.getWorld(rt.belt.world)?.let { runCatching { save(it, rt) } }
                removeDisplays(rt)
            }
        }
        runtimes.clear()
        processors.clear()
        playerSeen.clear()
        BeltVisuals.shutdown()
        BeltCollision.shutdown()
        collide.clear()
        warned.clear()
    }

    /** 已拆除的带：丢掉内存（物品已在 [dropAll] 处理）。 */
    fun retain(ids: Set<String>) {
        runtimes.entries.removeIf { (k, rt) -> (k !in ids).also { if (it) synchronized(rt) { removeDisplays(rt) } } }
        BeltVisuals.retain(ids)
        collide.keys.retainAll(ids)
    }

    // ---------------------------------------------------------------- tick

    /**
     * 每轮（[LogisticsModule.PERIOD] tick）一次：收掉落物、运送实体、推进物品、同步展示。
     * @param rpmOf 查任意一条带的带符号转速（判断相接的带是否对向）
     */
    fun tick(plugin: Plugin, world: World, belt: Belt, rpm: Double, rpmOf: (Belt) -> Double) {
        val line = belt.line
        val owned = allOwned(world, belt)
        val nearby = world.getNearbyEntities(beltBox(belt)) { it.isValid && ownedEntity(it) }
        for (e in nearby) {
            if (e is Item) {
                if (owned) capture(world, belt, e)
            } else {
                transportEntity(world, belt, e, rpm)
            }
        }
        if (!owned) return
        val rt = runtime(world, belt)
        synchronized(rt) {
            val worldSign = BeltMath.movementSign(line.axis, rpm)
            val delta = worldSign * BeltMath.startToEndSign(line) * BeltMath.itemSpeed(rpm) * LogisticsModule.PERIOD
            if (delta != 0.0 && !rt.inv.isEmpty) {
                val next = nextCell(belt, worldSign)
                val ending = resolveEnding(world, next)
                val removed = rt.inv.tick(
                    delta, ending,
                    process = { seg, e -> askProcessors(world, belt.cells[seg], e) },
                    exit = { e -> handOff(plugin, world, belt, next, worldSign, rpm, e, rpmOf) },
                )
                if (removed.isNotEmpty()) rt.dirty = true
            }
            sync(world, rt)
            if (--rt.saveIn <= 0 || rt.dirty) {
                save(world, rt)
                rt.saveIn = SAVE_EVERY
                rt.dirty = false
            }
        }
        maintain(world, belt, rpm)
    }

    /**
     * 视觉与碰撞的收敛：档位/部位变了换物品，碰撞载体被外力打断就补回来。
     *
     * 两条都必须跑在拥有该带的区域线程上（本函数在 [tick] 末尾调用，已在正确线程）。
     * 碰撞核对按 [COLLISION_CHECK_EVERY] 轮才做一次：它要逐格读方块状态，
     * 每轮都读等于把一个本来只算库存的 tick 变成全量方块扫描。
     */
    private fun maintain(world: World, belt: Belt, rpm: Double) {
        if (!BeltVisuals.isAttached(belt.id)) return
        val visuals = runCatching { BeltVisuals.sync(world, belt, rpm) }.getOrNull()
        if (visuals != null && !visuals.ok && visuals.failure != null) {
            warnOnce(belt.id, "visual", "[belt] 视觉未全部建立：${visuals.failure}")
        }
        val lt = collide.getOrPut(belt.id) { intArrayOf(0) }
        if (--lt[0] > 0) return
        lt[0] = COLLISION_CHECK_EVERY
        val reg = runCatching { MuCreatePlugin.registry }.getOrNull()
        val shaftAt: (LPos) -> Boolean = { c ->
            reg?.gearAt(belt.world, c.x, c.y, c.z)?.type == GearType.SHAFT
        }
        val report = runCatching { BeltCollision.ensure(world, belt, shaftAt) }.getOrNull() ?: return
        if (!report.ok && report.failure != null) {
            warnOnce(belt.id, "collision", "[belt] 碰撞载体未全部到位：${report.failure}")
        }
    }

    /** 同一个问题每条带只播报一次，避免每轮刷屏（原因变了才再报）。 */
    private fun warnOnce(beltId: String, kind: String, message: String) {
        val key = "$kind@$beltId"
        if (warned.put(key, message) == message) return
        runCatching { MuCreatePlugin.plugin.logger.warning(message) }
    }

    private val warned = ConcurrentHashMap<String, String>()

    /** 每条带剩几轮才做一次碰撞核对（[COLLISION_CHECK_EVERY]）。 */
    private val collide = ConcurrentHashMap<String, IntArray>()

    private fun ownedEntity(e: Entity): Boolean =
        !RegionDispatcher.isFolia || runCatching { Bukkit.isOwnedByCurrentRegion(e) }.getOrDefault(false)

    private fun beltBox(belt: Belt): BoundingBox {
        val s = belt.line.start
        val e = belt.line.end
        return BoundingBox(
            minOf(s.x, e.x).toDouble(), s.y.toDouble(), minOf(s.z, e.z).toDouble(),
            maxOf(s.x, e.x) + 1.0, s.y + 1.25, maxOf(s.z, e.z) + 1.0,
        )
    }

    /**
     * 落到带面附近的掉落物收进库存。
     *
     * **整堆吸入**：一个 [Item] 实体的全部 count 进同一个条目（用户要求「一个位置放一个物品堆」）。
     * 该格已有同种未堆满的条目时并进去；一个条目装不下的部分退回成掉落物实体（不吞不复制）。
     */
    private fun capture(world: World, belt: Belt, item: Item) {
        val line = belt.line
        val loc = item.location
        if (loc.y < line.start.y || loc.y > line.start.y + 1.25) return
        val pos = BeltCoords.posOf(line, loc.x, loc.z)
        if (pos < 0.0 || pos > line.length.toDouble()) return
        val side = BeltCoords.sideOf(line, loc.x, loc.z).coerceIn(-0.4, 0.4)
        val rt = runtime(world, belt)
        synchronized(rt) {
            val stack = item.itemStack
            val cap = BeltStacking.capOf(stack.maxStackSize)
            val moved = rt.inv.insertMerged(
                stack.clone(), stack.amount, pos.coerceIn(0.05, line.length - 0.05), side, randomAngle(),
                cap = cap,
                amountOf = { it.amount },
                setAmount = { s, n -> s.amount = n },
                sameKind = { a, b -> a.isSimilar(b) },
            )
            if (moved <= 0) return
            if (moved >= stack.amount) item.remove() else stack.amount = stack.amount - moved
            rt.dirty = true
        }
    }

    /**
     * 站在带上的实体分两条路走：
     * - **玩家**走 [BeltPlayerMotion]：只叠沿轴有限冲量，横向不居中、竖直原样（见 [transportPlayer]）；
     * - **其它生物**保持原口径 [BeltEntityMotion] + [GROUND_COMPENSATION] 覆盖速度，本函数不改变其行为。
     */
    private fun transportEntity(world: World, belt: Belt, e: Entity, rpm: Double) {
        if (e is Display || e is Interaction || e.isDead) return
        if (e is Player) {
            transportPlayer(world, belt, e, rpm)
            return
        }
        val line = belt.line
        val loc = e.location
        val height = loc.y - line.start.y
        val perpCenter = (if (line.axis == GearAxis.X) line.start.z else line.start.x) + 0.5
        val diff = perpCenter - (if (line.axis == GearAxis.X) loc.z else loc.x)
        val (mx, mz) = BeltEntityMotion.movement(line.axis, rpm, height, diff, false, false) ?: return
        if (e is LivingEntity) {
            e.addPotionEffect(PotionEffect(PotionEffectType.SLOWNESS, 10, 1, false, false, false))
        }
        e.fallDistance = 0f
        e.velocity = Vector(mx * GROUND_COMPENSATION, e.velocity.y, mz * GROUND_COMPENSATION)
    }

    /**
     * 玩家的运送：**只加沿带轴的有限冲量**，其余分量原样写回。
     *
     * 与原版的差别、以及为什么不能像原版那样 `move()`：见 [BeltPlayerMotion] 的类注释。
     * 这里只负责取世界事实（脚下是不是本带载体、本轮周期号），判断全部交给
     * [BeltPlayerMotion.impulseFor] —— 这样「什么情况下不搬」可以脱离世界单测。
     *
     * 不读 `currentInput`、不看朝向、不写横向与 Y —— 玩家的自主输入、冲刺、逆行、
     * 跳跃都因此保持原样，带只提供自己那一份有限搬运增量。
     */
    private fun transportPlayer(world: World, belt: Belt, p: Player, rpm: Double) {
        if (p.isFlying || p.gameMode == org.bukkit.GameMode.SPECTATOR) return
        val line = belt.line
        val loc = p.location
        val height = loc.y - line.start.y
        val perpCenter = (if (line.axis == GearAxis.X) line.start.z else line.start.x) + 0.5
        val diff = perpCenter - (if (line.axis == GearAxis.X) loc.z else loc.x)
        val cycle = world.fullTime
        val seen = playerSeen[p.uniqueId]
        val impulse = BeltPlayerMotion.impulseFor(
            height, diff, p.isSneaking, p.isOnGround,
            belt.id, carrierBeltUnderFeet(world, loc),
            rpm, line.axis, LogisticsModule.PERIOD,
            cycle, seen?.cycle,
        )
        if (impulse == 0.0) return
        val now = System.nanoTime()
        if (seen == null) playerSeen[p.uniqueId] = Seen(cycle, now) else { seen.cycle = cycle; seen.nanos = now }
        if (playerSeen.size > PLAYER_SEEN_PRUNE_AT) prunePlayerSeen(now)
        val v = p.velocity
        val (nx, ny, nz) = BeltPlayerMotion.combine(v.x, v.y, v.z, line.axis, impulse)
        p.velocity = Vector(nx, ny, nz)
        p.fallDistance = 0f
    }

    /**
     * 玩家脚下那一格是不是**本插件的带载体**，是则返回它所属带的 id。
     *
     * 为什么不能只看「这格登记为带格」：登记表是历史事实，玩家可能已经在带格上
     * 放了冰、或者载体被外力顶掉还没补回来。冲量系数是按载体滑度 0.6 推的，
     * 站到冰面（0.98）上会被推到约 4.2 倍带速 —— 所以这里**只认 CE 记录里的载体方块**
     * （与 [MachineCarrier.carrierIdAt] 同一口径），别的一律当作「不可信」返回 null，
     * 由 [BeltPlayerMotion.ownsFootprint] 决定不搬。
     *
     * 站上去时脚底在带格顶（[BeltMath.CARRIER_TOP_Y] = 1.0）或带面模型高度（13/16），
     * 取 `y - 0.05` 向下取整正好落回带格自身。
     */
    private fun carrierBeltUnderFeet(world: World, loc: Location): String? {
        val x = floor(loc.x).toInt()
        val z = floor(loc.z).toInt()
        // 跨区域的格不查：Folia 下读别的区域的方块没有意义，也拿不到一致结果。
        if (!LogisticsWorld.owned(world, x, z)) return null
        val y = floor(loc.y - 0.05).toInt()
        val belt = LogisticsStore.beltAt(BPos(world.name, x, y, z)) ?: return null
        val carrier = runCatching { MachineCarrier.carrierIdAt(world.getBlockAt(x, y, z)) }.getOrNull()
        if (carrier != "create:${BeltMath.CARRIER_BLOCK_ID}") return null
        return belt.id
    }

    /**
     * 玩家上一轮被搬的周期号 + 最后见到它的单调时刻。
     *
     * 一个玩家同一时刻只归一个区域所有，所以这两个字段实际是单线程写；
     * 只有 [prunePlayerSeen] 可能从别的区域线程读到它们，用 `@Volatile` 保证不会读到
     * 过期的 `nanos` 而误删一条刚刷新的去重记录。
     *
     * @param cycle 本轮去重用的周期号（[org.bukkit.World.getFullTime]）
     * @param nanos 最后触及时刻（[System.nanoTime]），**只用于内存 TTL 裁剪**，不参与任何运动计算
     */
    private class Seen(@field:Volatile var cycle: Long, @field:Volatile var nanos: Long)

    /**
     * 每个玩家上一轮被哪一轮搬过（见 [BeltPlayerMotion.claim]）。
     *
     * 键是玩家 UUID，长期运行会随历史玩家数增长，所以超过 [PLAYER_SEEN_PRUNE_AT] 条时
     * 按 [PLAYER_SEEN_TTL_NANOS] 做一次 TTL 裁剪。
     *
     * 裁剪**必须用单调时钟**：周期号来自 `World.getFullTime()`，不同世界的 time 各自计数、
     * 跨世界可能回退，用它算 TTL 会让"高 cycle 的旧条目"在低 time 世界里永远不满足
     * 淘汰条件 —— 那就不是有界裁剪。`System.nanoTime()` 单调不回退，只当内存 TTL 用，
     * 不引入第二套游戏时钟、不参与运动公式。
     *
     * **不能用 WeakHashMap**：那会在 GC 时机随机丢掉条目，去重就变成时有时无，
     * 端点重叠时会随机双倍搬运 —— 比多留几个条目严重得多。
     */
    private val playerSeen = ConcurrentHashMap<java.util.UUID, Seen>()

    /** 条目超过这个规模就触发一次 TTL 裁剪，避免按历史玩家数无界增长。 */
    private const val PLAYER_SEEN_PRUNE_AT = 256

    /** 超过这么久没被触及就丢弃。8 秒 ≈ 80 轮（[LogisticsModule.PERIOD] = 2 tick）。 */
    private const val PLAYER_SEEN_TTL_NANOS = 8_000_000_000L

    /** 丢掉长期没被触及的条目。只在超过 [PLAYER_SEEN_PRUNE_AT] 时调用，不在每轮路径上全表扫描。 */
    private fun prunePlayerSeen(now: Long) {
        playerSeen.entries.removeIf { now - it.value.nanos > PLAYER_SEEN_TTL_NANOS }
    }

    private fun askProcessors(world: World, cell: BPos, e: BeltEntry<ItemStack>): BeltStep<ItemStack> {
        for (p in processors) {
            val r = runCatching { p.process(world, cell, e) }.getOrDefault(BeltStep.Pass)
            if (r != BeltStep.Pass) return r
        }
        return BeltStep.Pass
    }

    /** 物品前进方向上、端头之外的那一格。 */
    private fun nextCell(belt: Belt, worldSign: Int): BPos {
        val line = belt.line
        val alongX = line.axis == GearAxis.X
        val terminal = if (worldSign > 0) line.maxAlong else line.minAlong
        val s = line.start
        return if (alongX) BPos(belt.world, terminal + worldSign, s.y, s.z) else BPos(belt.world, s.x, s.y, terminal + worldSign)
    }

    /** Create `resolveEnding`：能接收的设备 → INSERT；实心方块 → BLOCKED；否则弹出。 */
    private fun resolveEnding(world: World, next: BPos): BeltEnding {
        if (LogisticsStore.beltAt(next) != null || next in LogisticsStore.depots || LogisticsStore.funnels.containsKey(next)) {
            return BeltEnding.INSERT
        }
        if (!LogisticsWorld.owned(world, next.x, next.z)) return BeltEnding.BLOCKED
        return if (world.getBlockAt(next.x, next.y, next.z).type.isSolid) BeltEnding.BLOCKED else BeltEnding.EJECT
    }

    /** 到端头：返回余量（非 null = 物品留在带端等待）。 */
    private fun handOff(
        plugin: Plugin, world: World, belt: Belt, next: BPos, worldSign: Int, rpm: Double,
        e: BeltEntry<ItemStack>, rpmOf: (Belt) -> Double,
    ): ItemStack? {
        val stack = e.stack
        val line = belt.line
        val dx = if (line.axis == GearAxis.X) worldSign else 0
        val dz = if (line.axis == GearAxis.Z) worldSign else 0
        val nextBelt = LogisticsStore.beltAt(next)
        if (nextBelt != null) {
            if (nextBelt.id == belt.id || !allOwned(world, nextBelt)) return stack
            val nextRpm = rpmOf(nextBelt)
            // 同向相接的带对着走：当作堵住
            if (nextBelt.line.axis == line.axis && BeltMath.movementSign(line.axis, nextRpm) != worldSign) return stack
            val edgeX = next.x + 0.5 - dx * 0.5
            val edgeZ = next.z + 0.5 - dz * 0.5
            val pos = BeltCoords.posOf(nextBelt.line, edgeX, edgeZ).coerceIn(0.05, nextBelt.line.length - 0.05)
            val rt = runtime(world, nextBelt)
            synchronized(rt) {
                rt.inv.insert(stack, pos, e.side, e.angle) ?: return stack
                rt.dirty = true
            }
            return null
        }
        if (next in LogisticsStore.depots || LogisticsStore.funnels.containsKey(next)) {
            val f = LogisticsStore.funnels[next]
            if (f != null && !(f.mode == FunnelMode.PULL && f.frontX == -dx && f.frontZ == -dz)) return stack
            if (!LogisticsWorld.owned(world, next.x, next.z)) return stack
            return LogisticsModule.deliver(world, next, stack)
        }
        // EJECT（Create `BeltInventory.eject`）
        val (ox, oz) = BeltCoords.offsetOf(line, e.pos, e.side)
        val s = line.start
        val speed = maxOf(BeltMath.itemSpeed(rpm), 0.125)
        val at = Location(world, s.x + 0.5 + ox + dx * 0.001, s.y + BeltMath.SURFACE_Y, s.z + 0.5 + oz + dz * 0.001)
        world.dropItem(at, stack) { it.velocity = Vector(dx * speed, 0.125, dz * speed) }
        return null
    }

    // ---------------------------------------------------------------- 展示

    private fun randomAngle(): Int = (Math.random() * 360).toInt()

    private fun displayLocation(rt: Runtime, e: BeltEntry<ItemStack>, world: World): Location {
        val (dx, dz) = BeltCoords.offsetOf(rt.belt.line, e.pos, e.side)
        val s = rt.belt.line.start
        val lift = if (e.stack.type.isBlock) ITEM_SCALE / 4.0 else 1.0 / 32.0
        return Location(world, s.x + 0.5 + dx, s.y + BeltMath.SURFACE_Y + lift, s.z + 0.5 + dz)
    }

    private fun transformOf(e: BeltEntry<ItemStack>): Transformation {
        val yaw = (e.angle * PI / 180.0).toFloat()
        val rot = Quaternionf().rotateY(yaw)
        if (!e.stack.type.isBlock) rot.rotateX((PI / 2).toFloat())
        return Transformation(Vector3f(), rot, Vector3f(ITEM_SCALE, ITEM_SCALE, ITEM_SCALE), Quaternionf())
    }

    /** 让展示实体与库存一致：新物品生成、消失的移除、移动的插值传送。 */
    private fun sync(world: World, rt: Runtime) {
        val entries = rt.inv.entries()
        val live = java.util.Collections.newSetFromMap(IdentityHashMap<BeltEntry<ItemStack>, Boolean>())
        live.addAll(entries)
        rt.displays.keys.filter { it !in live }.forEach { k ->
            rt.displays.remove(k)?.let { runCatching { it.remove() } }
            rt.shownStack.remove(k)
        }
        for (e in entries) {
            val loc = displayLocation(rt, e, world)
            val d = rt.displays[e]?.takeIf { it.isValid }
            if (d == null) {
                // 优先虚拟（发包）实体：带上物品全局可见，与 viewRange 的距离裁剪同口径
                val look = DisplayLook(
                    itemDisplayTransform = ItemDisplay.ItemDisplayTransform.FIXED,
                    billboard = Display.Billboard.FIXED,
                    viewRange = (LogisticsWorld.VIEW_RADIUS / 64.0).toFloat(),
                    interpolationDuration = 0,
                    interpolationDelay = 0,
                    teleportDuration = LogisticsModule.PERIOD,
                    transformation = transformOf(e),
                    visibleToAll = true,
                )
                // 数量必须原样传给展示实体：写成 1 时堆叠永远只显示一件，
                // 看起来就像「物品没有堆起来」（用户报的展示不对）。
                val spawned = LogisticsVirtualSupport.spawn(world, loc, e.stack.clone(), look) ?: continue
                rt.displays[e] = spawned
                rt.shownStack[e] = e.stack
                continue
            }
            // 数量变化也要刷新：同种条目合并后 stack 对象可能没换、只是 amount 变了
            val shown = rt.shownStack[e]
            if (shown !== e.stack || shown?.amount != e.stack.amount) {
                d.setItemStack(e.stack.clone())
                d.transformation = transformOf(e)
                rt.shownStack[e] = e.stack
            }
            if (d.location.distanceSquared(loc) > 1e-6) d.teleport(loc)
        }
    }

    private fun removeDisplays(rt: Runtime) {
        rt.displays.values.forEach { runCatching { it.remove() } }
        rt.displays.clear()
        rt.shownStack.clear()
    }

    // ---------------------------------------------------------------- 持久化（起点格区块 PDC）

    private fun runtime(world: World, belt: Belt): Runtime =
        runtimes.getOrPut(belt.id) { Runtime(belt, load(world, belt)) }

    private fun keys(belt: Belt): Pair<NamespacedKey, NamespacedKey> {
        val s = belt.line.start
        val e = belt.line.end
        val tag = "${s.x}_${s.y}_${s.z}_${e.x}_${e.z}".replace('-', 'n')
        return NamespacedKey("mucreate", "beltinv_$tag") to NamespacedKey("mucreate", "beltpos_$tag")
    }

    private fun load(world: World, belt: Belt): BeltInventory<ItemStack> {
        val inv = BeltInventory<ItemStack>(belt.line.length)
        runCatching {
            val s = belt.startPos
            val pdc = world.getChunkAt(s.chunkX, s.chunkZ).persistentDataContainer
            val (ik, pk) = keys(belt)
            val bytes = pdc.get(ik, PersistentDataType.BYTE_ARRAY) ?: return inv
            val stacks = ItemStack.deserializeItemsFromBytes(bytes)
            val meta = pdc.get(pk, PersistentDataType.STRING).orEmpty().split(';')
            stacks.forEachIndexed { i, st ->
                if (st == null || st.type.isAir || st.amount <= 0) return@forEachIndexed
                val m = meta.getOrNull(i)?.split(',')
                val pos = m?.getOrNull(0)?.toDoubleOrNull() ?: 0.5
                val side = m?.getOrNull(1)?.toDoubleOrNull() ?: 0.0
                val angle = m?.getOrNull(2)?.toIntOrNull() ?: 0
                inv.insert(st, pos, side, angle, force = true)
            }
        }
        return inv
    }

    private fun save(world: World, rt: Runtime) {
        val s = rt.belt.startPos
        if (!world.isChunkLoaded(s.chunkX, s.chunkZ)) return
        val pdc = world.getChunkAt(s.chunkX, s.chunkZ).persistentDataContainer
        val (ik, pk) = keys(rt.belt)
        val entries = rt.inv.entries()
        if (entries.isEmpty()) {
            pdc.remove(ik); pdc.remove(pk)
            return
        }
        pdc.set(ik, PersistentDataType.BYTE_ARRAY, ItemStack.serializeItemsAsBytes(entries.map { it.stack }))
        pdc.set(pk, PersistentDataType.STRING, entries.joinToString(";") { "${it.pos},${it.side},${it.angle}" })
    }

    private fun clearSaved(world: World, belt: Belt) {
        val s = belt.startPos
        if (!world.isChunkLoaded(s.chunkX, s.chunkZ)) return
        val pdc = world.getChunkAt(s.chunkX, s.chunkZ).persistentDataContainer
        val (ik, pk) = keys(belt)
        pdc.remove(ik); pdc.remove(pk)
    }
}
