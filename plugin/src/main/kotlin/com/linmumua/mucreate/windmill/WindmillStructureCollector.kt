package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.listener.RegionDispatcher
import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.data.BlockData
import org.bukkit.plugin.Plugin
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 风车结构收集的**驱动层**：负责 Folia 的线程/区域约束，算法全在 [WindmillStructure]。
 *
 * ## Folia 下到底卡在哪
 *
 * 原版是一棵一次跑完的 BFS，从轴承出发一路读方块。Folia 下这是非法的：
 * 一个 region 线程只允许读写**自己拥有的区块**，跨区读会抛
 * `IllegalStateException: Accessing region data from a non-region thread`。
 * 而 Create 的风车**没有半径限制**，一台大风机跨 3 个 region 是正常摆法。
 *
 * ## 采用的做法：分波收集（每区在自己的线程上读自己那块）
 *
 * 和 `LogisticsModule.tick()` 同一个套路 —— 那里也是「按区块分组，每区块派发一个
 * `RegionDispatcher.runAt`」。这里把它用在 BFS 上：
 *
 * 1. **第 0 波**：在轴承所在区域的线程起跑。`readAt` 对不属于当前 region 的区块
 *    一律返回 [WindmillStructure.CellKind.UNREADABLE]（**根本不去碰那格方块**，
 *    只问"我拥有它吗"）；
 * 2. 第 0 波跑完，把 `deferred`（读不到的边界格）**按区块分组**，每个区块派发
 *    一个任务到**它自己的** region 线程上，用同一份 `visited` 续跑；
 * 3. 反复直到没有 `deferred`，或达到波数/格数上限，然后把各波帆数累加。
 *
 * 任一波都只读自己拥有的区块，所以**不存在跨区读**。
 *
 * ## 为什么 `visited` 必须跨波共享而且是并发安全的
 *
 * 多波可能在不同 region 线程上同时跑（同一波派的多个区块任务就是并行的）。
 * 若每波各持一份 visited，同一片帆会被两个相邻区块都数一次 ——
 * 帆数偏大 ⇒ 转速偏高 ⇒ 玩家白赚转速。所以用 [ConcurrentHashMap.newKeySet]。
 *
 * ## 已知代价（写在这里而不是藏起来）
 *
 * - **不是瞬时**：跨区的风车要多波、多 tick 才收集完，期间帆数是"未完成"的。
 *   因此驱动层只在**最后一次**回调时报告结果，中间不对外发布半成品帆数。
 * - **可能被截断**：超过 [maxWaves] 或 [cap] 时 [Callback.onComplete] 的
 *   `truncated` 为 true。截断意味着转速可能偏低，调用方需要能看见这个信号。
 *
 * @author linmumua
 */
object WindmillStructureCollector {

    /** 最多几波（每波 = 一轮跨区续跑）。跨 3 区一般 2~3 波就够，留足余量。 */
    const val DEFAULT_MAX_WAVES: Int = 4

    /** 单次收集的总格数上限（各波累加）。 */
    const val DEFAULT_CAP: Int = WindmillStructure.DEFAULT_CAP

    /** 一次收集的最终结果。 */
    data class Outcome(
        /** 结构里帆的总数（各波累加）。 */
        val sails: Int,
        /** 结构总格数（含非帆的可通行格）。 */
        val cells: Int,
        /** 是否因上限被截断（转速可能偏低，必须是可见信号）。 */
        val truncated: Boolean,
        /** 实际跑了几波。 */
        val waves: Int,
        /**
         * 结构包含的格子（各波累加）。
         *
         * 存在的唯一理由：**帆增减时要能定位"这一格属于哪台风车"**。
         * 没有它就只能在每次帆变动时扫描全世界的轴承（见 [WindmillFeature]）。
         * 只在未截断时有意义 —— 截断的格集是残缺的。
         */
        val cellSet: Set<WindmillStructure.Pos> = emptySet(),
    )

