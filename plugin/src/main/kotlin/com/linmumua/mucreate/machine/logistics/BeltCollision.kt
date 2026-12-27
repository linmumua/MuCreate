package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearType
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.plugin.Plugin
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 传送带每格的**真实 1×1×1 方块碰撞**，以及同格里「载体 ↔ 传动杆」的事务互换。
 *
 * ## 为什么要方块载体，而不是家具碰撞箱
 *
 * 家具只有 `interaction` 点击框（挡建造、**不参与物理**）或 `shulker`/活版门之类的整体替换。
 * 前者让玩家脚底直接穿到带下面（用户报的「脚底下陷」），后者会挡住自己的变体切换、
 * 并让客户端与服务端得到的碰撞不是同一个东西。本类改用 CE **透明方块**
 * [BeltMath.CARRIER_BLOCK_ID]（`create:belt_cell`）：客户端渲染空模型，碰撞保留一个完整立方体原版状态。
 *
 * 「不得给客户端发 AIR/LIGHT」这条也由此满足：客户端拿到的是真实的整格状态，
 * 没有在客户端侧伪造空气。
 *
 * ## 不重复覆盖
 *
 * 传送带的两端格本来就有真实的 `create:shaft` 驱动轴，中段插了传动杆的格子也有轴；
 * 轴本身就是完整立方体碰撞。所以这些格子 [carrierAction] 判成 [CarrierAction.SKIP_COLLIDES]，
 * 本类**不写**载体 —— 覆盖它们会把传动杆抹掉。
 *
 * ## 事务性（插轴 / 拆轴）
 *
 * 一格只能有一个方块，所以「插轴」不是叠加而是**替换**：见 [shaftSwapAction]。
 * `CraftEngineBlocks.place` 内部是一次 `setBlock`（flags=3），因此把载体换成传动杆是
 * **一次原子写**：不存在「先删载体、再放轴」之间的空气窗，
 * 也就不会出现用户验收里的「插拆轴时短暂失去碰撞」。
 *
 * 拆轴是两步（删轴 → 放回载体），所以 [restoreCarrier] 必须**校验返回值**：
 * 放回失败就把该格记进 [pending]，由 [ensure] 在后续轮次重试，并在日志里明确报出来
 * （绝不静默留一格没有碰撞的传送带）。
 *
 * ## 线程
 *
 * 所有世界读写都要求在该格所属区域线程上；[ensure] / [teardown] 会对整条带逐格判断归属，
 * 不归当前线程的格子跳过（记入报告），不会跨区读方块。Folia 安全。
 *
 * @author linmumua
 */
object BeltCollision {

    /** 单格载体的处置结论（纯判定，见 [carrierAction]）。 */
    enum class CarrierAction {
        /** 已经是载体，什么都不用做。 */
        KEEP,

        /** 该格没有碰撞来源，需要放载体。 */
        PLACE,

        /** 该格已经有传动杆（端点驱动轴 / 中段插轴），轴自带整格碰撞，**不得覆盖**。 */
        SKIP_COLLIDES,

        /** 该格是别的方块（不可替换），不覆盖、不放置，交回上层拒绝这次操作。 */
        REJECT_BLOCKED,
    }

    /**
     * 一格能否插传动杆（纯判定）。
     *
     * - [ALREADY_SHAFT]：已经是轴（幂等，不重复扣物品）；
     * - [REPLACE_CARRIER]：载体或空气 —— 可以直接用一次 `place` 原子替换；
     * - [REFUSED]：别的方块占着，拒绝，且**不能**因为拒绝去扣玩家手里的轴。
     */
    enum class ShaftSwapAction { ALREADY_SHAFT, REPLACE_CARRIER, REFUSED }

