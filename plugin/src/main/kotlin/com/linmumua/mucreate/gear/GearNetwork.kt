package com.linmumua.mucreate.gear

import kotlin.math.abs

/**
 * 齿轮传动网络求解：把一组已放置的传动件算成各自的转速与方向。
 *
 * 口径（与 [GearKinematics]、[PlacementRules] 保持一致）：
 * - 连边关系**全部**委托给 [GearKinematics.ratio]（逐条对标 Create 的
 *   `RotationPropagator.getRotationSpeedModifier`），这里不再自己维护邻居方向表：
 *   对每一对可能啮合的节点算一次速度比，非 0 即视为有一条啮合边。几何规则只有一处定义。
 * - 候选节点对用空间分桶筛（见 [buildAdjacency]）：啮合最远 2 格，所以只比同桶与
 *   3×3×3 邻桶内的节点对，结果与全量枚举完全一致，但不必对整张网做 O(n²)。
 * - 传动杆（[GearType.meshes] = false）只参与同轴直连（ratio = +1），不参与齿轮啮合。
 * - 每条边传播：`rpm ×= |ratio|`，`reversed xor= (ratio < 0)`。
 *
 * 关于"源"的确定性（重要）：每个连通分量取**按 (x, y, z) 字典序最小**的节点作为源，
 * 源转 `type.baseRpm`、正转。源与遍历顺序都不依赖输入顺序，
 * 因此同一批节点无论怎么排列，求解结果完全一致。
 *
 * 关于"源"的优先级：分量里若有**动力源**（[GearType.isSource]，目前是手摇曲柄），
 * 就由曲柄当源（多个曲柄取字典序最小那个），只有没有曲柄时才退回上面的字典序口径。
 * 理由见 [sourceOf]：曲柄才是玩家手摇输入的转速，按字典序选源会把输入端的转速
 * 算成"别处带过来的"。
 *
 * 关于"冲突"的口径：同一节点被两条路径算出不同的 `(rpm, reversed)` 时，把它所在的
 * **整个连通分量**记入 conflicts（保留**先到达**的结果，不抛异常、不打断整张网）。
 * 为什么是整个分量：机械上"环互锁"卡死的是整条连通链，不是某一颗齿轮 —— 只暂停被撞上的
 * 那一两颗、其余继续转，玩家看到的仍是"有的转有的不转"的自相矛盾画面。
 * 冲突有两大类：
 * - 转速不一致：只要环上同时出现大齿轮与小齿轮，两条路径的半径比累乘不同；
 * - 方向不一致：两轴不同的大齿轮咬合，符号取决于偏移方向。
 * 上层据此把整段链条 pause（见 `TrackerRegistry`）。
 *
 * 第 1 批动力部件（离合器 / 换挡器 / 链盒 / 水车 / 马达 / 加工机械）的附加口径：
 * - 连边走 [GearKinematics.ratio] 的 Part 重载（含背面单向、链传动、离合器断开）；
 * - 充能换挡器的反向依赖动力从哪一侧进入，在 BFS 里按"输入侧"处理（见 solveDetailed）；
 * - 无源（含无水水车）且挂在新部件上的分量整段转速为 0；
 * - 负载需求 = [Node.stressDemandSU] + [GearType.demandSU] × |RPM|。
 *
 * 这个类不碰 Bukkit / 模型，纯数据结构进出，可直接单测。
 *
 * 线程安全：[solveDetailed] 内部没有共享可变状态，但 [conflicts] 回报的是**上一次**求解的结果，
 * 调用方应保证同一时刻只有一个线程在求解；需要同时拿两份结果时用 [solveDetailed]。
 *
 * @author linmumua
 */
class GearNetwork {

