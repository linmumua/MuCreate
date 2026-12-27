package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.TrackerRegistry
import com.linmumua.mucreate.sail.SailCarrier
import com.linmumua.mucreate.sail.SailIdentity
import com.linmumua.mucreate.virtual.VirtualEntityHub
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.plugin.Plugin
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 风车轴承的**触发层 + 装配事务层**：什么时候重新数帆、怎么装配、怎么拆卸。
 *
 * ## 逐段主链（每一段都必须真的成功，下一段才允许写状态）
 *
 * ```
 * 触发(publish) → 结构权威(快照 or BFS) → 解析身份/物品 → 预检
 *   → 持久化完整快照（先落盘） → 按区域无掉落移除载体 → 整组 packet 帧提交
 *   → 成功才登记 renderedCells；失败按快照回滚
 * ```
 *
 * 旧实现的顺序是反的：先写 `renderedCells`，再 track。于是后端不可用或一片物品都取不到时，
 * 装配层认为"已经在渲染"，[WindmillAssembly.step] 判 IDLE，**永不重试**。
 * 现在每一段的成功/失败都有明确的返回值，只有最后一步成功才写状态。
 *
 * ## 结构权威：装配后不再是世界方块
 *
 * 装配会把帆载体**从世界里移除**（无掉落），所以下一轮 BFS 读到的是空气。
 * 若继续以方块为权威，就会得出"帆=0 ⇒ 不装配 ⇒ 拆掉渲染"，把玩家那台风车变成
 * 看不见也转不动的空架子。因此**装配成功后，权威转移到 [WindmillSnapshot]**：
 * 帆数、格集、轴向、相位都从快照读，BFS 不再覆盖它（见 [WindmillSnapshot] 的类注释）。
 *
 * ## 装配事务
 *
 * 1. **预检**：发包后端可用、轴向已知、每格都能解析出身份与展示物品、涉及区块都已加载；
 * 2. **持久化完整快照**并同步落盘（此刻世界还没动）；
 * 3. **按区域无掉落移除载体**：按区块分组派发，只有 [WindmillSailOrigin.CARRIER] 与
 *    [WindmillSailOrigin.VANILLA_BLOCK] 会被移除；**旧 CE 家具不动世界**（只藏视觉实体）；
 * 4. **整组 packet 提交**第一帧（失败即拆干净）；
 * 5. 任一步失败 → **回滚**已移除的格子，快照标记未装配，保留格记录以便下次重试。
 *
 * ## 拆卸事务
 *
 * 只在**整格对齐**的姿态恢复：每格按快照记录的 `identity + normal` 放回同一坐标；
 * 目标格被别的方块占住时**不覆盖**，也不删除快照（冲突会进日志，下一轮继续重试）。
 *
 * ## 范围（明确不做）
 *
 * 只有帆 / 帆框 / 已支持羊毛会成为帆格；不借机扩成任意方块的 contraption。
 * **旋转的展示实体不提供运动碰撞**，本层不伪造"可站人的旋转结构"。
 *
 * ## 线程（Folia）
 *
 * 本类任何方法都可以从任意线程调用：它自己不读世界，只查内存表并把真正的活
 * `RegionDispatcher.runAt` 到**轴承所在区域**；跨区部分由收集器/装配事务按区块各自派发。
 *
 * @author linmumua
 */
object WindmillFeature {

    /** 周期复核间隔（tick）。5 秒一次：兜底用，不追求即时。 */
    const val PERIOD_TICKS: Long = 100L

    /** 每轮周期复核最多重扫几台，避免一次把很多台风车同时打满。 */
    const val PERIOD_BATCH: Int = 8

    /** 找帆面时沿轴向最多穿透几格非帆方块（机壳 / 传动杆等）。 */
    const val SEED_REACH: Int = 4

    /**
     * 一次扫描超过这个时长（毫秒）就认为它已经丢了，允许重新发起。
     *
     * 为什么需要：收集是多波、跨 tick 的，回调由区域任务链驱动。若中途插件被停用
     * 或区域任务被丢弃，回调永远不来 —— 没有这个超时，该轴承的 `scanning` 会一直是 true，
     * 此后所有重扫都被它挡掉，风车永久停转且没有任何报错。
     */
    const val SCAN_STALE_MILLIS: Long = 30_000L

    /** 装配事务里"第一个失败原因"的日志前缀（用户排查时按这个搜）。 */
    private const val ASSEMBLE_TAG = "[windmill/assemble]"

    /**
     * 结构性失败后允许自动重建几次。
     *
     * 为什么需要上限：一次装配失败（后端不可用 / 物品取不到 / 实体立刻失效）如果每 5 秒
     * 复核都无条件再试，就会形成**重建风暴** —— 日志刷屏、每次还真的去建一批实体再拆掉。
     * 有上限之后，失败会收敛成一行"已停止自动重建"的诊断，玩家修好条件（重载 CE / 补资源
     * 包）或结构发生实际变化（加拆帆）时才重新获得预算。
     */
    private const val MAX_REBUILD_ATTEMPTS = 5

    @Volatile
    private var plugin: Plugin? = null

    @Volatile
    private var registry: TrackerRegistry? = null

    private var task: Any? = null

    /**
     * 一台风车轴承的运行时状态。
     *
     * @param cells 上次**成功**收集到的结构格（用于"帆变化 → 找到受影响的轴承"）
     */
    private class Bearing(val world: String, val x: Int, val y: Int, val z: Int) {
        @Volatile
        var cells: Set<WindmillStructure.Pos> = emptySet()

        /** 上次成功 remember 的帆数（null = 还没成功收集过）。 */
        @Volatile
        var lastSails: Int? = null

        /** 上次收集是否被截断（截断结果**不写缓存**，见 [publish]）。 */
        @Volatile
        var truncated: Boolean = false

        /** 正在扫：同一台不并发重扫，避免结果互相覆盖。 */
        @Volatile
        var scanning: Boolean = false

        /** 本次扫描的起始时刻（毫秒）。用于把"卡住的扫描"放行，见 [SCAN_STALE_MILLIS]。 */
        @Volatile
        var scanningSince: Long = 0L

        /**
         * 当前**正在渲染**的帆格集；`null` = 没在渲染。
         *
         * **只在装配真正成功之后才写**（见 [assembleNow]）。空 rig / 首帧失败 / 预检失败
         * 一律保持 `null`，[WindmillAssembly.step] 下一轮会再判 START —— 这是可重试的唯一途径。
         */
        @Volatile
        var renderedCells: Set<WindmillStructure.Pos>? = null

        /** 正在渲染那套的签名指纹；`null` = 没在渲染。用了重建判定（换轴/换色/换法线）。 */
        @Volatile
        var renderedSignature: String? = null

        /** 装配代数：每次重建 +1，旧代帧被包提交层拒绝。 */
        @Volatile
        var generation: Int = 0

        /**
         * 这一格帆的**身份**可能变了（换色 / 换法线 / 帆框），需要重建。
         *
         * 由帆变更事件置位（见 [notifyAt]）：换色在方块层面是"移除 + 再放置"，
         * 格集完全不变，只比格集的判定必然漏掉它。用事件驱动而不是每轮重解析，
         * 是因为重解析要跨区读家具/CE 状态，代价高且 5 秒一轮没有必要。
         */
        @Volatile
        var signatureDirty: Boolean = false

        /** "没有轴向所以不渲染"这条警告是否已经报过（周期复核每 5 秒会重试一次，不能每次都刷屏）。 */
        @Volatile
        var axisWarned: Boolean = false

