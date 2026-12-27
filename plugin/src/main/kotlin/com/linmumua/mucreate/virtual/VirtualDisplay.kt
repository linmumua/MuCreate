package com.linmumua.mucreate.virtual

import net.kyori.adventure.text.Component
import org.bukkit.Color
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.data.BlockData
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.entity.TextDisplay
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.UUID

/**
 * **谁在产生这个展示实体的更新**（诊断用，固定枚举 = 有界）。
 *
 * ## 为什么需要它
 *
 * 发包链路的计数原本只有"包类型"（spawn / metadata / teleport / destroy），
 * 那个维度回答不了本轮真正的问题：**动画更新与扇出到底花在哪个模块上**。
 * 齿轮、运动层、风车、机械臂都是"每帧改变换"，光看 metadata 总量无法区分。
 *
 * ## 为什么是固定枚举而不是字符串
 *
 * 若按结构 id / label 做 `Map<String, Long>`，键的数量随实体数与结构数无界增长，
 * 长跑之后诊断自己就变成内存泄漏。这里的键**只有 6 个**，矩阵大小恒定。
 *
 * ## 谁负责设置
 *
 * - **成组帧提交**（[PacketFrameCommitter]）会自动按结构 id 前缀回填
 *   （`arm@…` → [ARM]，`windmill@…` → [WINDMILL]），这两类不需要改任何代码；
 * - **逐帧直写变换**的模块（旋转显示 / 运动层）没有结构 id，需要由它们的持有者
 *   在创建 display 的 `configure` 里写一行 `d.producer = VirtualProducer.GEAR`
 *   （或 `MOTION_LAYER`）。未设置时保持 [OTHER]，不会被误算到别人头上。
 *
 * ## 已知归因边界（不要当成缺陷，也不要假装没有）
 *
 * 走前缀回填的 [ARM] / [WINDMILL]，在**首次 `commitFrame` 之前**仍是 [OTHER]：
 * 那时实体刚出生，没有任何结构身份可供推断。因此"出生即触发的 spawn 完整 metadata"
 * 会记在 [OTHER] 名下 —— 它确实发生在标注之前，这是事实而不是错配。
 * 首次提交帧之后的更新、以及之后任何一次重新 spawn，都会正确归到 [ARM] / [WINDMILL]。
 *
 * 想让出生那次也准确，只有一条路：创建方在自己的 `configure` 里补同样的那一行
 * （不在本文件租约内，由对应模块持有者落地）。**不要**为此引入按结构 id/label
 * 的映射表 —— 那是无界键。
 *
 * [SAIL] 目前没有生产方标注，静态帆一律是 [OTHER]；不做"六类全覆盖"的宣称。
 *
 * @author linmumua
 */
enum class VirtualProducer(val label: String) {

    /** 未标注（默认）。 */
    OTHER("其他"),

    /** 齿轮 / 旋转显示。 */
    GEAR("齿轮"),

    /** 运动层（MotionLayerTicker 一类）。 */
    MOTION_LAYER("运动层"),

    /** 风车（帆组）。 */
    WINDMILL("风车"),

    /** 机械臂（五件组）。 */
    ARM("机械臂"),

    /** 静态风帆载体。 */
    SAIL("风帆"),
    ;

    companion object {

        /**
         * 从组帧结构身份回填生产者（**只读前缀**，不建任何 map 索引）。
         *
         * 前缀取自实码：`ArmAnimator.structureId()` = `arm@world:x,y,z`，
         * `WindmillSailRender` = `windmill@world:x,y,z`。认不出就返回 [OTHER]，
         * 绝不按结构名猜。
         */
        fun fromStructureId(structureId: String): VirtualProducer = when {
            structureId.startsWith("arm@") -> ARM
            structureId.startsWith("windmill@") -> WINDMILL
            else -> OTHER
        }
    }
}