    /**
     * 单格的世界事实（一次读方块得到的三件事）。
     *
     * @param hasCarrier 这格是不是我们的 [BeltMath.CARRIER_BLOCK_ID] 载体
     * @param hasShaft   这格是不是传动杆方块（端点驱动轴 / 插进去的中段轴）
     * @param replaceable 这格是否可替换（空气 / 水 / 草等）
     */
    data class CellFacts(val hasCarrier: Boolean, val hasShaft: Boolean, val replaceable: Boolean)

    /** 一次整带操作的结果。 */
    data class Report(
        /** 全部格子都达到目标状态（没有失败）。 */
        val ok: Boolean,
        /** 参与判定的格子数。 */
        val cells: Int,
        /** 本次真正写入的格子数。 */
        val changed: Int,
        /** 已经是目标状态、跳过写入的格子数。 */
        val kept: Int,
        /** 不属于当前区域的格子数（本轮没碰，等下次）。 */
        val unowned: Int,
        /** 失败明细（`世界(x,y,z): 原因`），失败时不空。 */
        val failures: List<String>,
    ) {
        /** 失败原因（成功时为 null）。**非空就必须由调用方明确失败，不能当成功继续。** */
        val failure: String? get() = if (ok) null else failures.joinToString("；")

        override fun toString(): String =
            "BeltCollision.Report(ok=$ok cells=$cells changed=$changed kept=$kept unowned=$unowned" +
                (if (failures.isEmpty()) ")" else " failures=$failures)")
    }

    // ---------------------------------------------------------------- 纯判定

    /** 载体该不该放（纯判定）。 */
    fun carrierAction(hasCarrier: Boolean, hasShaft: Boolean, replaceable: Boolean): CarrierAction = when {
        hasShaft -> CarrierAction.SKIP_COLLIDES
        hasCarrier -> CarrierAction.KEEP
        replaceable -> CarrierAction.PLACE
        else -> CarrierAction.REJECT_BLOCKED
    }

    /** 插轴时这一格该走哪条路（纯判定）。 */
    fun shaftSwapAction(hasShaft: Boolean, hasCarrier: Boolean, replaceable: Boolean): ShaftSwapAction = when {
        hasShaft -> ShaftSwapAction.ALREADY_SHAFT
        hasCarrier || replaceable -> ShaftSwapAction.REPLACE_CARRIER
        else -> ShaftSwapAction.REFUSED
    }

    // ---------------------------------------------------------------- 世界读写

    /**
     * 让整条带的每一格都拿到碰撞（补载体 / 跳过轴格 / 拒绝被占格）。
     *
     * 幂等：已经是目标状态的格子不写。可反复调用（[BeltItems] 每若干轮调一次做自愈，
     * 这样「拆轴之后忘了补载体」也会自己补回来）。
     *
     * @param shaftAt 该格是否插着传动杆（实现读传动网登记表，见 [LogisticsWorld] 的调用点）
     */
    fun ensure(world: World, belt: Belt, shaftAt: (LPos) -> Boolean = { false }): Report {
        var changed = 0
        var kept = 0
        var unowned = 0
        val failures = ArrayList<String>()
        for (cell in belt.cells) {
            if (!LogisticsWorld.owned(world, cell.x, cell.z)) {
                unowned++
                continue
            }
            val block = world.getBlockAt(cell.x, cell.y, cell.z)
            val facts = factsOf(block, shaftAt(cell.local))
            when (carrierAction(facts.hasCarrier, facts.hasShaft, facts.replaceable)) {
                CarrierAction.KEEP, CarrierAction.SKIP_COLLIDES -> kept++
                CarrierAction.PLACE -> {
                    if (placeCarrier(world, cell)) {
                        changed++
                        pending.remove(cell)
                    } else {
                        pending[cell] = world.name
                        failures += "${describe(cell)}: 放置 ${BeltMath.CARRIER_BLOCK_ID} 失败（CE 未写入该格）"
                    }
                }
                CarrierAction.REJECT_BLOCKED -> failures +=
                    "${describe(cell)}: 该格被 ${block.type} 占着，不覆盖（传送带缺一格碰撞）"
            }
        }
        return Report(failures.isEmpty(), belt.cells.size, changed, kept, unowned, failures)
    }