        /** 装配事务正在进行：期间不再起第二次（避免两套实体/两次移除）。 */
        @Volatile
        var assembling: Boolean = false

        /** 本次装配事务的起始时刻（毫秒）。见 [tryBeginAssembling]。 */
        @Volatile
        var assemblingSince: Long = 0L

        /** 还能自动重建几次（结构真正变化时重置）。防止失败条件下形成重建风暴。 */
        @Volatile
        var rebuildBudget: Int = MAX_REBUILD_ATTEMPTS

        /** 上次判死的诊断是否已经报过（预算耗尽后不再每轮刷屏）。 */
        @Volatile
        var exhaustedWarned: Boolean = false

        /**
         * 申请开始一次装配/恢复事务。
         *
         * 为什么需要超时放行：事务是跨区域、回调驱动的。若中途区域任务被丢弃
         * （插件停用 / 区块卸载 / 线程池异常），回调永远不来，`assembling` 会一直是 `true`，
         * 此后**所有**装配都被它挡掉 —— 风车永久不装配，且没有任何报错。
         * 与 [SCAN_STALE_MILLIS] 同一口径：超过这个时长就认为上一次已经丢了，允许重来。
         */
        fun tryBeginAssembling(nowMillis: Long): Boolean {
            if (assembling && nowMillis - assemblingSince < SCAN_STALE_MILLIS) return false
            assembling = true
            assemblingSince = nowMillis
            return true
        }

        fun endAssembling() {
            assembling = false
            assemblingSince = 0L
        }

        val key: String get() = keyOf(world, x, y, z)

        fun pos(): WindmillStructure.Pos = WindmillStructure.Pos(x, y, z)
    }

    private val bearings = ConcurrentHashMap<String, Bearing>()

    /** 周期复核的轮转游标。 */
    private val roundRobin = AtomicInteger(0)

    private fun keyOf(world: String, x: Int, y: Int, z: Int): String = "$world|$x|$y|$z"

    // ------------------------------------------------------------------ 生命周期

    fun install(plugin: Plugin, registry: TrackerRegistry) {
        if (this.plugin != null) return
        this.plugin = plugin
        this.registry = registry
        // 快照是「装配态结构」的唯一权威：必须在任何一次复核之前载入
        WindmillSnapshotStore.load(plugin)
        WindmillSailRender.install(plugin)
        val r = Runnable {
            runCatching { periodic() }
                .onFailure { plugin.logger.warning("[windmill] 周期复核异常: ${it.message}") }
        }
        task = if (RegionDispatcher.isFolia) {
            // 全局调度器只用来"派发"：真正读世界都在各轴承所在区域线程上（见 scan）
            Bukkit.getGlobalRegionScheduler()
                .runAtFixedRate(plugin, { _ -> r.run() }, PERIOD_TICKS, PERIOD_TICKS)
        } else {
            Bukkit.getScheduler().runTaskTimer(plugin, r, PERIOD_TICKS, PERIOD_TICKS)
        }
        plugin.logger.info("[windmill] 风车结构收集已启动：每 $PERIOD_TICKS tick 复核一批")
    }

    fun shutdown() {
        runCatching {
            when (val t = task) {
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> t.cancel()
                is org.bukkit.scheduler.BukkitTask -> t.cancel()
            }
        }
        task = null
        // 视觉必须拆：虚拟实体不随插件停用消失，会以最后一次姿态冻在半空。
        // **方块不恢复**：装配态由快照保持，下次启用会按快照重新装配（见 WindmillSnapshot）。
        runCatching { WindmillSailRender.shutdown() }
        runCatching { WindmillSnapshotStore.saveNow() }
        bearings.clear()
        // 缓存是派生数据：停用即清空，重新启用后由周期复核 / 区块加载重建
        WindmillSails.clear()
        plugin = null
        registry = null
    }

    // ------------------------------------------------------------------ 触发点

    /** 轴承被放下（或被重新识别到）：立即重扫。任意线程可调。 */
    fun onBearingChanged(world: String, x: Int, y: Int, z: Int, reason: String) {
        val p = plugin ?: return
        val w = Bukkit.getWorld(world) ?: return
        val b = bearings.getOrPut(keyOf(world, x, y, z)) { Bearing(world, x, y, z) }
        scan(p, w, b, reason)
    }

    /**
     * 轴承被拆除：**先按快照把帆载体放回世界**，再清缓存与渲染。
     *
     * 顺序不能反：先把视觉拆掉再放回方块，中间那一瞬玩家会看到"帆凭空消失又出现"；
     * 而先放回方块、再拆视觉，玩家看到的是"风车停下、帆变回方块"，与 Create 的拆卸一致。
     */
    fun onBearingBroken(world: String, x: Int, y: Int, z: Int) {
        val gone = bearings.remove(keyOf(world, x, y, z))
        WindmillSails.forget(world, x, y, z)
        val p = plugin
        val w = Bukkit.getWorld(world)
        if (p != null && w != null) {
            val bearing = WindmillStructure.Pos(x, y, z)
            RegionDispatcher.runAt(p, Location(w, x + 0.5, y + 0.5, z + 0.5)) {
                WindmillSailRender.untrack(w, bearing)
                disassembleNow(p, w, world, x, y, z, "轴承拆除")
            }
        } else {
            w?.let { WindmillSailRender.untrack(it, WindmillStructure.Pos(x, y, z)) }
        }
        gone?.let { notifyAt(world, it.cells, WindmillStructure.Pos(x, y, z), "轴承拆除后重扫") }
    }

    /**
     * 帆被放置 / 破坏（含羊毛方块）。
     *
     * @param pos 变动的那一格（**格子坐标**，不是家具原点）
     */
    fun onSailChanged(world: String, pos: WindmillStructure.Pos, added: Boolean) {
        notifyAt(world, null, pos, if (added) "加帆" else "拆帆")
    }

    /**
     * 区块加载：**受影响**的轴承重扫。
     *
     * ## 受影响的判据不是"轴承在这一区块"
     *
     * 轴承与帆常常跨区块（一台 21 片帆的风车动辄横跨 2~4 个区块）。只匹配轴承所在区块
     * 会让"帆那块区块回载"变成**没人处理**的事件：帆的展示实体随区块卸载被回收，
     * 回载后没有任何人把它们补回来，玩家看到一台永久残缺的风车。
     *
     * 所以按 [WindmillChunkScope.touches] 判断：轴承格、已知结构格（`cells`）、
     * 正在渲染的格（`renderedCells`）任一落在该区块就算受影响。
     * 重扫本身很便宜（内存比对 + 一次发布判定，稳定时判 IDLE），
     * 而且**不会**触发重建 —— 缺成员由 [WindmillSailRender] 就地补建，相位不动。
     */
    fun onChunkLoaded(world: World, cx: Int, cz: Int) {
        val p = plugin ?: return
        val affected = bearings.values.filter { it.world == world.name && touchesChunk(it, cx, cz) }
        if (affected.isEmpty()) return
        for (b in affected) scan(p, world, b, if (inChunk(b, world, cx, cz)) "区块加载" else "帆所在区块加载")
    }

    /**
     * 区块卸载：只丢掉**轴承本身**所在区块的状态。
     *
     * 帆所在的区块卸载（轴承在别的区块）时**保留** [Bearing]：它的 `renderedCells`
     * 正是"这套结构本该有哪几片帆"的记录，丢了它，回载后只能整体重建（看得见的拆+建）。
     * 那些成员的实体由 Hub 随区块回收，[WindmillSailRender.tick] 会把它们记为**挂起**，
     * 回载后就地补建、并沿用同一套 rig 的相位。
     *
     * 为什么**保留** [WindmillSails] 里的帆数与快照：它们是"最后一次已知的正确值"。
     * 卸载期间没人能重算，清成 null 只会让风车在玩家离开视野时突然停转，
     * 或者让装配态结构失去格记录（方块已经被移除，丢了快照就找不回来）。
     */
    fun onChunkUnloaded(world: World, cx: Int, cz: Int) {
        bearings.entries.removeIf { (_, b) -> inChunk(b, world, cx, cz) }
    }