    /**
     * 一个已放置的传动件：方块坐标 + 类型 + 自转轴。
     *
     * @param axis 自转轴，决定啮合关系与模型朝向（`_x` / `_z` 后缀）。默认立式。
     * @param stressDemandSU 该节点的应力需求（Stress Unit），齿轮/轴为 0，加工机械后续配各自值。
     */
    data class Node(
        val x: Int,
        val y: Int,
        val z: Int,
        val type: GearType,
        val axis: GearAxis = GearAxis.Y,
        /**
         * 额外的固定应力需求（SU，不随转速变化）。类型自带的按转速需求
         * （[GearType.demandSU] × |RPM|）由求解器另算，不必写在这里。
         */
        val stressDemandSU: Double = 0.0,
        /** 单向件的接轴端朝向（单位向量）；null 按类型默认（见 [GearKinematics.Part.backDir]）。 */
        val shaftDir: Triple<Int, Int, Int>? = null,
        /** 红石充能（离合器 / 换挡器 / 可调链盒）。 */
        val powered: Boolean = false,
        /** 水车是否挨着水；false 时水车不出力，只当贯通件。对其它类型无意义。 */
        val active: Boolean = true,
        /**
         * 水车的**出力方向**（flowScore 的符号）：`+1` 正转、`-1` 反转、`0` 未指定/无净流。
         *
         * 只对 [GearType.needsWater] 的类型有意义：求解器把水车当源时用它的符号初始化
         * `Speed.reversed`（`reversed = waterFlowSign < 0`），方向再沿现有
         * `Speed.reversed` / `multiplierOf` 的符号链传给所有下游与两条渲染路径。
         *
         * 默认 `0` 是为了向后兼容：老调用方只给 [active]（有水）= 正转，行为与旧版一致；
         * 真正的水车方向由 `TrackerRegistry` 采样两侧水流后写入（见 [KineticEnvironment.flowScore]）。
         */
        val waterFlowSign: Int = 0,
    ) {
        /** 交给 [GearKinematics.ratio] 的部件描述。 */
        val part: GearKinematics.Part get() = GearKinematics.Part(type, axis, shaftDir, powered)

        /**
         * 是否是**正在出力**的动力源。
         *
         * [active] 由上层按类型给出语义：水车 = 挨着水；手摇曲柄 = 被摇后的有效期内；
         * 创造马达等常开源恒 true。非动力源永远 false。
         */
        val isActiveSource: Boolean get() = type.isSource && active
    }

    /**
     * 单个节点的求解结果。
     *
     * @param rpm 转速（RPM，绝对值）
     * @param reversed 相对所属连通分量的源是否反向
     */
    data class Speed(val rpm: Double, val reversed: Boolean)

    /**
     * 一次求解的完整结果。
     *
     * @param speeds 每个节点对应的转速与方向
     * @param conflicts 出现环形矛盾的**整条连通链**（保留先到达的结果）
     * @param totalCapacitySU 所有动力源节点的应力容量总和（SU）
     * @param totalDemandSU 所有非源节点的应力需求总和（SU）
     * @param isOverloaded 是否过载（需求超容量）
     */
    data class SolveResult(
        val speeds: Map<Node, Speed>,
        val conflicts: Set<Node>,
        /** 所有动力源节点的应力容量总和（SU）。 */
        val totalCapacitySU: Double,
        /** 所有非源节点的应力需求总和（SU）。 */
        val totalDemandSU: Double,
        /** 是否过载（需求超容量）。 */
        val isOverloaded: Boolean,
        /** 每个节点所在**连通网络**的应力汇总（应力表按它读数）。 */
        val networkStress: Map<Node, NetworkStress> = emptyMap(),
        /**
         * 每个**齿轮箱**的上游来源面：从该齿轮箱指向它接到动力的那个邻居的单位向量。
         *
         * 为什么求解器必须把它交出来：齿轮箱四根半轴的符号取决于动力从哪个面进入
         * （见 [GearDirection.gearboxPortWorldSign]），而"哪个面"只有在 BFS 走到它时才知道。
         * 渲染侧（半轴角度）与诊断都需要同一份数据，所以由求解器一次算好、随结果交出，
         * 不许渲染层再自己猜一次上游。
         *
         * 口径对齐 Create 的 `DirectionalShaftHalvesBlockEntity.getSourceFacing()`
         * （`Direction.getNearest(source − pos)`，已核字节码）：**没有上游时该节点不出现在表里**
         * ——原版此时 `sourceFacing = null`，所有端口符号都不翻转。
         *
         * 共位安装（曲柄装在同一格轴心，偏移为 0）也没有可用的来源面，同样不记入。
         */
        val gearboxSourceFaces: Map<Node, Triple<Int, Int, Int>> = emptyMap(),
    ) {
        /**
         * 所在连通网络过载的节点：只有这些节点停转（Create 的 KineticNetwork 口径，过载只停自己那条网）。
         * [isOverloaded] 仍是整张世界的汇总比较，只保留给旧调用方与诊断。
         */
        val overloadedNodes: Set<Node>
            get() = networkStress.filterValues { it.isOverloaded }.keys

        /** 生效转速：所在网络过载的节点转速置 0，其余与 [speeds] 相同。 */
        val effectiveSpeeds: Map<Node, Speed>
            get() {
                val over = overloadedNodes
                return speeds.mapValues { (node, s) -> if (node in over) s.copy(rpm = 0.0) else s }
            }

        /**
         * 转速绝对值**超过** [maxRpm] 的节点 —— 这些方块按 Create 的语义要被拆掉。
         *
         * 判定口径逐字对齐 Create 的 `RotationPropagator`：
         * `Math.abs(speed) > CKinetics.maxRotationSpeed.get()` 为真即
         * `level.destroyBlock(pos, true)`（已核字节码：`Math.abs` → `fcmpl` → `ifgt` → `destroyBlock`）。
         *
         * 三个**刻意的**口径选择，都有官方依据：
         * 1. **严格大于**：等于上限是合法的（256 RPM 正是官方默认上限，齿轮照转不拆）；
         * 2. 读 [speeds]（**理论转速**）而不是 [effectiveSpeeds]：超速是传动比（大带小 ×2）的产物，
         *    与应力过载是两套独立判定；官方同样在**传播阶段**就拆，不看这条网带不带得动负载。
         *    若改读生效转速，一根过载的网（转速被置 0）反而永远不会被拆，与官方行为相悖；
         * 3. 不做冲突（互锁）特判：互锁在本项目里已有既定处理（整段 pause，见
         *    `TrackerRegistry`），超速判定只回答“转太快了吗”，不兼任“卡死了吗”。
         *    官方那两处 `directionMismatch` / `flickerScore` 拆解分支不在本函数范围内。
         *
         * @param maxRpm 允许的最高转速（RPM），通常取 `MuCreateSettings.maxRotationSpeed`
         * @return 需要拆掉的节点；没有超速时返回空集
         */
        fun overSpeedNodes(maxRpm: Double): Set<Node> =
            speeds.filterValues { GearNetwork.isOverSpeed(it.rpm, maxRpm) }.keys
    }