    /**
     * 在**同一格里**把载体换成传动杆（插轴前的原子写）。
     *
     * 单次 `CraftEngineBlocks.place` 完成替换：先删载体再放轴会留一个空气窗，
     * 这里不那样做。放置返回 false 时**方块没有被改**（CE 的 `place` 先查 id 再 setBlock），
     * 所以失败不需要回滚，只需明确失败。
     *
     * @return `null` = 成功（含「本来就是轴」）；否则是失败原因
     */
    fun swapToShaft(world: World, cell: BPos, shaftCeId: String = GearType.SHAFT.id, playSound: Boolean = true): String? {
        // 预检内嵌在这里，不依赖调用方记得先调：漏掉的代价是「先扣了玩家的轴、再发现放不进去」。
        precheckShaftSwap(world, cell, shaftCeId)?.let { return it }
        val block = world.getBlockAt(cell.x, cell.y, cell.z)
        val facts = factsOf(block, shaftFromNetwork = false)
        return when (shaftSwapAction(facts.hasShaft, facts.hasCarrier, facts.replaceable)) {
            ShaftSwapAction.ALREADY_SHAFT -> null
            ShaftSwapAction.REFUSED ->
                "${describe(cell)}: 该格被 ${block.type} 占着，不能插传动杆（原方块未改动）"
            ShaftSwapAction.REPLACE_CARRIER -> {
                val ok = runCatching { placeCe(world, cell, shaftCeId, playSound) }.getOrDefault(false)
                if (!ok) {
                    "${describe(cell)}: 放置 $shaftCeId 失败（CE 未写入该格）"
                } else if (ceIdOf(world.getBlockAt(cell.x, cell.y, cell.z)) != "create:$shaftCeId") {
                    // 写进去了但读回来不是轴：宁可报失败，也不当成功去扣玩家手里的轴
                    "${describe(cell)}: 写入后读回不是 $shaftCeId（世界状态与预期不一致）"
                } else {
                    pending.remove(cell)
                    null
                }
            }
        }
    }

    /**
     * 插轴前的**预检**（不写世界）。
     *
     * ## 它到底挡住了什么
     *
     * 真实失败链有两条，`setBlock` 本身是原子的，但「写方块」和「插件记账」不是：
     * 1. CE 侧不认识目标 id（资源包没同步/被改名）→ `place` 直接返回 false。
     *     这种情况预检直接挡掉，不让调用方先扣掉玩家手里的轴。
     * 2. 方块写成功后，调用方还要扣物品、`BlockPlacement.register` 建锚点进传动网。
     *     这一步失败时世界里已经有轴、但传动网不认它 —— 预检挡不住这种情况，
     *     必须用 [rollbackShaftSwap] 回滚（见那里的说明）。
     *
     * @return `null` = 可以插；否则是拒绝原因（调用方必须据此**不扣物品**）
     */
    fun precheckShaftSwap(world: World, cell: BPos, shaftCeId: String = GearType.SHAFT.id): String? {
        if (!LogisticsWorld.owned(world, cell.x, cell.z)) return "${describe(cell)}: 不属于当前区域"
        if (!world.isChunkLoaded(cell.x shr 4, cell.z shr 4)) return "${describe(cell)}: 区块未加载"
        if (ceBlockDefined(shaftCeId).not()) return "CE 未加载 create:$shaftCeId（资源包未同步）"
        if (ceBlockDefined(BeltMath.CARRIER_BLOCK_ID).not()) {
            return "CE 未加载 create:${BeltMath.CARRIER_BLOCK_ID}（碰撞载体未落地，插轴会留下无碰撞的格子）"
        }
        val block = world.getBlockAt(cell.x, cell.y, cell.z)
        val facts = factsOf(block, shaftFromNetwork = false)
        return when (shaftSwapAction(facts.hasShaft, facts.hasCarrier, facts.replaceable)) {
            ShaftSwapAction.ALREADY_SHAFT -> null
            ShaftSwapAction.REPLACE_CARRIER -> null
            ShaftSwapAction.REFUSED -> "${describe(cell)}: 该格被 ${block.type} 占着，不能插传动杆"
        }
    }

