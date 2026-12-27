package com.linmumua.mucreate.virtual

import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Entity
import java.util.UUID

/**
 * **纯包家具托管**：一件「服务端没有实体、只有包」的家具的全部记录 ——
 * 身份、格位、姿态、碰撞、交互，以及它由哪些虚拟展示实体组成。
 *
 * ## 为什么需要这一层（而不是让各模块自己记）
 *
 * 家具从「CE 家具实体」迁到「纯包视觉」之后，服务端世界里**什么都不剩**：
 * 没有 `ItemDisplay` 根实体可以查、没有 PDC 可以读、`/kill @e` 也找不到。
 * 于是「这一格是不是我的家具」「拆掉要回收什么」「右键该走哪条业务」这三件事
 * 全部失去了数据来源。本类就是补这个来源：**先登记，后查询，只认登记**。
 *
 * ## 所有权：只认「确切登记」，不猜
 *
 * 迁移期最容易写错、也最危险的一段是「把旧世界的 CE 家具认领过来」。本类只允许
 * 两种**确切**的所有权证据：
 *
 * 1. **已登记的 UUID**：[adoptLegacy] 传入的实体，必须能被 CE 自己的运行期 API
 *    （`CraftEngineFurniture.getLoadedFurnitureByMetaEntity`）认出是家具，
 *    并读出它的 `uuid()`；此后该 UUID 就是所有权凭据（[owns]）。
 * 2. **已登记的记录**：[lookup] 按格位命中本类的记录。
 *
 * **明确不做**的事（这些在别处已经造成过误删）：
 * - 不按「附近 N 格内 id 是 `create:*` 的家具」来猜归属 —— 相邻两件同 id 家具会被互相删掉；
 * - 不按物品 id 前缀 `create:*` 猜归属 —— 那是全服共享的命名空间，不是本插件的标记；
 * - 不按「非持久化实体」猜归属 —— 任何插件都可能生成非持久化展示实体；
 * - 不运行全服 `kill`，不清理不认识的实体。
 *
 * ## 不重复造第二视觉
 *
 * 一条记录的视觉来源是**排他**的：
 * - [VisualSource.PLUGIN_PACKET]：由本插件用 [VirtualDisplay] 发包，成员登记在 [Record.displays]；
 * - [VisualSource.CRAFTENGINE]：视觉由 CE 自己发包，本类**拒绝**再挂插件展示实体。
 *
 * CE 已经有发包元素的位置如果又造一份插件视觉，玩家会看到两层模型互相闪烁；
 * 因此 [addDisplay] 在 [VisualSource.CRAFTENGINE] 上直接返回 `false` 并说明原因。
 *
 * ## CE 的真实根：必须靠证据，不能预设
 *
 * CE 的家具**可能有**真实 `ItemDisplay` 根，也可能只是发包元素，两者在不同版本/不同元素
 * 配置下都可能出现。因此 [Record.rootKind] 是三态而不是布尔：
 * - [RootKind.REAL_ENTITY]：**只有**通过 [observeRealRoot] 拿到确切实体 UUID 才会置成这个值；
 * - [RootKind.PACKET_ONLY]：由调用方在「已确认该结构零真实根」时显式声明；
 * - [RootKind.UNKNOWN]：默认值。没证据就是未知，**不得**据此宣称「已清零」或「有根需要删」。
 *
 * ## 线程
 *
 * 全部记录操作都在一把锁内完成，任意线程可调用。格位里的 `World` 用 [World.getUID] 标识，
 * 不持有 `World` 对象（世界卸载后对象失效，见 [VirtualEntityHub] 的世界生命周期处理）。
 *
 * @author linmumua
 */
object PacketFurnitureHost {

    /** 视觉来源（排他）。 */
    enum class VisualSource {
        /** 本插件用 [VirtualDisplay] 发包。 */
        PLUGIN_PACKET,

        /** CE 自己发包；本插件不得再挂展示实体。 */
        CRAFTENGINE,
    }

    /**
     * 真实根实体的判定状态。
     *
     * **默认 [UNKNOWN]**：没有证据就不能当成「有真实根」也不能当成「零真实根」。
     */
    enum class RootKind {
        UNKNOWN,
        REAL_ENTITY,
        PACKET_ONLY,
    }