    /** 诊断输出：当前已知的轴承、帆数、转速、装配态（进服排查时看这个）。 */
    fun snapshot(): List<String> = bearings.values
        .sortedWith(compareBy({ it.world }, { it.x }, { it.y }, { it.z }))
        .map { b ->
            val cached = WindmillSails.sailCount(b.world, b.x, b.y, b.z)
            val rpm = WindmillSails.rpmOf(b.world, b.x, b.y, b.z)
            val snap = WindmillSnapshotStore.get(b.key)
            "${b.world}(${b.x},${b.y},${b.z}) 帆=${cached ?: "未收集"} " +
                "转速=${rpm?.let { "${it.toInt()} RPM" } ?: "不出力"} " +
                "格=${b.cells.size}${if (b.truncated) " [截断]" else ""}" +
                (snap?.let { " 快照=${if (it.assembled) "装配态" else "待恢复"} gen=${it.generation} 相位=${"%.1f".format(it.phase)}°" } ?: "") +
                (b.renderedCells?.let { " 渲染=${it.size} 格" } ?: " 渲染=无") +
                (b.renderedSignature?.let { " 签名=${Integer.toHexString(it.hashCode())}" } ?: "") +
                (if (b.signatureDirty) " [待重建]" else "")
        } + WindmillSailRender.describe()

    private fun inChunk(b: Bearing, world: World, cx: Int, cz: Int): Boolean =
        b.world == world.name && b.x shr 4 == cx && b.z shr 4 == cz

    /** 该轴承是否**被**这个区块影响（轴承格 / 已知结构格 / 正在渲染的格）。 */
    private fun touchesChunk(b: Bearing, cx: Int, cz: Int): Boolean =
        WindmillChunkScope.touches(
            chunkX = cx,
            chunkZ = cz,
            bearingX = b.x,
            bearingZ = b.z,
            knownCells = b.cells,
            renderedCells = b.renderedCells,
        )

    // ------------------------------------------------------------------ 通知

    /**
     * 通知"结构里含 [pos]（或含 [also] 里任一格）"的轴承重扫。
     *
     * @param also 额外要比对的格集（轴承拆除时用它找"曾经挨着这台轴承"的风车）
     */
    private fun notifyAt(world: String, also: Set<WindmillStructure.Pos>?, pos: WindmillStructure.Pos, reason: String) {
        val p = plugin ?: return
        val w = Bukkit.getWorld(world) ?: return
        val probe = WindmillTriggerRules.probe(pos)
        val hit = bearings.values.filter { b ->
            b.world == world &&
                (WindmillTriggerRules.affected(b.cells, probe) || also?.any { it in b.cells } == true)
        }
        for (b in hit) {
            // 帆的身份可能变了（换色 / 换法线）：标记需要重建，让签名真正参与判定
            b.signatureDirty = true
            scan(p, w, b, reason)
        }
    }

    // ------------------------------------------------------------------ 周期复核