    /**
     * 插轴的**回滚**：把刚写进去的轴换回碰撞载体。
     *
     * 只在 [swapToShaft] 成功、但调用方后续步骤（扣物品 / 建锚点 / 进传动网）失败时调用。
     * 之所以需要它：CE 的 `place` 只保证「这次 `setBlock` 成功或什么都没改」，
     * **不包含**插件侧的记账。不提供回滚的话，记账失败会留下「世界里一根没人认的轴 +
     * 传送带少一格碰撞」这种半成品状态。
     *
     * **刻意不走 `CraftEngineBlocks.remove`**：那条走的是「方块被移除」的语义
     * （`LevelProxy.removeBlock`，会触发方块移除链路）。回滚发生在「玩家的轴还没被扣走」时，
     * 一旦那条链按掉落表吐出一份 `create:shaft`，就等于凭空多给玩家一根轴。
     * 这里用单次 `place` 覆盖：只做一次 `setBlock`，不走掉落，也不留空气窗。
     *
     * @return `null` = 已回到插轴前（载体在位）；否则是回滚失败原因（该格会记进 pending 重试）
     */
    fun rollbackShaftSwap(world: World, cell: BPos): String? {
        if (!LogisticsWorld.owned(world, cell.x, cell.z)) return "${describe(cell)}: 不属于当前区域"
        val block = world.getBlockAt(cell.x, cell.y, cell.z)
        if (factsOf(block, shaftFromNetwork = false).hasShaft) {
            if (overwriteWithCarrier(world, cell)) {
                pending.remove(cell)
                return null
            }
            pending[cell] = world.name
            return "${describe(cell)}: 回滚时覆盖传动杆失败（该格暂时没有碰撞，已登记重试）"
        }
        return restoreCarrier(world, cell, allowOverwriteShaft = true)
    }

    /**
     * 拆轴之后把碰撞补回来（轴格 → 载体）。
     *
     * **前提**：传动杆已由拆除链路从传动网摘掉（锚点/网络已重算）。本方法**不**替调用方
     * 决定一根轴还算不算数 —— 该格还有轴且 [allowOverwriteShaft] 为 false 时直接拒绝。
     *
     * 补载体失败时该格会没有碰撞，因此除了返回失败原因，还会把格子记进 [pending]，
     * 由后续 [ensure] 轮次重试，避免「拆了轴传送带变得能穿过」被静默留成终态。
     *
     * @param allowOverwriteShaft 该格现在是**我们自己的**轴、且调用方已把它移出传动网时传 true：
     *        此时用**单次** `place` 直接覆盖成载体（一次 `setBlock`，没有「先删轴」的空气窗）。
     *        传 false 时若还有轴则拒绝，让调用方先走它自己的拆除链路。
     * @return `null` = 已补上（含「本来就是载体」）；否则是失败原因
     */
    fun restoreCarrier(world: World, cell: BPos, allowOverwriteShaft: Boolean = false): String? {
        if (!LogisticsWorld.owned(world, cell.x, cell.z)) return "${describe(cell)}: 不属于当前区域"
        val block = world.getBlockAt(cell.x, cell.y, cell.z)
        val facts = factsOf(block, shaftFromNetwork = false)
        if (facts.hasCarrier) return null
        if (facts.hasShaft) {
            if (!allowOverwriteShaft) return "${describe(cell)}: 该格仍插着传动杆，需先由拆除链路移除轴"
            // 单次 place 覆盖：CE 的 place 是直接 setBlock，会覆盖掉轴；比「先删再放」少一个空气窗
            if (overwriteWithCarrier(world, cell)) {
                pending.remove(cell)
                return null
            }
            pending[cell] = world.name
            return "${describe(cell)}: 覆盖传动杆为载体失败（该格暂时没有碰撞，已登记重试）"
        }
        // 绝不覆盖别人的方块：拆轴之后玩家在这里放了东西，就该让传送带少一格碰撞而不是抹掉玩家的方块
        if (!facts.replaceable) {
            return "${describe(cell)}: 该格被 ${block.type} 占着，不覆盖（传送带缺一格碰撞）"
        }
        if (placeCarrier(world, cell)) {
            pending.remove(cell)
            return null
        }
        pending[cell] = world.name
        return "${describe(cell)}: 放回 ${BeltMath.CARRIER_BLOCK_ID} 失败（该格暂时没有碰撞，已登记重试）"
    }

