package com.linmumua.mucreate.machine.processing

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.machine.core.ProcessingKey
import com.linmumua.mucreate.machine.core.ProcessingProgressStore
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.TrackerRegistry
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.Item
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import java.util.logging.Level
import kotlin.math.abs

/**
 * 加工类机器的周期驱动：粉碎轮 / 石磨 / 辊压机 / 搅拌器。
 *
 * ## 调度模型（Folia 硬约束）
 *
 * 一个**全局**定时器（[PERIOD_TICKS] tick 一跳）只做一件事：读
 * [TrackerRegistry.snapshot] 把本模块关心的锚点挑出来，然后**逐个按坐标**
 * 用 [RegionDispatcher.runAt] 派到拥有那一格的 region 线程上去执行。
 *
 * 为什么不能在全局线程里直接干活：掉落物、容器、方块都是**区域数据**，
 * 在非拥有线程上读写会抛 `Accessing region data from a non-region thread`。
 * 所以全局线程只允许碰"坐标 + 转速"这类纯数据，一切世界访问都在派发之后。
 *
 * 只处理**已加载区块**：未加载区块里既没有掉落物也不该被我们强行加载
 * （加载区块是重操作，让一台没人看着的机器把区块钉住是典型的性能事故）。
 *
 * ## 加工速度
 *
 * 时长 ∝ 1/RPM，见 [ProcessingSpeed.durationTicks]。每个周期给进度加
 * [PERIOD_TICKS]（停转时加 0，进度冻结），累计到实际时长就出一次产物。
 *
 * ## 转速的符号从哪来
 *
 * [TrackerRegistry.currentRpm] 只给**绝对值**，而这里需要保留**方向**
 * （负 = 反转）以便将来按方向区分行为；不过粉碎轮配对**不再**要求两轮转向相反，
 * 只要求两轮都有转速，方向不参与判定（见 [CrushingWheelPairing]）。
 * 转向只能从播放倍率拿：
 * [TrackerRegistry.appliedMultiplierOf] 的符号就是世界方向
 * （负 = 反转，见 `TrackerRegistry.multiplierOf`）。所以这里用
 * 「倍率 × [GearKinematics.SPIN_CLIP_RPM]」作为有符号转速，
 * 取不到倍率时回落到 `currentRpm`（此时符号未知，按正处理）。
 *
 * @author linmumua
 */
object ProcessingDriver {

    /**
     * 调度周期（tick）。
     *
     * 10 tick = 0.5 秒。加工是"秒"级别的事（最快的配方 30 tick 基准），
     * 0.5 秒的粒度玩家感知不出差别，而把全服机器的世界访问压到每秒 2 轮。
     * 与 [ProcessingSpeed.MIN_DURATION_TICKS] 同值：再快的配方也至少占满一个周期。
     */
    const val PERIOD_TICKS = 10L

    /** 本模块关心的机器类型。 */
    private val HANDLED: Set<GearType> = setOf(
        GearType.CRUSHING_WHEEL,
        GearType.MILLSTONE,
        GearType.MECHANICAL_PRESS,
        GearType.MECHANICAL_MIXER,
    )

    /**
     * 掉落物的搜索半边长（格）。
     *
     * 取 0.5 而不是更大值有两个硬理由：
     * - **不跨格**：以格中心为原点、半边长 0.5 的立方体恰好覆盖这一格 [0,1]³，
     *   相邻格的搜索框最多在边界相接、不会互相重叠 —— 这是"同一掉落物被相邻两格
     *   各返回一次"（随后 mixGroundItems 少扣多产、复制物品）的根因；
     * - **Folia 安全**：搜索框不越过区块边界，避免跨区块读取区块数据触发区域线程校验。
     */
    private const val ITEM_SEARCH_RADIUS = 0.5

    private var plugin: Plugin? = null
    private var registry: TrackerRegistry? = null

    /** 周期任务句柄（Folia 与 Paper 返回类型不同，统一用 Any? 持有，做法同 `ActuatorDriver`）。 */
    private var task: Any? = null

    val isRunning: Boolean get() = task != null

    fun start(host: Plugin, reg: TrackerRegistry) {
        if (task != null) return
        plugin = host
        registry = reg
        com.linmumua.mucreate.machine.logistics.BeltItems.registerProcessor(beltPressProcessor)
        val runnable = Runnable { tick() }
        task = if (RegionDispatcher.isFolia) {
            Bukkit.getGlobalRegionScheduler()
                .runAtFixedRate(host, { _ -> runnable.run() }, 1L, PERIOD_TICKS)
        } else {
            Bukkit.getScheduler().runTaskTimer(host, runnable, 1L, PERIOD_TICKS)
        }
    }

    /** 停止周期任务并清空全部进度（库存由 `MillstoneInventoryStore` 自己管）。 */
    fun stop() {
        val handle = task
        task = null
        if (handle != null) {
            runCatching {
                when (handle) {
                    is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> handle.cancel()
                    is org.bukkit.scheduler.BukkitTask -> handle.cancel()
                }
            }
        }
        ProcessingProgressStore.clearAll()
        com.linmumua.mucreate.machine.logistics.BeltItems.unregisterProcessor(beltPressProcessor)
        beltStrokes.clear()
        pressCycles.clear()
        PressHeadAnimator.clear()
        registry = null
        plugin = null
    }

    // ---------------------------------------------------------------- 周期主体

    private fun tick() {
        val host = plugin ?: return
        val reg = registry ?: return
        val anchors = runCatching { reg.snapshot() }.getOrNull() ?: return

        // 粉碎轮要成对工作，必须先在全局线程上按世界聚齐再配对（纯坐标运算，不碰世界）
        val wheelsByWorld = HashMap<String, MutableList<Pair<AnimationAnchor, Double>>>()

        for (anchor in anchors) {
            if (anchor.mounted) continue
            val type = GearType.byModelId(anchor.modelId) ?: continue
            if (type !in HANDLED) continue
            val signedRpm = signedRpmOf(reg, anchor)

            if (type == GearType.CRUSHING_WHEEL) {
                wheelsByWorld.getOrPut(anchor.world) { ArrayList() } += anchor to signedRpm
                continue
            }

            // 其余三台都是"自己一格说了算"，直接派到自己那一格的 region 线程
            if (!ProcessingSpeed.isWorking(signedRpm)) {
                // 停转：进度冻结（不清除），下次转起来接着走
                continue
            }
            dispatch(host, anchor) { block ->
                when (type) {
                    GearType.MILLSTONE -> runMillstone(block, signedRpm)
                    GearType.MECHANICAL_PRESS -> runPress(block, signedRpm)
                    GearType.MECHANICAL_MIXER -> runMixer(block, signedRpm)
                    else -> Unit
                }
            }
        }

        wheelsByWorld.forEach { (world, wheels) -> tickCrushingWheels(host, world, wheels) }
    }

