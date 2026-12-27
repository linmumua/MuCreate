package com.linmumua.mucreate.virtual

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRespawnEvent
import org.bukkit.event.server.PluginDisableEvent
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 虚拟实体的登记表 + 下发调度中心。
 *
 * ## 职责
 * 1. **登记**：`id ↔ VirtualDisplay`，ID 由 [VirtualEntityIdPool] 从高位段分配；
 * 2. **按玩家维护「已下发集合」**：join / quit / 换维度 / 复活 / 走远走回
 *    全部归结成「重算目标集合 + 取差」([VirtualSync.diff])；
 * 3. **合并发包**：setter 只标脏，同 tick 内多处修改合并成**一个** `ENTITY_METADATA`；
 * 4. **降级**：ProtocolLib 缺失或 NMS 反射不通时 [isAvailable] 为 `false`，
 *    [VirtualDisplay] 的工厂方法一律返回 `null`，调用方回退真实实体。
 *
 * ## 线程模型（Folia 硬约束）
 * 所有发包都经 `player.scheduler`（`EntityScheduler`）派发到**该玩家所属区域线程**：
 * Folia 下玩家坐标属于区域数据，跨线程读会抛
 * `Accessing region data from a non-region thread`；实体包也只能在该区域线程发。
 * 非 Folia 端 `EntityScheduler` 同样存在（落到主线程），所以这里不需要平台分支。
 *
 * 由此，**本类的公开方法都能在任意线程调用**。
 *
 * @author linmumua
 */
object VirtualEntityHub {

    /** 每多少 tick 扫一遍所有玩家，处理「走进/走出可见距离」。 */
    private const val SWEEP_PERIOD_TICKS = 20L

    @Volatile
    private var initialized = false

    @Volatile
    private var available = false

    @Volatile
    private var plugin: Plugin? = null

    /** 不可用原因（`/mucreate virtualtest` 与日志用）。 */
    @Volatile
    var unavailableReason: String? = null
        private set

    private val ids = VirtualEntityIdPool()

    /** id → 实体。 */
    private val displays = LinkedHashMap<Int, VirtualDisplay>()

    /** 玩家 UUID → 该玩家**已收到**的虚拟实体 id。 */
    private val shown = HashMap<UUID, MutableSet<Int>>()

    /** 待发包：id → 脏槽位。 */
    private val dirty = LinkedHashMap<Int, MutableSet<VirtualMetadata.Slot>>()

    /**
     * 结构身份 → 仍在参与组帧的成员实体 id（与 [frameSequences] 同受 [lock] 保护）。
     *
     * 存在的理由：帧水位（[frameGenerations] / [frameSequences]）是**按结构身份**记的，
     * 而拆除走的是「按实体摘除」。两边没有关联时只有两种结局：
     * - 水位永不回收 → 结构原地重建（generation 从 1 重来、旧记录 gen=N）后，
     *   新结构的每一帧都被判「代数过期」而永远拒绝：实体在、画面不动；
     * - 或者反过来，为了重建就无条件清水位 → 同一结构里**仍然存活**的成员会重新接受
     *   旧代数/旧序号的在途帧，被旧姿态覆盖。
     *
     * 因此这里记「谁还在」，只在**最后一名成员也消失**时回收水位。
     */
    private val frameMembers = HashMap<String, MutableSet<Int>>()

    /** 实体 id → 它最近一次参与组帧的结构身份（[frameMembers] 的反查）。 */
    private val structureOfDisplay = HashMap<Int, String>()

    /**
     * 实体 id → 完整元数据包缓存（同一实体多名观察者只编码/建包一次）。
     *
     * 缓存键必须同时包含**实体身份**与**值版本**：
     * - 只有 id 不够：虚拟实体 id 会被 [VirtualEntityIdPool] 回收复用，复用后同一个 id
     *   属于另一个实体，命中旧包就是把 A 的完整元数据发给 B 的客户端实体；
     * - 只有值版本不够：两个实体的值版本可能都是 7。
     *
     * 所以缓存里同时存 `owner ===` 引用与 [VirtualDisplay.valueVersion]；任一不符即重建。
     * [VirtualMetadata.Slot.INTERP_START]（强制重开插值）在完整包里恒存在，且
     * [VirtualDisplay.forceInterpolationRestart] 会推进值版本 → 缓存一定会失效重建，
     * **不会**把"强制重开"缓存掉。
     */
    private val fullPacketCache = HashMap<Int, CachedFullPacket>()

    private class CachedFullPacket(
        val owner: VirtualDisplay,
        val valueVersion: Long,
        val kind: VirtualDisplayKind,
        val packet: Any,
    )

    /** 三张表必须同时一致（detach 时都要动），所以共用一把锁。 */
    private val lock = Any()

    /**
     * 尚未结清的 destroy 投递任务（受 [lock] 保护）。
     *
     * 存在的唯一理由：ID 池是**后进先出**复用的（[VirtualEntityIdPool] 的 `free` 用
     * `addLast` + `removeLast`），刚归还的 id 立刻会被下一次分配拿走。若在 destroy
     * 还没**真正执行**时就归还，新建实体会拿到同一个 id，然后那条迟到的
     * `DESTROY_ENTITIES` 会在客户端把它抹掉 —— 现象是"刚出现的东西一闪就没了"。
     *
     * 注意"真正执行"不是"提交"：[reconcile] 在玩家区域任务里**同步**调 `spawnFor`，
     * 提交顺序挡不住它。详见 [startDestroy]。
     */
    private val destroyJobs = ArrayList<DestroyJob>(4)

    /** destroy 的引用计数屏障：决定「什么时候才允许把 id 还回池里」。 */
    private val destroyBarrier = DestroyBarrier()

    /** 发包失败只警告一次，别把真正的问题淹掉。 */
    private val warned = ConcurrentHashMap.newKeySet<String>()

    /** 自己注册的监听器（停用时必须注销，否则重载会重复注册）。 */
    @Volatile
    private var syncListener: SyncListener? = null

    /** 自己起的 tick 任务（`ScheduledTask` 或 `BukkitTask`，按类型取消）。 */
    @Volatile
    private var tickTask: Any? = null

    // ── 初始化 ────────────────────────────────────────────────────────

    /** 是否已经显式初始化过（[init] 调用过且未 [shutdown]）。 */
    val isInitialized: Boolean get() = initialized

    /**
     * 显式初始化（幂等）。返回 [isAvailable]。
     *
     * **必须由主插件在 `onEnable` 里显式调用**（见交接契约）：
     * 依赖惰性初始化的旧路径只在「某个模块第一次问 isAvailable」时才探测，
     * 于是「插件启动时后端就已经坏了」这件事只能等到第一个展示实体创建失败才暴露，
     * 而且失败原因散落在各个模块的 `fine` 日志里。
     *
     * 这里把探测结果统一记在 [unavailableReason]，并由 [requireAvailable] 一次性播报。
     */
    fun init(plugin: Plugin): Boolean {
        return synchronized(lock) {
            if (initialized) {
                available
            } else {
                this.plugin = plugin

                val reason = probe()
                unavailableReason = reason
                available = reason == null
                initialized = true

                if (available) {
                    val listener = SyncListener()
                    syncListener = listener
                    Bukkit.getPluginManager().registerEvents(listener, plugin)
                    startTasks(plugin)
                } else {
                    plugin.logger.warning(
                        "[virtual] 发包后端不可用：$reason\n" +
                            "[virtual] 本插件不再创建真实 ItemDisplay/BlockDisplay/TextDisplay 兜底，" +
                            "依赖该视觉的结构会明确失败（不扣物品、不生成假视觉）。",
                    )
                }
                available
            }
        }
    }

    fun isAvailable(): Boolean {
        if (!initialized) {
            // 惰性初始化：迁移后的模块不必记得先 init。
            // 这是**兜底**而不是正路 —— 主插件应在 onEnable 显式 init，见 [init]。
            val p = runCatching { com.linmumua.mucreate.MuCreatePlugin.plugin }.getOrNull()
            if (p != null) init(p)
        }
        return available
    }

    /**
     * 后端可用性守卫：不可用时按 [tag] 只告警一次并返回 `false`。
     *
     * 调用方拿到 `false` 必须**明确失败**（记录原因、不创建视觉、不扣物品），
     * 不能伪造成功，也不能回退真实展示实体。
     */
    fun requireAvailable(tag: String): Boolean {
        if (isAvailable()) return true
        warnOnce("backend:$tag") {
            plugin?.logger?.warning(
                "[virtual] $tag 需要发包后端，但后端不可用：" +
                    (unavailableReason ?: "未知") + "（该视觉不会出现，且不会创建真实实体兜底）",
            )
        }
        return false
    }

    /** 探测用实体 ID（只用于构造包，不会真的注册）。 */
    private const val PROBE_ENTITY_ID = 1