    /** 世界 + 方块坐标。世界用 UUID 标识，避免持有会失效的 [World] 对象。 */
    data class Cell(val worldId: UUID, val x: Int, val y: Int, val z: Int) {

        /** 区块坐标。 */
        val chunkX: Int get() = x shr 4
        val chunkZ: Int get() = z shr 4

        override fun toString(): String = "Cell($x,$y,$z)"

        companion object {
            fun of(world: World, x: Int, y: Int, z: Int): Cell = Cell(world.uid, x, y, z)
        }
    }

    /**
     * 姿态。
     *
     * @param yaw 水平朝向（度）
     * @param pitch 垂直朝向（度）
     * @param baseY 实体/模型基准 Y（CE 家具的 ground/wall/ceiling 变体常带半像素偏移）
     */
    data class Pose(val yaw: Float, val pitch: Float = 0f, val baseY: Double = 0.0)

    /** 一个轴对齐碰撞盒（相对格最小角的偏移，单位格）。 */
    data class Box(
        val minX: Double, val minY: Double, val minZ: Double,
        val maxX: Double, val maxY: Double, val maxZ: Double,
    ) {
        init {
            require(maxX >= minX && maxY >= minY && maxZ >= minZ) { "碰撞盒必须 min <= max：$this" }
        }

        override fun toString(): String = "Box($minX,$minY,$minZ → $maxX,$maxY,$maxZ)"
    }

    /**
     * 交互记录。
     *
     * @param hitbox 可点击范围（相对格最小角）；`null` = 不可点击
     * @param key 业务路由键（例如 `belt.take` / `shaft.insert` / `arm.point`）。
     *        本类只存与转发，不认识具体业务 —— 由监听器按 key 分派。
     */
    data class Interaction(val hitbox: Box?, val key: String?)

    /**
     * 一条家具记录。
     *
     * 除 [displays] 外都是不可变字段；[displays] 用写时复制，读侧拿到的是快照。
     */
    class Record internal constructor(
        /** 格位。 */
        val cell: Cell,
        /** 家具身份：CE id（不含命名空间，如 `shaft`）或插件自有 id。 */
        val furnitureId: String,
        /** 变体名（CE 的 ground/wall/ceiling 等）；未知为 `null`。 */
        val variant: String?,
        /** 姿态。 */
        pose: Pose,
        /** 碰撞盒（世界坐标系下相对 [cell] 最小角的偏移）。 */
        collision: List<Box>,
        /** 交互记录。 */
        interaction: Interaction,
        /** 视觉来源。 */
        val visualSource: VisualSource,
        /** 真实根判定状态（默认 [RootKind.UNKNOWN]）。 */
        rootKind: RootKind,
        /** 真实根实体 UUID；只有 [RootKind.REAL_ENTITY] 时才非空。 */
        rootUuid: UUID?,
        /** 所有权标记（哪个模块/哪次装配登记的），用于精确迁移与冲突判定。 */
        val ownerTag: String,
        /** 已登记的插件发包成员。 */
        displays: List<VirtualDisplay>,
    ) {

        @Volatile
        var pose: Pose = pose
            internal set

        @Volatile
        var collision: List<Box> = collision
            internal set

        @Volatile
        var interaction: Interaction = interaction
            internal set

        @Volatile
        var rootKind: RootKind = rootKind
            internal set

        @Volatile
        var rootUuid: UUID? = rootUuid
            internal set

        @Volatile
        var displays: List<VirtualDisplay> = displays
            internal set

        override fun toString(): String =
            "Record(${cell} id=$furnitureId variant=$variant pose=$pose visual=$visualSource " +
                "root=$rootKind displays=${displays.size} owner=$ownerTag)"
    }

    /** CE 家具的一条读取结果（**只**来自 CE 运行期 API 的证据）。 */
    data class LegacyFurniture(
        /** CE id（不含命名空间）。 */
        val id: String,
        /** 家具根实体 UUID（所有权凭据）。 */
        val uuid: UUID?,
        /** 家具位置（CE 给出，可能带半像素偏移）。 */
        val location: Location?,
    )

    private val lock = Any()

    /** 格位 → 记录。 */
    private val byCell = LinkedHashMap<Cell, Record>()