    /**
     * 周期复核：轴承清单取自**锚点表**（持久化，重启后也在），轮转挑一批重扫。
     *
     * 这样即使所有事件都没触发（插件中途启用、结构被别的插件改动、帆在区块卸载时
     * 被外部改动），帆数也会在一个周期内收敛。
     */
    private fun periodic() {
        val p = plugin ?: return
        val reg = registry ?: return
        val all = reg.snapshot()
            .asSequence()
            .filter { !it.mounted }
            .filter { GearType.byModelId(it.modelId) == GearType.WINDMILL_BEARING }
            .toList()
        if (all.isEmpty()) return
        // 按锚点表补齐状态（重启后 bearings 是空的）
        for (a in all) {
            bearings.getOrPut(keyOf(a.world, a.x, a.y, a.z)) { Bearing(a.world, a.x, a.y, a.z) }
        }
        // 清掉已经不存在的（轴承被别的途径移除，没走到我们的破坏事件）
        val alive = all.mapTo(HashSet(all.size)) { keyOf(it.world, it.x, it.y, it.z) }
        val it = bearings.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key !in alive) {
                it.remove()
                WindmillSails.forget(e.value.world, e.value.x, e.value.y, e.value.z)
            }
        }
        // 轮转取一批，避免同一 tick 把很多台风车一起扫
        val start = Math.floorMod(roundRobin.getAndIncrement(), all.size)
        for (i in 0 until minOf(PERIOD_BATCH, all.size)) {
            val a = all[(start + i) % all.size]
            val world = Bukkit.getWorld(a.world) ?: continue
            if (!world.isChunkLoaded(a.x shr 4, a.z shr 4)) continue
            val b = bearings[keyOf(a.world, a.x, a.y, a.z)] ?: continue
            scan(p, world, b, "周期复核")
        }
    }

    // ------------------------------------------------------------------ 重扫

    /**
     * 派发一次重扫到**轴承所在区域**。
     *
     * 选种子要读方块，所以整段都在区域线程里；之后 [WindmillStructureCollector.collect]
     * 再按区块分波，把跨区部分派到各自区域。
     */
    private fun scan(p: Plugin, world: World, b: Bearing, reason: String) {
        val now = System.currentTimeMillis()
        if (b.scanning && now - b.scanningSince < SCAN_STALE_MILLIS) return
        // 卡住的扫描（区域任务被丢弃 / 插件停用重启）必须能放行，
        // 否则这台轴承的 scanning 永远是 true，之后再也不重扫 —— 风车永久停转且无人知情。
        b.scanning = true
        b.scanningSince = now
        val center = Location(world, b.x + 0.5, b.y + 0.5, b.z + 0.5)
        RegionDispatcher.runAt(p, center) {
            val handled = try {
                scanOnRegion(p, world, b, reason)
            } catch (t: Throwable) {
                p.logger.warning("[windmill] 重扫 ${b.key} 失败: ${t.message}")
                false
            }
            // 异步路径（collectCandidates）自己会在全部候选跑完后复位
            if (!handled) b.scanning = false
        }
    }

    /**
     * 区域线程上的同步部分。
     *
     * ## 快照权威在这里生效
     *
     * 装配态快照存在时**不做 BFS**：世界里的帆已经被移除，BFS 只会读到空气并得出 0 帆。
     * 这与"帆被玩家拆光"在方块层面无法区分，所以权威必须是快照。
     *
     * @return true 表示已转交异步收集（[collectCandidates] 负责复位 scanning）；
     *         false 表示本次没进入异步路径，调用方立刻复位
     */
    private fun scanOnRegion(p: Plugin, world: World, b: Bearing, reason: String): Boolean {
        if (!world.isChunkLoaded(b.x shr 4, b.z shr 4)) return false

        val snapshot = WindmillSnapshotStore.get(b.key)
        if (snapshot != null) {
            // 装配态（或待恢复）：结构以快照为权威，不读方块
            publishSnapshot(b, snapshot, reason)
            return false
        }

        val axis = axisOf(b) ?: return false
        val seeds = seedCells(world, b, axis)
        if (seeds == null) {
            // 这一侧读不到（跨区 / 未加载）：现在判不了，保持旧缓存，等周期复核
            return false
        }
        if (seeds.isEmpty()) {
            // 沿轴向确实找不到帆：**这是确定的结论**，可以写 0。
            // 0 片帆 = 不装配 = 不出力，与 Create 的 notEnoughSails 一致。
            publish(b, WindmillStructureCollector.Outcome(0, 0, false, 0), reason)
            return false
        }
        collectCandidates(p, world, b, seeds, 0, null, reason)
        return true
    }

    /** 逐个候选种子收集，取最优；全部结束后发布。 */
    private fun collectCandidates(
        p: Plugin,
        world: World,
        b: Bearing,
        seeds: List<WindmillStructure.Pos>,
        index: Int,
        best: WindmillStructureCollector.Outcome?,
        reason: String,
    ) {
        if (index >= seeds.size) {
            best?.let { publish(b, it, reason) }
            b.scanning = false
            return
        }
        WindmillStructureCollector.collect(
            plugin = p,
            world = world,
            bearing = WindmillStructure.Pos(b.x, b.y, b.z),
            front = seeds[index],
        ) { outcome ->
            collectCandidates(p, world, b, seeds, index + 1, WindmillTriggerRules.better(best, outcome), reason)
        }
    }

    /**
     * 写缓存 —— **截断结果一律不写**。
     *
     * 这是本类最重要的一条规则：`truncated == true` 意味着"还有一部分结构没数到"，
     * 帆数可能偏少。写进去玩家看到的就是"我 32 片帆只有 1 RPM"，而且**永远不会自愈**
     * （周期复核每次都是同一个截断结果）。宁可让缓存停在旧值 / 保持"未收集"，
     * 也不写一个假装数全了的错数。
     */
    private fun publish(b: Bearing, outcome: WindmillStructureCollector.Outcome, reason: String) {
        b.truncated = outcome.truncated
        val logger = plugin?.logger
        if (outcome.truncated) {
            logger?.warning(
                "[windmill] ${b.key} 结构收集被截断（帆=${outcome.sails} 格=${outcome.cells} " +
                    "波=${outcome.waves}，$reason）：不写缓存，保持 ${b.lastSails ?: "未收集"}",
            )
            return
        }
        val changed = b.lastSails != outcome.sails
        val cellsChanged = b.cells != outcome.cellSet
        b.lastSails = outcome.sails
        WindmillSails.remember(b.world, b.x, b.y, b.z, outcome.sails)
        // 格集只在成功时更新：截断时的格集残缺，拿它做匹配会漏
        b.cells = outcome.cellSet
        if (cellsChanged) {
            // 结构真的变了（玩家加拆帆 / 换轴）：重新给足自动重建预算
            b.rebuildBudget = MAX_REBUILD_ATTEMPTS
            b.exhaustedWarned = false
        }
        val rpm = if (WindmillSpeed.isAssembled(outcome.sails)) WindmillSpeed.rpmOf(outcome.sails) else null
        val line = "[windmill] ${b.key} $reason → 帆=${outcome.sails} 格=${outcome.cells} 波=${outcome.waves} " +
            "转速=${rpm?.let { "$it RPM" } ?: "不出力（未满 ${WindmillSpeed.MINIMUM_SAILS} 片）"}"
        // 帆数没变时降成 FINE：周期复核每 5 秒跑一次，INFO 会刷满控制台
        if (changed) logger?.info(line) else logger?.fine(line)
        // **帆数变了必须重算传动网**：转速是在 recomputeGearNetwork 里从 WindmillSails 读出来的，
        // 只写缓存不重算，玩家看到的就是"加了帆但转速没变"。
        if (changed) recompute(b)
        // 装配 / 拆卸 / 重建：与上面同一批时机（每次成功收集之后），不另造一套触发。
        syncRender(b, outcome.sails, outcome.cellSet, reason)
    }

    /**
     * 从**快照**发布（装配态结构）。
     *
     * 快照是权威：帆数、格集、轴向、相位都以它为准。这里只把结论同步给缓存与渲染判定，
     * 不重新读方块 —— 那正是"空气误判 0 帆"的来源。
     */
    private fun publishSnapshot(b: Bearing, snapshot: WindmillSnapshot, reason: String) {
        b.truncated = false
        val changed = b.lastSails != snapshot.sails
        b.lastSails = snapshot.sails
        WindmillSails.remember(b.world, b.x, b.y, b.z, snapshot.sails)
        b.cells = snapshot.cellSet
        if (changed) {
            plugin?.logger?.info(
                "[windmill] ${b.key} $reason → 以装配快照为权威：帆=${snapshot.sails} 格=${snapshot.cells.size} " +
                    "gen=${snapshot.generation} 相位=${"%.1f".format(snapshot.phase)}°",
            )
            recompute(b)
        }
        syncRender(b, snapshot.sails, snapshot.cellSet, reason)
    }

    // ------------------------------------------------------------------ 装配与渲染

    /**
     * 按本次结构结论同步渲染：该起就起、该拆就拆、结构没变就什么都不做。
     *
     * 判定本身是纯函数（[WindmillAssembly.step]），这里只负责派发与**成功后写状态**。
     */
    private fun syncRender(
        b: Bearing,
        sails: Int,
        cells: Set<WindmillStructure.Pos>,
        reason: String,
    ) {
        val p = plugin ?: return
        val world = Bukkit.getWorld(b.world) ?: return
        val snapshot = WindmillSnapshotStore.get(b.key)
        val bearing = b.pos()

        // 快照标记"待恢复"（上次拆卸/回滚没做完）：先按它把方块放回去。
        // 这一步必须在 step() 之前：待恢复状态下 step() 会判 IDLE（帆数够、也没在渲染），
        // 于是恢复流程永远不会被触发，那些格子就永远悬在"方块已移除、快照还在"的中间态。
        if (snapshot != null && !snapshot.assembled && b.renderedCells == null) {
            if (!b.tryBeginAssembling(System.currentTimeMillis())) return
            p.logger.info("[windmill] ${b.key} 检测到待恢复快照，继续按格恢复（$reason）")
            disassembleNow(p, world, b.world, b.x, b.y, b.z, reason) { b.endAssembling() }
            return
        }

        // 渲染层自己判死了（整组帧连续失败 / 成员补不回来）：必须拆掉重来，
        // 否则永远停在那套坏实体上
        val broken = b.renderedCells != null && WindmillSailRender.isBroken(b.world, b.x, b.y, b.z)
        if (broken) {
            // **实时相位必须在 untrack 之前接下来**：判死路径同样要重建，
            // 不接的话会退到快照里的旧相位（上次装配时写的），转了很久的风车可见地跳回去
            inheritLivePhase(b)
            p.logger.warning("[windmill] ${b.key} 渲染已判死，拆除后重建（$reason）")
            b.renderedCells = null
            b.renderedSignature = null
            WindmillSailRender.untrack(world, bearing)
        }

        val step = WindmillAssembly.step(
            sails = sails,
            renderedCells = b.renderedCells,
            cells = cells,
            motionAssembled = snapshot?.assembled ?: true,
            signatureChanged = b.signatureDirty,
        )
        if (step == WindmillAssembly.Step.IDLE) return
        when (step) {
            WindmillAssembly.Step.STOP -> {
                b.renderedCells = null
                b.renderedSignature = null
                // 方块必须先按快照放回，再拆视觉：反过来的话中间那一瞬帆会凭空消失
                disassembleNow(p, world, b.world, b.x, b.y, b.z, reason) {
                    WindmillSailRender.untrack(world, bearing)
                }
            }
            WindmillAssembly.Step.START, WindmillAssembly.Step.REBUILD -> {
                if (b.rebuildBudget <= 0) {
                    // 预算耗尽：**不**每秒重试，只留一行可执行的诊断。
                    // 玩家修好条件（重载 CE / 补资源包）后加拆一片帆即可重新获得预算。
                    if (!b.exhaustedWarned) {
                        b.exhaustedWarned = true
                        p.logger.warning(
                            "[windmill] ${b.key} 已连续 ${MAX_REBUILD_ATTEMPTS} 次装配失败，暂停自动重试（$reason）。" +
                                "代码未改动时不重复刷屏；请按上面的 $ASSEMBLE_TAG 日志修复条件，或改动结构（加/拆一片帆）以重新尝试",
                        )
                    }
                    return
                }
                if (!b.tryBeginAssembling(System.currentTimeMillis())) return
                if (step == WindmillAssembly.Step.REBUILD) {
                    // 诊断必须能区分两类重建：格集变了（加拆帆）还是身份变了（换色/换法线）。
                    // 两者在日志里长得一样的话，"我换了颜色还是不刷新"根本没法排查。
                    val cellChanged = b.renderedCells != cells
                    p.logger.info(
                        "[windmill] ${b.key} 重建原因：${if (cellChanged) "帆格集变了" else "帆身份变了（换色/换法线）"}" +
                            "（旧签名=${b.renderedSignature?.let { Integer.toHexString(it.hashCode()) } ?: "无"}，" +
                            "待重建=${b.signatureDirty}）",
                    )
                }
                b.renderedCells = null
                b.renderedSignature = null
                // **实时相位必须在 untrack 之前接下来**：`untrack` 只删实体、不保存相位，
                // 而快照里的 `phase` 是上次装配时写下的（运行期不刷新）。不在这里接一次，
                // 重建就会回到上次装配的角度 —— 转了很久的风车会看得见地跳回去。
                // 接进快照后，`commitAssembly` 那句"旧快照 / 当前渲染"的取值就真的是当前相位。
                inheritLivePhase(b)
                // 先拆旧的：REBUILD 时帆格/身份变了，旧实体按旧格集摆，不拆就会叠在一起
                WindmillSailRender.untrack(world, bearing)
                val generation = if (step == WindmillAssembly.Step.REBUILD) b.generation + 1 else b.generation
                assembleNow(p, world, b, cells, generation, reason)
            }
            WindmillAssembly.Step.IDLE -> Unit
        }
    }

    /**
     * 把**当前正在渲染**那套的实时相位写回快照（重建/判死之前必须调，且必须在 untrack 之前）。
     *
     * 快照的 `phase` 只在装配事务里写，运行期不刷新，所以它是"上次装配时的角度"；
     * 真正代表玩家屏幕上那一幕的是 [WindmillSailRender.phaseOf]。两条入口（身份/格集变化
     * 的 REBUILD、渲染层自判死）都会重建，都必须先接一次，否则会看得见地跳回旧角。
     *
     * 没有在渲染（`phaseOf == null`）时**什么都不写**：此时快照里的值就是唯一已知角度。
     */
    private fun inheritLivePhase(b: Bearing) {
        val live = WindmillSailRender.phaseOf(b.world, b.x, b.y, b.z) ?: return
        val stored = WindmillSnapshotStore.get(b.key) ?: return
        if (stored.phase == live) return
        WindmillSnapshotStore.put(stored.copy(phase = live))
    }

    /**
     * 装配事务（在轴承所在区域线程上投递）。
     *
     * 事务本身跨多个区域（每片帆可能在别的 region），所以进入后先按区块解析
     * 身份与物品，全部回来后回到轴承区域做预检 → 快照 → 移除 → 提交。
     */
    private fun assembleNow(
        p: Plugin,
        world: World,
        b: Bearing,
        cells: Set<WindmillStructure.Pos>,
        generation: Int,
        reason: String,
    ) {
        val finish = { ok: Boolean ->
            b.endAssembling()
            if (ok) {
                b.rebuildBudget = MAX_REBUILD_ATTEMPTS
                b.exhaustedWarned = false
            } else {
                // 失败不写 renderedCells：下一轮 publish 会再判 START，这是唯一的重试途径。
                // 但重试次数有上限（见 MAX_REBUILD_ATTEMPTS），否则失败条件会变成重建风暴。
                b.renderedCells = null
                b.renderedSignature = null
                if (b.rebuildBudget > 0) b.rebuildBudget--
            }
        }
        val axis = axisOf(b)
        if (axis == null) {
            // 没有轴向就转不起来（轴就是旋转轴，缺了只能瞎猜一个）。宁可不起，也不乱转。
            if (!b.axisWarned) {
                b.axisWarned = true
                p.logger.warning(
                    "[windmill] ${b.key} 帆数已达装配门槛（${WindmillSpeed.MINIMUM_SAILS} 片），" +
                        "但锚点表里没有这台轴承的轴向，无法装配；会在后续复核中继续重试",
                )
            }
            finish(false)
            return
        }
        b.axisWarned = false

        // 预检 1：发包后端
        if (!VirtualEntityHub.isAvailable()) {
            p.logger.warning(
                "$ASSEMBLE_TAG ${b.key} 预检失败：发包后端不可用（${VirtualEntityHub.unavailableReason ?: "未知"}）；" +
                    "不装配、不扣物品、不动世界，稍后重试",
            )
            finish(false)
            return
        }

        // 预检 2：落点 —— 所有帆格所在区块必须已加载（否则建不了实体也读不到身份）
        val chunks = cells.groupBy { it.chunkX() to it.chunkZ() }
        val notLoaded = chunks.keys.filter { (cx, cz) -> !world.isChunkLoaded(cx, cz) }
        if (notLoaded.isNotEmpty()) {
            p.logger.warning("$ASSEMBLE_TAG ${b.key} 预检失败：${notLoaded.size} 个区块未加载，暂不装配")
            finish(false)
            return
        }

        val pending = AtomicInteger(chunks.size)
        val plans = ConcurrentHashMap<WindmillStructure.Pos, WindmillSailRender.CellPlan>()
        val failures = ConcurrentHashMap<WindmillStructure.Pos, String>()
        val returned = AtomicBoolean(false)

        for ((chunk, group) in chunks) {
            val (cx, cz) = chunk
            val at = Location(world, cx * 16 + 8.0, b.y + 0.5, cz * 16 + 8.0)
            RegionDispatcher.runAt(p, at) {
                val index = runCatching { WindmillFurniture.indexChunk(world, cx, cz) }.getOrElse { emptyMap() }
                for (cell in group) {
                    val resolved = runCatching { WindmillSailResolver.resolve(world, cell, index) }.getOrNull()
                    if (resolved == null) {
                        failures[cell] = "身份解析失败（不是帆 / CE 读不到）"
                        continue
                    }
                    val item = resolved.item
                    if (item == null || item.type.isAir) {
                        failures[cell] = "展示物品取不到（${resolved.identity.modelId}）"
                        continue
                    }
                    plans[cell] = WindmillSailRender.CellPlan(
                        identity = resolved.identity,
                        pose = WindmillSailResolver.poseOf(world, cell, resolved.identity),
                        item = item,
                    )
                }
                if (pending.decrementAndGet() != 0) return@runAt
                if (!returned.compareAndSet(false, true)) return@runAt
                if (!p.isEnabled) {
                    finish(false)
                    return@runAt
                }
                // 回到轴承所在区域做剩余的预检与事务
                RegionDispatcher.runAt(p, Location(world, b.x + 0.5, b.y + 0.5, b.z + 0.5)) {
                    if (failures.isNotEmpty()) {
                        p.logger.warning(
                            "$ASSEMBLE_TAG ${b.key} 预检失败：${failures.size}/${cells.size} 片帆无法渲染，暂不装配。" +
                                "首个原因：${failures.entries.first().let { "${it.key.x},${it.key.y},${it.key.z} → ${it.value}" }}",
                        )
                        finish(false)
                        return@runAt
                    }
                    val ordered = cells.sortedWith(compareBy({ it.x }, { it.y }, { it.z }))
                        .mapNotNull { plans[it] }
                    if (ordered.size != cells.size) {
                        p.logger.warning("$ASSEMBLE_TAG ${b.key} 预检失败：装配计划缺片（${ordered.size}/${cells.size}）")
                        finish(false)
                        return@runAt
                    }
                    commitAssembly(p, world, b, axis, generation, ordered, reason, finish)
                }
            }
        }
    }

    /**
     * 装配事务主体：**先落盘快照，再动世界**。
     *
     * 顺序（每一步失败都必须能回到上一步）：
     * 1. 写快照 + 同步落盘；
     * 2. 按区域无掉落移除载体（只动 CARRIER / VANILLA_BLOCK）；
     * 3. 整组 packet 首帧提交；
     * 4. 成功才写 `renderedCells` / 签名 / 代数。
     */
    private fun commitAssembly(
        p: Plugin,
        world: World,
        b: Bearing,
        axis: GearAxis,
        generation: Int,
        plans: List<WindmillSailRender.CellPlan>,
        reason: String,
        finish: (Boolean) -> Unit,
    ) {
        val bearing = b.pos()
        val identities = plans.map { it.identity }
        val snapshot = WindmillSnapshot(
            world = b.world,
            x = b.x,
            y = b.y,
            z = b.z,
            axis = axis,
            generation = generation,
            sails = identities.size,
            // 相位：**实时渲染优先**（唯一代表玩家此刻所见的角度），其次快照，最后 0。
            // 三段都是度、同一条时钟轴。实时那套在 START/REBUILD 前已经由 inheritLivePhase
            // 写进快照，这里兜的是"两条路都拿不到"的极端情况。
            phase = WindmillSailRender.phaseOf(b.world, b.x, b.y, b.z)
                ?: WindmillSnapshotStore.get(b.key)?.phase
                ?: 0.0,
            assembled = true,
            cells = identities,
        )
        // 1) 先落盘：崩服后还能按快照把方块放回去
        WindmillSnapshotStore.put(snapshot)
        WindmillSnapshotStore.saveNow()

        // 2) 按区域无掉落移除载体
        removeCarriers(p, world, identities) { removed, failure ->
            if (failure != null) {
                // 移除失败就**停止，不进入首帧**：此时世界已经处于"一部分载体没了、
                // 一部分还在、个别格可能被换成了别的方块"的状态，继续提交首帧等于
                // 在中间态上宣称装配成功。
                //
                // 回滚目标是**全部可动格**而不是"成功清单"：`RemoveResult.Failed` 明确写着
                // "世界可能已被部分改动"，只恢复成功清单会漏掉那些格。
                // （恢复本身不会覆盖被占的格子，见 restoreOne。）
                val shouldRestore = identities.count { it.worldMutable }
                p.logger.warning(
                    "$ASSEMBLE_TAG ${b.key} 移除载体失败：$failure；停止装配（本次已移除 ${removed.size} 格），" +
                        "按快照回滚全部 $shouldRestore 格",
                )
                restoreCarriers(p, world, identities) { restored ->
                    if (restored.size != shouldRestore) {
                        p.logger.warning(
                            "$ASSEMBLE_TAG ${b.key} 回滚不完整：${restored.size}/$shouldRestore 格已放回。" +
                                "快照保留（下次复核会继续按它恢复），被占用的格子不会被覆盖",
                        )
                    }
                    WindmillSnapshotStore.put(snapshot.withAssembled(false))
                    WindmillSnapshotStore.saveNow()
                    finish(false)
                }
                return@removeCarriers
            }
            // 3) 整组 packet 首帧提交
            val signature = WindmillRenderSignature.of(axis, generation, identities)
            val result = WindmillSailRender.track(
                plugin = p,
                world = world,
                bearing = bearing,
                center = WindmillRigidBody.Vec3(b.x + 0.5, b.y + 0.5, b.z + 0.5),
                axis = axis,
                signature = signature,
                startDegrees = snapshot.phase,
                plans = plans,
            )
            when (result) {
                is WindmillSailRender.TrackResult.Mounted -> {
                    // **只有真的建出实体且首帧提交成功，才登记成功**
                    b.generation = generation
                    b.renderedSignature = signature.fingerprint()
                    b.signatureDirty = false
                    b.renderedCells = identities.mapTo(HashSet(identities.size)) { it.pos }
                    val legacy = identities.count { it.origin == WindmillSailOrigin.LEGACY_FURNITURE }
                    val legacyNote = if (legacy > 0) {
                        "；其中 $legacy 片是未迁移旧 CE 家具帆（只做了逐玩家视觉隐藏，真实根未清零）"
                    } else {
                        ""
                    }
                    val rpm = WindmillSpeed.rpmOf(identities.size)
                    if (result.displays <= 0) {
                        // 结构已登记，但**一片成员都还没就位**（典型：帆所在区块刚回载，
                        // 展示实体被 Hub 随区块回收）。这不是失败、也不是"装配成功实体=0"，
                        // 而是"等就地补建"——措辞必须如实，否则看日志的人会以为渲染坏了。
                        p.logger.info(
                            "$ASSEMBLE_TAG ${b.key} 结构已登记、**成员待补建**（$reason）：" +
                                "帆=${identities.size} 已就位=0 轴向=$axis gen=$generation " +
                                "转速=$rpm RPM；缺的成员由 tick 就地补建（区块回载），相位不动" + legacyNote,
                        )
                    } else {
                        p.logger.info(
                            "$ASSEMBLE_TAG ${b.key} 装配成功（$reason）：帆=${identities.size} 实体=${result.displays} " +
                                "轴向=$axis gen=$generation 转速=$rpm RPM " +
                                "（$rpm RPM ⇒ ${"%.1f".format(revolutionSeconds(identities.size))} 秒一圈）" +
                                legacyNote,
                        )
                    }
                    finish(true)
                }
                is WindmillSailRender.TrackResult.Failed -> {
                    p.logger.warning("$ASSEMBLE_TAG ${b.key} 首帧提交失败：${result.reason}；按快照回滚载体")
                    restoreCarriers(p, world, identities) { restored ->
                        if (restored.size != identities.count { it.worldMutable }) {
                            p.logger.warning(
                                "$ASSEMBLE_TAG ${b.key} 回滚不完整：${restored.size}/" +
                                    "${identities.count { it.worldMutable }} 格已放回，快照保留待下次恢复",
                            )
                        }
                        WindmillSnapshotStore.put(snapshot.withAssembled(false))
                        WindmillSnapshotStore.saveNow()
                        finish(false)
                    }
                }
            }
        }
    }

    /** 该帆数下转一圈需要几秒（诊断用，用户验收就是拿它比 30 秒）。 */
    fun revolutionSeconds(sails: Int): Double {
        val rpm = WindmillSpeed.rpmOf(sails).toDouble()
        if (rpm <= 0.0) return Double.POSITIVE_INFINITY
        return 60.0 / rpm
    }

    /**
     * 按区域**无掉落**移除可动帆格。
     *
     * - 只有 [WindmillSailIdentity.worldMutable] 为真的格会动世界；
     * - 旧 CE 家具**不在这里移除**（只藏视觉实体，见 [WindmillSailRender]）：
     *   它的所有权凭证是精确 UUID，但"删掉一件家具再重放"不是本插件该做的破坏性操作；
     * - 已经被移除过的格（空气 / 已不是帆）视为"已是目标态"，不报错（幂等，重试安全）。
     */
    private fun removeCarriers(
        p: Plugin,
        world: World,
        identities: List<WindmillSailIdentity>,
        done: (removed: List<WindmillSailIdentity>, failure: String?) -> Unit,
    ) {
        val movable = worldMutableCells(identities)
        if (movable.isEmpty()) {
            done(emptyList(), null)
            return
        }
        val groups = movable.groupBy { it.pos.chunkX() to it.pos.chunkZ() }
        val pending = AtomicInteger(groups.size)
        val removed = java.util.Collections.synchronizedList(ArrayList<WindmillSailIdentity>())
        val failure = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val finished = AtomicBoolean(false)
        for ((chunk, group) in groups) {
            val (cx, cz) = chunk
            val at = Location(world, cx * 16 + 8.0, group.first().pos.y + 0.5, cz * 16 + 8.0)
            RegionDispatcher.runAt(p, at) {
                for (identity in group) {
                    if (failure.get() != null) continue
                    val pos = identity.pos
                    val res = removeOne(world, identity)
                    if (res != null) {
                        failure.compareAndSet(null, "${pos.x},${pos.y},${pos.z} → $res")
                    } else {
                        removed += identity
                    }
                }
                if (pending.decrementAndGet() != 0) return@runAt
                if (!finished.compareAndSet(false, true)) return@runAt
                done(removed.toList(), failure.get())
            }
        }
    }

    /**
     * 移除一格的可动载体。
     *
     * @return `null` = 已是目标态或移除成功；非 null = 失败原因
     */
    private fun removeOne(world: World, identity: WindmillSailIdentity): String? {
        val pos = identity.pos
        val block = runCatching { world.getBlockAt(pos.x, pos.y, pos.z) }.getOrNull() ?: return "读不到方块"
        if (block.type.isAir) return null // 幂等：已经移除过
        return when (identity.origin) {
            WindmillSailOrigin.CARRIER -> when (val r = SailCarrier.remove(world, pos.x, pos.y, pos.z, dropItem = false)) {
                is SailCarrier.RemoveResult.Removed -> null
                // 预检时这格就不是帆（被玩家拆了 / 迁移中途）：视为已达成目标态
                SailCarrier.RemoveResult.NotSail -> null
                // **拆除没有确认成功，且世界可能已被部分改动** —— 必须按失败处理：
                // 继续装配会在"方块可能是旧的、也可能已被换成别的方块"的状态上提交首帧，
                // 玩家看到的是半台结构 + 说不清归属的方块。所以整台停止并回滚。
                is SailCarrier.RemoveResult.Failed ->
                    "CE 拆除未确认成功：${r.reason}（世界可能已被部分改动）"
                SailCarrier.RemoveResult.WrongThread -> "不在该格所属区域线程"
            }
            WindmillSailOrigin.VANILLA_BLOCK -> {
                val ok = runCatching { block.type = org.bukkit.Material.AIR }.isSuccess
                if (ok) null else "设置空气失败"
            }
            // 旧家具永远不会进到"可动"列表，这里防御性返回
            WindmillSailOrigin.LEGACY_FURNITURE -> "旧 CE 家具不属于可移除载体"
        }
    }

    /**
     * 按快照恢复（回滚 / 拆卸共用）：每格按记录的 `identity + normal` 放回同一坐标。
     *
     * **占位冲突不覆盖**：目标格被别的东西占住时跳过并记日志，快照保留（不丢格记录）。
     */
    private fun restoreCarriers(
        p: Plugin,
        world: World,
        identities: List<WindmillSailIdentity>,
        done: (restored: List<WindmillSailIdentity>) -> Unit,
    ) {
        val movable = worldMutableCells(identities)
        if (movable.isEmpty()) {
            done(emptyList())
            return
        }
        val groups = movable.groupBy { it.pos.chunkX() to it.pos.chunkZ() }
        val pending = AtomicInteger(groups.size)
        val restored = java.util.Collections.synchronizedList(ArrayList<WindmillSailIdentity>())
        val finished = AtomicBoolean(false)
        for ((chunk, group) in groups) {
            val (cx, cz) = chunk
            val at = Location(world, cx * 16 + 8.0, group.first().pos.y + 0.5, cz * 16 + 8.0)
            RegionDispatcher.runAt(p, at) {
                for (identity in group) {
                    if (restoreOne(p, world, identity)) restored += identity
                }
                if (pending.decrementAndGet() != 0) return@runAt
                if (!finished.compareAndSet(false, true)) return@runAt
                done(restored.toList())
            }
        }
    }

    /**
     * 原地放回一格（**整格对齐**：坐标、身份、法线全部来自快照，不做任何近似）。
     *
     * @return 是否真的放回
     */
    private fun restoreOne(p: Plugin, world: World, identity: WindmillSailIdentity): Boolean {
        val pos = identity.pos
        val block = runCatching { world.getBlockAt(pos.x, pos.y, pos.z) }.getOrNull() ?: return false
        return when (identity.origin) {
            WindmillSailOrigin.CARRIER -> {
                val normal = identity.normal ?: run {
                    p.logger.warning(
                        "$ASSEMBLE_TAG 恢复 ${pos.x},${pos.y},${pos.z} 失败：快照里没有 normal（六态载体必须有法线）",
                    )
                    return false
                }
                val sailIdentity = SailIdentity.fromCeId(identity.modelId) ?: run {
                    p.logger.warning("$ASSEMBLE_TAG 恢复 ${pos.x},${pos.y},${pos.z} 失败：${identity.modelId} 不是帆身份")
                    return false
                }
                when (val r = SailCarrier.place(world, pos.x, pos.y, pos.z, sailIdentity, normal)) {
                    is SailCarrier.PlaceResult.Placed -> true
                    SailCarrier.PlaceResult.Occupied -> {
                        // 不覆盖：占位冲突必须保留快照，让下一轮再试
                        p.logger.warning(
                            "$ASSEMBLE_TAG 恢复 ${pos.x},${pos.y},${pos.z} 跳过：该格被 ${block.type} 占用，" +
                                "不覆盖原方块，快照保留",
                        )
                        false
                    }
                    else -> {
                        p.logger.warning(
                            "$ASSEMBLE_TAG 恢复 ${pos.x},${pos.y},${pos.z} 失败：CE 放置被拒（${r::class.simpleName}）",
                        )
                        false
                    }
                }
            }
            WindmillSailOrigin.VANILLA_BLOCK -> {
                if (!block.type.isAir && !runCatching { block.isReplaceable }.getOrDefault(false)) {
                    p.logger.warning(
                        "$ASSEMBLE_TAG 恢复 ${pos.x},${pos.y},${pos.z} 跳过：该格被 ${block.type} 占用，" +
                            "不覆盖原方块，快照保留",
                    )
                    return false
                }
                val material = runCatching { org.bukkit.Material.matchMaterial(identity.modelId) }.getOrNull()
                if (material == null) {
                    p.logger.warning("$ASSEMBLE_TAG 恢复 ${pos.x},${pos.y},${pos.z} 失败：${identity.modelId} 不是有效方块")
                    return false
                }
                runCatching { block.type = material }.isSuccess
            }
            // 旧家具没被动过世界，无需恢复
            WindmillSailOrigin.LEGACY_FURNITURE -> true
        }
    }

    /**
     * 拆卸事务：按快照逐格恢复，**全部恢复成功才删快照**。
     *
     * @param afterRestored 恢复流程跑完之后执行（用来拆视觉：先放回方块，再移除展示实体）
     */
    private fun disassembleNow(
        p: Plugin,
        world: World,
        worldName: String,
        x: Int,
        y: Int,
        z: Int,
        reason: String,
        afterRestored: () -> Unit = {},
    ) {
        val key = keyOf(worldName, x, y, z)
        val snapshot = WindmillSnapshotStore.get(key)
        if (snapshot == null) {
            afterRestored()
            return
        }
        restoreCarriers(p, world, snapshot.cells) { restored ->
            val want = snapshot.cells.count { it.worldMutable }
            if (restored.size == want) {
                WindmillSnapshotStore.remove(worldName, x, y, z)
                WindmillSnapshotStore.saveNow()
                p.logger.info(
                    "[windmill] $key 拆卸完成（$reason）：已按快照放回 $want 格帆载体，快照已清除",
                )
            } else {
                // 冲突/失败：快照必须保留，否则那些格永远回不来
                WindmillSnapshotStore.put(snapshot.withAssembled(false))
                WindmillSnapshotStore.saveNow()
                p.logger.warning(
                    "[windmill] $key 拆卸未完成（$reason）：$restored/$want 格已恢复，" +
                        "其余格被占用或放置失败；**快照保留**，下次复核继续重试",
                )
            }
            afterRestored()
        }
    }

    /** 让该轴承所在世界重算一次传动网（派到轴承区域，避免跨区写区域数据）。 */
    private fun recompute(b: Bearing) {
        val p = plugin ?: return
        val reg = registry ?: return
        val world = Bukkit.getWorld(b.world) ?: return
        RegionDispatcher.runAt(p, Location(world, b.x + 0.5, b.y + 0.5, b.z + 0.5)) {
            runCatching { reg.recomputeGearNetwork(b.world) }
                .onFailure { p.logger.warning("[windmill] 重算传动网失败 ${b.key}: ${it.message}") }
        }
    }

    // ------------------------------------------------------------------ 种子与轴向

    /**
     * 轴承的自转轴：取锚点表的 `axis`（持久化，重启后也在）。
     *
     * 为什么不从方块状态读朝向：`create:windmill_bearing` 的 CE 定义是
     * `auto_state: non_tintable_leaves`，**没有任何方向状态**；朝向只存在于本插件的锚点里。
     */
    private fun axisOf(b: Bearing): GearAxis? =
        registry?.hostAnchorAt(b.world, b.x, b.y, b.z)?.axis
            // 装配态快照里的轴是权威：锚点表被外部清掉时仍要能转
            ?: WindmillSnapshotStore.get(b.key)?.axis

    /**
     * 沿轴向两侧找帆面种子。
     *
     * ## 为什么要"穿透"
     *
     * 帆面与轴承之间常隔着一层机壳 / 传动杆（都不算帆），从正前方一格起跑会读到
     * WALL 而立刻停下 —— 数出 0 片帆。所以沿轴向最多穿透 [SEED_REACH] 格非帆方块，
     * 遇到第一片帆就用它当种子。
     *
     * ## 为什么两侧都试
     *
     * 轴承方块没有方向状态，锚点只有"轴"（X/Y/Z）而没有正反。两侧各试一次、
     * 取更好的那一侧（[WindmillTriggerRules.better]），比猜一个方向可靠。
     *
     * 线程：必须在拥有轴承区块的区域线程上调用（会读方块）。
     *
     * @return 种子列表；**null 表示有一侧读不到**（跨区 / 未加载），此时不能当作"没有帆"
     */
    private fun seedCells(world: World, b: Bearing, axis: GearAxis): List<WindmillStructure.Pos>? {
        val out = ArrayList<WindmillStructure.Pos>(2)
        val indexes = ConcurrentHashMap<Long, WindmillFurniture.Index>()
        for ((dx, dy, dz) in WindmillTriggerRules.directions(axis)) {
            for (d in 1..SEED_REACH) {
                val pos = WindmillStructure.Pos(b.x + dx * d, b.y + dy * d, b.z + dz * d)
                when (WindmillStructureCollector.readCell(world, pos, indexes)) {
                    WindmillStructure.CellKind.SAIL -> {
                        out += pos
                        break
                    }
                    // 读不到（跨区 / 未加载）：这一侧现在判不了，别当成"没有帆"
                    WindmillStructure.CellKind.UNREADABLE -> return null
                    // 空 / 非帆方块：继续穿透
                    else -> Unit
                }
            }
        }
        return out
    }
}