    /**
     * 体检：ProtocolLib + NMS 反射 + **真把四类包各造一遍**。
     *
     * 必须真的造包，而且要**分开报每一步**：只检查类存在不够 —— 早先的 bug 正是
     * "类都找得到、`PacketContainer` 也 new 得出来，只有写字段才炸"，而当时只报了一句
     * "SPAWN_ENTITY 构造失败"，看不出是哪一层坏。现在每一步都单独归因。
     *
     * @return `null` = 可用；否则是不可用原因
     */
    private fun probe(): String? {
        if (!Bukkit.getPluginManager().isPluginEnabled("ProtocolLib")) {
            return "未安装/未启用 ProtocolLib"
        }
        val manager = runCatching {
            com.comphenix.protocol.ProtocolLibrary.getProtocolManager()
        }.getOrNull() ?: return "ProtocolLib 已安装但 getProtocolManager() 返回 null"
        if (manager.isClosed) return "ProtocolLib 已关闭"

        if (!NmsBridge.available) return NmsBridge.failureReason ?: "NMS 反射锚点解析失败"

        // 逐字段体检：字段改名时能直接指出是哪个，而不是只报"实体不显示"
        val missing = NmsBridge.missingFields(
            VirtualMetadata.fullSlots(VirtualDisplayKind.ITEM).map { it.holder to it.field } +
                VirtualMetadata.fullSlots(VirtualDisplayKind.TEXT).map { it.holder to it.field } +
                VirtualMetadata.fullSlots(VirtualDisplayKind.BLOCK).map { it.holder to it.field },
        )
        if (missing.isNotEmpty()) {
            return "下列 Display 元数据字段解析不到（映射口径可能变了）：${missing.joinToString("、")}"
        }

        val world = Bukkit.getWorlds().firstOrNull()
        val probe = runCatching {
            newProbeDisplay(VirtualDisplayKind.ITEM, world, "probe-spawn")
        }.getOrNull() ?: return "无法构造探测用 VirtualDisplay"
        probe.id = PROBE_ENTITY_ID

        // ① SPAWN_ENTITY
        val spawn = VirtualTransport.spawn(probe)
            ?: return "SPAWN_ENTITY 构造失败：" + (VirtualTransport.lastFailure ?: "未知")

        // ② ENTITY_METADATA（编码 + 包构造分开归因）
        val values = VirtualMetadata.encode(probe, VirtualMetadata.fullSlots(VirtualDisplayKind.ITEM))
            ?: return "ENTITY_METADATA 编码失败：" + (VirtualMetadata.lastFailure ?: "未知")
        VirtualTransport.metadata(probe.id, values)
            ?: return "ENTITY_METADATA 包构造失败：" + (VirtualTransport.lastFailure ?: "未知")

        // ③ ENTITY_TELEPORT（移动走的路径）
        VirtualTransport.teleportAbsolute(probe)
            ?: return "ENTITY_TELEPORT 构造失败：" + (VirtualTransport.lastFailure ?: "未知")

        // ④ DESTROY_ENTITIES（注销/走出可见距离走的路径）
        VirtualTransport.destroy(probe.id)
            ?: return "DESTROY_ENTITIES 构造失败：" + (VirtualTransport.lastFailure ?: "未知")

        // ⑤ 发送通道。这一步**不判可用性**：包已经是造好的 NMS 对象，直发锚点
        //    （CraftPlayer#getHandle / ServerPlayer.connection.send）已在 NmsBridge 里
        //    解析过，解析不到的话上面早就失败了。这里只记下实际走哪条通道：
        //    ProtocolLib 的 fromPacket 不行 → 之后所有发送都走 NMS 直发。
        VirtualTransport.rawChannelOnly = VirtualTransport.wrap(spawn) == null
        return null
    }

    private fun newProbeDisplay(kind: VirtualDisplayKind, world: World?, tag: String): VirtualDisplay =
        VirtualDisplay(
            kind = kind,
            uniqueId = UUID.nameUUIDFromBytes("mucreate-virtual-$tag".toByteArray()),
            // 探测用坐标没有世界也无所谓：spawn 只读数值字段，不碰世界对象
            initialLocation = Location(world, 0.0, 0.0, 0.0),
        )

    // ── 登记 ──────────────────────────────────────────────────────────

    /** 登记并立刻对可见玩家下发；不可用时返回 `null`。 */
    internal fun attach(display: VirtualDisplay): VirtualDisplay? {
        if (!available) return null
        synchronized(lock) {
            if (displays.containsValue(display)) return null
            val id = ids.allocate()
            display.id = id
            displays[id] = display
            // 这里不放脏位：attach 紧接着就会发全量元数据（spawnFor），
            // 留着 configure 阶段标下的脏位只会让下一 tick 再白发一遍。
            dirty[id] = LinkedHashSet()
        }
        // 立即下发，不等下一 tick：调用方通常紧接着就把它当作"已经看得见"
        for (player in Bukkit.getOnlinePlayers()) {
            onPlayerThread(player) { reconcileOne(player, display) }
        }
        return display
    }

    /** 注销：给已下发的玩家发销毁包，**destroy 真正执行完之后**才回收 ID。 */
    internal fun detach(display: VirtualDisplay) {
        val id = display.id
        if (id == VirtualDisplay.UNASSIGNED) return
        val targets = synchronized(lock) {
            if (displays.remove(id) == null) return
            dirty.remove(id)
            forgetDisplayLocked(id)
            val out = ArrayList<UUID>(4)
            for ((playerId, set) in shown) if (set.remove(id)) out += playerId
            out
        }
        startDestroy(id, targets)
    }

    /**
     * 开始一条 destroy 投递：**id 在这条任务的引用计数结清前不会回到 ID 池**。
     *
     * ## 为什么"提交顺序"不够（这是本方法存在的唯一理由）
     *
     * [reconcile] / [reconcileOne] 本身就跑在**玩家区域线程**上，它们在 add 循环里
     * **同步**调用 [spawnFor]（不走队列）。于是下面这条交错是可能的：
     *
     * ```
     * T1 = 玩家 P 的区域线程：reconcile 已算完 desired/current，暂停在 add 循环前
     * T2 = 别的线程：detach → 提交 destroy 任务到 P 的队列（排队、尚未执行）
     * T3 = 别的线程：attach + allocate → 若 id 已回收，新实体拿到同一个 id
     * T1 恢复：add 循环里 displays[id] 命中**新实体** → 直接 spawn（同步发出）
     * 队列里的老 destroy 这才执行 → 把刚出现的新实体抹掉
     * ```
     *
     * 也就是说：**提交顺序不等于执行顺序**，因为 `spawnFor` 可以在一个已经运行中的
     * 区域任务里同步执行，绕过队列。
     *
     * ## 解法：id 的归还绑在"实际执行完"上
     *
     * [DestroyBarrier] 给这条 destroy 开一张引用计数票（每个目标观众 1 次签收）。
     * id 只有在这张票结清（所有 destroy 任务真的执行完，或观众离线/放弃）后才归还。
     * T3 因此**拿不到**同一个 id —— 竞态在结构上不成立，不依赖任何 tick 延迟经验值。
     */
    private fun startDestroy(entityId: Int, viewers: List<UUID>) {
        if (viewers.isEmpty()) {
            // 没有人收到过 → 不需要 destroy，也就不存在迟到的包，id 立刻可以回收
            ids.release(entityId)
            return
        }
        val job = synchronized(lock) {
            DestroyJob(entityId, viewers, destroyBarrier.begin(entityId, viewers))
                .also { destroyJobs += it }
        }
        deliverDestroy(job)
    }

    /**
     * 建包并给每个目标观众排一个 destroy 任务；**每个任务执行完（或观众已离线）记一次签收**。
     *
     * 状态机（受 [lock]）：`READY → DELIVERING → DELIVERED`。
     * T2（detach 线程）与 tick 的重试可能同时进来，只有把状态从 READY 抢过去的一方负责投递，
     * 否则会重复建包、重复签收 → 引用计数提前归零 → id 被提前归还（又回到上面那个竞态）。
     */
    private fun deliverDestroy(job: DestroyJob) {
        synchronized(lock) {
            if (job.state != DestroyJob.READY) return
            job.state = DestroyJob.DELIVERING
        }
        val packet = VirtualTransport.destroy(job.entityId)
        if (packet == null) {
            val giveUp = synchronized(lock) {
                job.attempts++
                job.state = DestroyJob.READY
                job.attempts >= DESTROY_MAX_ATTEMPTS
            }
            if (giveUp) abandonDestroy(job)
            return
        }
        synchronized(lock) { job.state = DestroyJob.DELIVERED }
        for (playerId in job.viewers) {
            val player = Bukkit.getPlayer(playerId)
            if (player == null) {
                // 观众已离线：重连时客户端会重建整张实体表，不存在残留 → 视为已签收
                ackDestroy(job, playerId)
                continue
            }
            onPlayerThread(player) {
                if (VirtualTransport.send(player, packet)) {
                    VirtualDiagnostics.inc(VirtualDiagnostics.Counter.DESTROY)
                }
                // 无论发送成败都签收：失败时也没有更安全的补救（id 不能只为一次
                // 发送失败就永久占住），只记 SEND_FAIL 让计数暴露问题。
                ackDestroy(job, playerId)
            }
        }
    }