    /**
     * 有符号转速：符号取播放倍率（世界方向），绝对值优先取倍率、回落到 `currentRpm`。
     * 理由见类注释"转速的符号从哪来"。
     */
    private fun signedRpmOf(reg: TrackerRegistry, anchor: AnimationAnchor): Double {
        val multiplier = runCatching { reg.appliedMultiplierOf(anchor) }.getOrNull()
        if (multiplier != null) return multiplier.toDouble() * GearKinematics.SPIN_CLIP_RPM
        return runCatching { reg.currentRpm(anchor.world, anchor.x, anchor.y, anchor.z) }
            .getOrNull() ?: 0.0
    }

    /**
     * 派发到拥有该锚点坐标的 region 线程，并在那里确认区块已加载后执行 [body]。
     *
     * 区块加载检查必须放在**派发之后**：`isChunkLoaded` 本身也是区域数据。
     */
    private fun dispatch(host: Plugin, anchor: AnimationAnchor, body: (Block) -> Unit) {
        val world = Bukkit.getWorld(anchor.world) ?: return
        // 先在全局线程判断区块是否已加载（只读，安全；`SpinLayerTicker` 等也这么做）：
        // 若直接拿未加载区块的坐标去 RegionScheduler.execute，Folia 会把区块拉起来，
        // 让一台没人看的机器钉住区块 —— 典型的性能事故。这里直接跳过。
        if (!world.isChunkLoaded(anchor.x shr 4, anchor.z shr 4)) return
        val location = Location(world, anchor.x + 0.5, anchor.y + 0.5, anchor.z + 0.5)
        RegionDispatcher.runAt(host, location) {
            // 二次确认：从判断到执行之间区块可能已卸载
            if (!world.isChunkLoaded(anchor.x shr 4, anchor.z shr 4)) return@runAt
            // 不静默吞异常：按机器坐标做 60 秒节流，避免每周期刷屏但又能看到真实故障。
            // 必须连 throwable 一起打印 —— 只打 t.message 会把 NoClassDefFoundError 的
            // 真实 cause（ClassNotFoundException / ExceptionInInitializerError）丢掉，
            // 排查时只能看到一个类名，误以为该类静态初始化坏了。
            try {
                body(world.getBlockAt(anchor.x, anchor.y, anchor.z))
            } catch (t: Throwable) {
                val machineKey = "${anchor.world}:${anchor.x},${anchor.y},${anchor.z}"
                ProcessingLog.warnThrottled("dispatch:$machineKey", 60_000L) {
                    plugin?.logger?.log(Level.WARNING, "[processing] 机器调度异常（$machineKey）", t)
                }
            }
        }
    }

    // ---------------------------------------------------------------- 石磨

    /**
     * 石磨：磨**内部输入槽**里的物品，产物进内部产物槽。
     *
     * 另外把方块顶面上的掉落物吸进输入槽 —— 这同时覆盖了"漏斗从上方投入"
     * （漏斗投不进 CE 方块，玩家实际是把东西丢在上面）与"手动丢物品"两种路径。
     */
    private fun runMillstone(block: Block, rpm: Double) {
        val key = ProcessingKey(block.world.name, block.x, block.y, block.z)

        // 1) 收料：优先从正上方容器（漏斗 / 箱子）抽，再吸上方的掉落物。
        //    为什么两者都要：漏斗对着 CE 方块（服务端是空气）推不进去，但玩家会把
        //    箱子/漏斗架在石磨上方期望它"持续供料"；而直接把物品丢在石磨上同样常见。
        pullFromContainerAbove(key, block)
        absorbItemsAbove(block) { stack -> MillstoneInventoryStore.insert(key, stack) }
        // 产物推入正下方容器（漏斗 / 箱子），Create 里由下方漏斗抽取；塞不下的留在产物槽
        pushOutputBelow(key, block)

        // 2) 磨输入槽
        val input = MillstoneInventoryStore.slotsOf(key).input
        if (input == null || input.amount <= 0) {
            ProcessingProgressStore.clear(key)
            return
        }
        val recipe = millingRecipe(input.type)
        if (recipe == null) {
            ProcessingProgressStore.clear(key)
            return
        }
        // 石磨有自己的转速公式（原版 getProcessingSpeed：每 tick 扣 |RPM|/16，夹 1..512），
        // 不能用 ProcessingSpeed 的统一近似 —— 那在 32 RPM 会慢一倍，见 [MillstoneRules]。
        val duration = MillstoneRules.durationTicks(recipe.durationTicks, rpm) ?: return
        val done = ProcessingProgressStore.advance(
            key,
            signature = input.type.name,
            deltaTicks = PERIOD_TICKS.toInt(),
            requiredTicks = duration,
        )
        if (!done) return

        // 3) 出产物
        //    3a) 保底产物（chance=1）构建失败（如 CE id 取不到）→ 不扣料、不产出，避免玩家的东西凭空消失
        if (abortOnGuaranteedFailure(recipe.outputs)) return

        val products = rollOutputs(recipe.outputs)
        if (products.isEmpty()) {
            MillstoneInventoryStore.consumeInput(key, 1)
            return
        }
        // 3b) 先确定每一份产物的去向：产物槽优先，进不去的下方容器，再不行落到石磨上方地面。
        //     全部都有去处才扣料；任何情况下都不静默销毁产物（旧实现第二种产物会被静默丢弃）。
        val existing = MillstoneInventoryStore.slotsOf(key).output
        val inSlot = MachineReach.routeIntoMailSlot(
            products.map { it to it.amount },
            existing,
            existing?.amount ?: 0,
            MillstoneInventoryStore.OUTPUT_CAPACITY,
        ) { a, b -> a.isSimilar(b) }
        MillstoneInventoryStore.consumeInput(key, 1)
        products.forEachIndexed { i, product ->
            val placed = inSlot[i] && MillstoneInventoryStore.offerOutput(key, product)
            if (!placed) deliverOverflow(block, product)
        }
    }

    // ---------------------------------------------------------------- 辊压机