    /**
     * 一条连通网络的应力汇总。
     *
     * @param capacitySU 本网络正在出力的动力源容量之和
     * @param demandSU 本网络负载需求之和
     */
    data class NetworkStress(val capacitySU: Double, val demandSU: Double) {
        /** 本网络是否过载（需求超容量；0/0 不算）。 */
        val isOverloaded: Boolean get() = demandSU > capacitySU
    }

    /** 上一次求解出现环形矛盾的整条连通链；上层据此 pause 整段。 */
    @Volatile
    private var lastConflicts: Set<Node> = emptySet()

    /** 上一次求解出现环形矛盾的整条连通链（空集表示本次没有矛盾）。 */
    fun conflicts(): Set<Node> = lastConflicts

    /**
     * 求解全部节点的转速与方向（只要结果，不取冲突集合）。
     *
     * 简化的包装，语义与 [solveDetailed] 完全一致；冲突结果仍可通过 [conflicts] 读上一次的。
     *
     * @param nodes 已放置的全部传动部件
     * @return 每个输入节点对应的转速与方向；空输入返回空 map
     */
    fun solve(nodes: Collection<Node>): Map<Node, Speed> = solveDetailed(nodes).speeds

    /**
     * 求解全部节点，并把结果与冲突集合一起返回。
     *
     * 同一坐标只认一个节点（一块位置放不了两个传动件）：坐标重复时按
     * (类型, 轴向) 取最小的那个，仍然与输入顺序无关。
     *
     * @param nodes 已放置的全部传动部件
     * @param sourceRpm 覆盖「源节点自己的转速」的回调，返回 null 表示用 `type.baseRpm`。
     *
     *   为什么需要这个钩子：手摇曲柄是玩家驱动的动力源，摇得快时源转速要高于基准值。
     *   转速的物理量属于运行时状态（谁在摇、摇多快），不该硬编码进求解器，
     *   所以由调用方（[com.linmumua.mucreate.model.TrackerRegistry]）按坐标提供，
     *   求解器只负责把该转速沿传动链传播。
     */
    fun solveDetailed(
        nodes: Collection<Node>,
        /**
         * 额外的同向 1:1 连边（坐标对），目前只给传送带用：一条传送带两端的传动杆
         * 由皮带连着，转速相同、转向相同（Create `BeltBlock` 两端 pulley 同速）。
         * 坐标上没有节点的端点忽略。默认空，旧调用方结果不变。
         */
        links: Collection<Pair<Triple<Int, Int, Int>, Triple<Int, Int, Int>>> = emptyList(),
        sourceRpm: ((Node) -> Double?)? = null,
    ): SolveResult {
        val ordered = order(nodes)
        val components = ArrayList<List<Node>>()
        val governed = HashSet<Node>()
        val adjacency = buildAdjacency(ordered, governed)
        addLinks(ordered, adjacency, links)

        val speeds = LinkedHashMap<Node, Speed>()
        val conflicts = LinkedHashSet<Node>()

        // 齿轮箱 → 上游来源面。跨分量共用一个表：同一节点只属于一个分量，不会互相覆盖。
        val gearboxSources = HashMap<Node, Triple<Int, Int, Int>>()

        // 播种顺序：**正在出力的动力源优先**，其余保持 NODE_ORDER。
        //
        // 为什么源必须先播：充能离合器对两侧都"接受"、对两侧都不"输出"（见
        // [GearKinematics.ratio] 规则 5），于是**下游一侧的有向可达集会包含那颗离合器**。
        // 若下游先被播种，它会被判成"无源分量"、连离合器一起清零；等真正的源播到时
        // 离合器已有 0 转速，反而被判成环形矛盾 —— 表现就是"离合器充能后本体不转"。
        // 源先播种后，离合器一定先按输入侧定好转速，下游分量再被独立清零。
        //
        // 对旧（对称）图无影响：对称分量的成员互相可达，`collectComponent` 无论从哪个
        // 成员播种都得到同一集合，真正的源由 [sourceOf] 按 NODE_ORDER 决定，与播种顺序无关。
        val seedOrder = ordered.filter { it.isActiveSource } + ordered.filterNot { it.isActiveSource }

        for (seed in seedOrder) {
            // 已由更早的分量算出结果，跳过
            if (speeds.containsKey(seed)) continue

            // 本连通分量的全部节点：冲突一旦出现，整段一起停（环互锁卡死的是整条链）。
            // 必须先探出分量再定源：源要看分量里有没有动力源（曲柄），
            // 只拿到 seed 的那一刻还判断不了（见 sourceOf）。
            //
            // **只处理尚未解出的成员**：充能离合器的有向可达集会把**已解出的**离合器
            // 带进下游分量（它接受下游那一侧的轴端，见规则 5），不剔除就会把它一起清零。
            val component = collectComponent(seed, adjacency).filter { it !in speeds }
            if (component.isEmpty()) continue
            components += component
            // 本次真正要解的节点集合。冲突判定只允许落在这个集合里：
            // 充能离合器的"接受侧"会让另一个分量的 BFS 走到它，而它已经由**上游那条网**
            // 解出转速了（见规则 5 的单向阀语义）。拿外部已解值去比 `differs` 会把整侧
            // 判成环形矛盾 —— 表现就是"离合器两侧各接一个源，其中一侧被冻住"。
            // 跨分量的目标只是"走到边界、不继续传播"，不构成矛盾。
            val componentSet = component.toHashSet()
            // 没有正在出力的动力源 → 整段不转（Create 口径）。
            // 典型场景：离合器充能断开后的下游、无水的水车、没被摇的手摇曲柄、孤零零一个齿轮。
            // 旧实现给"纯旧部件"留了按基准转速转的口径，那会让没动力的齿轮自己转，已去掉。
            if (component.none { it.isActiveSource }) {
                component.forEach { speeds[it] = Speed(0.0, reversed = false) }
                continue
            }
            val source = sourceOf(component)

            var conflicted = false

            // 分量源：动力源优先（曲柄），否则字典序最小的节点。
            // 源转速允许被覆盖（曲柄摇速 / 创造马达的 ValueBox 读数），取不到就用该类型的基准转速。
            // 源转速可能带符号（创造马达调负值 = 反转）。这里统一把符号折算进 `Speed.reversed`、
            // `rpm` 恒取绝对值：求解器对外契约是 `Speed.rpm` 为非负、方向只由 `reversed` 承载，
            // 这样符号能沿 BFS 的 xor 链传到所有下游与两条渲染路径（appliedMultiplier / Drive）。
            // 历史 bug：只取绝对值会让负的源转速变成正转；若直接保留负 rpm 则会被
            // `TrackerRegistry.multiplierOf` 的 `rpm <= 0 → 0` 判成停转 —— 两边都错。
            val rawSourceRpm = sourceRpm?.invoke(source) ?: source.type.baseRpm
            // 水车是"按流向决定转向"的源：它的初始方向由 flowScore 符号给出
            // （waterFlowSign < 0 → 反转）。其余源（曲柄 / 马达）waterFlowSign 恒 0，仍由上面符号决定。
            val sourceReversed = (source.type.needsWater && source.waterFlowSign < 0) xor (rawSourceRpm < 0.0)
            speeds[source] = Speed(abs(rawSourceRpm), reversed = sourceReversed)
            val queue = ArrayDeque<Node>()
            queue.addLast(source)

            // 充能换挡器 → 动力进入它的那一侧（指向上游邻居的单位向量）。
            // Create 的 `GearshiftBlock`：只有非输入侧反向，所以必须记住动力从哪边来。
            val entry = HashMap<Node, Triple<Int, Int, Int>>()

            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                val currentSpeed = speeds.getValue(current)
                for (edge in adjacency[current].orEmpty()) {
                    val back = negate(edge.offset)
                    var flip = edge.reversed
                    // 从充能换挡器的非输入侧传出：反向
                    if (isPoweredGearshift(current) && entry[current] != edge.offset) flip = !flip
                    // 传进一个已定好输入侧的充能换挡器、且不是从输入侧进：同样隔着一次反向
                    if (isPoweredGearshift(edge.target)) {
                        val known = entry[edge.target]
                        if (known != null && known != back) flip = !flip
                    }
                    // 齿轮箱端口符号（Create `getAxisModifier`，见 [GearDirection]）。
                    // 与上面两条的区别：这不是"边存在与否"的判定，而是**同一条边在不同输入面下
                    // 符号不同**——原版把它写在传播期而不是建图期，正是因为来源面要到传播时才知道。
                    // 两侧都可能是齿轮箱（齿轮箱串齿轮箱），原版是 `mA × (1/mB)`；
                    // 因为 m 恒为 ±1，除法与乘法等价，这里直接连乘并注明。
                    // **共位安装没有端口面**：`offset` 为 0 时这条边由 [GearKinematics.ratio]
                    // 的规则 0 给出（曲柄吸附在齿轮箱轴心，同一根轴、+1），它根本没有"从哪一面进出"
                    // 可言。若仍去查端口符号表，[GearDirection.gearboxPortWorldSign] 会因为
                    // `faceOf((0,0,0))` 取不到面而返回 `0`——那个 `0` 的语义是"这个面上没有半轴"，
                    // 这里却被当成"没有面"来读，于是这条合法边被下面的 `continue` 静默删掉，
                    // 齿轮箱及其下游整段拿不到转速（表现为"曲柄装在齿轮箱上，齿轮箱却带不动轴"）。
                    val coLocated = edge.offset == Triple(0, 0, 0)
                    var portSign = 1
                    if (!coLocated) {
                        if (current.type.isGearbox) {
                            portSign *= GearDirection.gearboxPortWorldSign(current.axis, gearboxSources[current], edge.offset)
                        }
                        if (edge.target.type.isGearbox) {
                            portSign *= GearDirection.gearboxPortWorldSign(edge.target.axis, gearboxSources[edge.target], back)
                        }
                    }
                    // 该面没有半轴 ⇒ 这条边本来就不该存在（建图期 [GearKinematics.ratio] 已挡过一次）
                    if (portSign == 0) continue
                    val expected = Speed(
                        rpm = currentSpeed.rpm * edge.ratio,
                        reversed = currentSpeed.reversed xor flip xor (portSign < 0),
                    )
                    val known = speeds[edge.target]
                    if (known == null) {
                        speeds[edge.target] = expected
                        if (isPoweredGearshift(edge.target)) entry[edge.target] = back
                        // 第一次到达一个齿轮箱：记下它接到动力的那一面（共位安装没有面可记）
                        if (edge.target.type.isGearbox && back != Triple(0, 0, 0)) {
                            gearboxSources[edge.target] = back
                        }
                        queue.addLast(edge.target)
                    } else if (edge.target in componentSet && differs(known, expected)) {
                        // 环形矛盾：保留先到达的结果，只做记录、不打断遍历；
                        // 记的是整个分量，等 BFS 走完再一次性并入 conflicts。
                        // **只在分量内部判**：`edge.target` 若已被别的分量解出（充能离合器的
                        // 接受侧就是这种情况），那是两条独立传动网在边界处相遇，不是环。
                        conflicted = true
                    }
                }
            }

            // 冲突按**整段**记：component 是进 BFS 前就探好的分量全集，
            // 不依赖 BFS 恰好把每个节点都新赋值一次
            if (conflicted) conflicts += component
        }