    /** 收集完成后的回调。**在最后一个区域线程上执行**，不要在里头做重活。 */
    fun interface Callback {
        fun onComplete(outcome: Outcome)
    }

    /**
     * 收集以 [bearing] 处风车轴承为锚的整个结构。
     *
     * @param bearing 轴承方块坐标（结构 BFS 的锚点边界，也是第 0 波的派发点）
     * @param front 轴承**正面一格**（原版从这里起跑，见 `Contraption.searchMovedStructure`）
     * @param maxWaves 最多几波
     * @param cap 总格数上限
     */
    fun collect(
        plugin: Plugin,
        world: World,
        bearing: WindmillStructure.Pos,
        front: WindmillStructure.Pos,
        maxWaves: Int = DEFAULT_MAX_WAVES,
        cap: Int = DEFAULT_CAP,
        callback: Callback,
    ) {
        val visited = ConcurrentHashMap.newKeySet<WindmillStructure.Pos>()
        // 轴承自身标记已访问：它是锚点边界，任何时候都不该被当成帆数进去。
        visited += bearing

        val totalSails = AtomicInteger(0)
        val totalCells = AtomicInteger(0)
        val truncated = AtomicBoolean(false)
        val done = AtomicBoolean(false)
        val waves = AtomicInteger(0)
        val cellSet = ConcurrentHashMap.newKeySet<WindmillStructure.Pos>()

        val finish = {
            if (done.compareAndSet(false, true)) {
                callback.onComplete(
                    Outcome(
                        sails = totalSails.get(),
                        cells = totalCells.get(),
                        truncated = truncated.get(),
                        waves = waves.get(),
                        cellSet = cellSet,
                    ),
                )
            }
        }

        // 一波：在第 0 步所在区域起跑；后续波由调用方按区块派发，见 runWave。
        runWave(
            plugin = plugin,
            world = world,
            seeds = listOf(front),
            visited = visited,
            cap = cap,
            maxWaves = maxWaves,
            waveIndex = 1,
            totalSails = totalSails,
            totalCells = totalCells,
            truncated = truncated,
            waves = waves,
            cellSet = cellSet,
            finish = finish,
            origin = bearing,
        )
    }

    /**
     * 跑一波：把 [seeds] 按区块分组，每个区块派发一个**在它自己 region 线程上**的任务。
     *
     * 为什么按区块分组而不是一格一个任务：同一区块内的格读起来是同一次线程占用，
     * 分开发只会多几倍调度开销（`LogisticsModule` 也按区块分组，理由相同）。
     */
    private fun runWave(
        plugin: Plugin,
        world: World,
        seeds: Collection<WindmillStructure.Pos>,
        visited: MutableSet<WindmillStructure.Pos>,
        cap: Int,
        maxWaves: Int,
        waveIndex: Int,
        totalSails: AtomicInteger,
        totalCells: AtomicInteger,
        truncated: AtomicBoolean,
        waves: AtomicInteger,
        cellSet: MutableSet<WindmillStructure.Pos>,
        finish: () -> Unit,
        origin: WindmillStructure.Pos,
    ) {
        if (seeds.isEmpty()) {
            finish()
            return
        }
        if (waveIndex > maxWaves) {
            truncated.set(true)
            finish()
            return
        }
        waves.set(waveIndex)

        // 按区块分组；每组在自己的区域线程上跑
        val byChunk = seeds.groupBy { it.chunkX() to it.chunkZ() }
        val pending = AtomicInteger(byChunk.size)
        val nextSeeds = ConcurrentHashMap.newKeySet<WindmillStructure.Pos>()

        // 家具索引按区块缓存，**每次收集一份**（跨波共享，收集结束即丢弃）：
        // 一次收集可能跨好几个区块，而同一区块会被多波反复读到 —— 每波重建会把
        // 「一个区块枚举一次实体」退化成「一波枚举一次」，白烧 CPU。
        val furnitureIndexes = ConcurrentHashMap<Long, WindmillFurniture.Index>()

        for ((chunk, group) in byChunk) {
            val (cx, cz) = chunk
            val at = org.bukkit.Location(world, cx * 16 + 8.0, origin.y.toDouble(), cz * 16 + 8.0)
            RegionDispatcher.runAt(plugin, at) {
                if (!world.isChunkLoaded(cx, cz)) {
                    // 区块已卸载：无法再读，按截断处理（宁可报不完整，也不要假装数全了）
                    truncated.set(true)
                } else {
                    val remaining = cap - totalCells.get()
                    if (remaining <= 0) {
                        truncated.set(true)
                    } else {
                        val r = WindmillStructure.collect(
                            seeds = group,
                            visited = visited,
                            cap = remaining,
                            readAt = { p -> readCell(world, p, furnitureIndexes) },
                        )
                        totalSails.addAndGet(r.sails)
                        totalCells.addAndGet(r.cells.size)
                        cellSet += r.cells
                        if (r.truncated) truncated.set(true)
                        nextSeeds += r.deferred
                    }
                }
                // 最后一个完成的任务负责收尾或续跑下一波
                if (pending.decrementAndGet() == 0) {
                    if (nextSeeds.isEmpty()) {
                        finish()
                    } else {
                        runWave(
                            plugin, world, nextSeeds, visited, cap, maxWaves, waveIndex + 1,
                            totalSails, totalCells, truncated, waves, cellSet, finish, origin,
                        )
                    }
                }
            }
        }
    }