    /**
     * 辊压机：压**下方**那一格。
     *
     * 两条来源，与 Create 一致（它压的是下方传送带上的物品或下方的工作盆）：
     * - 下方方块是容器 → 压容器里第一个有配方的物品，产物回同一容器；
     * - 否则 → 压躺在下方方块上的掉落物，产物原地掉落。
     */
    private fun runPress(block: Block, rpm: Double) {
        // 正下方 1~2 格有工作盆 → 走盆的压缩配方（machine/basin）
        if (com.linmumua.mucreate.machine.basin.BasinMachines.runBasin(
                block, com.linmumua.mucreate.machine.basin.BasinRecipes.Kind.COMPACTING, rpm)) return
        val key = ProcessingKey(block.world.name, block.x, block.y, block.z)

        // 原版 PressingBehaviour：空闲时扫描到可压的目标才开始一轮行程；
        // 行程走到 PRESS_AT（压头触底）那一刻才对物品生效，走完 CYCLE 才扫描下一件。
        // 下方 2 格是传送带：带上物品在带内库存里，由 [beltPressProcessor] 回调处理，这里不再找实体
        if (beltUnder(block)) return
        val elapsed = pressCycles[key]
        if (elapsed == null && !pressHasWork(block)) return
        // 新一轮行程开始：播放压头下压动画（置物台按原版 BELT 行程，其余按 WORLD）
        if (elapsed == null) plugin?.let { host ->
            PressHeadAnimator.start(host, block.world, key, 0L, rpm, pressModeOffset(block))
        }
        val step = PressRules.advance(elapsed, PERIOD_TICKS.toInt(), rpm)
        if (step.elapsed == null) pressCycles.remove(key) else pressCycles[key] = step.elapsed
        if (step.pressedNow) pressOnce(block, rpm)
    }

    /** 压机行程进度（本轮已走 tick）。仅在拥有该压机坐标的 region 线程读写，用并发容器防跨线程可见性问题。 */
    private val pressCycles = java.util.concurrent.ConcurrentHashMap<ProcessingKey, Int>()

    /** 原版 `PressingBehaviour.Mode`：下方 2 格是置物台 → BELT（1.1875 格），否则 WORLD（1 格）。 */
    private fun pressModeOffset(block: Block): Double =
        if (com.linmumua.mucreate.machine.logistics.LogisticsModule.isDepot(block.world, block.x, block.y - 2, block.z))
            PressHeadMath.BELT_OFFSET else PressHeadMath.WORLD_OFFSET

    /** 压头下方 2 格的传送带格（原版：压机悬在传送带上方 2 格）。 */
    private fun beltUnder(block: Block): Boolean =
        com.linmumua.mucreate.machine.logistics.LogisticsStore.beltAt(
            com.linmumua.mucreate.machine.logistics.BPos(block.world.name, block.x, block.y - 2, block.z),
        ) != null

    /** 下方是否有能压的东西（置物台 / 容器 / 传送带物品 / 落地的掉落物）。 */
    private fun pressHasWork(block: Block): Boolean {
        val world = block.world
        for (dy in 1..MachineReach.MAX_DEPTH) {
            if (!com.linmumua.mucreate.machine.logistics.LogisticsModule.isDepot(world, block.x, block.y - dy, block.z)) continue
            val stack = com.linmumua.mucreate.machine.logistics.LogisticsModule.depotItem(world, block.x, block.y - dy, block.z)
            return stack != null && pressingRecipe(stack.type) != null
        }
        containerAt(block.getRelative(0, -1, 0))?.let { inv ->
            return inv.contents.any { it != null && it.amount > 0 && pressingRecipe(it.type) != null }
        }
        return pressTargetItem(block) != null
    }

    /**
     * 压头下要压的那个掉落物：正下方一格里**已落地**的（原版 `itemEntity.onGround()`，半空中下落的不压）。
     * 传送带上的物品不是实体，走 [beltPressProcessor]。
     */
    private fun pressTargetItem(block: Block): Item? =
        itemsIn(block.getRelative(0, -1, 0))
            .firstOrNull { PressRules.isPressable(it.isOnGround, onBelt = false) && pressingRecipe(it.itemStack.type) != null }

    /** 传送带压制的行程状态（按压机坐标；带回调线程与压机 tick 线程可能不同，内部原子迁移）。 */
    private val beltStrokes = BeltPressTracker<ProcessingKey>()

    /**
     * 传送带加工回调：物品所在格正上方 2 格有转动的压机、且物品有压制配方时，
     * 行程未触底 → Hold；触底 → Replace(产物 + 剩余堆叠)，每次只压 1 个；否则 Pass。
     * 在传送带起点所在区域线程同步调用，这里只读登记表与配方（纯数据），不碰压机所在格的世界数据。
     */
    internal val beltPressProcessor = com.linmumua.mucreate.machine.logistics.BeltItems.Processor { world, cell, entry ->
        val reg = registry ?: return@Processor com.linmumua.mucreate.machine.logistics.BeltStep.Pass
        val px = cell.x
        val py = cell.y + 2
        val pz = cell.z
        if (reg.gearAt(world.name, px, py, pz)?.type != GearType.MECHANICAL_PRESS) {
            return@Processor com.linmumua.mucreate.machine.logistics.BeltStep.Pass
        }
        val rpm = runCatching { reg.currentRpm(world.name, px, py, pz) }.getOrNull() ?: 0.0
        val stack = entry.stack
        val recipe = pressingRecipe(stack.type)
        val key = ProcessingKey(world.name, px, py, pz)
        // 以 50ms 为 1 tick 的墙钟：Folia 各区域没有统一的 tick 计数，墙钟在任何线程都一致
        val now = System.currentTimeMillis() / 50L
        val action = beltStrokes.step(key, now, rpm, recipe != null)
        // 带上有行程：按行程起点对齐播放压头动画（已在播放则忽略；实体读写派到压机 region）
        if (action != BeltPressTracker.Action.PASS) {
            val start = beltStrokes.strokeStart(key)
            val host = plugin
            if (start != null && host != null && !PressHeadAnimator.isAnimating(key)) {
                PressHeadAnimator.start(host, world, key, now - start, rpm, PressHeadMath.BELT_OFFSET)
            }
        }
        when (action) {
            BeltPressTracker.Action.PASS -> com.linmumua.mucreate.machine.logistics.BeltStep.Pass
            BeltPressTracker.Action.HOLD -> com.linmumua.mucreate.machine.logistics.BeltStep.Hold
            BeltPressTracker.Action.PRESS -> {
                // 保底产物构建失败 → 不扣料、放行（物品原样继续走）
                if (recipe == null || abortOnGuaranteedFailure(recipe.outputs)) {
                    com.linmumua.mucreate.machine.logistics.BeltStep.Pass
                } else {
                    val products = rollOutputs(recipe.outputs)
                    // Create convertToAndLeaveHeld：产物前进，剩余原料留在压头下继续锁定
                    com.linmumua.mucreate.machine.logistics.BeltStep.ReplaceAndHold(
                        products,
                        BeltPressTracker.heldAfterPress(stack.amount) { n -> stack.clone().apply { amount = n } },
                    )
                }
            }
        }
    }

    /** 压头触底：对下方目标生效一次（置物台 → 容器 → 掉落物 / 传送带物品，优先级同旧实现）。 */
    private fun pressOnce(block: Block, rpm: Double) {
        for (dy in 1..MachineReach.MAX_DEPTH) {
            if (pressDepot(block, dy)) return
        }
        val container = containerAt(block.getRelative(0, -1, 0))
        if (container != null) {
            processContainer(container, ::pressingRecipe)
            return
        }
        val target = pressTargetItem(block) ?: return
        pressItemEntity(target, ::pressingRecipe)
    }