        lastConflicts = conflicts

        // 应力汇总：容量只由**成功求解的动力源**贡献，需求由其余节点贡献。
        // 口径：容量与需求都是整张网求和，然后比一次大小 —— Create 的应力系统同样是
        // 「网络总需求 vs 网络总容量」，不是逐条链分别判定。
        var totalCapacitySU = 0.0
        var totalDemandSU = 0.0
        val capacityOf = HashMap<Node, Double>()
        val demandOf = HashMap<Node, Double>()
        for (node in ordered) {
            // 冲突节点会被上层 pause，不产生也不消耗应力：
            // 把它们计入需求，会让一条本该卡死的链把正常负载拖成"过载"。
            if (node in conflicts) continue
            val speed = speeds[node]
            // 只有**被成功求解**（speeds 里有它）且正在出力的动力源才算容量。
            // 没解出速度的源不该凭空供电，否则一条不成立的传动网也能带动负载。
            if (speed != null && node.isActiveSource) {
                // 发电机（水车 / 创造马达）按 Create 口径：SU/RPM × |实际转速|；曲柄是固定值
                val cap = if (node.type.capacityPerRpm) {
                    node.type.capacitySU * kotlin.math.abs(speed.rpm)
                } else {
                    node.type.capacitySU
                }
                totalCapacitySU += cap
                capacityOf[node] = cap
            } else {
                // 负载：固定需求 + 类型系数 × |RPM|（Create 的 stressImpact 口径）
                val demand = node.stressDemandSU + node.type.demandSU * kotlin.math.abs(speed?.rpm ?: 0.0)
                totalDemandSU += demand
                demandOf[node] = demand
            }
        }