    /** 已认领的真实根 UUID → 格位（所有权凭据表）。 */
    private val byRootUuid = HashMap<UUID, Cell>()

    /** 已认领的真实根 UUID → 所有权标记（冲突判定用）。 */
    private val rootOwner = HashMap<UUID, String>()

    // ── 登记 ──────────────────────────────────────────────────────────

    /**
     * 登记（或整体替换）一件家具。
     *
     * 同格位重复登记会**替换**旧记录并返回它，调用方负责先释放旧记录里的展示实体
     * （见 [release] 的返回值）—— 这里不自动删，因为「替换」和「拆除」是两件事。
     *
     * ## 覆盖时对真实根映射的处理
     *
     * 旧记录若挂了「真实根 UUID」（[byRootUuid] / [rootOwner] 两张表），替换后那两行
     * 会变成**过期映射**：UUID 仍指向这一格，但这一格的记录已经换人/换件。
     * 后果是 `owns(uuid)` 继续对旧实体返回 true —— 迁移代码据此认定「这个实体是我的」
     * 并去做破坏性操作，实际已经不是了。
     *
     * 因此覆盖时**清掉被替换记录自己的**根映射，但三条限制保证不会误伤：
     * 1. 只清 `byRootUuid[uuid] == 本格` 的项（已被其它记录重新指认的不动）；
     * 2. 只清 `rootOwner[uuid] == 被替换记录的 ownerTag` 的项（**不抢别人的所有权**）；
     * 3. 新记录一律从 [RootKind.UNKNOWN] 起步，**不继承**旧记录的根证据。
     *
     * @param expectedOwnerTag 非空时要求该格现有记录属于这个 owner（装配/替换的所有权守卫）。
     *        不匹配则**不改动任何记录**、返回现有记录，并把原因记进 [lastFailure]。
     *        默认 `null` = 保持既有行为（直接替换）。
     */
    fun register(
        cell: Cell,
        furnitureId: String,
        variant: String?,
        pose: Pose,
        collision: List<Box> = emptyList(),
        interaction: Interaction = Interaction(null, null),
        visualSource: VisualSource = VisualSource.PLUGIN_PACKET,
        ownerTag: String,
        expectedOwnerTag: String? = null,
    ): Record = synchronized(lock) {
        val existing = byCell[cell]
        if (existing != null) {
            if (expectedOwnerTag != null && existing.ownerTag != expectedOwnerTag) {
                // 所有权不匹配：拒绝覆盖，返回原记录让调用方明确失败
                lastFailure = "格位 $cell 已由 ${existing.ownerTag} 登记，拒绝被 $ownerTag 覆盖"
                return@synchronized existing
            }
            forgetRootLocked(existing.rootUuid, cell, existing.ownerTag)
        }
        val record = Record(
            cell = cell,
            furnitureId = furnitureId,
            variant = variant,
            pose = pose,
            collision = collision,
            interaction = interaction,
            visualSource = visualSource,
            rootKind = RootKind.UNKNOWN,
            rootUuid = null,
            ownerTag = ownerTag,
            displays = emptyList(),
        )
        byCell[cell] = record
        record
    }

    /**
     * 清掉一条**过期**的真实根映射。
     *
     * 三个条件必须同时满足才动（任一条不满足都说明这行映射已经不归这条记录管）：
     * - `uuid` 非空；
     * - `byRootUuid[uuid]` 仍指向同一个 [cell]（否则已被别的格位重新指认）；
     * - `rootOwner[uuid]` 仍是同一个 [ownerTag]（否则已被别的 ownerTag 认领）。
     *
     * 这是「不盲覆他人所有权」的唯一实现点：只清自己名下的过期行。
     */
    private fun forgetRootLocked(uuid: UUID?, cell: Cell, ownerTag: String) {
        if (uuid == null) return
        if (byRootUuid[uuid] != cell) return
        if (rootOwner[uuid] != ownerTag) return
        byRootUuid.remove(uuid)
        rootOwner.remove(uuid)
    }

    /** 按格位取记录（未登记为 `null`）。任意线程可调。 */
    fun lookup(world: World, x: Int, y: Int, z: Int): Record? =
        lookup(Cell.of(world, x, y, z))

    /** 按格位取记录。 */
    fun lookup(cell: Cell): Record? = synchronized(lock) { byCell[cell] }