    /** 压制配方：YAML 覆盖优先，再查代码内常量表。 */
    private fun pressingRecipe(material: Material): ProcessingRecipes.Recipe? =
        com.linmumua.mucreate.machine.recipe.RecipeConfig.pressing(material) ?: ProcessingRecipes.pressing(material)

    /** 粉碎配方：YAML 覆盖优先，再查常量表。 */
    internal fun crushingRecipe(material: Material): ProcessingRecipes.Recipe? =
        com.linmumua.mucreate.machine.recipe.RecipeConfig.crushing(material) ?: ProcessingRecipes.CRUSHING[material]

    /**
     * 粉碎轮真正可用的配方：先 [crushingRecipe]，再回落 [millingRecipe]。
     *
     * 原版 `CrushingWheelControllerBlockEntity.findRecipe()` 就是
     * `CRUSHING.find(...)` 失败后回落 `MILLING.find(...)`（两轮本身也能磨粉）。
     * 这里必须同样回落，否则**只有研磨配方**的物品（小麦、圆石、沙砾、骨粉、
     * 糖蔗、各种花……）掉进缝隙会被判成"无配方"，而原版的无配方分支
     * （`applyRecipe` 的 else 分支 `inventory.clear()`）是**把物品直接销毁**——
     * 玩家的小麦凭空消失，且没有任何提示。
     *
     * 回落顺序与原版一致：粉碎配方优先（同名物品两边都有时用粉碎产物）。
     * 每一级都保持"YAML 覆盖优先"，所以服主覆盖过的研磨配方也会被粉碎轮用上。
     */
    internal fun crushingWheelRecipe(material: Material): ProcessingRecipes.Recipe? =
        crushingRecipe(material) ?: millingRecipe(material)

    /** 研磨配方：YAML 覆盖优先，再查常量表。 */
    internal fun millingRecipe(material: Material): ProcessingRecipes.Recipe? =
        com.linmumua.mucreate.machine.recipe.RecipeConfig.milling(material) ?: ProcessingRecipes.MILLING[material]

    /**
     * 压置物台上的整组物品（Create 的 `applyRecipeOn` 对整组生效）。
     *
     * 只在压头触底那一刻调用（节奏由 [PressRules] 决定）。
     *
     * @return true 表示该深度有置物台（无论是否压成功），调用方不再看更下层
     */
    private fun pressDepot(block: Block, dy: Int): Boolean {
        val world = block.world
        val x = block.x
        val y = block.y - dy
        val z = block.z
        if (!com.linmumua.mucreate.machine.logistics.LogisticsModule.isDepot(world, x, y, z)) return false
        val stack = com.linmumua.mucreate.machine.logistics.LogisticsModule.depotItem(world, x, y, z)
        val recipe = stack?.let { pressingRecipe(it.type) }
        if (stack == null || recipe == null) return true

        // 保底产物构建失败 → 不产出、不扣置物台上的原料（保持原样，等资源就绪）
        if (abortOnGuaranteedFailure(recipe.outputs)) return true

        val products = ArrayList<ItemStack>()
        repeat(stack.amount) { products += rollOutputs(recipe.outputs) }
        // 按"同种物品"合并数量再按堆叠上限拆堆（数量守恒），代表物取首次出现的那一份
        val samples = ArrayList<ItemStack>()
        val counts = products.map { p ->
            val sample = samples.firstOrNull { it.isSimilar(p) } ?: p.clone().also { samples += it }
            sample to p.amount
        }
        val merged = MachineReach.mergeCounts(counts) { it.maxStackSize }
            .map { (sample, n) -> sample.clone().apply { amount = n } }
        com.linmumua.mucreate.machine.logistics.LogisticsModule.setDepotItem(world, x, y, z, merged.firstOrNull())
        // 置物台只有一格：放不下的其余产物掉在台面上，不静默销毁
        val top = Location(world, x + 0.5, y + 1.0, z + 0.5)
        merged.drop(1).forEach { world.dropItemNaturally(top, it) }
        return true
    }

    // ---------------------------------------------------------------- 搅拌器

    /**
     * 搅拌器：对**下方**的容器 / 掉落物做多输入混合。
     *
     * 简化点：Create 的搅拌器必须配工作盆（basin）且多数配方要流体。
     * 本项目既无 basin 方块也无流体系统，所以退化为"下方容器 / 下方掉落物"，
     * 配方表也只保留纯固体的几条（见 [ProcessingRecipes.MIXING]）。
     */
    private fun runMixer(block: Block, rpm: Double) {
        // 正下方 1~2 格有工作盆 → 走盆的搅拌配方（machine/basin）
        if (com.linmumua.mucreate.machine.basin.BasinMachines.runBasin(
                block, com.linmumua.mucreate.machine.basin.BasinRecipes.Kind.MIXING, rpm)) return
        val below = block.getRelative(0, -1, 0)
        val key = ProcessingKey(block.world.name, block.x, block.y, block.z)

        val container = containerAt(below)
        if (container != null) {
            mixInContainer(key, container, rpm)
            return
        }
        mixGroundItems(key, block, rpm)
    }

    private fun mixInContainer(key: ProcessingKey, inventory: Inventory, rpm: Double) {
        val available = HashMap<Material, Int>()
        inventory.contents.forEach { stack ->
            if (stack != null && stack.amount > 0) {
                available[stack.type] = (available[stack.type] ?: 0) + stack.amount
            }
        }
        val recipe = com.linmumua.mucreate.machine.recipe.RecipeConfig.mixing(available)
        if (recipe == null) {
            ProcessingProgressStore.clear(key)
            return
        }
        val duration = ProcessingSpeed.durationTicks(recipe.durationTicks, rpm) ?: return
        val done = ProcessingProgressStore.advance(
            key, signatureOf(recipe.inputs), PERIOD_TICKS.toInt(), duration,
        )
        if (!done) return

        // 保底产物构建失败 → 不扣容器原料、不产出
        if (abortOnGuaranteedFailure(recipe.outputs)) return

        val products = rollOutputs(recipe.outputs)
        recipe.inputs.forEach { (material, need) ->
            inventory.removeItem(ItemStack(material, need))
        }
        products.forEach { product ->
            // 容器塞不下的部分掉在容器上方，不静默销毁
            inventory.addItem(product).values.forEach { leftover ->
                inventory.location?.let { loc ->
                    loc.world?.dropItemNaturally(loc.clone().add(0.5, 1.0, 0.5), leftover)
                }
            }
        }
    }