/**
 * 装配事务**允许动世界**的格。
 *
 * 只有"能无掉落移除 / 原样重放"的来源才在里面：
 * [WindmillSailOrigin.CARRIER]（六态载体）与 [WindmillSailOrigin.VANILLA_BLOCK]（羊毛）。
 *
 * [WindmillSailOrigin.LEGACY_FURNITURE]（旧 CE 家具）**永远不在里面**：
 * 它的所有权凭证只有 CE 家具自己的 UUID，而"删掉一件家具再重放"不是本插件该做的破坏性
 * 操作。风车对它是**只藏不拆** —— 藏的是逐玩家的客户端可见性，服务端一个字节都不改。
 *
 * 抽成纯函数是为了让"旧根零世界修改"这条能被离线用例钉住：只要有人把它改成
 * `identities.filter { true }`，"旧家具不删"立刻变红，而不是等到实机上玩家丢家具。
 */
internal fun worldMutableCells(identities: List<WindmillSailIdentity>): List<WindmillSailIdentity> =
    identities.filter { it.worldMutable }

/**
 * **区块 → 轴承**的静态归属判定（纯函数）。
 *
 * ## 为什么需要它
 *
 * 轴承与它的帆经常不在同一个区块：一台 21 片帆的风车横跨 2~4 个区块很常见。
 * 旧实现只用"轴承格在不在这个区块"来挑受影响者，于是**帆那块区块**卸载/回载时：
 *
 * ```text
 * 帆区块卸载 → Hub 回收那几个随区块存在的展示实体 → 轴承在别的区块、区块还加载着
 *            → 没有任何事件认领这件事 → 回载后没人补建 → 玩家看到永久缺几片的风车
 * ```
 *
 * 所以"影响"要按**结构覆盖范围**算：轴承格、已知结构格、正在渲染的格，任一落在该区块
 * 就算受影响。
 *
 * ## 为什么是纯函数
 *
 * 它是"跨区块恢复到底有没有被触发"的唯一判定处，必须能在没有任何服务端的情况下
 * 逐条验证（轴承在别的区块 / 帆在别的区块 / 完全无关的区块三种情形）。
 *
 * @param knownCells 上次成功收集到的结构格（[WindmillFeature] 的 `cells`）
 * @param renderedCells 正在渲染的格；没在渲染传 `null`
 */
internal object WindmillChunkScope {

    fun touches(
        chunkX: Int,
        chunkZ: Int,
        bearingX: Int,
        bearingZ: Int,
        knownCells: Collection<WindmillStructure.Pos>,
        renderedCells: Collection<WindmillStructure.Pos>?,
    ): Boolean {
        if (bearingX shr 4 == chunkX && bearingZ shr 4 == chunkZ) return true
        if (knownCells.any { it.x shr 4 == chunkX && it.z shr 4 == chunkZ }) return true
        return renderedCells?.any { it.x shr 4 == chunkX && it.z shr 4 == chunkZ } == true
    }
}