    /** 全部记录的快照（诊断/序列化用）。 */
    fun records(): List<Record> = synchronized(lock) { ArrayList(byCell.values) }

    /** 已登记记录数。 */
    val size: Int get() = synchronized(lock) { byCell.size }

    /** 该格是否已登记为「本插件的家具」。 */
    fun isHosted(world: World, x: Int, y: Int, z: Int): Boolean =
        synchronized(lock) { byCell.containsKey(Cell.of(world, x, y, z)) }

    /** 该格是否由 CE 自己发包（本插件**不得**在此再挂视觉）。 */
    fun declaresCraftEngineVisual(cell: Cell): Boolean =
        synchronized(lock) { byCell[cell]?.visualSource == VisualSource.CRAFTENGINE }

    /**
     * 给一条记录挂一个插件发包成员。
     *
     * @return `false` = 拒绝（记录不存在 / 视觉来源是 CE / 该实体已失效）。
     *         拒绝时调用方必须自己释放这个实体，**不要**当成已挂上。
     */
    fun addDisplay(cell: Cell, display: VirtualDisplay): Boolean = synchronized(lock) {
        val record = byCell[cell] ?: return@synchronized false
        if (record.visualSource == VisualSource.CRAFTENGINE) {
            // CE 已经发包画了这一件；再挂一份就是两层模型互相闪。
            return@synchronized false
        }
        if (!display.isValid) return@synchronized false
        if (record.displays.any { it === display }) return@synchronized false
        record.displays = record.displays + display
        true
    }

    /** 摘掉一个成员（不销毁实体本身）。 */
    fun removeDisplay(cell: Cell, display: VirtualDisplay): Boolean = synchronized(lock) {
        val record = byCell[cell] ?: return@synchronized false
        if (record.displays.none { it === display }) return@synchronized false
        record.displays = record.displays.filter { it !== display }
        true
    }

    // ── 所有权与旧 CE 家具 ─────────────────────────────────────────────

    /**
     * 用 CE 运行期 API 读一件实体背后的家具身份。
     *
     * @return `null` = 该实体不是 CE 家具（或 CE 不可用）。**没有证据就不返回任何东西**，
     *         调用方不得据此推断「这格是空气，所以可以删」。
     */
    fun readLegacy(entity: Entity): LegacyFurniture? {
        return runCatching {
            val furniture = CraftEngineFurniture.getLoadedFurnitureByMetaEntity(entity) ?: return@runCatching null
            val id = runCatching { furniture.id() }.getOrNull() ?: return@runCatching null
            val uuid = runCatching { furniture.uuid() }.getOrNull()
            val location = runCatching { furniture.location() }.getOrNull()
            LegacyFurniture(id.value(), uuid, location)
        }.getOrNull()
    }

    /**
     * 认领一件旧 CE 家具（迁移路径的**唯一**入口）。
     *
     * 三条硬约束，缺一不可：
     * 1. 必须能被 [readLegacy] 读出身份（CE 自己的证据）；
     * 2. 必须拿到 `uuid()`（所有权凭据）—— 拿不到就**不认领**，返回 `null`；
     * 3. 同一 UUID 已被别的 [ownerTag] 认领过时拒绝（返回 `null`），不抢别人的东西。
     *
     * 认领**不等于删除**。本方法只登记「这个 UUID 归我」，实体本身怎么处理由调用方决定
     * （例如交给 CE 的 `destroy()`）；本类不做任何按位置/按 id 的批量清除。
     *
     * @return 认领成功的记录；失败返回 `null`（并已把原因记在 [lastFailure]）
     */
    fun adoptLegacy(entity: Entity, cell: Cell, furnitureId: String, variant: String?, pose: Pose, ownerTag: String): Record? {
        val legacy = readLegacy(entity)
        if (legacy == null) {
            lastFailure = "不是 CE 家具（CE API 未认出该实体），拒绝认领"
            return null
        }
        val uuid = legacy.uuid
        if (uuid == null) {
            lastFailure = "CE 家具 ${legacy.id} 读不到 uuid()，没有所有权凭据，拒绝认领"
            return null
        }
        return synchronized(lock) {
            val existingOwner = rootOwner[uuid]
            if (existingOwner != null && existingOwner != ownerTag) {
                lastFailure = "UUID $uuid 已被 $existingOwner 认领，拒绝被 $ownerTag 抢走"
                null
            } else {
                val record = Record(
                    cell = cell,
                    furnitureId = furnitureId.ifEmpty { legacy.id },
                    variant = variant,
                    pose = pose,
                    collision = emptyList(),
                    interaction = Interaction(null, null),
                    visualSource = VisualSource.CRAFTENGINE,
                    rootKind = RootKind.REAL_ENTITY,
                    rootUuid = uuid,
                    ownerTag = ownerTag,
                    displays = emptyList(),
                )
                byCell[cell] = record
                byRootUuid[uuid] = cell
                rootOwner[uuid] = ownerTag
                lastFailure = null
                record
            }
        }
    }

