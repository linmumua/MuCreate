package com.linmumua.mucreate.windmill

/**
 * 风车结构收集（纯逻辑，不依赖 Bukkit）。
 *
 * ## 原版口径
 *
 * Create 的风车轴承**没有**自己的收集逻辑：它复用 `Contraption.searchMovedStructure`
 * 的通用连通洪水填充 —— 从轴承正面一格起做 BFS，遇到任意轴承方块当作锚点停下，
 * 上限 100000 格，**没有半径限制**。收集完之后 `BearingContraption` 才去数
 * `WINDMILL_SAILS` tag 的成员个数。
 *
 * ## 本文件为什么只有"算法"，没有"读世界"
 *
 * 读方块必须在线程与区域约束下做（见 [WindmillStructureCollector]），
 * 而这套遍历/边界/去重的逻辑与"怎么读一格"无关。所以这里把读世界抽成注入的
 * lambda `readAt`，与 `CrushingWheelPairing.pairsIn(wheels, emptyCheck)` 同一个套路：
 * 纯逻辑可以脱离服务端跑单测，线程问题只在驱动层出现一次。
 *
 * ## `UNREADABLE` 为什么必须是一种**独立的**格子类型
 *
 * Folia 下一个线程只能读自己 region 拥有的区块。把"读不到"当成"墙"，会让跨 region
 * 的风车被悄悄截断 —— 玩家看到的是"我这台风车明明 32 片帆，却只有 1 RPM"，
 * 而且**没有任何报错**。所以这里把不可读单独建模成 [CellKind.UNREADABLE]：
 *
 * - 它**不**计入墙，也**不**计入帆；
 * - 它**不进** `visited`（否则下一波就再也不会重新读它）；
 * - 它被收进 [Result.deferred]，交给驱动层在**拥有那块区域的线程上**重跑，
 *   最终帆数是多波结果的累加。
 *
 * @author linmumua
 */
object WindmillStructure {

    /** 结构上限：远小于原版 100000。风车是帆拼的平面，实用规模在千格以内。 */
    const val DEFAULT_CAP: Int = 4096

    /** 单波最多暂存多少格"读不到"的边界，防止病态结构把队列撑爆。 */
    const val DEFAULT_DEFERRED_CAP: Int = 1024

    /** 结构里一格的分类。 */
    enum class CellKind {
        /** 帆（`WINDMILL_SAILS` 成员）：计数，且继续扩散。 */
        SAIL,

        /**
         * 可通行但不算帆的方块（空气 / 结构骨架）。
         *
         * 保留这一类是为了让"结构由帆 + 骨架组成"这种摆法也能连通，
         * 而不是逼着玩家必须让帆面自成一整块连通体。
         */
        PASSABLE,

        /** 挡住去路的普通方块：不扩散、不计数。 */
        WALL,

        /** 轴承方块：原版 BFS 的锚点边界，整棵结构到此为止。 */
        ANCHOR,

        /** 这一格在当前线程上读不到（跨 region / 区块未加载）：推迟到对应线程再读。 */
        UNREADABLE,
    }

    /** 方块坐标（整数，与 Bukkit `Location` 的 blockX/Y/Z 同口径）。 */
    data class Pos(val x: Int, val y: Int, val z: Int) {
        fun offset(dx: Int, dy: Int, dz: Int): Pos = Pos(x + dx, y + dy, z + dz)
        fun chunkX(): Int = x shr 4
        fun chunkZ(): Int = z shr 4
    }

    /** 一次遍历的结果（可能是多波中的一波）。 */
    data class Result(
        /** 本波实际读到的可通行格（含帆），已排除 `visited` 里原有的。 */
        val cells: List<Pos>,
        /** 本波数到的帆数。 */
        val sails: Int,
        /** 本波读不到、需要另起一波再读的格子。**不含**已 visited 的格子。 */
        val deferred: List<Pos>,
        /**
         * 因 [cap] 截断而来不及展开的前沿格（它们已被从 `visited` 撤回）。
         *
         * 有这个字段，调用方才能"下一 tick 接着跑"而不是丢掉半棵结构 ——
         * 丢掉的话玩家看到的就是帆数凭空少一半。
         */
        val frontier: List<Pos>,
        /** 是否因 [cap] 或 [deferredCap] 被截断（截断说明结果不完整，调用方要能看见）。 */
        val truncated: Boolean,
    )