    private fun mixGroundItems(key: ProcessingKey, below: Block, rpm: Double) {
        val items = itemsBelow(below)
        if (items.isEmpty()) {
            ProcessingProgressStore.clear(key)
            return
        }
        val available = HashMap<Material, Int>()
        items.forEach { item ->
            val stack = item.itemStack
            available[stack.type] = (available[stack.type] ?: 0) + stack.amount
        }
        val recipe = com.linmumua.mucreate.machine.recipe.RecipeConfig.mixing(available)
        if (recipe == null) {
            ProcessingProgressStore.clear(key)
            return
        }
        val duration = ProcessingSpeed.durationTicks(recipe.durationTicks, rpm) ?: return
        val done = ProcessingProgressStore.advance(
            key, signatureOf(recipe.inputs), PERIOD_TICKS.toInt(), duration,
        )
        if (!done) return

        // 保底产物构建失败 → 不扣料、不产出
        if (abortOnGuaranteedFailure(recipe.outputs)) return
        val products = rollOutputs(recipe.outputs)

        // 产物落点取第一堆原料的位置（必须在扣料 / 移除实体之前取）
        val center = items.first().location.clone()
        // 先算扣料计划：跳过失效实体、同一实体（下方两格搜索框重叠）只算一次；
        // 只有所有原料都凑齐才提交扣减，否则本周期不产出（否则"料没扣齐却产了东西"就是复制）。
        val stacks = items.map { Triple(it.itemStack.type, it.itemStack.amount, it.isValid) }
        val takes = MachineReach.planGroundDeduction(stacks, recipe.inputs)
        if (takes == null) {
            // 原料不足以凑齐配方（实体失效 / 数量不够）：不产出，保留进度语义由下次重来
            return
        }
        items.forEachIndexed { i, item ->
            val take = takes[i]
            if (take <= 0) return@forEachIndexed
            if (!item.isValid) return@forEachIndexed
            val stack = item.itemStack
            val left = stack.amount - take
            if (left <= 0) item.remove() else item.itemStack = stack.clone().apply { amount = left }
        }
        products.forEach { below.world.dropItem(center, it) }
    }

    // ---------------------------------------------------------------- 粉碎轮

    /**
     * 粉碎轮：先按几何配对（[CrushingWheelPairing]），再处理缝隙里的掉落物。
     *
     * 配对判定需要知道"中间那格是不是空的"，而那是世界数据 —— 所以这里的流程是
     * 「全局线程做候选配对（纯坐标） → 派到缝隙所在 region 线程 → 在那里确认空气并干活」。
     */
    private fun tickCrushingWheels(
        host: Plugin,
        worldName: String,
        wheels: List<Pair<AnimationAnchor, Double>>,
    ) {
        if (wheels.size < 2) return
        val world = Bukkit.getWorld(worldName) ?: return

        for (i in wheels.indices) {
            for (j in i + 1 until wheels.size) {
                val (anchorA, rpmA) = wheels[i]
                val (anchorB, rpmB) = wheels[j]
                val a = CrushingWheelPairing.Wheel(anchorA.x, anchorA.y, anchorA.z, anchorA.axis, rpmA)
                val b = CrushingWheelPairing.Wheel(anchorB.x, anchorB.y, anchorB.z, anchorB.axis, rpmB)
                // 先用"假定中间是空的"过一遍纯几何判定；真正的空气检查在 region 线程里做
                val candidate = CrushingWheelPairing.pair(a, b, middleIsEmpty = true)
                if (candidate == null) {
                    // 诊断：几何成立但没形成粉碎区，几乎只可能是某只轮拿到的转速为 0（传动未接入）
                    val geometric = CrushingWheelPairing.pair(
                        a.copy(signedRpm = 1.0), b.copy(signedRpm = 1.0), middleIsEmpty = true,
                    )
                    if (geometric != null) {
                        val gapKey = "$worldName:${geometric.crushX},${geometric.crushY},${geometric.crushZ}"
                        ProcessingLog.warnThrottled("crush-idle:$gapKey", 60_000L) {
                            plugin?.logger?.info(
                                "[processing] 粉碎轮几何成立但转速不足（$gapKey）：rpmA=$rpmA rpmB=$rpmB",
                            )
                        }
                    }
                    continue
                }

                val speed = maxOf(abs(rpmA), abs(rpmB))
                val wheelAxis = anchorA.axis
                // 全局线程先判区块加载，避免把未加载区块拉起来（理由同 dispatch）
                if (!world.isChunkLoaded(candidate.crushX shr 4, candidate.crushZ shr 4)) continue
                val location = Location(
                    world,
                    candidate.crushX + 0.5,
                    candidate.crushY + 0.5,
                    candidate.crushZ + 0.5,
                )
                RegionDispatcher.runAt(host, location) {
                    if (!world.isChunkLoaded(candidate.crushX shr 4, candidate.crushZ shr 4)) return@runAt
                    val gap = world.getBlockAt(candidate.crushX, candidate.crushY, candidate.crushZ)
                    // 条件 3c 的真实检查：缝隙必须是空的，物品才能落进去
                    if (!gap.type.isAir) return@runAt
                    // 不静默吞异常：按缝隙坐标节流告警，避免每期刷屏；
                    // 但必须连 throwable 一起打印，否则 NoClassDefFoundError 的真实 cause 会丢失。
                    try {
                        hurtEntitiesIn(gap, speed)
                        val tops = if (candidate.gapAxis == GearAxis.Y) emptyList() else listOf(
                            world.getBlockAt(anchorA.x, anchorA.y + 1, anchorA.z),
                            world.getBlockAt(anchorB.x, anchorB.y + 1, anchorB.z),
                        )
                        pullEntitiesOnTops(gap, speed, tops)
                        crushIn(
                            gap, speed, candidate.gapAxis, wheelAxis,
                            candidate.referenceRpm, tops,
                        )
                    } catch (t: Throwable) {
                        val machineKey = "$worldName:${candidate.crushX},${candidate.crushY},${candidate.crushZ}"
                        ProcessingLog.warnThrottled("crush:$machineKey", 60_000L) {
                            plugin?.logger?.log(Level.WARNING, "[processing] 粉碎轮调度异常（$machineKey）", t)
                        }
                    }
                }
            }
        }
    }

    /** 产物上的"刚从哪条缝隙吐出"标记（对应原版 `BypassCrushingWheel`）。 */
    private val BYPASS_KEY = org.bukkit.NamespacedKey("mucreate", "crush_bypass")