    /**
     * 记录「这件结构的真实根实体是哪一个」（**唯一**能把 [RootKind] 置成
     * [RootKind.REAL_ENTITY] 的入口）。
     *
     * 必须由实际观察到实体的一方调用（例如 CE 元素遍历拿到确切实体）。没有实体就不要调，
     * 保持 [RootKind.UNKNOWN]。
     */
    fun observeRealRoot(cell: Cell, uuid: UUID, ownerTag: String): Boolean = synchronized(lock) {
        val record = byCell[cell] ?: return@synchronized false
        val existingOwner = rootOwner[uuid]
        if (existingOwner != null && existingOwner != ownerTag) return@synchronized false
        // 换根：旧根映射必须跟着失效，否则 owns(旧 UUID) 会永远返回 true
        if (record.rootUuid != null && record.rootUuid != uuid) {
            forgetRootLocked(record.rootUuid, cell, record.ownerTag)
        }
        record.rootKind = RootKind.REAL_ENTITY
        record.rootUuid = uuid
        byRootUuid[uuid] = cell
        rootOwner[uuid] = ownerTag
        true
    }

    /** 显式声明「该结构零真实根」（仅在**已确认**时调用；未确认请保持 [RootKind.UNKNOWN]）。 */
    fun declarePacketOnly(cell: Cell): Boolean = synchronized(lock) {
        val record = byCell[cell] ?: return@synchronized false
        // 声明零真实根 = 之前那条根映射作废，必须一起清（自己名下的才清）
        forgetRootLocked(record.rootUuid, cell, record.ownerTag)
        record.rootKind = RootKind.PACKET_ONLY
        record.rootUuid = null
        true
    }

    /** 该 UUID 是否已被本类确切登记为某件家具的真实根。 */
    fun owns(uuid: UUID): Boolean = synchronized(lock) { rootOwner.containsKey(uuid) }

    /** 该 UUID 的登记格位（未登记为 `null`）。 */
    fun cellOfRoot(uuid: UUID): Cell? = synchronized(lock) { byRootUuid[uuid] }

    /** 该 UUID 的认领者标记（未登记为 `null`）。 */
    fun ownerOfRoot(uuid: UUID): String? = synchronized(lock) { rootOwner[uuid] }

    /**
     * 判断一个实体是否**确实**属于本插件托管（可以安全处理它）。
     *
     * 只有两条路返回 `true`：UUID 已被认领，或它所在格位有本类登记且该实体正是记录里的根。
     * 其余一律 `false` —— 调用方**不得**把 `false` 当成「可以删」。
     */
    fun isOwned(entity: Entity): Boolean {
        val uuid = runCatching { entity.uniqueId }.getOrNull() ?: return false
        if (owns(uuid)) return true
        val loc = runCatching { entity.location }.getOrNull() ?: return false
        val world = loc.world ?: return false
        val record = lookup(world, loc.blockX, loc.blockY, loc.blockZ) ?: return false
        return record.rootUuid == uuid
    }

    // ── 拆除 ──────────────────────────────────────────────────────────

    /**
     * 注销一格，并返回该记录里**所有**插件发包成员（调用方负责 `remove()` 它们）。
     *
     * 只按格位精确注销；不会顺带清理任何实体 —— 拆除实体属于调用方的业务
     * （掉落、退款、方块恢复），本类不替它决定。
     */
    fun release(world: World, x: Int, y: Int, z: Int): List<VirtualDisplay> =
        release(Cell.of(world, x, y, z))

