package com.linmumua.mucreate.gear

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.placement.BlockPlacement
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Location
import org.bukkit.World
import java.util.concurrent.ConcurrentHashMap

/**
 * 超速拆解：把转速超过 `max-rotation-speed` 的传动件按 Create 的语义**拆掉并掉落物品**。
 *
 * ## 为什么要有这一步
 * Create 的 `RotationPropagator` 在传播转速时判定
 * `tooFast = |speed| > CKinetics.maxRotationSpeed`，为真就
 * `level.destroyBlock(pos, true)`（已核字节码）。本插件的求解器原先**没有上限**
 * （见 [GearNetwork.solveDetailed]），「大带小」的 ×2 增速可以一路叠上去，
 * 齿轮会以任何转速安静地转 —— 与官方行为不一致，也让 `max-rotation-speed` 无从生效。
 *
 * ## 为什么拆解必须复用 [BlockPlacement.unregister]
 * 传动件在本项目里是**三层结构**：
 * 1. CE 透明方块（世界里的方块本体）；
 * 2. 模型 tracker（`TrackerRegistry` 里的锚点 + 模型实例）；
 * 3. 外壳 ItemDisplay（`CasingDisplay`）。
 *
 * 只删其中一层就会留下「幽灵」：只删方块 → 模型悬空不动也不掉；
 * 只删模型 → 方块还在但再也转不起来。[BlockPlacement.unregister] 正是覆盖
 * 三层 + 整网重算的**唯一**既有入口（`CustomBlockListener.onBreak` 也走它），
 * 所以这里直接调它，不另写一套清理。
 *
 * ## 掉落必须是「放下去的那一件」而不是「算出来的那一件」
 * 传动网把 encased 变体折成基础类型（`andesite_encased_cogwheel` → 小齿轮），
 * 这是算转速需要的口径；掉落要用放置时原样记下的 id，见 [returnItemId]。
 *
 * ## 线程与重入
 * - **线程**：拆方块属于区域数据操作，`Folia` 下必须在拥有该区块的 region 线程执行。
 *   本对象的 [enforce] 可以在任意线程调用：它按坐标把真正的拆除派发到区域线程
 *   （[RegionDispatcher.runLaterAt]）。**延后 1 tick 不是凑数** —— 求解结果的调用方此刻
 *   可能正处在 `recomputeGearNetwork` 中间，同期拆方块会立刻触发
 *   `破坏 → unregister → removeAt → 重算 → 再判超速` 的同步递归，
 *   外层拿着已经失效的节点继续算，玩家看到的是「方块没了但转速还在」。
 * - **重入**：同一坐标并发/重复进入用 [demolishing] 闸门去重，保证一个方块只拆一次、
 *   只掉一次物品。闸门在 [schedule] 里（**派发之前**）就占位，而不是等 [demolish] 真正
 *   跑起来才占位 —— 理由与失败路径的清理保证都写在 [schedule] 的 KDoc 里。
 *
 * @author linmumua
 */
object OverSpeedDemolition {

    /** CE 方块 id 的命名空间前缀。放置登记存的是完整 id（`create:<ceId>`），本项目只用一个命名空间。 */
    private const val NS = "create:"

    /**
     * 正在拆除中 / 已排进拆除队列的坐标（`世界|x|y|z`）。
     *
     * 覆盖两个阶段：**排队中**（[schedule] 占位后到 [demolish] 开始之前）与
     * **执行中**（[demolish] 内部）。占位与释放在同一对方法里（[claimDemolition] /
     * [releaseDemolition]），调用方必须成对使用，否则坐标会被永久锁死。
     */
    private val demolishing: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * 按一次求解结果拆掉所有超速的传动件。
     *
     * 调用点应当在**求解完成之后**，即拿得到 [GearNetwork.SolveResult] 的位置：
     * `TrackerRegistry.recomputeGearNetwork` 里 `solveDetailed` 之后紧接着调一次即可。
     *
     * @param world 求解所在世界（区域调度要用真实世界对象，名字在这里反查）
     * @param solved 本次求解结果
     * @param maxRpm 允许的最高转速（RPM），通常传 `MuCreateSettings.maxRotationSpeed`
     * @return 本轮**真正排进调度队列**的方块数；已在队列里/正在拆的坐标不重复计数
     *         （真正的拆除是异步的，不在这里完成）
     */
    fun enforce(
        world: String,
        solved: GearNetwork.SolveResult,
        maxRpm: Double = MuCreateSettings.maxRotationSpeed,
    ): Int {
        val victims = solved.overSpeedNodes(maxRpm)
        if (victims.isEmpty()) return 0
        var scheduled = 0
        for (node in victims) {
            val rpm = solved.speeds[node]?.rpm ?: continue
            if (schedule(world, node, rpm, maxRpm)) scheduled++
        }
        return scheduled
    }