    /**
     * 结清一条 destroy 任务的一个观众。**只有把票结清的那一次才归还 id**（保证不二次释放）。
     *
     * [DestroyBarrier.ack] 按玩家 UUID 幂等、[DestroyBarrier.retire] 一次性，因此
     * 「停用（retire）」「quit 替签」「区域任务真的跑完了（ack）」三条路径同时发生时，
     * 只有一方会把票结清。
     */
    private fun ackDestroy(job: DestroyJob, viewer: UUID) {
        if (!destroyBarrier.ack(job.ticket, viewer)) return
        releaseSettledDestroy(job)
    }

    /** 放弃投递（重试耗尽）：归还 id，但明确记录客户端可能残留。 */
    private fun abandonDestroy(job: DestroyJob) {
        warnOnce("destroy-retry") {
            "[virtual] DESTROY_ENTITIES 连续构造失败，放弃投递并归还 id=${job.entityId}" +
                "（该实体可能在客户端残留，属已知降级；用 /mucreate virtualtest 看计数）"
        }
        if (!destroyBarrier.retire(job.ticket)) return
        releaseSettledDestroy(job)
    }

    /** 票已结清 → 摘掉任务记录并归还 id（唯一归还点）。 */
    private fun releaseSettledDestroy(job: DestroyJob) {
        synchronized(lock) { destroyJobs.remove(job) }
        ids.release(job.entityId)
    }

    /**
     * 玩家退出时替它签收所有还没结清的 destroy。
     *
     * 必须做：`onPlayerThread` 排进该玩家 `EntityScheduler` 的任务在玩家退出后
     * **可能永远不执行**（区域任务被丢弃）。那这条票就永不结清，id 会被永久占住 ——
     * 不是内存泄漏，是 ID 池泄漏（跑到 `LIMIT` 就再也建不了虚拟实体）。
     *
     * 按 UUID 幂等：如果任务其实已经跑过，这里不会重复扣。
     */
    private fun ackDestroysForViewer(playerId: UUID) {
        val jobs = synchronized(lock) {
            if (destroyJobs.isEmpty()) return
            destroyJobs.filter { playerId in it.viewers }
        }
        for (job in jobs) ackDestroy(job, playerId)
    }

    /**
     * tick 侧重试「建包失败」的 destroy 任务（**有界**，不做无约束等待）。
     *
     * 为什么必须有这一层：`DESTROY_ENTITIES` 造不出来时若直接放弃，`shown` 里那条记录
     * 已经被删掉，这个实体在客户端就成了**永不消失的幽灵**（服务端认为已经清干净了，
     * 再没有任何逻辑会去摘它）。
     *
     * 为什么不能无脑重试：构造器签名对不上时它**每次**都会失败，无限重试等于每 tick
     * 白建一次包。上限 [DESTROY_MAX_ATTEMPTS]，到顶即放弃投递并归还 id。
     */
    private fun deliverPendingDestroys() {
        if (!available) return
        val pending = synchronized(lock) {
            if (destroyJobs.isEmpty()) return
            destroyJobs.filter { it.state == DestroyJob.READY }
        }
        for (job in pending) deliverDestroy(job)
    }

    /**
     * destroy 建包失败后的最大重试次数；到顶即放弃投递并归还 id。
     *
     * 与 [DestroyJob.attempts] 配合：正常情况下只会在 `NmsBridge` 构造器签名不匹配时用满。
     */
    private const val DESTROY_MAX_ATTEMPTS = 5

    internal fun isRegistered(display: VirtualDisplay): Boolean = synchronized(lock) {
        val id = display.id
        id != VirtualDisplay.UNASSIGNED && displays[id] === display
    }

    // ── 脏标记与合并发包 ───────────────────────────────────────────────

    internal fun markDirty(display: VirtualDisplay, slots: Collection<VirtualMetadata.Slot>) {
        if (slots.isEmpty()) return
        synchronized(lock) {
            val id = display.id
            if (id == VirtualDisplay.UNASSIGNED || !displays.containsKey(id)) return
            dirty.getOrPut(id) { LinkedHashSet() }.addAll(slots)
        }
    }

    /**
     * 一个组帧成员的写入意图（由 [PacketFrameCommitter] 组装）。
     *
     * @param pose 不可变姿态快照（[VirtualDisplay.poseSnapshot] 同口径的深拷贝）
     * @param interpolationTicks 本帧插值时长；`null` = 不改
     * @param forceInterpolationRestart 是否强制重发插值起点（每帧都要 true，见
     *        [VirtualDisplay.forceInterpolationRestart]）
     */
    class GroupEntry(
        val display: VirtualDisplay,
        val pose: org.bukkit.util.Transformation?,
        val interpolationTicks: Int?,
        val forceInterpolationRestart: Boolean,
    )

    /** 结构身份 → 已提交的最大代数（与 [frameSequences] 同受 [lock] 保护）。 */
    private val frameGenerations = HashMap<String, Int>()

    /** 结构身份 → 已提交的最大帧序号。 */
    private val frameSequences = HashMap<String, Long>()

    /** 一次组帧事务的结果。 */
    internal class FrameOutcome(
        val frameSeq: Long,
        val committed: Int,
        val failure: String?,
    )

    /**
     * **组帧事务**：代数/序号守卫 + 逐成员完整预检 + 值写入 + 脏槽位标记 + 水位推进，
     * 全部在**同一把锁**内完成。
     *
     * ## 为什么必须是单一临界区
     *
     * 若守卫、序号分配、写入分散在几处，会出现两类真实故障：
     * - **旧帧覆盖新帧**：两个线程各自拿到序号后，后提交的旧序号帧把新姿态写回去；
     * - **半组提交**：五个部件写了三个，第四个发现已销毁 —— 客户端看到「断肢」，
     *   而调用方还以为整帧成功。
     *
     * ## 全有或全无
     *
     * 任一成员未登记 / 已销毁 → 整帧失败且**一个成员都不写**（[FrameOutcome.committed] = 0）。
     * 这样调用方拿到 `failure` 就能明确失败，不必去猜「到底动了几个」。
     *
     * ## 与 flush 的关系
     *
     * [flushTick] 的「取脏槽位 + 编码」也在 [lock] 内，因此它**永远看不到**本方法写了一半的组；
     * 观察者要读一致姿态请走 [readPose]（同样在 [lock] 内）。
     */
    internal fun commitFrame(
        structureId: String,
        generation: Int,
        requestedSeq: Long?,
        entries: List<GroupEntry>,
    ): FrameOutcome = synchronized(lock) {
        if (!available) {
            return@synchronized FrameOutcome(
                frameSequences[structureId] ?: 0L, 0,
                "发包后端不可用：" + (unavailableReason ?: "未知"),
            )
        }
        val lastGeneration = frameGenerations[structureId]
        val lastSeq = frameSequences[structureId]
        val verdict = PacketFrameCommitter.FrameGuard.decide(generation, requestedSeq, lastGeneration, lastSeq)
        val seq = when (verdict) {
            is PacketFrameCommitter.FrameGuard.Verdict.Reject ->
                return@synchronized FrameOutcome(lastSeq ?: 0L, 0, verdict.reason)
            is PacketFrameCommitter.FrameGuard.Verdict.Accept -> verdict.frameSeq
        }
        // ① 完整预检：任一成员不满足就整帧零写入
        for (entry in entries) {
            val display = entry.display
            val id = display.id
            if (id == VirtualDisplay.UNASSIGNED || !displays.containsKey(id)) {
                VirtualDiagnostics.inc(VirtualDiagnostics.Counter.FRAME_REJECT)
                return@synchronized FrameOutcome(
                    seq, 0,
                    "成员未登记或已销毁（id=$id label=${display.label}）：整帧零写入",
                )
            }
            // 合法性预检也必须在**写第一个成员之前**整组完成：
            // 放在应用循环里就会出现"前四个写了、第五个抛异常"的半组状态（断肢）。
            val illegal = TransformSanity.check(
                entry.pose,
                entry.interpolationTicks,
                "$structureId/${display.label.ifEmpty { display.kind.name }}#${display.id}",
            )
            if (illegal != null) {
                VirtualDiagnostics.inc(VirtualDiagnostics.Counter.FRAME_REJECT)
                return@synchronized FrameOutcome(seq, 0, "$illegal：整帧零写入")
            }
        }
        // ② 应用：所有成员的值与脏槽位一起落下（仍在同一把锁内）
        var committed = 0
        for (entry in entries) {
            val display = entry.display
            val id = display.id
            // 诊断回填：结构身份前缀可辨识的（`arm@` / `windmill@`）不用调用方额外设置；
            // 已显式设置过的（非 OTHER）不覆盖。只是标记，不标脏、不进包。
            if (display.producer === VirtualProducer.OTHER) {
                display.producer = VirtualProducer.fromStructureId(structureId)
            }
            val slots = LinkedHashSet<VirtualMetadata.Slot>(4)
            val pose = entry.pose
            if (pose != null) {
                val before = display.transformation
                // setter 内部深拷贝并只对变化分量标脏；这里额外把「到底变了哪几个」
                // 补进本帧的脏集合，保证同组所有成员的槽位一次落齐。
                display.transformation = pose
                for (part in VirtualTransformDiff.changed(before, pose)) {
                    when (part) {
                        VirtualTransformDiff.Part.TRANSLATION -> slots += VirtualMetadata.Slot.TRANSLATION
                        VirtualTransformDiff.Part.SCALE -> slots += VirtualMetadata.Slot.SCALE
                        VirtualTransformDiff.Part.LEFT_ROTATION -> slots += VirtualMetadata.Slot.LEFT_ROTATION
                        VirtualTransformDiff.Part.RIGHT_ROTATION -> slots += VirtualMetadata.Slot.RIGHT_ROTATION
                    }
                }
            }
            val ticks = entry.interpolationTicks
            if (ticks != null && ticks != display.interpolationDuration) {
                display.interpolationDuration = ticks
                slots += VirtualMetadata.Slot.INTERP_DURATION
            }
            if (entry.forceInterpolationRestart) slots += VirtualMetadata.Slot.INTERP_START
            if (slots.isNotEmpty()) dirty.getOrPut(id) { LinkedHashSet() }.addAll(slots)
            committed++
        }
        // ③ 水位推进（只有整组真的落地才走这里）
        frameGenerations[structureId] = maxOf(lastGeneration ?: generation, generation)
        frameSequences[structureId] = seq
        // 记下「这一帧有哪些成员在这个结构里」：它们是水位回收的判据（见 [frameMembers]）。
        for (entry in entries) {
            val id = entry.display.id
            val previous = structureOfDisplay.put(id, structureId)
            if (previous != null && previous != structureId) {
                // 同一个实体被另一结构接管：先从旧结构的成员表里摘掉
                dropMemberLocked(previous, id)
            }
            frameMembers.getOrPut(structureId) { LinkedHashSet() } += id
        }
        VirtualDiagnostics.inc(VirtualDiagnostics.Counter.FRAME_COMMIT)
        FrameOutcome(seq, committed, null)
    }