    /** 六邻域（原版 `searchMovedStructure` 就是正交 6 向，航向不做斜角连通）。 */
    private val NEIGHBOURS: List<Triple<Int, Int, Int>> = listOf(
        Triple(1, 0, 0), Triple(-1, 0, 0),
        Triple(0, 1, 0), Triple(0, -1, 0),
        Triple(0, 0, 1), Triple(0, 0, -1),
    )

    /**
     * 从 [seeds] 起做连通洪水填充。
     *
     * [visited] 由调用方持有并跨波复用：这就是"多波拼成一次完整收集"的接缝 ——
     * 第二波派到另一个 region 的线程上时，靠它避免重复计数同一片帆。
     *
     * @param seeds 起点（第一波 = 轴承正面一格；后续波 = 上一波的 [Result.deferred]）
     * @param cap 本波最多展开多少格
     * @param deferredCap 本波最多暂存多少不可读边界
     * @param visited 已处理过的格子；**会被本函数写入**，请传可变集合
     * @param readAt 读一格的方法。可能在任意线程上被调用 —— 驱动层负责保证合法性
     */
    fun collect(
        seeds: Collection<Pos>,
        visited: MutableSet<Pos>,
        cap: Int = DEFAULT_CAP,
        deferredCap: Int = DEFAULT_DEFERRED_CAP,
        readAt: (Pos) -> CellKind,
    ): Result {
        val cells = ArrayList<Pos>()
        val deferred = ArrayList<Pos>()
        val deferredSeen = HashSet<Pos>()
        val frontier = ArrayList<Pos>()
        val queue = ArrayDeque<Pos>()
        var sails = 0
        var truncated = false

        for (s in seeds) if (visited.add(s)) queue.addLast(s)

        while (queue.isNotEmpty()) {
            if (cells.size >= cap) {
                truncated = true
                break
            }
            val p = queue.removeFirst()
            val kind = readAt(p)
            when (kind) {
                CellKind.UNREADABLE -> {
                    // 关键：从 visited 里撤回来，否则下一波永远不会重读它。
                    visited.remove(p)
                    if (deferredSeen.add(p)) {
                        if (deferred.size >= deferredCap) {
                            truncated = true
                        } else {
                            deferred += p
                        }
                    }
                }
                CellKind.WALL, CellKind.ANCHOR -> Unit // 边界：既不算，也不扩散
                CellKind.SAIL, CellKind.PASSABLE -> {
                    cells += p
                    if (kind == CellKind.SAIL) sails++
                    for ((dx, dy, dz) in NEIGHBOURS) {
                        val n = p.offset(dx, dy, dz)
                        if (visited.add(n)) queue.addLast(n)
                    }
                }
            }
        }
        // 队列里没来得及展开的格子要还回去，否则截断后它们永久丢失；
        // 同时记进 frontier，调用方下一轮才能接着跑。
        if (queue.isNotEmpty()) {
            for (p in queue) {
                visited.remove(p)
                frontier += p
            }
        }

        return Result(cells = cells, sails = sails, deferred = deferred, frontier = frontier, truncated = truncated)
    }

    /** 帆 / 帆框 / 羊毛的 16 色（Minecraft `DyeColor` 全量）。 */
    internal val DYE_COLORS: Set<String> = setOf(
        "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
        "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black",
    )

    /**
     * 该 id 是否属于 `WINDMILL_SAILS`（决定"算不算一片帆"）。
     *
     * 已核 Create 6.0.10 的 `windmill_sails.json`，全部成员就是三类：
     * - `create:sail_frame`（木帆框）
     * - `create:<color>_sail`（16 色帆，本插件的帆就是 CE 家具）
     * - `#minecraft:wool`（羊毛，16 色）
     *
     * 命名空间可带可不带（`create:white_sail` 与 `white_sail` 同判）。
     *
     * **用精确颜色集合而不是后缀匹配**：`blue_sail` 与 `light_blue_sail` 都
     * `endsWith("_sail")`，靠 `removeSuffix` 得到颜色名再查集合，才能保证
     * 少一个颜色或多一个奇怪 id（如 `sail`）不会被误判成帆。
     */
    fun isSailId(id: String): Boolean {
        val base = id.substringAfter(':')
        if (base == "sail_frame") return true
        return colored(base, "_sail") || colored(base, "_wool")
    }

    private fun colored(base: String, suffix: String): Boolean =
        base.endsWith(suffix) && base.removeSuffix(suffix) in DYE_COLORS
}