    /**
     * 安排拆掉一个超速方块。
     *
     * 坐标派发到该格的 region 线程、延后 1 tick 执行（理由见类 KDoc 的「线程与重入」）。
     *
     * ## 为什么去重闸门在这里占位，而不是在 [demolish] 里面
     * [demolish] 会经由 `BlockPlacement.unregister` → `removeAt` → `recomputeGearNetwork`
     * → [enforce] 再进来一次，**而那时其余超速节点仍然在线**。若闸门等 [demolish] 跑起来才
     * `add`，那么在本坐标占位之前的那一轮 [enforce] 已经把这些节点又排了一遍 ——
     * n 个超速件的派发次数是 n + (n-1) + … + 1 ≈ n²/2。闸门提前到派发之前占位后，
     * 还在队列里的坐标会被 [claimDemolition] 直接挡掉，派发次数降回 O(n)；
     * 而「每个坐标最多拆一次、最多掉一次物品」的语义不变 —— 闸门仍然覆盖
     * 排队中与执行中两个阶段，第二次进入不会重复移除、也不会重复掉落。
     *
     * ## 派发失败必须放开闸门
     * 占位早于派发，就必须保证「没排上」时把位子还回去：`runLaterAt` 在插件卸载、
     * region 已失效等情况下会抛（Folia 的 region 调度器不保证一定接单，非 Folia 的
     * Bukkit 调度器在插件停用时也会拒）。若此时不 [releaseDemolition]，该坐标会永久留在
     * [demolishing] 里，之后每一轮重算的 [claimDemolition] 都返回 false，
     * 那块超速齿轮再也不会被拆 —— 一个偶发异常换一个永久锁死。所以派发本身单独
     * `try/catch`：异常路径先放开闸门，再记一条警告（警告里写明「下一轮重算会重试」，
     * 免得运维以为这次失败就丢了方块）。就算这条路径没走到，[demolish] 的 `finally`
     * 也是同一把兜底：只要任务真的跑起来，无论正常结束、提前 return 还是抛异常，
     * 坐标都会回到可拆状态。
     *
     * @return true 表示本次真的排进了队列；false 表示该坐标已在队列里/正在拆，
     *         或派发失败（此时闸门已放开，下一轮重算可以重新排）
     */
    private fun schedule(worldName: String, node: GearNetwork.Node, rpm: Double, maxRpm: Double): Boolean {
        val world = MuCreatePlugin.plugin.server.getWorld(worldName) ?: return false
        // 先占位再派发：占位是「这一坐标已被认领」的唯一依据，必须赶在任何重入路径生效之前
        if (!claimDemolition(worldName, node.x, node.y, node.z)) return false
        val plugin = MuCreatePlugin.plugin
        val location = Location(world, node.x.toDouble(), node.y.toDouble(), node.z.toDouble())
        return try {
            RegionDispatcher.runLaterAt(plugin, location, 1L) { demolish(world, node, rpm, maxRpm) }
            true
        } catch (t: Throwable) {
            releaseDemolition(worldName, node.x, node.y, node.z)
            plugin.logger.warning(
                "[overspeed] 派发拆除 ${worldName}(${node.x},${node.y},${node.z}) 失败，已放开去重闸门" +
                    "（下一轮重算会重试）：${t.javaClass.simpleName}: ${t.message}",
            )
            false
        }
    }