    /**
     * 拆整条带：把**载体**全部删掉（传动杆不碰，那是传动网的东西）。
     *
     * 逐格判断区域线程归属；不属于当前区域的格子交给 [LogisticsWorld.runAt] 投递。
     *
     * @param plugin 插件实例（用于跨区投递）；`null` 时只处理当前线程拥有的格子
     */
    fun teardown(world: World, belt: Belt, plugin: Plugin? = null): Report {
        // 跨区格子会投递到别的区域线程执行，所以计数必须是原子的、失败表必须同步：
        // 用普通 var 会变成「两个区域线程同改一个 Int」的数据竞争（Folia 下不保证可见性）。
        val changed = AtomicInteger()
        val kept = AtomicInteger()
        val failures = Collections.synchronizedList(ArrayList<String>())
        var unowned = 0
        for (cell in belt.cells) {
            pending.remove(cell)
            val body = Runnable { removeCarrierAt(world, cell, changed, kept, failures) }
            if (LogisticsWorld.owned(world, cell.x, cell.z)) {
                body.run()
            } else if (plugin != null) {
                // 投递出去之后本方法立刻返回：该格的成败在报告里体现为 unowned，日志由拆除链路统一看
                LogisticsWorld.runAt(plugin, world, cell) { body.run() }
                unowned++
            } else {
                unowned++
            }
        }
        return Report(failures.isEmpty(), belt.cells.size, changed.get(), kept.get(), unowned, failures.toList())
    }

    /** 删掉一格的载体（只在格子确实是我们的载体时动手）。 */
    private fun removeCarrierAt(
        world: World,
        cell: BPos,
        changed: AtomicInteger,
        kept: AtomicInteger,
        failures: MutableList<String>,
    ) {
        val block = world.getBlockAt(cell.x, cell.y, cell.z)
        if (ceIdOf(block) != "create:${BeltMath.CARRIER_BLOCK_ID}") {
            kept.incrementAndGet()
            return
        }
        if (removeCeBlock(block, BeltMath.CARRIER_BLOCK_ID)) {
            changed.incrementAndGet()
        } else {
            failures += "${describe(cell)}: 移除载体失败（回读该格仍是载体）"
        }
    }

    /**
     * 把已登记的重试格再试一次（[ensure] 已经覆盖整条带，这里只给「带已不在登记表」的残留格收尾）。
     *
     * @return 本次成功补回的格数
     */
    fun retryPending(world: World): Int {
        var done = 0
        for ((cell, worldName) in pending.entries.toList()) {
            if (worldName != world.name) continue
            if (!LogisticsWorld.owned(world, cell.x, cell.z)) continue
            if (placeCarrier(world, cell)) {
                pending.remove(cell)
                done++
            }
        }
        return done
    }

    /** 待重试的格子数（诊断用）。 */
    fun pendingCount(): Int = pending.size

    /**
     * 读一格的世界事实（供 A12 的连接校验/诊断使用）。
     *
     * 只读：不会因为「这一格长得像传送带残留」就改世界。
     */
    fun factsAt(world: World, cell: BPos, shaftAt: Boolean = false): CellFacts =
        factsOf(world.getBlockAt(cell.x, cell.y, cell.z), shaftAt)