/**
 * 一个**纯客户端**的展示实体（item_display / block_display / text_display）。
 *
 * ## 与 `world.spawn(...)` 的一对一对应关系
 *
 * 迁移时按下表替换即可（左边是现有代码，右边是本类）：
 *
 * ```kotlin
 * // 之前
 * val d = world.spawn(loc, ItemDisplay::class.java) { d ->
 *     d.setItemStack(item); d.itemDisplayTransform = NONE
 *     d.billboard = FIXED; d.isPersistent = false
 *     d.isVisibleByDefault = false; d.viewRange = 0.5f
 *     d.interpolationDuration = 1; d.interpolationDelay = 0; d.teleportDuration = 0
 *     d.transformation = Transformation(t, lr, s, rr)
 * }
 * player.showEntity(plugin, d)
 *
 * // 之后
 * val d = VirtualDisplay.item(world, loc, item) {
 *     itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
 *     billboard = Display.Billboard.FIXED            // isPersistent 不需要（虚拟实体不落盘）
 *     viewRange = 0.5f
 *     interpolationDuration = 1; interpolationDelay = 0; teleportDuration = 0
 *     transformation = Transformation(t, lr, s, rr)
 * } ?: return fallbackToRealEntity()                 // null = ProtocolLib 不可用
 * d.visibleToNone()                                  // = isVisibleByDefault = false
 * d.visibleTo(player)                                // = player.showEntity(...)
 * ```
 *
 * 之后的每帧操作同样一一对应：
 * | 真实实体 | 虚拟实体 |
 * |---|---|
 * | `d.transformation = t` | `d.transformation = t`（只对变化的分量发包） |
 * | `d.setTransformationMatrix(m)` | `d.setTransformationMatrix(m)` |
 * | `d.setInterpolationDelay(0)` | `d.interpolationDelay = 0` |
 * | `d.teleport(loc)` | `d.teleport(loc)` |
 * | `d.setItemStack(x)` | `d.itemStack = x` |
 * | `player.showEntity(p, d)` / `hideEntity` | `d.visibleTo(p)` / `d.hideFrom(p)` |
 * | `d.remove()` | `d.remove()` |
 * | `d.isValid` | `d.isValid` |
 *
 * ## 线程模型（Folia）
 *
 * 所有 setter 都是**纯内存写**，可以在任意线程调用：它们只把槽位标脏，
 * 真正的发包由 [VirtualEntityHub] 在**玩家所属区域线程**上完成
 * （Folia 下跨区读玩家/发实体包都不合法）。因此本类没有任何线程约束，
 * 迁移时不必再写 `RegionDispatcher.runAtSmart`。
 *
 * 唯一需要注意的是**位置副本**：`location` 永远是创建/传送时给的那份拷贝，
 * 不会去读真实实体（虚拟实体服务端根本不存在），所以不存在跨区读。
 *
 * @author linmumua
 */