    /** [release] 的格位版本。 */
    fun release(cell: Cell): List<VirtualDisplay> = release(cell, null)

    /**
     * 按格位注销，并可要求「现有记录必须属于 [expectOwnerTag]」。
     *
     * @param expectOwnerTag 非空时，记录不存在**或**归属不匹配都不会改动任何状态，
     *        返回空列表并把原因记进 [lastFailure]。这是给"拆一方块"这类破坏性路径用的：
     *        它必须能区分「我拆的是我装的那件」和「这一格现在是别人装的」，
     *        后者若被当成空结果静默通过，就可能把别人的家具从登记表里抹掉。
     *        默认 `null` = 保持既有行为（不校验归属）。
     * @return 该记录里的插件发包成员（调用方负责 `remove()`）
     */
    fun release(cell: Cell, expectOwnerTag: String?): List<VirtualDisplay> = synchronized(lock) {
        val record = byCell[cell]
        if (record == null) {
            if (expectOwnerTag != null) lastFailure = "格位 $cell 没有登记记录，$expectOwnerTag 的拆除未生效"
            return@synchronized emptyList()
        }
        if (expectOwnerTag != null && record.ownerTag != expectOwnerTag) {
            lastFailure = "格位 $cell 由 ${record.ownerTag} 登记，拒绝被 $expectOwnerTag 拆除"
            return@synchronized emptyList()
        }
        byCell.remove(cell)
        val uuid = record.rootUuid
        if (uuid != null) {
            byRootUuid.remove(uuid)
            rootOwner.remove(uuid)
        }
        record.displays
    }

    /**
     * **只摘掉视觉成员，保留全部持久身份**（区块卸载/临时隐身用）。
     *
     * ## 为什么必须有这一条，不能复用 [release]
     *
     * [release] 是「拆除」语义：它把记录从 [byCell]/[byRootUuid]/[rootOwner] 里删掉，
     * 身份、格位、姿态、碰撞、交互、真实根 UUID 一并消失。拿它处理**区块卸载**会丢身份：
     * 区块卸载只是「客户端暂时看不见」，重新加载必须按原身份把同一件家具重建回来；
     * 台账一删，重启/重载后就没有任何东西知道这格原本是哪 36 件物品中的哪一件 ——
     * 这正是 `PreserveDisplay.retractChunk → retract → release` 造成身份丢失的根因。
     *
     * 因此本方法**只做一件事**：把 [Record.displays] 移出记录并原样返回，
     * 让调用方决定 `remove()` 与否。以下内容一律保持不动：
     * - 记录本身（[byCell] 里仍在）；
     * - 真实根所有权（[byRootUuid]、[rootOwner]）—— **不销毁旧 CE 根**，也不解除认领；
     * - 身份与全部持久字段：[Record.furnitureId]、[Record.variant]、[Record.pose]、
     *   [Record.collision]、[Record.interaction]、[Record.visualSource]、
     *   [Record.rootKind]、[Record.rootUuid]、[Record.ownerTag]。
     *
     * ## 与 [VirtualDisplay.remove] 的关系
     *
     * 本类**没有**任何「实体被移除 → 删记录」的回调（[VirtualDisplay.remove] 只经过
     * `VirtualEntityHub.detach`，不回头动 Host）。所以调用方在没有清除
     * [Record.displays] 的情况下直接 `remove()` 已摘下的实体，也不会波及记录。
     *
     * ## 线程
     *
     * 只改内存台账，任意线程可调用；返回的实体 `remove()` 也只标脏 + 由 hub 在各玩家
     * 区域线程发销毁包，因此**不需要**先切到该方块的 region 线程。
     * 反过来，若要「重建视觉」，创建实体那一步仍须在 region 线程（沿用
     * `RotationVirtualSupport.createChunkBoundItem` / `VirtualDisplay` 工厂的既有约定）。
     *
     * @param expectOwnerTag 非空时要求记录归属必须匹配；不匹配则**不改动任何状态**、
     *        返回空列表并把原因记进 [lastFailure]
     * @return 被摘下的插件发包成员（调用方负责 `remove()`；也可能是空列表）
     */
    fun detachDisplays(cell: Cell, expectOwnerTag: String? = null): List<VirtualDisplay> = synchronized(lock) {
        val record = byCell[cell]
        if (record == null) {
            if (expectOwnerTag != null) lastFailure = "格位 $cell 没有登记记录，$expectOwnerTag 的隐身未生效"
            return@synchronized emptyList()
        }
        if (expectOwnerTag != null && record.ownerTag != expectOwnerTag) {
            lastFailure = "格位 $cell 由 ${record.ownerTag} 登记，拒绝被 $expectOwnerTag 隐身"
            return@synchronized emptyList()
        }
        val detached = record.displays
        if (detached.isEmpty()) return@synchronized emptyList()
        // 只清成员列表；记录的其它字段与两张所有权表都不动（见上方清单）
        record.displays = emptyList()
        detached
    }