    /**
     * 读一格。
     *
     * **Folia 安全检查放在最前面**，而且是"问拥有权"而不是"读方块"：
     * `world.isChunkLoaded` 与 `isOwnedByCurrentRegion` 都只看元数据，
     * 不会触碰区域数据；真正的 `getBlockAt` 只在两者都通过之后才发生。
     * 这个顺序与 `LogisticsWorld.owned` 一致。
     */
    fun readCell(world: World, p: WindmillStructure.Pos): WindmillStructure.CellKind =
        readCell(world, p, ConcurrentHashMap())

    /**
     * 读一格，并**认家具形式的帆**。
     *
     * ## 为什么必须有家具这一支
     *
     * Create 的帆在本插件里是 CE 家具（服务端那格是空气），只读 CE 方块状态永远
     * 数不到帆（见 [WindmillFurniture]）。这一支让「帆面」被正确计入 SAIL。
     *
     * ## 索引为什么按需建、且必须按**被读格所在区块**建
     *
     * BFS 会从种子格扩散到相邻格，而相邻格**可能落在同 region 的另一个区块**里
     * （`isOwnedByCurrentRegion` 判的是 region 不是 chunk）。若只用"本波派发的那个
     * 区块"的索引，邻块里的帆会因为查不到而落到"非帆"分支 —— 静默少数帆。
     * 所以按 `p` 自己的区块取索引，缺了才建，建一次用整轮收集。
     *
     * @param furnitureIndexes 本次收集的家具索引缓存（区块 → 索引）；**可被写入**
     */
    fun readCell(
        world: World,
        p: WindmillStructure.Pos,
        furnitureIndexes: MutableMap<Long, WindmillFurniture.Index>,
    ): WindmillStructure.CellKind {
        if (!owned(world, p)) return WindmillStructure.CellKind.UNREADABLE
        val block = world.getBlockAt(p.x, p.y, p.z)
        val ceId = ceIdOf(block)
        if (ceId != null) {
            // 任意轴承都是原版 BFS 的锚点边界，不只是风车轴承。
            if (ceId in BEARING_IDS) return WindmillStructure.CellKind.ANCHOR
            return if (WindmillStructure.isSailId(ceId)) {
                WindmillStructure.CellKind.SAIL
            } else {
                WindmillStructure.CellKind.WALL
            }
        }
        // 家具形式的帆（本插件的帆就是 CE 家具）：那一格的方块是空气，必须查家具索引。
        val furniture = furnitureIndexes.getOrPut(chunkKey(p)) { WindmillFurniture.indexChunk(world, p.chunkX(), p.chunkZ()) }
        val furnitureId = furniture[p]?.ceId
        if (furnitureId != null) {
            return if (WindmillStructure.isSailId(furnitureId)) {
                WindmillStructure.CellKind.SAIL
            } else {
                // 非帆家具在服务端同样是空气：按空气判（见下面 air 那段的理由）
                WindmillStructure.CellKind.WALL
            }
        }
        if (WindmillStructure.isSailId(block.type.key.key)) return WindmillStructure.CellKind.SAIL
        // **空气判成 WALL（既不计数也不扩散），不是 PASSABLE。**
        //
        // 理由：Create 的 `Contraption.searchMovedStructure` 对空气是「跳过且不扩散」——
        // 空气不是机械结构的一部分，结构必须是一块**连通的非空气体**。
        // 若这里判成 PASSABLE（会扩散），风车在开阔地里会被周围空气一路灌到 cap：
        // 帆数虽然还是对的，但 `truncated` 恒为 true，按规则就永远不能 remember，
        // 风车一辈子不转 —— 这是"看起来能跑、其实永远不出力"的静默失效。
        //
        // 代价（写在这里而不是藏起来）：结构只在**帆与帆之间**连通，隔着非帆实体方块
        // （木板 / 机壳等）就会断开。Create 里那些是"可动方块"，会继续扩散；
        // 本插件只把帆当结构，所以这类摆法会**少数帆**（不会多数）。
        // 为此 [WindmillFeature] 在选种子时会沿轴向最多穿透几格非帆方块去找帆面，
        // 把"帆面与轴承之间隔了一层机壳 / 传动杆"这种常见摆法补回来。
        return WindmillStructure.CellKind.WALL
    }