    /** 占用某坐标的拆除闸门。 */
    internal fun claimDemolition(world: String, x: Int, y: Int, z: Int): Boolean =
        demolishing.add(key(world, x, y, z))

    /** 放开某坐标的拆除闸门（拆除结束或被跳过时都必须调用）。 */
    internal fun releaseDemolition(world: String, x: Int, y: Int, z: Int) {
        demolishing.remove(key(world, x, y, z))
    }

    private fun key(world: String, x: Int, y: Int, z: Int) = "$world|$x|$y|$z"

    /**
     * 真正拆掉一个方块：掉落物品 → 移除 CE 方块 → 复用既有清理链。
     *
     * 顺序有讲究：
     * 1. **先掉落**：掉落物按 CE 物品 `create:<ceId>` 生成 —— 放置时 `BlockPlacement`
     *    正是消耗**一件**该物品（`consumeHeldItem`），所以 1:1 返还才是与放置对称的口径。
     *    不走 CE 的掉落表：那需要玩家上下文（掉落表会算附魔/精准采集），
     *    而超速拆解是**世界事件**、没有玩家，返还本件物品才是玩家能理解的补偿；
     * 2. **再移除方块**：`CraftEngineBlocks.remove(block, false)` 是 CE 的公开 API
     *    （内部 `Level.removeBlock(pos, isMoving=false)`），不产生任何事件与掉落，
     *    因此不会与第 1 步重复掉落；
     * 3. **最后清理三层**：[BlockPlacement.unregister] 负责外壳 ItemDisplay、
     *    lore 登记、锚点/模型 tracker 与整网重算。
     *    若第 2 步的移除已经让 CE 派发了 `CustomBlockBreakEvent`
     *    （它的监听在 MONITOR 上调的正是同一个 [BlockPlacement.unregister]），
     *    这里就什么都不用做 —— 用 [MuCreatePlugin.registry] 的登记状态判断，避免重复清理。
     *
     * 进入本方法时 [demolishing] 已由 [schedule] 占好位，本方法的 `finally` 无条件放开，
     * 所以 [demolishAt] 内部的每一条 return / 异常路径都不需要自己释放。
     */
    private fun demolish(world: World, node: GearNetwork.Node, rpm: Double, maxRpm: Double) {
        try {
            demolishAt(world, node, rpm, maxRpm)
        } finally {
            // 闸门必须无条件放开 —— 这是「占位提前到派发之前」的对价：
            // 少放一次就等于把这个坐标判了死刑，之后每一轮重算的 claimDemolition 都会返回
            // false，那块超速齿轮再也不会被拆。所以释放放在最外层，连拆除前的登记查询
            // 抛异常也能覆盖（那种情况下方块还在，下一轮重算会重新排队）。
            releaseDemolition(world.name, node.x, node.y, node.z)
        }
    }