    /**
     * 从某个结构的成员表里摘掉一个实体；**最后一名成员也摘掉时回收帧水位**。
     *
     * 这是「结构拆除/区块卸载/世界卸载」与「帧代数」之间唯一正确的连接点：
     * - 只摘成员、不判空 → 水位永久残留，结构原地重建后每一帧都被判「代数过期」，
     *   实体在、画面不动（不可自愈）；
     * - 无条件清水位 → 同一结构里仍然存活的成员会重新接受旧代数/旧序号的在途帧，
     *   刚拆一半的结构会被上一代 ticker 改回旧姿态。
     *
     * 因此判据是「成员集合是否真的空了」，而不是「有没有人调过 release」。
     */
    private fun dropMemberLocked(structureId: String, displayId: Int) {
        val members = frameMembers[structureId] ?: return
        members.remove(displayId)
        if (members.isNotEmpty()) return
        frameMembers.remove(structureId)
        frameGenerations.remove(structureId)
        frameSequences.remove(structureId)
        // 诊断表（PacketFrameCommitter 的两张 ConcurrentHashMap）也要一起清，
        // 否则 release 后的 Result/诊断仍会报出已经不存在结构的旧代数。
        PacketFrameCommitter.forget(structureId)
        VirtualDiagnostics.inc(VirtualDiagnostics.Counter.FRAME_WATERMARK_RECLAIM)
    }

    /** 某个实体消失（销毁/摘除）时，把它从所属结构的成员表里摘掉并修正反查表。 */
    private fun forgetDisplayLocked(displayId: Int) {
        // 整包缓存必须**无条件**清：id 会被 ID 池回收复用，缓存必须随实体一起消失。
        // 放前面是刻意的 —— 下面按结构回收路径有可能提前 return。
        fullPacketCache.remove(displayId)
        val structureId = structureOfDisplay.remove(displayId) ?: return
        dropMemberLocked(structureId, displayId)
    }

    /** 清掉某个结构的帧水位记录（结构拆除时调用）。 */
    internal fun releaseFrameState(structureId: String) {
        synchronized(lock) {
            frameGenerations.remove(structureId)
            frameSequences.remove(structureId)
            val members = frameMembers.remove(structureId)
            if (members != null) {
                // 反查表也要一起清，否则这些实体的下一次"消失"会指向一个已不存在的结构
                for (id in members) structureOfDisplay.remove(id)
            }
        }
    }

    /**
     * 原子读取某个实体当前的姿态快照。
     *
     * 与 [commitFrame] 共用 [lock]，因此不会读到「一组里一半已更新」的中间态。
     * 直接读 [VirtualDisplay.transformation] 仍然更快，但它只保证单个字段自身一致；
     * 需要与组帧对齐的观察者（诊断、录像、回归对比）应当用本方法。
     */
    internal fun readPose(display: VirtualDisplay): org.bukkit.util.Transformation =
        synchronized(lock) { VirtualDisplay.snapshotOf(display.transformation) }

    /**
     * 一次性摘除满足条件的实体（世界卸载 / 区块卸载 / 结构拆除）。
     *
     * 与逐个 [VirtualDisplay.remove] 的区别：这里在**一次**加锁里把登记表、脏表、
     * 各玩家已下发集合一起清干净，避免「实体已摘除但某个玩家的 shown 里还留着 id」，
     * 那种残留会让下一次 ID 复用把包发给一个已经不该收到它的客户端。
     *
     * @return 被摘除的实体数
     */
    internal fun releaseWhere(predicate: (VirtualDisplay) -> Boolean): Int {
        val targets = ArrayList<VirtualDisplay>(8)
        /**
         * id → **真正收到过**它的玩家。
         *
         * 旧实现在这里对全部在线玩家广播 destroy：没有该实体的人也会收到一个
         * `DESTROY_ENTITIES`（客户端会忽略未知 id，但那是白发的包，而且随人数线性放大）。
         * [shown] 就是"我们真的发过 spawn 给谁"的唯一记录，按它发即可。
         */
        val destroyTargets = LinkedHashMap<Int, MutableList<UUID>>()
        synchronized(lock) {
            val cursor = displays.values.iterator()
            while (cursor.hasNext()) {
                val display = cursor.next()
                if (!predicate(display)) continue
                targets += display
            }
            for (display in targets) {
                val id = display.id
                displays.remove(id)
                dirty.remove(id)
                forgetDisplayLocked(id)
                // 注意：这里**不**回收 id，见下面的顺序说明
                val viewers = ArrayList<UUID>(2)
                for ((playerId, set) in shown) if (set.remove(id)) viewers += playerId
                if (viewers.isNotEmpty()) destroyTargets[id] = viewers
            }
        }
        if (targets.isEmpty()) return 0
        for (display in targets) {
            val id = display.id
            val viewers = destroyTargets[id]
            if (viewers == null) {
                // 没有人收到过 → 不需要 destroy，立刻归还
                ids.release(id)
                continue
            }
            // 与 detach 同一条路径：id 要等这条 destroy 的票结清（真的执行完）才归还
            startDestroy(id, viewers)
        }
        return targets.size
    }

    /** 摘除某个世界里所有 [VirtualDisplay.chunkBound] 或全部实体（`onlyChunkBound = false`）。 */
    fun releaseWorld(world: World, onlyChunkBound: Boolean = false): Int =
        releaseWhere { d ->
            d.world === world && (!onlyChunkBound || d.chunkBound)
        }

    /**
     * 摘除某一区块里「随区块存在」的虚拟实体。
     *
     * 虚拟实体不随区块卸载失效（服务端没有它），若不在此时摘掉，客户端会继续看着
     * 一堆属于已卸载结构的东西，且区块重新加载后与新建的实体叠成双份。
     */
    fun releaseChunk(world: World, chunkX: Int, chunkZ: Int): Int =
        releaseWhere { d ->
            val at = d.location
            d.chunkBound && at.world === world && (at.blockX shr 4) == chunkX && (at.blockZ shr 4) == chunkZ
        }