    /**
     * 注销某一世界里所有已登记记录（世界卸载时用），返回全部成员。
     *
     * 与 [VirtualEntityHub.releaseWorld] 的区别：那边管的是「虚拟实体」，这边管的是
     * 「家具记录」。两者都要做，否则世界重载后记录会指向一批已经失效的实体。
     */
    fun releaseWorld(world: World): List<VirtualDisplay> = synchronized(lock) {
        val worldId = world.uid
        val removed = ArrayList<VirtualDisplay>(8)
        val cursor = byCell.entries.iterator()
        while (cursor.hasNext()) {
            val (cell, record) = cursor.next()
            if (cell.worldId != worldId) continue
            cursor.remove()
            record.rootUuid?.let { uuid ->
                byRootUuid.remove(uuid)
                rootOwner.remove(uuid)
            }
            removed += record.displays
        }
        removed
    }

    /** 清空全部记录（停用/重载时用），返回全部成员。 */
    fun clear(): List<VirtualDisplay> = synchronized(lock) {
        val removed = ArrayList<VirtualDisplay>(8)
        for (record in byCell.values) removed += record.displays
        byCell.clear()
        byRootUuid.clear()
        rootOwner.clear()
        removed
    }

    // ── 碰撞 / 交互查询（供 A2/A12 的业务路由使用） ─────────────────────

    /** 该格的碰撞盒（未登记或无碰撞返回空列表）。 */
    fun collisionAt(world: World, x: Int, y: Int, z: Int): List<Box> =
        lookup(world, x, y, z)?.collision ?: emptyList()

    /** 该格的交互路由键（未登记或无交互返回 `null`）。 */
    fun interactionKeyAt(world: World, x: Int, y: Int, z: Int): String? =
        lookup(world, x, y, z)?.interaction?.key

    /** 更新姿态（例如 CE 变体重算后）。 */
    fun updatePose(cell: Cell, pose: Pose): Boolean = synchronized(lock) {
        val record = byCell[cell] ?: return@synchronized false
        record.pose = pose
        true
    }

    /** 更新碰撞盒。 */
    fun updateCollision(cell: Cell, boxes: List<Box>): Boolean = synchronized(lock) {
        val record = byCell[cell] ?: return@synchronized false
        record.collision = boxes
        true
    }

    /** 更新交互记录。 */
    fun updateInteraction(cell: Cell, interaction: Interaction): Boolean = synchronized(lock) {
        val record = byCell[cell] ?: return@synchronized false
        record.interaction = interaction
        true
    }

    // ── 持久化（纯数据，不落盘） ────────────────────────────────────────

    /**
     * 导出成纯数据（可直接写 YAML/JSON）。
     *
     * **不做文件 IO**：落盘位置、升级与备份属于资源管理模块的范围（见交接契约），
     * 本类只保证「导出的数据足以无损还原身份/格位/姿态/碰撞/交互」。
     * 展示实体（[Record.displays]）不导出 —— 虚拟实体不可持久化，重启后由各模块重建。
     */
    fun export(): List<Map<String, Any?>> = synchronized(lock) {
        byCell.values.map { r ->
            mapOf(
                "world" to r.cell.worldId.toString(),
                "x" to r.cell.x,
                "y" to r.cell.y,
                "z" to r.cell.z,
                "id" to r.furnitureId,
                "variant" to r.variant,
                "yaw" to r.pose.yaw,
                "pitch" to r.pose.pitch,
                "baseY" to r.pose.baseY,
                "collision" to r.collision.map { b ->
                    listOf(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ)
                },
                "hitbox" to r.interaction.hitbox?.let { b ->
                    listOf(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ)
                },
                "interaction" to r.interaction.key,
                "visual" to r.visualSource.name,
                "rootKind" to r.rootKind.name,
                "rootUuid" to r.rootUuid?.toString(),
                "owner" to r.ownerTag,
            )
        }
    }