    /** [demolish] 的实际工作：掉落 → 移除 → 三层清理 → 记日志。闸门的占位/释放由 [demolish] 负责。 */
    private fun demolishAt(world: World, node: GearNetwork.Node, rpm: Double, maxRpm: Double) {
        val logger = MuCreatePlugin.plugin.logger
        // 两套状态都要看：**登记**决定要不要清三层（锚点 / tracker / 外壳），
        // **方块本体**决定要不要掉落与移除。两者可能已经不同步
        // （玩家手动拆了方块、区块卸载后重建、上一次拆除已经跑过一部分）。
        val registered = MuCreatePlugin.registry.gearAt(world.name, node.x, node.y, node.z)
        // 返还 id 走放置登记（见 [returnItemId]）：encased 变体只有那里还留着机壳信息
        val returned = returnItemId(
            loreId = MuCreatePlugin.loreProvider.idAt(world.name, node.x, node.y, node.z),
            registeredTypeId = registered?.type?.id,
            solvedTypeId = node.type.id,
        )
        val ceId = returned.ceId
        if (returned.source != ReturnedItem.Source.PLACEMENT_RECORD) {
            // 不静默：登记表里没有这一格时，掉落只能退回基础件 —— 这正是
            // 「拆了黄铜包齿轮却掉普通齿轮」的样子，日志里必须第一眼看得出来
            logger.warning(
                "[overspeed] ${world.name}(${node.x},${node.y},${node.z}) 没有放置登记（idAt=null），" +
                    "返还 id 退回${returned.source.label}：$ceId；若该方块带机壳，机壳会跟着这个 id 一起丢失",
            )
        }
        try {
            val block = world.getBlockAt(node.x, node.y, node.z)
            val customBlock = CraftEngineBlocks.isCustomBlock(block)
            // 队列里的任务可能在方块已经被清掉之后才执行（玩家抢先手动拆了、上一轮拆除
            // 已经跑过、或区块重建后锚点丢了）：此时什么都不做，不再重复掉落或重复告警。
            if (registered == null && !customBlock) return

            // 挂载槽位必须在**拆之前**问：CraftEngineBlocks.remove 可能同步派发 CE 的破坏事件，
            // 其监听在 MONITOR 上调的正是 BlockPlacement.unregister → removeAt，锚点当场就没了。
            val crankMounted = MuCreatePlugin.registry.crankAt(world.name, node.x, node.y, node.z) != null
            if (registered != null && customBlock) {
                dropItem(world, node, ceId)
                for (extra in extraReturnIds(crankMounted)) dropItem(world, node, extra)
                CraftEngineBlocks.remove(block, false)
            }

            // 三层清理：CE 方块已移除后，这里仍有外壳 / 锚点 / tracker 要收
            // 判据用"任一登记"而不只是宿主锚点：CE 破坏事件可能已删掉锚点，但方块登记
            // （loreProvider）或吸附曲柄锚点还在，只看 gearAt 会把它们留成占格残留。
            if (com.linmumua.mucreate.placement.StaleCellHealer.hasRecord(world.name, node.x, node.y, node.z)) {
                BlockPlacement.unregister(world.name, node.x, node.y, node.z)
            }
            com.linmumua.mucreate.valuebox.ValueBoxStore.remove(world.name, node.x, node.y, node.z)

            logger.info(
                String.format(
                    java.util.Locale.ROOT,
                    "[overspeed] 转速 %.2f RPM 超过上限 %.2f RPM，已拆掉 %s 于 %s(%d,%d,%d)" +
                        "（返还 id 来源：%s%s）",
                    rpm, maxRpm, ceId, world.name, node.x, node.y, node.z, returned.source.label,
                    if (crankMounted) "；并额外返还一件 ${GearType.CRANK.id}" else "",
                ),
            )
        } catch (t: Throwable) {
            // 拆解不能让区域线程抛出：一个坐标失败不该影响同批次的其它方块
            logger.warning(
                "[overspeed] 拆掉 $ceId 于 ${world.name}(${node.x},${node.y},${node.z}) 失败：${t.message}",
            )
        }
    }

    /**
     * 拆解返还物品的决定结果：[ceId] 是要返还的 CE id（不带命名空间），[source] 是它的来源。
     *
     * 来源要带出来而不是只返回 id：登记丢失时掉落会退化成基础件，必须能在日志里说清
     * 「这次掉的是放下去的那一件，还是退回基础件」。
     */
    internal data class ReturnedItem(
        /** 返还的 CE id，不含 `create:` 前缀。 */
        val ceId: String,
        /** 这个 id 是从哪里读到的。 */
        val source: Source,
    ) {
        /** 返还 id 的来源，按可信度从高到低。 */
        internal enum class Source(val label: String) {
            /** 放置时原样记下的 id（`BlockLoreProvider.idAt`）—— 唯一能区分 encased 变体的来源。 */
            PLACEMENT_RECORD("放置登记"),

            /** 传动网锚点的类型 id：`GearType.byModelId` 已把 encased 变体折成基础件。 */
            NETWORK_TYPE("传动网类型"),

            /** 本次求解结果的节点类型（连锚点都没有时的最后兜底）。 */
            SOLVED_NODE("求解节点"),
        }
    }