    /**
     * 每 tick 把脏槽位合并成**一个** `ENTITY_METADATA` 发出。
     *
     * ## 顺序是「先观众，再编码」
     *
     * 旧实现在锁内把**所有**脏实体都编码一遍，再在锁外按玩家过滤 —— 没有观众的实体
     * 白编码一次（还要走一次 [VirtualMetadata.encode] 的值转换）。现在锁内先算出
     * 「本帧谁真的在收」（[VirtualFramePlan]），只对**有观众**的实体编码。
     *
     * 跳过编码是**无损**的：值已经落在 [VirtualDisplay] 上（setter 与标脏同源），
     * 下一位观众走 `spawn + fullSlots` 拿到的是**最新**姿态。因此脏标记可以直接丢弃，
     * 不会让任何客户端停在旧值上。
     *
     * ## 锁边界（与组帧事务的关系）
     *
     * 「取脏槽位 + 从实体读值 + 编码」整段都在 [lock] 内，而 [commitFrame] 写值+标脏
     * 也在同一把锁内。因此本方法**永远看不到**一组刚体写了一半的状态：
     * 要么整组的新值都被编码（并且槽位已落齐），要么整组还是旧值。
     *
     * ## 编码与发送之间是故意分开的
     *
     * 编码产物是不可变值列表；建包在锁外（同一实体同一帧只建**一个**包，所有观察者复用），
     * 发送排到各玩家区域线程，中间再发生多少帧更新都不会影响已编码的这一批。
     */
    private fun flushTick() {
        if (!available) return
        val startedAt = System.nanoTime()

        /** 观众 → 本帧该发给它的实体 id（由 [VirtualFramePlan] 在锁内给出）。 */
        var batches: Map<UUID, List<Int>> = emptyMap()

        // ① 锁内：先算观众扇出，再只对「有观众」的实体编码。
        val encoded: List<EncodedFrame> = synchronized(lock) {
            if (dirty.isEmpty()) return

            if (shown.isEmpty()) {
                // 一个观众都没有：状态已经在 VirtualDisplay 上，谁也不需要这个包。
                // 脏标记直接丢弃（下一位观众走 spawn + 全量 metadata，拿的是最新值）。
                VirtualDiagnostics.inc(
                    VirtualDiagnostics.Counter.ENCODE_SKIP_NO_VIEWER,
                    dirty.size.toLong(),
                )
                dirty.clear()
                return
            }

            val plan = VirtualFramePlan.plan(dirty, shown)
            // 无观众 / 空槽位：丢弃脏标记（同上，无损）
            for (id in plan.skippedNoViewer) dirty.remove(id)
            for (id in plan.skippedEmpty) dirty.remove(id)
            VirtualDiagnostics.inc(
                VirtualDiagnostics.Counter.ENCODE_SKIP_NO_VIEWER,
                plan.skippedNoViewer.size.toLong(),
            )
            batches = plan.batches

            val out = ArrayList<EncodedFrame>(plan.targets.size)
            for (target in plan.targets) {
                val display = displays[target.entityId] ?: continue
                VirtualDiagnostics.inc(VirtualDiagnostics.Counter.ENCODE)
                val values = VirtualMetadata.encode(display, target.slots)
                if (values == null) {
                    // 编码失败：保留脏标记等下次重试，别把这次更新丢掉
                    VirtualDiagnostics.inc(VirtualDiagnostics.Counter.ENCODE_FAIL)
                    continue
                }
                dirty.remove(target.entityId)
                VirtualDiagnostics.observeProducer(
                    display.producer,
                    VirtualDiagnostics.Metric.ENTITY_UPDATE,
                )
                out += EncodedFrame(target.entityId, target.slots, values, display.producer)
            }
            out
        }
        if (encoded.isEmpty()) return

        // ② 锁外：**同一实体同一帧只建包一次**，所有观察者复用同一个 NMS 包对象。
        //    这些包只会被序列化（只读），或由 ProtocolLib 逐玩家包一层外壳；
        //    本插件不会往包里写字段，所以跨玩家复用不会造成「可变容器串扰」。
        //    计数说明：PACKET_BUILD 已在 VirtualTransport.build 内按包类型累加，这里不再重复加。
        val packetById = LinkedHashMap<Int, Any>(encoded.size)
        val producerById = HashMap<Int, VirtualProducer>(encoded.size)
        for (frame in encoded) {
            val packet = VirtualTransport.metadata(frame.entityId, frame.values)
            if (packet == null) {
                // 建包失败（版本字段变化之类）：把槽位放回脏表，下一帧重试。
                // 与 ENCODE_FAIL 同策略 —— 已经更新到 VirtualDisplay 上的值不能就这么丢掉，
                // 否则客户端会永久停在旧值，而调用方以为这一帧成功了。
                synchronized(lock) {
                    val slots = dirty.getOrPut(frame.entityId) { LinkedHashSet() }
                    slots.addAll(frame.slots)
                }
                continue
            }
            packetById[frame.entityId] = packet
            // 诊断归因表：只在本帧真的建出包时才有意义（建包失败的实体不算一次投递）
            producerById[frame.entityId] = frame.producer
        }
        if (packetById.isEmpty()) return

        // ③ 按观众归组：每个玩家每帧只排**一个**任务，并在该任务里批量发送
        //    （可合并 flush 的通道上只 flush 一次）。顺序保持 targets 顺序，
        //    不跨玩家/跨世界重排。
        for ((playerId, ids) in batches) {
            // (包, 生产者) 一一对齐，顺序**就是** ids 的顺序；发送成功前缀数直接用于归因，
            // 因此不会因为"排了队但没发出去"而高估（见下面任务内的注释）。
            val aligned = ArrayList<Pair<Any, VirtualProducer>>(ids.size)
            for (id in ids) {
                val packet = packetById[id] ?: continue
                aligned += packet to (producerById[id] ?: VirtualProducer.OTHER)
            }
            if (aligned.isEmpty()) continue
            val player = Bukkit.getPlayer(playerId)
            if (player == null) {
                // 观众已经离线：把它的「已下发集合」清掉。留着的话，ID 被回收复用后
                // 会用同一个 id 命中一条属于旧会话的记录，之后的收敛判断全错。
                synchronized(lock) { shown.remove(playerId) }
                VirtualDiagnostics.inc(VirtualDiagnostics.Counter.VIEWER_OFFLINE_DROPPED)
                continue
            }
            val packets = aligned.map { it.first }
            onPlayerThread(player) {
                // **只在这里**计数：这是「已经交给发送通道」的事实，不是"排了队"。
                // - 任务被取消（玩家退出/区域关停）→ 本段根本不执行 → 0，不会高估；
                // - 通道中途失败 → sendBatch 返回成功前缀数，只按前缀归因，不会把
                //   没发出去的包算成已投递。
                // 注意口径：这是"成功提交到发送通道"，**不是**网络 ACK，也不代表客户端已渲染。
                val sent = VirtualTransport.sendBatch(player, packets)
                val counted = sent.coerceAtMost(aligned.size)
                for (index in 0 until counted) {
                    VirtualDiagnostics.observeProducer(
                        aligned[index].second,
                        VirtualDiagnostics.Metric.METADATA_DELIVERY,
                    )
                }
                VirtualDiagnostics.observeFanout(counted)
                // 排队延迟：从"本帧取脏槽位"到"真的发到玩家区域线程"的墙钟时间。
                // 这是"按帧排队"的真实代价，只有实测值才能用来判断批处理是否值得。
                VirtualDiagnostics.observeQueueLatency(System.nanoTime() - startedAt)
            }
        }
    }

    /** 一帧里一个实体编码后的产物（锁内产出，锁外建包）。 */
    private class EncodedFrame(
        val entityId: Int,
        /** 本帧编码的槽位：建包失败时用它们把脏标记放回去（与 [VirtualMetadata.encode] 失败同策略）。 */
        val slots: Set<VirtualMetadata.Slot>,
        val values: List<Any>,
        /** 产生这个实体的模块（诊断归因用，取自编码那一刻的值）。 */
        val producer: VirtualProducer,
    )

    // ── 可见性 / 位置 ─────────────────────────────────────────────────

    /** 可见性策略变了：重算这台实体对每个在线玩家的状态。 */
    internal fun onVisibilityChanged(display: VirtualDisplay) {
        if (!available) return
        // 工厂方法里 configure 先于 attach 执行，此时 id 还没分配：
        // 直接放过去会发出一个 id = -1 的实体
        if (display.id == VirtualDisplay.UNASSIGNED) return
        for (player in Bukkit.getOnlinePlayers()) {
            onPlayerThread(player) { reconcileOne(player, display) }
        }
    }

    /** 位置变了（同世界）：发传送包；传送包造不出来就退化成重发。 */
    internal fun onMoved(display: VirtualDisplay) {
        if (!available) return
        if (!isRegistered(display)) return
        val id = display.id
        val viewers = synchronized(lock) { shown.filterValues { id in it }.keys.toList() }
        if (viewers.isEmpty()) return
        val packet = VirtualTransport.teleportAbsolute(display)
        if (packet != null) VirtualDiagnostics.inc(VirtualDiagnostics.Counter.TELEPORT)
        for (playerId in viewers) {
            val player = Bukkit.getPlayer(playerId) ?: continue
            onPlayerThread(player) {
                if (packet != null) {
                    VirtualTransport.send(player, packet)
                } else {
                    // 传送包构造失败（版本字段变化）：退回"销毁 + 重发"，位置仍然正确
                    warnOnce("teleport") { "[virtual] ENTITY_TELEPORT 构造失败，移动退化为重发" }
                    respawnFor(player, display)
                }
            }
        }
    }

    /** 换世界重发：客户端实体表按世界隔离，只能销毁后重建。 */
    internal fun onRespawn(display: VirtualDisplay) {
        if (!available) return
        if (!isRegistered(display)) return
        val id = display.id
        val viewers = synchronized(lock) { shown.filterValues { id in it }.keys.toList() }
        for (playerId in viewers) {
            val player = Bukkit.getPlayer(playerId) ?: continue
            onPlayerThread(player) { respawnFor(player, display) }
        }
    }

    private fun respawnFor(player: Player, display: VirtualDisplay) {
        val id = display.id
        synchronized(lock) { shown[player.uniqueId]?.remove(id) }
        VirtualTransport.destroy(id)?.let { VirtualTransport.send(player, it) }
        spawnFor(player, display)
    }

    // ── 玩家同步 ──────────────────────────────────────────────────────