    /** 区块键（与 [WindmillStructure.Pos.chunkX] 同口径，压成一个 Long 便于做 map 键）。 */
    private fun chunkKey(p: WindmillStructure.Pos): Long =
        (p.chunkX().toLong() shl 32) or (p.chunkZ().toLong() and 0xFFFFFFFFL)


    /** 该格区块已加载且归当前线程所有。跨区/未加载的格返回 false，调用方据此推迟。 */
    fun owned(world: World, p: WindmillStructure.Pos): Boolean {
        if (!world.isChunkLoaded(p.chunkX(), p.chunkZ())) return false
        if (!RegionDispatcher.isFolia) return true
        return runCatching { Bukkit.isOwnedByCurrentRegion(world, p.chunkX(), p.chunkZ()) }
            .getOrDefault(false)
    }

    /** 任意轴承都是结构 BFS 的锚点（原版 `searchMovedStructure` 遇到 `BearingBlockEntity` 就停）。 */
    private val BEARING_IDS: Set<String> = setOf(
        "windmill_bearing", "mechanical_bearing", "clockwork_bearing",
    )

    /**
     * 该格的 CE 自定义方块 id（不含命名空间）；不是 CE 方块返回 null。
     *
     * 口径照抄项目里已有的两处用法（`CustomBlockListener.isCreateCustomBlockOrRegistered`、
     * `PartCellGuardListener.partIdOf`）：`CraftEngineBlocks.getCustomBlockState` →
     * `owner().value().id()`。CE 读不到时返回 null，**不要**当成"这格没东西"，
     * 调用方会退回原版方块类型判断。
     */
    fun ceIdOf(block: Block): String? = runCatching {
        net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
            .getCustomBlockState(block)
            ?.owner()?.value()?.id()?.asString()?.substringAfter(':')
    }.getOrNull()

    /** [ceIdOf] 的 [BlockData] 重载（放置事件里拿不到 Block 时用）。 */
    fun ceIdOf(data: BlockData): String? = runCatching {
        net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
            .getCustomBlockState(data)
            ?.owner()?.value()?.id()?.asString()?.substringAfter(':')
    }.getOrNull()
}