    /**
     * 缝隙里的生物受粉碎伤害（[CrushingWheelRules]：每周期 4 点，不随转速缩放，停转不伤）。
     *
     * 只在缝隙所在 region 线程调用；搜索框就是缝隙这一格（半边长 0.5），不跨区块。
     * Folia 下再按实体逐个确认归属，跨 region 边界的实体跳过。
     */
    private fun hurtEntitiesIn(gap: Block, rpm: Double) {
        val damage = CrushingWheelRules.damageFor(rpm)
        if (damage <= 0.0) return
        val center = gap.location.add(0.5, 0.5, 0.5)
        val entities = runCatching {
            gap.world.getNearbyEntities(center, ITEM_SEARCH_RADIUS, ITEM_SEARCH_RADIUS, ITEM_SEARCH_RADIUS)
        }.getOrDefault(emptyList())
        for (e in entities) {
            if (e !is org.bukkit.entity.LivingEntity || !e.isValid || e.isDead) continue
            if (RegionDispatcher.isFolia && !runCatching { Bukkit.isOwnedByCurrentRegion(e) }.getOrDefault(false)) continue
            val player = e as? org.bukkit.entity.Player
            val creative = player != null &&
                (player.gameMode == org.bukkit.GameMode.CREATIVE || player.gameMode == org.bukkit.GameMode.SPECTATOR)
            val peaceful = player != null && gap.world.difficulty == org.bukkit.Difficulty.PEACEFUL
            if (!CrushingWheelRules.shouldHurt(true, rpm, creative, peaceful)) continue
            // 原版把实体夹在缝隙中心：水平速度改为朝中心的拉力，避免被弹出缝隙
            val loc = e.location
            e.velocity = e.velocity
                .setX(CrushingWheelRules.centerPull(center.x - loc.x))
                .setZ(CrushingWheelRules.centerPull(center.z - loc.z))
            // 不能用 CRAMMING：Paper `collisions.allow-player-cramming-damage: false`（默认）让玩家免疫 CRAMMING，
            // 生存玩家站在缝隙里不掉血的根因就是它。GENERIC 同样在 bypasses_armor 标签里（无视护甲，同 create:crush）。
            val source = org.bukkit.damage.DamageSource.builder(org.bukkit.damage.DamageType.GENERIC).build()
            e.damage(damage, source)
            if (player != null) {
                ProcessingLog.warnThrottled("crush-hurt:${player.uniqueId}", 60_000L) {
                    plugin?.logger?.info(
                        "[processing] 粉碎轮伤害 ${player.name} ${damage}（缝隙 ${gap.x},${gap.y},${gap.z}，rpm=$rpm）",
                    )
                }
            }
        }
    }

    /**
     * 站在轮顶上的生物朝缝隙推（原版 `CrushingWheelBlock.entityInside`：轮子朝内转，把轮顶实体送进缝隙）。
     * 轮子是满格 CE 方块，不推的话玩家可以一直站在轮顶上，永远进不了缝隙。
     */
    private fun pullEntitiesOnTops(gap: Block, rpm: Double, tops: List<Block>) {
        if (!ProcessingSpeed.isWorking(rpm)) return
        val gapCenter = gap.location.add(0.5, 0.5, 0.5)
        for (top in tops) {
            val topCenter = top.location.add(0.5, 0.5, 0.5)
            if (RegionDispatcher.isFolia &&
                !runCatching { Bukkit.isOwnedByCurrentRegion(topCenter) }.getOrDefault(false)) continue
            val entities = runCatching {
                top.world.getNearbyEntities(topCenter, ITEM_SEARCH_RADIUS, ITEM_SEARCH_RADIUS, ITEM_SEARCH_RADIUS)
            }.getOrDefault(emptyList())
            for (e in entities) {
                if (e !is org.bukkit.entity.LivingEntity || !e.isValid || e.isDead) continue
                if (RegionDispatcher.isFolia && !runCatching { Bukkit.isOwnedByCurrentRegion(e) }.getOrDefault(false)) continue
                val player = e as? org.bukkit.entity.Player
                if (player != null && (player.gameMode == org.bukkit.GameMode.CREATIVE ||
                        player.gameMode == org.bukkit.GameMode.SPECTATOR)) continue
                val loc = e.location
                e.velocity = e.velocity
                    .setX(CrushingWheelRules.topPush(gapCenter.x - loc.x))
                    .setZ(CrushingWheelRules.topPush(gapCenter.z - loc.z))
            }
        }
    }