    /**
     * 重算某个玩家的整份「已下发集合」。**必须在玩家区域线程调用**。
     *
     * ## 为什么这里必须是「逐 display 的迟滞」
     *
     * 目标集合是按距离算的。若进入与退出共用同一半径，玩家站在边界上时
     * 目标集合会逐 tick 翻转 → 每次翻转是一对 destroy + spawn → 客户端实体闪烁。
     * 因此**已在 [shown] 里**的实体按退出距离（`range × 1.125`）判定，其余按进入距离。
     * 详见 [VirtualRange]。
     *
     * ## 关于「不全表 P×D 扫」
     *
     * 本方法是**每 SWEEP_PERIOD_TICKS 才跑一次**的收敛，不是每 tick 的热路径
     * （每 tick 的是 [flushTick]，那边已经把「玩家 × 每帧实体」的双层扫描换成了
     * 一次反查表）。这里先按世界身份剪掉绝大多数实体，再算距离，
     * 不为它另建「实体按世界/区块分桶」的索引 —— 那种索引要在 attach/detach/
     * releaseWhere 三处同步维护，出错时表现为"实体永远不下发"，
     * 代价远大于这里省下的几十次比较。
     */
    private fun reconcile(player: Player) {
        if (!available) return
        val world = player.world
        val at = player.location
        val (desired, current) = synchronized(lock) {
            val currentSet = shown.getOrPut(player.uniqueId) { LinkedHashSet() }
            val desiredIds = LinkedHashSet<Int>()
            for (display in displays.values) {
                // 先按世界身份剪掉（换维度后旧世界的实体全部不该保留）
                if (display.world !== world) continue
                if (!display.visibility.allows(player.uniqueId)) continue
                if (!shouldKeepSending(display, at, display.id in currentSet)) continue
                desiredIds += display.id
            }
            desiredIds to LinkedHashSet(currentSet)
        }
        val (add, remove) = VirtualSync.diff(current, desired)

        for (id in remove) {
            synchronized(lock) { shown[player.uniqueId]?.remove(id) }
            VirtualTransport.destroy(id)?.let { VirtualTransport.send(player, it) }
        }
        for (id in add) {
            val display = synchronized(lock) { displays[id] } ?: continue
            spawnFor(player, display)
        }
    }

    /**
     * 边界迟滞判定：已下发的用退出距离，未下发的用进入距离。
     *
     * @param currentlyShown 该玩家**已经收着**这个实体（决定用哪个半径）
     */
    private fun shouldKeepSending(display: VirtualDisplay, at: Location, currentlyShown: Boolean): Boolean {
        val distanceSq = VirtualTransport.distanceSq(display, at)
        if (distanceSq == Double.MAX_VALUE) return false
        return VirtualRange.shouldSend(currentlyShown, distanceSq, VirtualTransport.rangeOf(display))
    }

    /** 单个实体的收敛（可见性变更时用）。**必须在玩家区域线程调用**。 */
    private fun reconcileOne(player: Player, display: VirtualDisplay) {
        if (!available) return
        // has 必须先算：它决定用进入还是退出距离（迟滞）
        val has = synchronized(lock) { shown[player.uniqueId]?.contains(display.id) == true }
        val wanted = display.visibility.allows(player.uniqueId) &&
            display.world === player.world &&
            shouldKeepSending(display, player.location, has)
        when {
            wanted && !has -> spawnFor(player, display)
            !wanted && has -> {
                synchronized(lock) { shown[player.uniqueId]?.remove(display.id) }
                VirtualTransport.destroy(display.id)?.let { VirtualTransport.send(player, it) }
            }
        }
    }