class VirtualDisplay internal constructor(
    /** 载荷类型。 */
    val kind: VirtualDisplayKind,
    /** 客户端实体 UUID（用生成包里的 UUID 字段；同一个 id 重发时保持不变，客户端才不会重启插值）。 */
    val uniqueId: UUID,
    initialLocation: Location,
) {

    /**
     * 客户端实体 ID，由 [VirtualEntityHub] 从 [VirtualEntityIdPool] 分配。
     *
     * 尚未登记时为 [UNASSIGNED]；迁移代码不该依赖它的具体数值。
     */
    var id: Int = UNASSIGNED
        internal set

    private val selfLock = Any()

    private var locationCopy: Location = initialLocation.clone()

    /** 位置副本（调用方拿到的是拷贝，改了不会生效；要移动实体请用 [teleport]）。 */
    var location: Location
        get() = locationCopy.clone()
        private set(value) {
            locationCopy = value.clone()
        }

    /** 所在世界；世界被卸载后可能是 `null`。 */
    val world: World? get() = locationCopy.world

    // ── 变换与插值 ────────────────────────────────────────────────────

    /**
     * 变换（平移 × 左旋 × 缩放 × 右旋）。
     *
     * 只会对**真正变化的分量**发包（见 [VirtualTransformDiff]）。
     *
     * ## 写入即快照（为什么必须深拷贝）
     *
     * `Transformation` 只有 getter，但内部四个 `Vector3f`/`Quaternionf` **是可变对象**，
     * 而且调用方普遍复用工作区（`SpinLayerDisplay` 每帧改的是同一个 `renderRotation`、
     * `MotionDisplay` 复用 `renderScale`）。若这里直接持有调用方给的实例：
     * 1. 下一帧调用方原地改它，本字段的内容**跟着变**，`VirtualTransformDiff` 比较时
     *    两边是同一份数据 → 判成「没变」→ 齿轮静止；
     * 2. 或者反过来，上一帧还没 flush，这一帧已经被改写 → flush 拿到的值既不是上一帧
     *    也不是这一帧，整组部件被截在「半帧」上。
     *
     * 因此 setter 一律先深拷贝再保存：本字段是**不可变姿态快照**，帧边界由
     * [VirtualEntityHub] 的合并发包决定，与调用方后续怎么改工作区无关。
     */
    var transformation: Transformation = IDENTITY
        set(value) {
            val snapshot = snapshotOf(value)
            val changed = VirtualTransformDiff.changed(field, snapshot)
            if (changed.isEmpty()) return
            field = snapshot
            val slots = ArrayList<VirtualMetadata.Slot>(4)
            for (part in changed) {
                when (part) {
                    VirtualTransformDiff.Part.TRANSLATION -> slots += VirtualMetadata.Slot.TRANSLATION
                    VirtualTransformDiff.Part.SCALE -> slots += VirtualMetadata.Slot.SCALE
                    VirtualTransformDiff.Part.LEFT_ROTATION -> slots += VirtualMetadata.Slot.LEFT_ROTATION
                    VirtualTransformDiff.Part.RIGHT_ROTATION -> slots += VirtualMetadata.Slot.RIGHT_ROTATION
                }
            }
            markDirty(slots)
        }

    /** 变换插值时长（tick）。1 = 每 tick 更新之间由客户端补间，抹平 20Hz 台阶。 */
    var interpolationDuration: Int = 0
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.INTERP_DURATION)
        }

    /** 变换插值起始延迟（tick）。改成 0 会强制客户端重置插值时钟（等价 `setInterpolationDelay(0)`）。 */
    var interpolationDelay: Int = 0
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.INTERP_START)
        }

    /**
     * **强制**重发插值起点字段，即使它的值一直是 `0`。
     *
     * 客户端只在收到 `DATA_TRANSFORMATION_INTERPOLATION_START_DELTA_TICKS_ID` 的同步时
     * 才把插值起点重置为当前 tick；光发改动的 `leftRotation` **不会**重开插值窗口，
     * 进度会钳在 1.0，画面从「连续补间」退化成「一跳一跳的台阶」。
     *
     * [interpolationDelay] 的 setter 有「值没变就不发包」的去重（这是它的性能前提），
     * 所以每帧必须走这条入口把槽位重新标脏 —— 否则重复写 0 会被 setter 吞掉。
     * 与真实实体的 `setInterpolationDelay(0)`（Paper 走 force 同步，每次写都发包）逐字等价。
     *
     * 同一帧内的变换写入与这里的强制重开由 [VirtualEntityHub] 合并进**同一个**
     * `ENTITY_METADATA`，不会出现「变换发了、插值起点晚一帧」的错位。
     */
    fun forceInterpolationRestart() {
        markDirty(VirtualMetadata.Slot.INTERP_START)
    }

    /**
     * 标记为「随区块存在」：该实体所表现的方块结构消失（区块卸载）时必须被摘除。
     *
     * 虚拟实体在服务端**没有实体**，区块卸载不会让 [isValid] 变假，也不会自动停止下发。
     * 旋转层/外壳/运动层这类「表现某个方块」的实体必须调用本方法，由
     * [VirtualEntityHub] 在 `ChunkUnloadEvent` 里统一回收；而跟随玩家的实体
     * （悬停面板、数值框、取放点边框）**不要**调用，否则玩家所在区块卸载会把面板也摘掉。
     *
     * @return 自身，便于链式写法
     */
    fun boundToChunk(): VirtualDisplay = this.also { it.chunkBound = true }

    /** 是否已 [boundToChunk]。 */
    @Volatile
    internal var chunkBound: Boolean = false
        private set

    /**
     * 当前姿态的一份不可变快照（组帧提交 / 一致读取用）。
     *
     * 走 [VirtualEntityHub.readPose]，与组帧写入共用同一把锁：因此不会读到
     * 「一组里一半已更新」的中间态。直接读 [transformation] 更快，但只保证单字段自身一致。
     */
    fun poseSnapshot(): Transformation = VirtualEntityHub.readPose(this)

    /** 位置/朝向插值时长（tick），对应 Bukkit 的 `teleportDuration`。 */
    var teleportDuration: Int = 0
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.TELEPORT_DURATION)
        }

    // ── 外观 ──────────────────────────────────────────────────────────

    /** 可见距离倍率（1.0 = 原版 64 格）。同时决定服务端把实体发给谁。 */
    var viewRange: Float = 1.0f
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.VIEW_RANGE)
        }

    /** 公告板约束。 */
    var billboard: Display.Billboard = Display.Billboard.FIXED
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.BILLBOARD)
        }

    /** 亮度覆盖；`null` = 跟随世界光照（原版 `NO_BRIGHTNESS_OVERRIDE`）。 */
    var brightness: Display.Brightness? = null
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.BRIGHTNESS)
        }

    var shadowRadius: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.SHADOW_RADIUS)
        }

    var shadowStrength: Float = 1f
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.SHADOW_STRENGTH)
        }

    var displayWidth: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.WIDTH)
        }

    var displayHeight: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.HEIGHT)
        }

    // ── 载荷：物品 ────────────────────────────────────────────────────

    /**
     * 未显式写入时的 Air 载荷（惰性）。
     *
     * 为什么必须惰性：`ItemStack(Material.AIR)` 在 Paper 上走
     * `Bukkit.getUnsafe().createEmptyStack()`，而 `Bukkit.getUnsafe()` 直接读静态
     * `Bukkit.server` —— 纯离线（无服务端）环境里构造 [VirtualDisplay] 会在这里 NPE。
     * 本类除载荷默认值外全是不碰服务端的纯数据（`locationCopy`、[transformation]、枚举、`Color`），
     * 所以把「需要服务端」的默认载荷推迟到**第一次读**，构造就回到纯内存。
     *
     * 读侧语义不变：公开的 [itemStack] 仍然恒为非空 [ItemStack]，且首次求值后缓存，
     * 与原「构造时创建一次、之后一直返回同一实例」一致。生产路径（[VirtualDisplay.item]）
     * 总会显式写入载荷，因此这条默认值在实机上不会被求值。
     */
    @Volatile
    private var itemStackDefault: ItemStack? = null

    /** 展示物品（仅 [VirtualDisplayKind.ITEM]）。 */
    var itemStack: ItemStack
        get() = itemStackDefault ?: ItemStack(Material.AIR).also { itemStackDefault = it }
        set(value) {
            // 这里**刻意不做同值短路**，理由与 [block] 正好相反：
            // `ItemStack` 也是可变对象（`setAmount` / `setType` / `getItemMeta` 原地改），
            // 但它的"同值"有两种都不适合放在热路径上的判定：
            // 1. 引用相等（`===`）会漏掉"同一个实例被改过再赋回来"——那是最常见的真实变化；
            // 2. 结构相等（`equals`）要逐层比 meta，比多发一个槽位贵得多。
            // 因此保持「写入即标脏」，由调用方负责"真的变了才写"（`ArmAnimator` 等已经这么做）。
            itemStackDefault = value
            markDirty(VirtualMetadata.Slot.ITEM)
        }

    /**
     * 物品展示上下文（仅 ITEM）。
     *
     * 协议侧是 `ItemDisplayContext` 的 id；Bukkit 枚举与原版枚举的前 9 项同序
     * （NONE=0 … FIXED=8），所以直接取 `ordinal`。
     */
    var itemDisplayTransform: ItemDisplay.ItemDisplayTransform = ItemDisplay.ItemDisplayTransform.FIXED
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.ITEM_TRANSFORM)
        }

    // ── 载荷：方块 ────────────────────────────────────────────────────

    /**
     * 未显式写入时的默认方块载荷（惰性）。
     *
     * 理由同 [itemStackDefault]：`Material.createBlockData()` 转发到
     * `Bukkit.createBlockData(material)`，同样直接读静态 `Bukkit.server`。
     */
    @Volatile
    private var blockDefault: BlockData? = null

    /**
     * 展示方块（仅 [VirtualDisplayKind.BLOCK]）。
     *
     * ## 写：克隆 + 状态比较（不能比引用）
     *
     * `BlockData` 是**可变**对象（`Directional#setFacing`、`Ageable#setAge` 之类都是原地改），
     * 于是两种"省事"写法都是错的：
     * - 只比引用 `field === value`：调用方复用同一份 `BlockData` 工作区、改完再赋回来时，
     *   引用相同 → 判成"没变" → **真实变化被漏掉**，客户端永远看不到新方块；
     * - 直接存调用方实例：本字段会在调用方下一次原地修改时**跟着变**，
     *   [VirtualEntityHub] 上一帧与这一帧的包指向同一份可变数据（半帧/闪烁）。
     *
     * 所以这里保存私有副本（[BlockData.clone]），并按**状态**比较
     * （[BlockData.matches]：同类型且数据相同，不依赖 `equals` 的实现口径）。
     *
     * ## 读：也给副本
     *
     * 内部存的是快照，直接把它交出去等于把「不标脏就改内部状态」这条路打开：
     * 调用方 `display.block.setFacing(...)` 会静默改掉本字段，而 [VirtualEntityHub]
     * 完全不会知道要发包（脏标记只由 setter 打）。因此读侧同样 [BlockData.clone]。
     *
     * 代价可接受：`Slot.BLOCK` 只在**生成/换方块**时编码（块展示体是静态外壳，
     * 不在每帧路径上），且 `CraftBlockData.clone()` 只复制一份不可变 `BlockState` 引用。
     */
    var block: BlockData
        get() = (blockDefault ?: Material.STONE.createBlockData().also { blockDefault = it }).clone()
        set(value) {
            val current = blockDefault
            if (current != null && current.matches(value)) {
                VirtualDiagnostics.inc(VirtualDiagnostics.Counter.BLOCK_SKIP_SAME)
                return
            }
            blockDefault = value.clone()
            markDirty(VirtualMetadata.Slot.BLOCK)
        }

    // ── 载荷：文本 ────────────────────────────────────────────────────

    /**
     * 展示文本（仅 [VirtualDisplayKind.TEXT]）。
     *
     * `Component` 是不可变树、`equals` 是结构比较，所以同值写入可以直接短路：
     * 悬停面板/数值框每 tick 重设同一份文本是很常见的写法，不去重就是每 tick 一个
     * `ENTITY_METADATA`。与 [interpolationDelay] 的 `0` 不同，文本**不存在**
     * "同值但必须重发才能生效"的语义（插值起点是唯一那种字段），因此这里短路是无损的。
     */
    var text: Component = Component.empty()
        set(value) {
            if (field == value) {
                VirtualDiagnostics.inc(VirtualDiagnostics.Counter.TEXT_SKIP_SAME)
                return
            }
            field = value
            markDirty(VirtualMetadata.Slot.TEXT)
        }

    var lineWidth: Int = 200
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.TEXT_LINE_WIDTH)
        }

    /** 背景色；[defaultBackground] 为 `true` 时客户端用默认背景（半透明黑）。 */
    var backgroundColor: Color = Color.fromARGB(VirtualMetadata.INITIAL_BACKGROUND)
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.TEXT_BACKGROUND)
        }

    /** 是否使用客户端默认背景（原版 `FLAG_USE_DEFAULT_BACKGROUND`）。 */
    var defaultBackground: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.TEXT_BACKGROUND, VirtualMetadata.Slot.TEXT_FLAGS)
        }

    /** 文本不透明度（byte，-1 = 继承）。 */
    var textOpacity: Byte = -1
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.TEXT_OPACITY)
        }

    var shadowed: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.TEXT_FLAGS)
        }

    var seeThrough: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.TEXT_FLAGS)
        }

    var alignment: TextDisplay.TextAlignment = TextDisplay.TextAlignment.CENTER
        set(value) {
            if (field == value) return
            field = value
            markDirty(VirtualMetadata.Slot.TEXT_FLAGS)
        }

    // ── 可见性 ────────────────────────────────────────────────────────

    @Volatile
    internal var visibility: VirtualVisibility = VirtualVisibility.All
        private set

    /**
     * 设置为「全局可见」（对应 `isVisibleByDefault = true`，也是默认值）。
     *
     * 仍受世界与 [viewRange] 约束，不会真的发给全服。
     */
    fun visibleToAll() {
        if (visibility is VirtualVisibility.All) return
        visibility = VirtualVisibility.All
        VirtualEntityHub.onVisibilityChanged(this)
    }

    /** 只发给 [player]（对应 `player.showEntity(plugin, d)`，可在已有白名单上追加）。 */
    fun visibleTo(player: Player) = visibleTo(player.uniqueId)

    /** [visibleTo] 的 UUID 版本（会话/离线玩家场景用）。 */
    fun visibleTo(playerId: UUID) {
        val current = visibility
        when (current) {
            // 已经对所有人可见：再"只发给某人"反而是收窄，容易踩坑，这里按幂等处理
            is VirtualVisibility.All -> return
            is VirtualVisibility.Only -> if (!current.add(playerId)) return
            is VirtualVisibility.None -> visibility = VirtualVisibility.Only(linkedSetOf(playerId))
        }
        VirtualEntityHub.onVisibilityChanged(this)
    }

    /** 谁都不发（实体保留）。 */
    fun visibleToNone() {
        if (visibility is VirtualVisibility.None) return
        visibility = VirtualVisibility.None
        VirtualEntityHub.onVisibilityChanged(this)
    }

    /** 从白名单移除 [player]（对应 `player.hideEntity(plugin, d)`）。 */
    fun hideFrom(player: Player) {
        val current = visibility
        if (current !is VirtualVisibility.Only) return
        if (!current.remove(player.uniqueId)) return
        VirtualEntityHub.onVisibilityChanged(this)
    }

    // ── 移动与生命周期 ────────────────────────────────────────────────

    /**
     * 把实体移到 [location]（绝对坐标 + 朝向）。
     *
     * 同世界改位置走 `ENTITY_TELEPORT`（客户端会按 [teleportDuration] 做插值）；
     * 换世界必须重发（客户端实体表按世界隔离），此时行为等同 [respawn]。
     *
     * ## 同值短路（无损）
     *
     * 位置、朝向、世界**都完全没变**时直接返回：不建包、不派发收敛任务。
     * 跟随玩家的面板/取放点每 tick 都会 `teleport(相同坐标)`，那条路径是纯浪费，
     * 而且它会让 `onMoved` 每 tick 给每个观众排一个任务（扇出放大）。
     *
     * 用**精确相等**而不是"距离小于某阈值"：任何真实移动都会产生不同的 double，
     * 而"差 1e-9 格"这种量级的变化本来就该发（它是插值的输入）。
     * NaN 坐标比较结果为 `false`（判成变了），这是有意的安全方向。
     *
     * @return 永远 `true`；保留返回值只是为了迁移时能直接吃掉原有 `d.teleport(...)` 的 Boolean
     */
    fun teleport(location: Location): Boolean {
        if (!isValid) return false
        if (samePose(locationCopy, location)) {
            VirtualDiagnostics.inc(VirtualDiagnostics.Counter.TELEPORT_SKIP_SAME)
            return true
        }
        val sameWorld = this.locationCopy.world === location.world
        this.location = location
        if (sameWorld) VirtualEntityHub.onMoved(this) else VirtualEntityHub.onRespawn(this)
        return true
    }

    /** 改名（只影响诊断日志）。 */
    var label: String = ""

    /**
     * 产生这个实体的模块（**纯诊断**：不进包内容、不标脏、不影响任何发送判定）。
     *
     * 逐帧直写变换的模块（旋转显示 / 运动层）在创建时写一行即可：
     * ```kotlin
     * display.producer = VirtualProducer.GEAR
     * ```
     * 走 [PacketFrameCommitter] 成组提交的结构会被自动回填（`arm@` / `windmill@`），
     * 不需要设置。未设置时是 [VirtualProducer.OTHER]。
     */
    var producer: VirtualProducer = VirtualProducer.OTHER

    /** 是否仍然有效（未 [remove]、未因发包失败被摘除）。 */
    val isValid: Boolean get() = !removed && VirtualEntityHub.isRegistered(this)

    private var removed = false

    /**
     * 销毁：给所有已下发的玩家发 `DESTROY_ENTITIES` 并回收 ID。
     *
     * 幂等，可在任意线程调用。
     */
    fun remove() {
        if (removed) return
        removed = true
        VirtualEntityHub.detach(this)
    }

    /**
     * 用矩阵整体写入变换（等价 `Display#setTransformationMatrix`）。
     *
     * 矩阵被分解成 `T × R × S`（右旋视为单位）。因此**不能**含剪切/非均匀旋转，
     * 这与现有代码的用法一致（`SpinDisplay` 就是 `translationRotateScale` 造出来的）。
     */
    fun setTransformationMatrix(matrix: Matrix4f) {
        val translation = matrix.getTranslation(Vector3f())
        val scale = matrix.getScale(Vector3f())
        val rotation = matrix.getNormalizedRotation(Quaternionf())
        transformation = Transformation(translation, rotation, scale, Quaternionf())
    }

    // ── 内部 ──────────────────────────────────────────────────────────

    private fun markDirty(vararg slots: VirtualMetadata.Slot) {
        bumpValueVersion()
        VirtualEntityHub.markDirty(this, slots.asList())
    }

    private fun markDirty(slots: Collection<VirtualMetadata.Slot>) {
        bumpValueVersion()
        VirtualEntityHub.markDirty(this, slots)
    }

    /**
     * **值版本**：每次可能改变载荷的值写入都会 +1。
     *
     * 用途只有一个，但很关键：[VirtualEntityHub] 的完整元数据包缓存靠它失效。
     * 缓存键是 `(实体身份, 值版本)`，两者任一变化就必须重新编码 + 建包 —— 否则
     * 新进入视野的玩家会收到一份**过期**的完整元数据（例如旧物品、旧变换），
     * 而 flush 路径又只发改动的槽位，那一帧的差异永远补不回来。
     *
     * 为什么用 [java.util.concurrent.atomic.AtomicLong] 而不是加锁：setter 可以在任意线程调用
     * （见类注释的线程模型），而读侧（hub 的 spawn 路径）在玩家区域线程；这里只需要
     * 「写入对读侧可见」和「不会因为并发自增丢更新」，不需要与其它字段构成事务
     * （值的原子性由 [VirtualEntityHub] 的组帧锁保证）。
     */
    private val versionCounter = java.util.concurrent.atomic.AtomicLong()

    /** 当前值版本（只读）。 */
    internal val valueVersion: Long get() = versionCounter.get()

    private fun bumpValueVersion() {
        versionCounter.incrementAndGet()
    }

    /** 全量标脏（重新生成/换世界重发时用）。 */
    internal fun markEverythingDirty() {
        markDirty(VirtualMetadata.fullSlots(kind))
    }

    internal fun moveInternal(location: Location) {
        this.location = location
    }

    override fun toString(): String = buildString {
        append("VirtualDisplay($kind id=$id")
        if (label.isNotEmpty()) append(" label=$label")
        val at = locationCopy
        append(" @${at.world?.name}:${at.blockX},${at.blockY},${at.blockZ})")
    }

    companion object {

        /** 尚未分配 ID。 */
        const val UNASSIGNED = -1

        /**
         * 两份位置是否**完全相同**（世界身份 + x/y/z + yaw/pitch）。
         *
         * 单独提出来是为了可离线单测：它决定 [teleport] 的同值短路，
         * 而"该短路却没短路"（浪费）与"不该短路却短路"（位置永不更新）都不易在实机上发现。
         *
         * 用世界**身份**（`===`）而不是名字：同名世界重新加载后是另一个 `World` 实例，
         * 客户端实体表按世界隔离，必须当成"换了世界"重发。
         */
        internal fun samePose(a: Location, b: Location): Boolean =
            a.world === b.world &&
                a.x == b.x && a.y == b.y && a.z == b.z &&
                a.yaw == b.yaw && a.pitch == b.pitch

        /** 单位变换。 */
        val IDENTITY: Transformation = Transformation(
            Vector3f(), Quaternionf(), Vector3f(1f, 1f, 1f), Quaternionf(),
        )

        /**
         * 深拷贝一份变换。
         *
         * `Transformation` 的四个分量是可变 JOML 对象，直接持有调用方实例会让
         * 「上一帧的包」和「这一帧的包」指向同一份数据（见 [VirtualDisplay.transformation] 的说明）。
         */
        internal fun snapshotOf(t: Transformation): Transformation = Transformation(
            Vector3f(t.translation),
            Quaternionf(t.leftRotation),
            Vector3f(t.scale),
            Quaternionf(t.rightRotation),
        )

        /**
         * 创建一个虚拟物品展示实体（对应 `world.spawn(loc, ItemDisplay::class.java) { ... }`）。
         *
         * @param item 展示物品（CraftEngine 的模型物品同样适用——但注意 CE 的
         *        `client-bound-model` 物品必须传**已补上模型组件**的那份，
         *        见 `rotation/display/CasingDisplay` 的 `displayItem` 处理）
         * @param configure 属性初始化（等价 spawn 的 consumer，顺序在首次下发之前）
         * @return 句柄；ProtocolLib/NMS 不可用时返回 `null`（**调用方必须回退真实实体**）
         */
        fun item(
            world: World,
            location: Location,
            item: ItemStack,
            configure: VirtualDisplay.() -> Unit = {},
        ): VirtualDisplay? = create(VirtualDisplayKind.ITEM, world, location, configure) { it.itemStack = item }

        /** 创建一个虚拟方块展示实体（对应 `world.spawn(loc, BlockDisplay::class.java) { ... }`）。 */
        fun block(
            world: World,
            location: Location,
            block: BlockData,
            configure: VirtualDisplay.() -> Unit = {},
        ): VirtualDisplay? = create(VirtualDisplayKind.BLOCK, world, location, configure) { it.block = block }

        /** 创建一个虚拟文本展示实体（对应 `world.spawn(loc, TextDisplay::class.java) { ... }`）。 */
        fun text(
            world: World,
            location: Location,
            text: Component,
            configure: VirtualDisplay.() -> Unit = {},
        ): VirtualDisplay? = create(VirtualDisplayKind.TEXT, world, location, configure) { it.text = text }

        private inline fun create(
            kind: VirtualDisplayKind,
            world: World,
            location: Location,
            configure: VirtualDisplay.() -> Unit,
            payload: (VirtualDisplay) -> Unit,
        ): VirtualDisplay? {
            if (!VirtualEntityHub.isAvailable()) return null
            val display = VirtualDisplay(
                kind = kind,
                uniqueId = UUID.nameUUIDFromBytes(
                    "mucreate-virtual-${kind.name}-${location.world?.name}-${System.nanoTime()}".toByteArray(),
                ),
                initialLocation = location,
            )
            payload(display)
            // configure 在首次下发**之前**跑完：与 `world.spawn(loc, cls) { ... }`
            // 的 consumer 同语义（实体进世界前就把外观设好，避免客户端先看到一帧初始态）
            display.apply(configure)
            return VirtualEntityHub.attach(display)
        }
    }
}