    /**
     * 粉碎缝隙里的掉落物（逆向口径见 [CrushingWheelRules]）。
     *
     * - 捕获：竖直面缝隙看缝隙列（下 1 格仍在下落的 ~ 上 [CrushingWheelRules.CAPTURE_ABOVE] 格）；
     *   水平面缝隙（两轮上下叠放）看缝隙同层、沿出口轴两侧各 [CrushingWheelRules.CAPTURE_SIDE] 格，
     *   并把这段侧面列向上看到 [CrushingWheelRules.CAPTURE_ABOVE] 格（物品从侧面落入的整段路径）。
     *   取第一个不是刚从本缝隙吐出的掉落物 —— 与原版一样**不看配方**；另把停在两只轮子顶面上的物品拉进缝隙
     *   （原版 `CrushingWheelBlock.entityInside` 会把轮顶的实体朝缝隙推）；
     * - 夹住：清速度、关重力、关拾取，物品留在缝隙中心直到处理完；
     * - 有配方：时长 [CrushingWheelRules.processTicks]，整堆每个各摇一次，朝出口吐出并打 bypass 标记；
     * - 无配方：按原版 `remainingTime = 100` 计时，到点后物品被销毁、不产出（原版 `applyRecipe` 的 else 分支）。
     */
    private fun crushIn(
        gap: Block, rpm: Double, gapAxis: GearAxis, wheelAxis: GearAxis,
        signedRpm: Double, wheelTops: List<Block>,
    ) {
        val key = ProcessingKey(gap.world.name, gap.x, gap.y, gap.z)
        val gapKey = "${gap.world.name}:${gap.x},${gap.y},${gap.z}"
        val hold = gap.location.add(0.5, 0.5, 0.5)
        fun bypassOf(item: Item) =
            item.persistentDataContainer.get(BYPASS_KEY, org.bukkit.persistence.PersistentDataType.STRING)

        // 轮顶上的物品：拉进缝隙（轮子是满格 CE 方块，物品丢偏了会停在轮顶、永远掉不进缝隙）
        for (top in wheelTops) {
            if (RegionDispatcher.isFolia &&
                !runCatching { Bukkit.isOwnedByCurrentRegion(top.location) }.getOrDefault(false)) continue
            itemsIn(top).forEach { item ->
                if (!CrushingWheelRules.shouldCapture(bypassOf(item), gapKey)) return@forEach
                if (RegionDispatcher.isFolia && !runCatching { Bukkit.isOwnedByCurrentRegion(item) }.getOrDefault(false)) return@forEach
                item.teleportAsync(hold.clone().add(0.0, 1.0, 0.0))
            }
        }

        // 捕获口径按缝隙平面分两种：
        // - 竖直面缝隙（gapAxis = X/Z）：物品从上方落下，一个周期（10 tick）能下落约 2 格，
        //   所以看整段缝隙列（同一 x/z 列，不跨区块），捕获后拉回缝隙中心并关重力夹住；
        // - 水平面缝隙（gapAxis = Y，两轮上下叠放）：上面/下面都是轮子，物品只能从侧面、
        //   沿出口轴进入。水平只认出口轴两侧各 CAPTURE_SIDE 格（不扩大到 3×3，避免吸旁边
        //   横向路过的传送带物品）；竖直看同层、上 CAPTURE_ABOVE 格、下 1 格仍在下落的。
        val candidates = if (gapAxis == GearAxis.Y) {
            val exitAxis = CrushingWheelRules.exitAxis(gapAxis, wheelAxis)
            (-CrushingWheelRules.CAPTURE_SIDE..CrushingWheelRules.CAPTURE_SIDE).flatMap { offset ->
                val ox = if (exitAxis == GearAxis.X) offset else 0
                val oz = if (exitAxis == GearAxis.Z) offset else 0
                // 从侧面落入的物品可能在缝隙同层、上一格甚至再上一格（10 tick 一个周期），
                // 整段侧面列都看；下方 1 格仍在下落的也算，已落地的不吸。
                (-1..CrushingWheelRules.CAPTURE_ABOVE).flatMap { dy ->
                    itemsIn(gap.getRelative(ox, dy, oz))
                        .filter {
                            CrushingWheelRules.inSideCaptureRange(ox, oz, exitAxis) &&
                                CrushingWheelRules.inCaptureRange(dy, it.isOnGround)
                        }
                }
            }.distinctBy { it.uniqueId }
        } else {
            (-1..CrushingWheelRules.CAPTURE_ABOVE).flatMap { dy ->
                itemsIn(gap.getRelative(0, dy, 0)).filter { CrushingWheelRules.inCaptureRange(dy, it.isOnGround) }
            }.distinctBy { it.uniqueId }
        }
        val target = candidates.firstOrNull { CrushingWheelRules.shouldCapture(bypassOf(it), gapKey) }
        if (target == null) {
            ProcessingProgressStore.clear(key)
            return
        }
        val stack = target.itemStack
        val recipe = crushingWheelRecipe(stack.type)
        val count = stack.amount
        val duration = CrushingWheelRules.processTicks(
            recipe?.durationTicks ?: CrushingWheelRules.NO_RECIPE_TICKS, rpm, count,
        ) ?: return

        // 夹住：不让物品滚出缝隙、也不让玩家半路捡走
        if (target.location.distanceSquared(hold) > 0.01) target.teleportAsync(hold)
        target.setGravity(false)
        target.velocity = org.bukkit.util.Vector(0, 0, 0)
        target.pickupDelay = maxOf(target.pickupDelay, PERIOD_TICKS.toInt() * 2)

        val signature = CrushingWheelRules.signature(target.uniqueId.toString(), stack.type.name, count)
        val done = ProcessingProgressStore.advance(key, signature, PERIOD_TICKS.toInt(), duration)
        if (!done) return

        if (recipe == null) {
            // 原版：无配方物品被粉碎销毁，不产出
            target.remove()
            return
        }
        // 保底产物构建失败 → 不扣料、不产出（原料原样留在缝隙）
        if (abortOnGuaranteedFailure(recipe.outputs)) return
        val rolled = CrushingWheelRules.rollStack(recipe.outputs, count, Math::random)
        val products = ArrayList<ItemStack>()
        for (o in rolled) {
            val one = toStack(o.copy(amount = 1)) ?: continue
            CrushingWheelRules.splitStacks(o.amount, one.maxStackSize).forEach { n ->
                products += one.clone().apply { amount = n }
            }
        }

        target.remove()
        val (dx, dy, dz) = CrushingWheelRules.outputDirection(gapAxis, wheelAxis, signedRpm)
        val out = gap.location.add(0.5 + dx * 0.8, 0.5 + dy * 0.8, 0.5 + dz * 0.8)
        val push = org.bukkit.util.Vector(dx * 0.1, dy * 0.1, dz * 0.1)
        products.forEach { product ->
            gap.world.dropItem(out, product) { item ->
                item.velocity = push
                item.persistentDataContainer.set(
                    BYPASS_KEY, org.bukkit.persistence.PersistentDataType.STRING, gapKey,
                )
            }
        }
    }

    // ---------------------------------------------------------------- 共用

    /** 压头触底时压下方容器里第一个有配方的物品（一次一个）。 */
    private fun processContainer(
        inventory: Inventory,
        lookup: (Material) -> ProcessingRecipes.Recipe?,
    ) {
        val slot = inventory.contents.withIndex().firstOrNull { (_, stack) ->
            stack != null && stack.amount > 0 && lookup(stack.type) != null
        } ?: return
        val stack = slot.value ?: return
        val recipe = lookup(stack.type) ?: return

        // 保底产物构建失败 → 不扣容器原料、不产出
        if (abortOnGuaranteedFailure(recipe.outputs)) return
        val products = rollOutputs(recipe.outputs)
        inventory.removeItem(ItemStack(stack.type, 1))
        products.forEach { product ->
            inventory.addItem(product).values.forEach { leftover ->
                inventory.location?.let { loc ->
                    loc.world?.dropItemNaturally(loc.clone().add(0.5, 1.0, 0.5), leftover)
                }
            }
        }
    }

    /**
     * 压头触底时压一个掉落物（原版世界模式 `canProcessInBulk=false`：每轮只压堆里的一个）。
     * 产物在原地生成；传送带上的产物由传送带下一轮接管继续运走。
     */
    private fun pressItemEntity(target: Item, lookup: (Material) -> ProcessingRecipes.Recipe?) {
        if (!target.isValid) return
        if (RegionDispatcher.isFolia && !runCatching { Bukkit.isOwnedByCurrentRegion(target) }.getOrDefault(false)) return
        val stack = target.itemStack
        val recipe = lookup(stack.type) ?: return

        // 保底产物构建失败 → 不扣料、不产出
        if (abortOnGuaranteedFailure(recipe.outputs)) return
        val products = rollOutputs(recipe.outputs)

        val left = stack.amount - 1
        val at = target.location.clone()
        if (left <= 0) target.remove() else target.itemStack = stack.clone().apply { amount = left }
        products.forEach { target.world.dropItem(at, it) }
    }

    /**
     * 按概率摇出一次产物。
     *
     * 概率为 1 的条目恒产出；小于 1 的条目逐份独立判定
     * （Create 的副产物就是"每份独立概率"，不是"整条配方一起中奖"）。
     */
    private fun rollOutputs(outputs: List<ProcessingRecipes.Output>): List<ItemStack> =
        ProcessingRecipes.roll(outputs, Math::random).mapNotNull { toStack(it) }