    /**
     * 给一个玩家完整下发（生成包 + 全量元数据），成功后登记到 `shown`。
     *
     * **必须在玩家区域线程调用。**
     */
    private fun spawnFor(player: Player, display: VirtualDisplay): Boolean {
        // 防御：未登记的实体绝不能变成包（否则客户端会收到 id=-1 的野实体）
        if (display.id == VirtualDisplay.UNASSIGNED) return false
        val spawn = VirtualTransport.spawn(display) ?: run {
            warnOnce("spawn") { "[virtual] SPAWN_ENTITY 构造失败，虚拟实体不会显示" }
            return false
        }
        // PACKET_BUILD 已在 VirtualTransport.build 内按包类型累加，这里不再重复加
        val metadata = fullMetadataPacket(display) ?: run {
            warnOnce("meta") { "[virtual] 元数据编码失败，虚拟实体不会显示" }
            return false
        }
        // spawn 与完整 metadata 属于**同一玩家的同一帧**：一次批量提交、
        // 在可合并 flush 的通道上只 flush 一次。顺序必须是 spawn → metadata，
        // 否则客户端会收到一个还没"出生"的实体的元数据。
        //
        // `sendBatch` 的返回值是**成功的前缀包数**（失败即停、不重排），所以：
        // - `sent < 2` = metadata 根本没进发送通道（spawn 就失败了）→ 直接返回 false，
        //   不登记 shown、也不计 DELIVERY，下游链路保持"没发成功就没发生"；
        // - `sent == 2` = 两包都进了通道 → 这才算一次该生产者的真实提交。
        // 口径同 flush：这是「成功提交到发送通道」，不是网络 ACK、不代表客户端已渲染。
        val sent = VirtualTransport.sendBatch(player, listOf(spawn, metadata))
        if (sent < 2) return false
        VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SPAWN)
        VirtualDiagnostics.observeProducer(
            display.producer,
            VirtualDiagnostics.Metric.METADATA_DELIVERY,
        )
        synchronized(lock) { shown.getOrPut(player.uniqueId) { LinkedHashSet() }.add(display.id) }
        return true
    }

    /**
     * 取（或重建）该实体的**完整元数据包**，多个观察者复用同一个不可变包对象。
     *
     * ## 缓存键
     *
     * `实体 id + owner 引用 + [VirtualDisplay.valueVersion] + kind`，四者全中才复用：
     * - **id 必须带**：不同实体绝不能共用一个完整元数据包（那会把 A 的物品/变换
     *   写给 B 的客户端实体）。id 只是定位槽位的键，真正的身份校验是 `owner ===`；
     * - **valueVersion 必须带**：任何值写入（含 `forceInterpolationRestart`）都会让它 +1，
     *   于是"强制重开插值"这一帧一定打穿缓存重建，不会把重开丢掉；
     * - **kind 必须带**：同一 id 复用后 kind 可能不同，完整槽位集合随之不同。
     *
     * ## 锁边界
     *
     * 编码必须在 [lock] 内（与 [commitFrame] 的写值互斥，否则可能读到半帧）；
     * 建包也在锁内完成，保证缓存里存的包与它记录的值版本**严格对应**
     * （锁外建包的话，两个观察者可能各自建包并互相覆盖缓存，值版本却已前进）。
     */
    private fun fullMetadataPacket(display: VirtualDisplay): Any? {
        val id = display.id
        if (id == VirtualDisplay.UNASSIGNED) return null
        return synchronized(lock) {
            val version = display.valueVersion
            val cached = fullPacketCache[id]
            if (cached != null && cached.owner === display &&
                cached.valueVersion == version && cached.kind == display.kind
            ) {
                VirtualDiagnostics.inc(VirtualDiagnostics.Counter.PACKET_CACHE_HIT)
                return@synchronized cached.packet
            }
            VirtualDiagnostics.inc(VirtualDiagnostics.Counter.PACKET_CACHE_MISS)
            VirtualDiagnostics.inc(VirtualDiagnostics.Counter.ENCODE)
            val values = VirtualMetadata.encode(display, VirtualMetadata.fullSlots(display.kind))
            if (values == null) {
                // 编码失败时把缓存也清掉：留着一个旧包比没有更危险（会被当成当前完整状态发出去）
                fullPacketCache.remove(id)
                VirtualDiagnostics.inc(VirtualDiagnostics.Counter.ENCODE_FAIL)
                return@synchronized null
            }
            val packet = VirtualTransport.metadata(id, values) ?: return@synchronized null
            // PACKET_BUILD 已在 VirtualTransport.build 内按包类型累加，这里不再重复加
            fullPacketCache[id] = CachedFullPacket(display, version, display.kind, packet)
            packet
        }
    }

    /** 已在玩家区域线程则直接跑，否则派发过去。 */
    private fun onPlayerThread(player: Player, task: () -> Unit) {
        val p = plugin ?: return
        runCatching {
            player.scheduler.run(p, { _ -> runCatching { task() } }, null)
        }.onFailure {
            runCatching { Bukkit.getScheduler().runTask(p, Runnable { runCatching { task() } }) }
        }
    }

    private fun startTasks(plugin: Plugin) {
        var ticks = 0L
        val tick = Runnable {
            runCatching { flushTick() }
            // destroy 建包失败的重试（有界）；正常情况下队列是空的，开销是一次 isEmpty 判断
            runCatching { deliverPendingDestroys() }
            // 周期性扫一遍，处理「走进/走出可见距离」
            if (ticks++ % SWEEP_PERIOD_TICKS == 0L) runCatching { sweep() }
        }
        tickTask = runCatching<Any?> {
            Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, { _ -> tick.run() }, 1L, 1L)
        }.getOrElse {
            runCatching { Bukkit.getScheduler().runTaskTimer(plugin, tick, 1L, 1L) }.getOrNull()
        }
    }

    /** 取消自己起的 tick 任务（停用/重载时必做，否则重载会叠出第二个循环）。 */
    private fun cancelTasks() {
        val task = tickTask ?: return
        tickTask = null
        runCatching {
            when (task) {
                is org.bukkit.scheduler.BukkitTask -> task.cancel()
                is io.papermc.paper.threadedregions.scheduler.ScheduledTask -> task.cancel()
            }
        }
    }

    /** 让每个在线玩家重新收敛一次（走远/走近）。 */
    private fun sweep() {
        if (!available) return
        for (player in Bukkit.getOnlinePlayers()) {
            onPlayerThread(player) { reconcile(player) }
        }
    }

    private fun warnOnce(key: String, message: () -> Unit) {
        if (warned.add(key)) message()
    }

    // ── 关闭 ──────────────────────────────────────────────────────────

    /**
     * 停用：注销自己的监听器与 tick 任务，给所有在线玩家发销毁包，并清空全部状态。
     *
     * 虚拟实体是**纯客户端**的，插件停用/重载后不主动销毁的话，玩家会一直看着一堆
     * 不动的东西直到重连。同时必须把监听器与定时任务一并撤掉：
     * - 不注销监听器 → 重载后同一个事件被处理两次（重复收敛、重复发包）；
     * - 不取消任务 → 重载后两个 flush 循环同时跑，脏表被两边抢。
     *
     * 幂等：重复调用（`PluginDisableEvent` + 主插件 `onDisable` 都会走到）只生效一次。
     */
    fun shutdown() {
        cancelTasks()
        syncListener?.let { listener ->
            syncListener = null
            runCatching { org.bukkit.event.HandlerList.unregisterAll(listener) }
        }
        val wasAvailable = available
        val all = synchronized(lock) {
            val snapshot = ArrayList(displays.values)
            displays.clear()
            dirty.clear()
            shown.clear()
            frameGenerations.clear()
            frameSequences.clear()
            frameMembers.clear()
            structureOfDisplay.clear()
            fullPacketCache.clear()
            snapshot
        }
        // 未结清的 destroy 一并放弃：retire 是一次性的，之后任何迟到的区域任务回调（ack）
        // 都会返回 false，因此这些 id 不会被二次归还。
        val stranded = synchronized(lock) {
            val copy = ArrayList(destroyJobs)
            destroyJobs.clear()
            copy
        }
        for (job in stranded) {
            if (destroyBarrier.retire(job.ticket)) ids.release(job.entityId)
        }
        // 释放 ID 池里的全部占用，避免重载后水位虚高（显示实体数量是持续增删的）
        for (display in all) ids.release(display.id)
        if (wasAvailable) {
            for (display in all) {
                val packet = VirtualTransport.destroy(display.id) ?: continue
                for (player in Bukkit.getOnlinePlayers()) {
                    onPlayerThread(player) { VirtualTransport.send(player, packet) }
                }
            }
        }
        warned.clear()
        available = false
        initialized = false
        plugin = null
        unavailableReason = null
    }

    // ── 诊断 ──────────────────────────────────────────────────────────

    /** `/mucreate virtualtest` 用的状态摘要。 */
    fun statusLine(): String {
        val count = synchronized(lock) { displays.size }
        val viewers = synchronized(lock) { shown.values.sumOf { it.size } }
        val pending = synchronized(lock) { destroyJobs.size }
        return "available=$available 实体=$count 已下发=$viewers ID池=${ids.allocatedCount} " +
            "待清理=$pending " +
            "通道=${if (VirtualTransport.rawChannelOnly) "NMS直发" else "ProtocolLib"} " +
            "批量flush=${if (NmsBridge.canControlFlush()) "可用" else "不可用"} " +
            "不可用原因=${unavailableReason ?: "无"}"
    }

    /**
     * 发包链路的实际计数（编码 / 建包 / 缓存命中 / 发送 / flush / 排队延迟）。
     *
     * 这些数只描述**本插件自己的动作次数**，不是带宽估算：一个元数据包里有几个
     * `DataValue` 才有字节数含义，本方法不猜。
     */
    fun metricsLine(): String = VirtualDiagnostics.line()

    /**
     * 不可用时的详细诊断（`/mucreate virtualtest` 在降级时逐行发给玩家）。
     *
     * 内容刻意贴到"这一版的实际签名"这一层：构造器对不上时，最后两行会直接给出
     * 我们期望的参数列表与服务器实际的参数列表，照抄就能改 [NmsBridge]。
     */
    fun diagnostics(): List<String> {
        val out = ArrayList<String>(8)
        out += "§7[virtual/diag] NmsBridge：${NmsBridge.failureReason ?: "锚点已解析"}"
        out += "§7[virtual/diag] 最后一步失败：${VirtualTransport.lastFailure ?: "无"}"
        out += "§7[virtual/diag] 元数据失败槽位：${VirtualMetadata.lastFailure ?: "无"}"
        out += "§7[virtual/diag] 发送通道：${if (VirtualTransport.rawChannelOnly) "NMS 直发" else "ProtocolLib"}"
        out += "§7[virtual/diag] 批量 flush 能力：" +
            (if (NmsBridge.canControlFlush()) "可用（Connection#send(packet,null,false) + 末包 flush）"
            else "不可用（逐包 flush，行为与优化前相同）")
        out += "§7[virtual/diag] 计数：" + VirtualDiagnostics.line()
        for (line in NmsBridge.describeConstructors()) {
            out += "§7[virtual/diag] $line"
        }
        return out
    }

    /** 当前登记的实体快照（诊断用）。 */
    fun snapshot(): List<VirtualDisplay> = synchronized(lock) { ArrayList(displays.values) }

    // ── 监听 ──────────────────────────────────────────────────────────

    /**
     * 玩家侧同步。
     *
     * join / respawn / 换世界都要**延后一 tick**：事件触发时客户端还没完成
     * 维度切换与实体表清理，立刻发的生成包会被丢弃或残留到旧世界。
     */
    private class SyncListener : Listener {

        @EventHandler
        fun onJoin(event: PlayerJoinEvent) = later(event.player)

        @EventHandler
        fun onRespawn(event: PlayerRespawnEvent) = later(event.player)

        @EventHandler
        fun onChangedWorld(event: PlayerChangedWorldEvent) = later(event.player)

        @EventHandler
        fun onQuit(event: PlayerQuitEvent) {
            synchronized(lock) { shown.remove(event.player.uniqueId) }
            // 排进该玩家 EntityScheduler 的 destroy 任务可能因退出而永不执行 →
            // 由这里替它签收，否则票永不结清、id 被永久占住（ID 池泄漏）。
            runCatching { ackDestroysForViewer(event.player.uniqueId) }
        }

        /**
         * 世界卸载：该世界的虚拟实体全部摘除。
         *
         * 必须做，因为 `VirtualDisplay` 只持有一份 `Location` 副本，世界卸载后那个
         * `World` 对象就废了；若不摘除，重新加载同名世界会拿到**另一个** World 实例，
         * `display.world !== player.world` 恒成立，这些实体从此永远不会再被下发，
         * 也不会被任何逻辑回收 —— 纯泄漏。
         */
        @EventHandler
        fun onWorldUnload(event: org.bukkit.event.world.WorldUnloadEvent) {
            runCatching { releaseWorld(event.world, onlyChunkBound = false) }
        }

        /**
         * 区块卸载：只摘除**随区块存在**的虚拟实体（[VirtualDisplay.boundToChunk]）。
         *
         * 虚拟实体在服务端不存在，区块卸载不会让它们失效；不摘就是「区块已经空了，
         * 客户端还在看那堆东西」，而且区块重新加载后与重建的实体叠成双份。
         * 跟随玩家的实体（悬停面板/数值框/取放点）不绑定区块，因此不受影响。
         */
        @EventHandler
        fun onChunkUnload(event: org.bukkit.event.world.ChunkUnloadEvent) {
            val chunk = event.chunk
            runCatching { releaseChunk(chunk.world, chunk.x, chunk.z) }
        }

        /** 自己停用时清干净，不必依赖主插件改 onDisable。 */
        @EventHandler
        fun onPluginDisable(event: PluginDisableEvent) {
            if (event.plugin === plugin) shutdown()
        }

        /**
         * 延后一 tick 让该玩家重新收敛。
         *
         * 用 `EntityScheduler.runDelayed` 而不是 `RegionScheduler` + `player.location`：
         * 后者要在**当前**线程读玩家坐标，Folia 下这本身就是非法的跨区读。
         */
        private fun later(player: Player) {
            val p = plugin ?: return
            runCatching {
                player.scheduler.runDelayed(p, { _ -> runCatching { reconcile(player) } }, null, 1L)
            }.onFailure {
                runCatching { Bukkit.getScheduler().runTaskLater(p, Runnable { reconcile(player) }, 1L) }
            }
        }
    }
}