    /** 这一格现在是不是传送带碰撞载体（`create:belt_cell`）。 */
    fun isCarrierAt(world: World, cell: BPos): Boolean = factsAt(world, cell).hasCarrier

    /**
     * 清掉一格的**残留载体**（带已不在登记表、但方块还留着）。
     *
     * 为什么需要：载体是真实方块，残留会一直把「连接新传送带的中间格」判成被占，
     * 而且没有任何传送带登记会去拆它。连接校验在判定阻挡前调这里即可自愈。
     *
     * @return `true` = 这一格确实是残留载体且已被清掉
     */
    fun clearStaleCarrier(world: World, cell: BPos): Boolean {
        if (!LogisticsWorld.owned(world, cell.x, cell.z)) return false
        val block = world.getBlockAt(cell.x, cell.y, cell.z)
        if (ceIdOf(block) != "create:${BeltMath.CARRIER_BLOCK_ID}") return false
        pending.remove(cell)
        return removeCeBlock(block, BeltMath.CARRIER_BLOCK_ID)
    }

    /**
     * 移除一格 CE 方块，并**回读校验**它真的没了。
     *
     * ## 为什么必须回读（有实证，不是防御性编程）
     *
     * CE 26.8.2 的 `CraftEngineBlocks.remove(Block, boolean)` 实现是：
     * ```
     * if (!isCustomBlock(block)) return false;
     * LevelProxy.INSTANCE.removeBlock(world, pos, movedByPiston);
     * return true;                     // ← 调完就返回 true，不检查方块到底有没有被移除
     * ```
     * 也就是说它的返回值只表示「我调了 removeBlock，且这格原本是自定义方块」。
     * 直接把 `true` 当「已经拆干净」会让 [teardown] 报告成功、而世界里还留着载体
     * （下一轮又判定「该格被占」，新传送带连不过去）。
     */
    private fun removeCeBlock(block: Block, expectCeId: String): Boolean {
        val called = runCatching { CraftEngineBlocks.remove(block, false) }.getOrDefault(false)
        if (!called) return false
        val after = block.world.getBlockAt(block.x, block.y, block.z)
        return ceIdOf(after) != "create:$expectCeId"
    }

    /** 诊断行。 */
    fun statusLine(): String = "BeltCollision(carrier=${BeltMath.CARRIER_BLOCK_ID} pending=${pending.size})"

    /**
     * 插件停用：清掉「待补载体」与「已退连接器」两张表。
     *
     * 为什么必须显式清：这两张表都是**进程内状态**。
     * - `pending` 留着 → 下次 enable 后 `retryPending` 会去补一批早已被玩家改动过的格子；
     * - `refunded` 留着 → 同一条带在 disable/enable 之后「已经退过」的记忆还在，
     *   玩家拆带时**拿不到连接器**（退款闸门的键是 belt.id，重启不会自然失效）。
     *
     * 由 [BeltItems.shutdown] 调用（与其它模块的 shutdown 同一时机）。
     */
    fun shutdown() {
        pending.clear()
        refunded.clear()
    }

    // ---------------------------------------------------------------- 连接器退款闸门

    /**
     * 「拆一条带只退一个连接器」的闸门。
     *
     * 为什么需要一个闸门而不再靠「调用一次就掉一次」：拆除有多个入口
     * （拆端点轴 / 拆中段 / 拆带上一格 / 拆掉载体方块），任何一个入口重复进到
     * 「移除整条带」都会再掉一个连接器。这个集合保证同一条带在**重建之前**只放行一次。
     *
     * @return true = 本次可以掉连接器；false = 这条带已经退过，不要再退
     */
    fun claimConnectorRefund(beltId: String): Boolean = refunded.add(beltId)