        // 每条连通网络各自的应力汇总（应力表读数要按表所在的那条网络，Create 的 KineticNetwork 口径）。
        // 同一套计数规则（冲突节点不计、只认正在出力的源），只是按分量分开求和。
        val networkStress = HashMap<Node, NetworkStress>()
        for (component in components) {
            val stress = NetworkStress(
                capacitySU = component.sumOf { capacityOf[it] ?: 0.0 },
                demandSU = component.sumOf { demandOf[it] ?: 0.0 },
            )
            component.forEach { networkStress[it] = stress }
        }

        return SolveResult(
            speeds = speeds,
            conflicts = conflicts,
            totalCapacitySU = totalCapacitySU,
            totalDemandSU = totalDemandSU,
            // 容量为 0 而需求也为 0 时不算过载（空网 / 纯传动件网络）
            isOverloaded = totalDemandSU > totalCapacitySU,
            networkStress = networkStress,
            // 只交出真的解出速度的齿轮箱：没解出转速的分量整段为 0，谈不上"动力从哪面进"
            gearboxSourceFaces = gearboxSources.filterKeys { it in speeds },
        )
    }

    /** 一条啮合边：目标节点 + 速度倍率（正数）+ 是否反转 + 目标相对起点的偏移。 */
    private class Edge(val target: Node, val ratio: Double, val reversed: Boolean, val offset: Triple<Int, Int, Int>)

    private fun negate(v: Triple<Int, Int, Int>) = Triple(-v.first, -v.second, -v.third)

    private fun isPoweredGearshift(n: Node) = n.type == GearType.GEARSHIFT && n.powered

    /**
     * 去重并排序。
     *
     * 排序的作用不只是好看：它让「先被扫到的分量」与"BFS 邻居顺序"都不依赖调用方的输入顺序，
     * 于是[sourceOf]里"最小的曲柄 / 最小节点"这个判定也是确定的，
     * 冲突节点保留哪条路径的结果同样确定。
     *
     * 去重键是 **(坐标, 类型, 轴向)** 而不是只看坐标：手摇曲柄吸附后与宿主
     * 共用同一个方块坐标（曲柄装在宿主轴心、不占独立方块位），两者必须作为
     * 两个节点同时参与求解，再由 [GearKinematics.ratio] 的「共位安装」规则
     * 以 +1 连成同一根轴。只按坐标去重会把曲柄或宿主丢掉，导致整条链失去动力源。
     */
    private fun order(nodes: Collection<Node>): List<Node> =
        nodes.sortedWith(NODE_ORDER).distinctBy { SlotKey(it.x, it.y, it.z, it.type, it.axis) }

    /** 节点槽位：同一坐标允许「宿主 + 吸附曲柄」并存，但同槽位只保留一条。 */
    private data class SlotKey(
        val x: Int,
        val y: Int,
        val z: Int,
        val type: GearType,
        val axis: GearAxis,
    )

    /**
     * 建图：对每一对**可能啮合**的节点按 [GearKinematics.ratio] 决定是否连边。
     *
     * 不手写邻居方向表，是因为"哪些相对位置能咬合"依赖双方的尺寸与轴向
     * （同轴直连 / 大-大斜向 / 大小斜向 / 小小正交共四种情形），
     * 只有 [GearKinematics.ratio] 一处权威，这里照它的输出建边即可。
     *
     * 候选对的筛法是空间分桶，而不是全量两两枚举：任何啮合关系最远只到斜向 2 格
     * （[GearKinematics.ratio] 开头就以 `manhattan > 2` 挡掉更远的），
     * 而桶边长 [BUCKET_SIZE] = 3 时，坐标差 ≤2 的两个节点必然落在同一个桶或相邻桶里。
     * 所以「同桶 + 26 个邻桶」等价于全量枚举，只是把比较次数从 O(n²) 降到
     * 约 O(n × 每桶节点数)：上千节点的整世界网络不再有百万次 ratio 计算。
     */
    private fun buildAdjacency(nodes: List<Node>, governed: MutableSet<Node>): Map<Node, List<Edge>> {
        nodes.filterTo(governed) { it.type.isBatchPart }
        val adjacency = nodes.associateWith { mutableListOf<Edge>() }

        val buckets = HashMap<Triple<Int, Int, Int>, MutableList<Node>>()
        for (node in nodes) {
            buckets.getOrPut(bucketOf(node)) { mutableListOf() }.add(node)
        }

        for (a in nodes) {
            // 用 Set 去重：同一个邻居可能同时落在多个被扫到的桶里
            val candidates = HashSet<Node>()
            val base = bucketOf(a)
            for (dx in -1..1) {
                for (dy in -1..1) {
                    for (dz in -1..1) {
                        buckets[Triple(base.first + dx, base.second + dy, base.third + dz)]
                            ?.let(candidates::addAll)
                    }
                }
            }

            for (b in candidates.sortedWith(NODE_ORDER)) {
                if (b == a) continue
                val offset = Triple(b.x - a.x, b.y - a.y, b.z - a.z)
                // 旧部件之间 Part 重载原样委托旧 ratio，结果不变
                val ratio = GearKinematics.ratio(a.part, b.part, offset)
                // 不看红石也连得上新部件 → 这段网络受新规则管（无源时转 0）
                if ((a.type.isBatchPart || b.type.isBatchPart) &&
                    GearKinematics.linkedIgnoringPower(a.part, b.part, offset)
                ) {
                    governed += a
                    governed += b
                }
                if (ratio == 0.0) continue
                // 按 NODE_ORDER 追加，邻接表顺序与全量枚举时完全一致 —— BFS 的"先到达"因此确定
                adjacency.getValue(a).add(Edge(b, abs(ratio), ratio < 0, offset))
            }
        }
        return adjacency
    }

    /**
     * 把 [links]（传送带两端）并入邻接表：两端各取该坐标上排序最前的节点，加一对 +1 同向边。
     * 已存在的边不重复添加；端点重合或缺节点时跳过。
     */
    private fun addLinks(
        nodes: List<Node>,
        adjacency: Map<Node, List<Edge>>,
        links: Collection<Pair<Triple<Int, Int, Int>, Triple<Int, Int, Int>>>,
    ) {
        if (links.isEmpty()) return
        val byPos = HashMap<Triple<Int, Int, Int>, Node>()
        for (n in nodes) byPos.putIfAbsent(Triple(n.x, n.y, n.z), n)
        for ((pa, pb) in links.sortedWith(compareBy({ it.first.first }, { it.first.second }, { it.first.third }))) {
            if (pa == pb) continue
            val a = byPos[pa] ?: continue
            val b = byPos[pb] ?: continue
            val ea = adjacency.getValue(a) as MutableList<Edge>
            val eb = adjacency.getValue(b) as MutableList<Edge>
            if (ea.none { it.target == b }) ea.add(Edge(b, 1.0, false, Triple(b.x - a.x, b.y - a.y, b.z - a.z)))
            if (eb.none { it.target == a }) eb.add(Edge(a, 1.0, false, Triple(a.x - b.x, a.y - b.y, a.z - b.z)))
        }
    }

    /**
     * 探出 [seed] 所在的整个连通分量（只走边、不算转速）。
     *
     * 必须先知道分量成员才能定源：曲柄优先（见 [sourceOf]），而曲柄可能不在 seed 上。
     * 返回按 [NODE_ORDER] 排好序的列表，因此「分量里字典序最小的节点 / 最小的曲柄」
     * 都是确定的，与调用方传入顺序无关。
     */
    private fun collectComponent(seed: Node, adjacency: Map<Node, List<Edge>>): List<Node> {
        val members = LinkedHashSet<Node>()
        members += seed
        val queue = ArrayDeque<Node>()
        queue.addLast(seed)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (edge in adjacency[current].orEmpty()) {
                if (members.add(edge.target)) queue.addLast(edge.target)
            }
        }
        return members.sortedWith(NODE_ORDER)
    }

    /**
     * 决定连通分量的源。
     *
     * **曲柄优先**：曲柄是玩家手摇的动力源，它才是整条链真正的转速输入。
     * 若仍一律按字典序取源，把曲柄接在链条中间（坐标恰好不是最小）时，
     * 求解会拿链条另一端那颗齿轮的基准转速当输入，再把曲柄算成"被别处带动的从动件"，
     * 于是"手摇 32 RPM"与求解结果对不上，表现就是曲柄的转速凭空来自别处。
     *
     * 分量里没有曲柄时保持原口径（字典序最小），因此旧布局的求解结果一字不变，
     * 也仍然与输入顺序无关。
     *
     * 多个曲柄落在同一分量时取字典序最小那个当源：它们的输入转速都是
     * [GearType.baseRpm]，谁是源都不改变任何节点的数值，取最小只是为了确定性。
     *
     * @param component 已按 [NODE_ORDER] 排序的分量成员（见 [collectComponent]）
     */
    private fun sourceOf(component: List<Node>): Node =
        component.firstOrNull { it.isActiveSource } ?: component.first()

    /** 空间分桶的桶键：坐标除以桶边长后向下取整。 */
    private fun bucketOf(node: Node): Triple<Int, Int, Int> = Triple(
        node.x.floorDiv(BUCKET_SIZE),
        node.y.floorDiv(BUCKET_SIZE),
        node.z.floorDiv(BUCKET_SIZE),
    )

    private fun differs(known: Speed, expected: Speed): Boolean =
        known.reversed != expected.reversed || abs(known.rpm - expected.rpm) > RPM_EPSILON

    companion object {
        /**
         * 单个转速是否**超速**（绝对值严格大于 [maxRpm]）。
         *
         * 纯函数，是整套超速拆解的唯一判定口径：求解结果（[SolveResult.overSpeedNodes]）
         * 与拆解执行器都调它，避免两处各写一遍比较、把“严格大于”写成“大于等于”。
         *
         * 官方依据见 [SolveResult.overSpeedNodes] 的 KDoc（Create `RotationPropagator`）。
         *
         * @param rpm 实测转速（RPM，带符号）
         * @param maxRpm 允许的最高转速（RPM）
         */
        fun isOverSpeed(rpm: Double, maxRpm: Double): Boolean = abs(rpm) > maxRpm

        /** 转速差超过这个值才算两条路径算出了不同结果。 */
        private const val RPM_EPSILON = 1e-6

        /**
         * 空间分桶边长。
         *
         * 啮合最远 2 格（斜向），桶长 ≥ 3 时坐标差 ≤2 的两点必定在同桶或相邻桶，
         * 所以扫 3×3×3 邻域不会漏掉任何一条边。
         */
        private const val BUCKET_SIZE = 3

        /** 节点的规范顺序；邻接表按它排序，BFS 的"先到达"因此与输入顺序无关。 */
        private val NODE_ORDER: Comparator<Node> =
            compareBy({ it.x }, { it.y }, { it.z }, { it.type.ordinal }, { it.axis.ordinal })
    }
}