/**
 * 一次 flush 的**纯逻辑计划**：先算「谁在收」，再决定「编码谁、谁收哪些包」。
 *
 * ## 为什么单独抽出来
 *
 * 这几条是本模块最容易"看起来对、实际错"的判断，而且全部可以在**没有服务端**的环境里
 * 验证（不碰 Bukkit、不碰 NMS、不碰玩家对象）：
 * - **无观众就不该编码**：值已经写在 [VirtualDisplay] 上，下一位观众走 spawn + 全量
 *   metadata 拿最新姿态，所以"跳过编码"是无损的 —— 但这条一旦写错，
 *   表现是"没人看的时候实体状态停更"，实机上极难复现；
 * - **同一实体同一 tick 只能产生一个 metadata**：脏槽位是 `Set`，合并由
 *   [VirtualEntityHub.markDirty] 保证；计划层必须仍然只吐一个 `Target`；
 * - **私有 viewers（`VirtualVisibility.Only`）不能被"顺手发给所有人"**：
 *   `shown` 是唯一权威，计划只按它反查；
 * - **观众扇出**是真实投递次数（包 × 观众），比"建包次数"更能解释带宽。
 *
 * [VirtualEntityHub.flushTick] 的锁内决策**只**走这里，所以测试驱动的是生产路径本身，
 * 不是另写一份"预算函数"自证。
 *
 * @author linmumua
 */
internal object VirtualFramePlan {

    /** 一帧里一个实体要编码的目标。 */
    class Target(
        val entityId: Int,
        /** 本帧**合并后**的最终槽位集合（`Set` 语义：同 tick 多次写只留一份合并结果）。 */
        val slots: Set<VirtualMetadata.Slot>,
        /** 本帧真正要收它的观众（按 [VirtualEntityHub] 里 `shown` 的插入顺序）。 */
        val viewers: List<UUID>,
    )

    /** 一帧的完整计划。 */
    class Plan(
        /** 需要编码的实体，保持脏表插入顺序；**无观众的实体不会出现在这里**。 */
        val targets: List<Target>,
        /** 因为没有观众被跳过的实体 id（脏标记可以安全丢弃）。 */
        val skippedNoViewer: List<Int>,
        /** 因为槽位为空被跳过的实体 id。 */
        val skippedEmpty: List<Int>,
        /** 观众 → 本帧该发给它的实体 id（保持 [targets] 顺序，可直接断言一实体一条）。 */
        val batches: Map<UUID, List<Int>>,
    )

    /**
     * @param dirty 脏表：实体 id → 待发槽位
     * @param shown 「已下发集合」：玩家 → 该玩家已收到的实体 id（下发/私有可见性的唯一权威）
     */
    fun plan(
        dirty: Map<Int, Collection<VirtualMetadata.Slot>>,
        shown: Map<UUID, Set<Int>>,
    ): Plan {
        // 观众反查：一次 O(已下发总数)，替代「玩家 × 每帧实体」的双层过滤
        val viewersById = HashMap<Int, MutableList<UUID>>(shown.size * 2)
        for ((playerId, ids) in shown) {
            for (id in ids) viewersById.getOrPut(id) { ArrayList(2) } += playerId
        }

        val targets = ArrayList<Target>(dirty.size)
        val skippedNoViewer = ArrayList<Int>(4)
        val skippedEmpty = ArrayList<Int>(2)
        for ((id, slots) in dirty) {
            if (slots.isEmpty()) {
                skippedEmpty += id
                continue
            }
            val viewers = viewersById[id]
            if (viewers == null) {
                skippedNoViewer += id
                continue
            }
            // 逐个实体只产出一个 Target：这就是「一帧最多 1 个 metadata」的来源
            targets += Target(id, LinkedHashSet(slots), viewers)
        }
        if (targets.isEmpty()) return Plan(targets, skippedNoViewer, skippedEmpty, emptyMap())

        val batches = LinkedHashMap<UUID, MutableList<Int>>(targets.size)
        for (target in targets) {
            for (viewer in target.viewers) {
                batches.getOrPut(viewer) { ArrayList(4) } += target.entityId
            }
        }
        return Plan(targets, skippedNoViewer, skippedEmpty, batches)
    }
}

/**
 * 一条 destroy 投递任务。
 *
 * `entityId` 在它结清（引用计数归零 / 被放弃）之前**不会被归还到 ID 池**，
 * 这是 [VirtualEntityHub] 防止「迟到的 destroy 杀掉复用同 id 的新实体」的唯一手段。
 *
 * 状态与计数都受 [VirtualEntityHub] 的 `lock` 保护；只有 `DELIVERED` 之后才可能被签收。
 *
 * @author linmumua
 */
internal class DestroyJob(
    val entityId: Int,
    /** 真正收过这个实体的玩家（只有他们需要 destroy）。 */
    val viewers: List<UUID>,
    /** 引用计数票，见 [DestroyBarrier]。 */
    val ticket: DestroyBarrier.Ticket,
) {
    /** 投递状态：只有 [READY] 的任务会被 tick 侧捡起来重试。 */
    var state: Int = READY

    /** 建包失败重试次数。 */
    var attempts: Int = 0

    companion object {
        /** 待投递（含建包失败待重试）。 */
        const val READY = 0

        /** 正在投递（已有一方抢到，别的线程不许重复建包/重复签收）。 */
        const val DELIVERING = 1

        /** 已经投递出去，等待各观众签收。 */
        const val DELIVERED = 2
    }
}

/**
 * destroy 投递的**引用计数屏障**：决定「什么时候才允许把 id 还回 ID 池」。
 *
 * ## 为什么需要"引用计数"而不是"提交完就归还"
 *
 * [VirtualEntityHub.reconcile] 本身跑在玩家区域线程上，并在 add 循环里**同步**调用
 * `spawnFor` —— 它不走队列。所以"把 destroy 任务提交到玩家队列，然后立刻归还 id"
 * 并不能保证执行顺序：
 *
 * ```
 * T1 玩家区域线程：reconcile 算完目标集合，暂停在 add 循环前
 * T2 别的线程    ：detach 提交 destroy 任务（排队，尚未执行）并归还 id
 * T3 别的线程    ：新实体 allocate 拿到同一个 id
 * T1 恢复        ：add 循环命中新实体 → 同步 spawn 发出
 * 队列里的老 destroy 这才执行   → 刚出现的新实体被抹掉
 * ```
 *
 * 把归还绑在「每个目标观众的 destroy 任务**实际执行完**」上，T3 就根本拿不到同一个 id，
 * 这条竞态在结构上不成立 —— 不依赖任何 tick 延迟经验值。
 *
 * ## 一次性语义（跨停用/迟到回调不二次归还）
 *
 * [ack] / [retire] 共享同一个 `settled` 标志：**结清之后所有调用一律返回 `false`**。
 * 因此"停用时 retire"与"迟到的区域任务 ack"同时发生时，只有一方能拿到 `true`，
 * 调用方据此 `ids.release` 恰好一次。
 *
 * 纯逻辑、无 Bukkit 依赖，可直接离线单测。
 *
 * @author linmumua
 */
internal class DestroyBarrier {

    /**
     * 一次 destroy 投递的引用计数票。
     *
     * 未签收的集合是**按玩家 UUID** 记的，而不是一个整数：
     * - 玩家退出时区域任务可能被直接丢弃（永远跑不到），必须能由 quit 路径替它签收；
     * - 同一次签收可能来自两条路径（任务真正执行 / quit），按 UUID 去重才不会重复扣，
     *   否则票会提前归零 → id 提前归还 → 又回到"迟到的 destroy 杀掉新实体"。
     */
    class Ticket internal constructor(
        val entityId: Int,
        viewers: Collection<UUID>,
    ) {
        /** 还没签收的观众。 */
        private val pending: MutableSet<UUID> = LinkedHashSet(viewers)

        private var settledFlag: Boolean = false

        /** 还剩几个观众没签收。 */
        val remaining: Int get() = synchronized(this) { pending.size }

        /** 是否已经结清。 */
        val isSettled: Boolean get() = synchronized(this) { settledFlag }

        /**
         * 幂等签收（调用方须持有本票的锁）。
         *
         * @return 签收后还剩几个；`-1` = 这次不该算（已结清，或这个观众已经签过了）
         */
        internal fun checkoutLocked(viewer: UUID): Int {
            if (settledFlag) return -1
            if (!pending.remove(viewer)) return -1
            return pending.size
        }

        internal fun settleLocked() {
            settledFlag = true
        }

        internal fun isSettledLocked(): Boolean = settledFlag
    }

    /**
     * 开一张票。
     *
     * @param viewers 真正收过该实体的玩家（每一位都要签收一次）
     */
    fun begin(entityId: Int, viewers: Collection<UUID>): Ticket = Ticket(entityId, viewers)

    /**
     * 某个观众签收：destroy 任务执行完、或该观众退出、或（下发时就已离线）视为完成。
     *
     * **幂等**：同一个玩家重复调用只算一次。
     *
     * @return `true` = **这一次**把票结清，调用方必须（且只能）在这里归还 id
     */
    fun ack(ticket: Ticket, viewer: UUID): Boolean = synchronized(ticket) {
        val remaining = ticket.checkoutLocked(viewer)
        if (remaining != 0) return@synchronized false
        ticket.settleLocked()
        true
    }

    /**
     * 放弃剩余签收（建包重试耗尽 / 插件停用）。
     *
     * @return `true` = 这一次结清，调用方归还 id
     */
    fun retire(ticket: Ticket): Boolean = synchronized(ticket) {
        if (ticket.isSettledLocked()) return@synchronized false
        ticket.settleLocked()
        true
    }
}