    /** 带被（重新）建好时清掉退款记录，让下一次拆除能再退一次。 */
    fun onBeltCreated(beltId: String) {
        refunded.remove(beltId)
    }

    // ---------------------------------------------------------------- 内部

    /** 待补载体的格子：格 → 世界名。只在失败/被外力打断后出现。 */
    private val pending = ConcurrentHashMap<BPos, String>()

    /** 已经退过连接器的带 id。 */
    private val refunded = ConcurrentHashMap.newKeySet<String>()

    private fun describe(cell: BPos): String = "${cell.world}(${cell.x},${cell.y},${cell.z})"

    /** 读一格的世界事实。[shaftFromNetwork] 是传动网的说法，方块读数是世界的说法，两者取「或」。 */
    private fun factsOf(block: Block, shaftFromNetwork: Boolean): CellFacts {
        val ce = ceIdOf(block)
        val hasShaft = shaftFromNetwork || ce == "create:${GearType.SHAFT.id}"
        return CellFacts(
            hasCarrier = ce == "create:${BeltMath.CARRIER_BLOCK_ID}",
            hasShaft = hasShaft,
            replaceable = runCatching { block.isReplaceable }.getOrDefault(false),
        )
    }

    /**
     * 该格 CE 方块的完整 id（`命名空间:值`）；不是 CE 自定义方块返回 `null`。
     *
     * 只读：`getCustomBlockState` 对原版方块返回 null，不会因为读到来路不明的方块就改世界。
     */
    private fun ceIdOf(block: Block): String? = runCatching {
        val state = CraftEngineBlocks.getCustomBlockState(block) ?: return@runCatching null
        if (state.isEmpty) return@runCatching null
        val key = state.owner().value().id()
        "${key.namespace()}:${key.value()}"
    }.getOrNull()

    /**
     * 往格子放载体。
     *
     * **只写可替换的格子**：这是最后一道保护。CE 的 `place` 是直接 `setBlock`（会覆盖任何方块），
     * 所以「谁来调」必须由本方法自己把关 —— 否则拆轴后玩家在那一格放了箱子，
     * 自愈就会把箱子抹成透明载体。
     */
    private fun placeCarrier(world: World, cell: BPos): Boolean {
        val block = world.getBlockAt(cell.x, cell.y, cell.z)
        if (!runCatching { block.isReplaceable }.getOrDefault(false)) return false
        return runCatching { placeCe(world, cell, BeltMath.CARRIER_BLOCK_ID, false) }.getOrDefault(false)
    }

    /**
     * 用载体**覆盖**当前方块（不再检查 `isReplaceable`）。
     *
     * 唯一合法用途：把**我们自己刚放下的那根轴**换回载体（[restoreCarrier] 的
     * `allowOverwriteShaft` 分支、以及 [rollbackShaftSwap]）。那时候格子里的方块属于本插件，
     * 覆盖它不是「抹掉玩家的东西」。**不要**在别的路径上用它。
     */
    private fun overwriteWithCarrier(world: World, cell: BPos): Boolean =
        runCatching { placeCe(world, cell, BeltMath.CARRIER_BLOCK_ID, false) }.getOrDefault(false)

    /** CE 是否已经加载了这个方块 id（不含命名空间）。 */
    private fun ceBlockDefined(ceId: String): Boolean =
        runCatching { CraftEngineBlocks.byId(Key.of("create", ceId)) != null }.getOrDefault(false)

    /**
     * 在格子上放一个 CE 方块。
     *
     * `playSound` 只影响 CE 是否播放置音：载体是结构件，补载体不该「啪」一声；
     * 插传动杆沿用原来的可听反馈。
     */
    private fun placeCe(world: World, cell: BPos, ceId: String, playSound: Boolean): Boolean =
        CraftEngineBlocks.place(
            Location(world, cell.x.toDouble(), cell.y.toDouble(), cell.z.toDouble()),
            Key.of("create", ceId),
            playSound,
        )
}