    /**
     * 决定「拆掉这一格该返还哪件 CE 物品」，并说明这个 id 的来源。
     *
     * ## 为什么不能直接用传动网节点的类型 id
     * [GearType.byModelId] 会把 encased 变体折成基础类型
     * （`create_andesite_encased_cogwheel` → `andesite_encased_cogwheel` → `SMALL` → `cogwheel`）。
     * 这是**传动计算**需要的口径 —— 机壳不改变半径、不改变转速比 —— 但掉落要的是**原样**
     * 那一件。用基础类型 id 掉落，玩家放的安山岩 / 黄铜包齿轮、包轴（共 6 个 id）拆下来会变成
     * 普通 `create:cogwheel` / `create:shaft`，机壳凭空蒸发。
     *
     * ## 来源优先级
     * 1. [loreId]：放置时原样记下的完整 CE id（`BlockLoreProvider` 的 `create:<ceId>`，
     *    与 `BlockPlacement.cellAt` 同一口径），唯一能区分 encased 变体的一层；
     * 2. [registeredTypeId]：传动网锚点的类型 id —— 老存档 / 登记丢失时的回落，
     *    encased 信息此时已经不可恢复；
     * 3. [solvedTypeId]：本次求解结果里的节点类型，连锚点都没有时（例如锚点已被清掉、
     *    只剩排队中的任务）的最后兜底。
     *
     * 回落到 2 / 3 时不静默：调用方按 [ReturnedItem.source] 打日志说明掉的是基础件。
     *
     * @param loreId `BlockLoreProvider.idAt` 的原始返回值（带 `create:` 前缀；未登记为 null）
     * @param registeredTypeId 锚点类型 id；该坐标没有锚点时传 null
     * @param solvedTypeId 求解节点类型 id（最后兜底）
     */
    internal fun returnItemId(
        loreId: String?,
        registeredTypeId: String?,
        solvedTypeId: String,
    ): ReturnedItem {
        loreId?.removePrefix(NS)?.takeIf { it.isNotBlank() }?.let {
            return ReturnedItem(it, ReturnedItem.Source.PLACEMENT_RECORD)
        }
        return if (registeredTypeId != null) {
            ReturnedItem(registeredTypeId, ReturnedItem.Source.NETWORK_TYPE)
        } else {
            ReturnedItem(solvedTypeId, ReturnedItem.Source.SOLVED_NODE)
        }
    }

    /**
     * 拆掉该格时**除宿主以外**还要额外返还的 CE id。
     *
     * 目前只有吸附的手摇曲柄：它与宿主共位（`AnimationAnchor.mounted`），
     * [BlockPlacement.unregister] 内部的 `removeAt` 按坐标会把宿主 + 曲柄两条锚点一起删掉，
     * 但曲柄放置时同样扣过一件物品（`CrankSnapHandler.mount` 末尾的 `consumeHeldItem`）。
     * 只返还宿主那一件等于让玩家每次拆齿轮都白丢一个曲柄。
     *
     * 抽成独立函数是为了把「挂没挂曲柄」这个判断与撤销动作分开：判断可单测，
     * 而真正掉落依赖世界对象，单测里造不出来。
     *
     * @param crankMounted 拆除前该坐标是否挂着曲柄（`TrackerRegistry.crankAt` 非空）
     */
    internal fun extraReturnIds(crankMounted: Boolean): List<String> =
        if (crankMounted) listOf(GearType.CRANK.id) else emptyList()

    /**
     * 在该格中心自然抛出一件本件物品（`create:<ceId>`）。
     *
     * 取不到 CE 物品（资源未释放 / 未注册）时只打 fine 日志：方块仍然要拆，
     * 玩家拿不到返还物属于资源包问题，不该让拆解本身失败。
     */
    private fun dropItem(world: World, node: GearNetwork.Node, ceId: String) {
        val item = runCatching { CraftEngineItems.byId(Key.of("create", ceId))?.buildBukkitItem() }.getOrNull()
        if (item == null) {
            MuCreatePlugin.plugin.logger.fine(
                "[overspeed] 取不到 CE 物品 create:$ceId，超速拆解不返还物品（${world.name}(${node.x},${node.y},${node.z})）",
            )
            return
        }
        world.dropItemNaturally(Location(world, node.x + 0.5, node.y + 0.5, node.z + 0.5), item)
    }
}