    /**
     * 保底产物（`chance=1`）构建失败时返回 true，调用方应"不扣料、不产出"。
     *
     * 业务原因见 [ProcessingRecipes.missingGuaranteed]：chance=1 的产物恒产出，
     * 若它构建失败（CE id 取不到等），机器扣了料却给不出东西，等于凭空销毁玩家物品。
     * 告警按产物 id 节流，每个配方/物品 id 只警告一次，避免每周期刷屏。
     */
    private fun abortOnGuaranteedFailure(outputs: List<ProcessingRecipes.Output>): Boolean {
        val missing = ProcessingRecipes.missingGuaranteed(outputs) { toStack(it) != null }
        if (missing.isEmpty()) return false
        missing.forEach { id ->
            ProcessingLog.warnOnce("missing-guaranteed:$id") {
                plugin?.logger?.warning(
                    "[processing] 保底产物（$id）构建失败，已跳过该配方产出且不扣输入；请检查 CE 物品定义",
                )
            }
        }
        return true
    }

    /**
     * 产物槽放不下的产物：先尝试塞进石磨正下方的容器，塞不下的部分掉在石磨上方地面。
     *
     * 这是"任何情况下不得静默销毁产物"的最后一道兜底 —— 即使没有下方容器，也一定会落地。
     */
    private fun deliverOverflow(block: Block, product: ItemStack) {
        val dropAt = Location(block.world, block.x + 0.5, block.y + 1.0, block.z + 0.5)
        val below = containerAt(block.getRelative(0, -1, 0))
        if (below == null) {
            block.world.dropItemNaturally(dropAt, product)
            return
        }
        below.addItem(product).values.forEach { leftover ->
            block.world.dropItemNaturally(dropAt, leftover)
        }
    }

    /**
     * 产物 → ItemStack。CE 产物走 `CraftEngineItems.byId(create:<id>)`（同 `OverSpeedDemolition.dropItem`）；
     * 取不到时该份跳过并打 fine 日志——拿底材 paper 冒充只会产出一张白纸。
     */
    private fun toStack(output: ProcessingRecipes.Output): ItemStack? {
        val ceId = output.ceId ?: return ItemStack(output.material, output.amount)
        val item = runCatching {
            CraftEngineItems.byId(Key.of("create", ceId))?.buildBukkitItem()
        }.getOrNull()
        if (item == null) {
            plugin?.logger?.fine("[processing] 取不到 CE 物品 create:$ceId，该份产物跳过")
            return null
        }
        item.amount = output.amount
        return item
    }

    /** 多输入配方的进度标识：输入种类与个数一变就重新计时。 */
    private fun signatureOf(inputs: Map<Material, Int>): String =
        inputs.entries.sortedBy { it.key.name }.joinToString(",") { "${it.key.name}x${it.value}" }

    /** 该方块是不是容器；是则返回它的 [Inventory]。 */
    private fun containerAt(block: Block): Inventory? {
        val state = runCatching { block.state }.getOrNull() ?: return null
        return (state as? InventoryHolder)?.inventory
    }

    /**
     * 从方块**正上方**的容器（漏斗朝下 / 箱子）里抽一件能磨的物品进输入槽。
     *
     * 这是"漏斗持续供料"的实际落地方式：CE 方块在服务端是空气，原版漏斗无法把它当
     * 容器推送，所以改成石磨主动从上方容器拉取。每次只抽一件，避免一周期搬空整箱。
     */
    private fun pullFromContainerAbove(key: ProcessingKey, block: Block) {
        val inventory = containerAt(block.getRelative(0, 1, 0)) ?: return
        val contents = inventory.contents
        for (index in contents.indices) {
            val stack = contents[index] ?: continue
            if (stack.amount <= 0 || millingRecipe(stack.type) == null) continue
            val moved = MillstoneInventoryStore.insert(key, stack)
            if (moved > 0) {
                val left = stack.amount - moved
                inventory.setItem(index, if (left <= 0) null else stack.clone().apply { amount = left })
            }
            return
        }
    }

    /**
     * 机器 [machine] 正下方 1~[MachineReach.MAX_DEPTH] 格里的掉落物（近的优先）。
     * 压机 / 搅拌器的机头朝下：物品躺在机器下方那格，而不是机器自己那格。
     */
    private fun itemsBelow(machine: Block): List<Item> =
        MachineReach.workCellYs(machine.y)
            .flatMap { y -> itemsIn(machine.world.getBlockAt(machine.x, y, machine.z)) }
            // 下方 y-1、y-2 两格的搜索框在旧半径下会重叠，同一掉落物可能被返回两次；
            // 按实体 id 去重，避免 mixGroundItems 把它当两份原料（少扣多产 = 复制）。
            .distinctBy { it.uniqueId }

    /** 石磨产物槽 → 正下方容器；放不下的部分放回产物槽。 */
    private fun pushOutputBelow(key: ProcessingKey, block: Block) {
        val inventory = containerAt(block.getRelative(0, -1, 0)) ?: return
        val output = MillstoneInventoryStore.takeOutput(key) ?: return
        inventory.addItem(output).values.forEach { MillstoneInventoryStore.offerOutput(key, it) }
    }

    /** 躺在 [block] 顶面上的掉落物（即 block 上方那一格里的）。 */
    private fun itemsOn(block: Block): List<Item> = itemsIn(block.getRelative(0, 1, 0))

    /** [block] 这一格里的掉落物（按实体 id 去重，防止同格边界的重复返回）。 */
    private fun itemsIn(block: Block): List<Item> {
        val center = block.location.add(0.5, 0.5, 0.5)
        return runCatching {
            block.world
                .getNearbyEntities(center, ITEM_SEARCH_RADIUS, ITEM_SEARCH_RADIUS, ITEM_SEARCH_RADIUS)
                .filterIsInstance<Item>()
                .filter { it.isValid && it.itemStack.amount > 0 }
                .distinctBy { it.uniqueId }
        }.getOrDefault(emptyList())
    }

    /**
     * 把 [block] 上方的掉落物吸进机器（石磨用）。
     *
     * @param insert 返回实际吸入的个数
     */
    private fun absorbItemsAbove(block: Block, insert: (ItemStack) -> Int) {
        itemsOn(block).forEach { item ->
            val stack = item.itemStack
            if (millingRecipe(stack.type) == null) return@forEach
            val moved = insert(stack)
            if (moved <= 0) return@forEach
            val left = stack.amount - moved
            if (left <= 0) item.remove() else item.itemStack = stack.clone().apply { amount = left }
        }
    }

    /** 清掉某世界的全部状态（世界卸载时调用）。 */
    fun clearWorld(world: World) {
        ProcessingProgressStore.clearWorld(world.name)
        MillstoneInventoryStore.clearWorld(world.name)
    }
}