    /**
     * 从 [export] 的数据还原记录（展示实体留空，由调用方重建）。
     *
     * 单条数据损坏只跳过该条并记 [lastFailure]，不整体失败。
     *
     * @return 还原成功的条数
     */
    fun restore(rows: List<Map<*, *>>): Int {
        var restored = 0
        for (row in rows) {
            val record = runCatching { recordOf(row) }.getOrNull() ?: continue
            synchronized(lock) {
                // 还原可能覆盖同格已有记录（例如重复恢复）：旧记录的根映射必须先失效，
                // 否则旧 UUID 会一直指向这一格（见 [forgetRootLocked]）
                byCell[record.cell]?.let { forgetRootLocked(it.rootUuid, record.cell, it.ownerTag) }
                byCell[record.cell] = record
                if (record.rootUuid != null) {
                    val uuid = record.rootUuid!!
                    val existingOwner = rootOwner[uuid]
                    if (existingOwner == null || existingOwner == record.ownerTag) {
                        byRootUuid[uuid] = record.cell
                        rootOwner[uuid] = record.ownerTag
                    }
                }
            }
            restored++
        }
        return restored
    }

    private fun recordOf(row: Map<*, *>): Record? {
        val worldId = UUID.fromString(row["world"] as? String ?: return null)
        val x = (row["x"] as? Number)?.toInt() ?: return null
        val y = (row["y"] as? Number)?.toInt() ?: return null
        val z = (row["z"] as? Number)?.toInt() ?: return null
        val id = row["id"] as? String ?: return null
        val pose = Pose(
            yaw = (row["yaw"] as? Number)?.toFloat() ?: 0f,
            pitch = (row["pitch"] as? Number)?.toFloat() ?: 0f,
            baseY = (row["baseY"] as? Number)?.toDouble() ?: y.toDouble(),
        )
        val collision = boxesOf(row["collision"])
        val hitbox = boxesOf(row["hitbox"]).firstOrNull()
        val visual = runCatching { VisualSource.valueOf(row["visual"] as? String ?: "") }
            .getOrDefault(VisualSource.PLUGIN_PACKET)
        val rootKind = runCatching { RootKind.valueOf(row["rootKind"] as? String ?: "") }
            .getOrDefault(RootKind.UNKNOWN)
        val rootUuid = (row["rootUuid"] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        return Record(
            cell = Cell(worldId, x, y, z),
            furnitureId = id,
            variant = row["variant"] as? String,
            pose = pose,
            collision = collision,
            interaction = Interaction(hitbox, row["interaction"] as? String),
            visualSource = visual,
            rootKind = rootKind,
            rootUuid = rootUuid,
            ownerTag = row["owner"] as? String ?: "restore",
            displays = emptyList(),
        )
    }

    private fun boxesOf(raw: Any?): List<Box> {
        val list = raw as? List<*> ?: return emptyList()
        val out = ArrayList<Box>(list.size)
        for (item in list) {
            val numbers = item as? List<*> ?: continue
            if (numbers.size < 6) continue
            val v = numbers.map { (it as? Number)?.toDouble() ?: continue }
            if (v.size < 6) continue
            runCatching { out += Box(v[0], v[1], v[2], v[3], v[4], v[5]) }
        }
        return out
    }

    // ── 诊断 ──────────────────────────────────────────────────────────

    /** 最近一次认领/还原失败的原因（诊断用）。 */
    @Volatile
    var lastFailure: String? = null
        private set

    /** `/mucreate` 诊断用的一行摘要。 */
    fun statusLine(): String = synchronized(lock) {
        val ce = byCell.values.count { it.visualSource == VisualSource.CRAFTENGINE }
        val packet = byCell.size - ce
        val displays = byCell.values.sumOf { it.displays.size }
        val owned = rootOwner.size
        "记录=${byCell.size}（插件发包=$packet CE发包=$ce）成员实体=$displays 已认领根=$owned"
    }
}
