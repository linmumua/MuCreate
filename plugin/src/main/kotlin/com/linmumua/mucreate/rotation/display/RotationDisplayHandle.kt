package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.virtual.RotationVirtualSupport
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.joml.Matrix4f

/**
 * 旋转层四个展示类（[SpinLayerDisplay] / [MotionDisplay] / [CasingDisplay] / [SpinDisplay]）
 * 背后的写入面。
 *
 * ## 只有纯发包实现
 *
 * 用户需求是「所有展示实体改为发包实体（降低开销 + 防 kill）」。本接口因此**只有一个实现**
 * [VirtualRotationHandle]：服务端不生成实体，只给玩家发 `ENTITY_METADATA`。
 * 迁移期的「ProtocolLib / NMS 不可用时退回真实 `ItemDisplay`」降级路径**已移除**，
 * 相应的真实实体实现类一并删除；不可用时由 [RotationDisplayHandles.virtualItem] 返回 `null`，
 * 调用方按各自口径失败（记 warning、置 `dead`、下个 tick 重试），**不再生成真实 Display 兜底**。
 *
 * 接口本身保留，是因为四个展示类都以它作为字段类型、并只调用这里的成员；
 * 删掉接口等于把四个类改成直接持有 [VirtualDisplay]，diff 更大且丢掉
 * 「[needsRegionThread] 是唯一线程口径出口」这层语义。
 *
 * ## 每个成员对应的客户端行为
 *
 * | 接口成员 | [VirtualRotationHandle] 的行为 |
 * |---|---|
 * | `transformation` / `setTransformation` | 只发改动的分量（[VirtualDisplay] 内部按分量 diff） |
 * | `setTransformationMatrix` | 拆成四分量后同上（方案 B 自转件走这条） |
 * | `setInterpolationDuration` | 写插值时长；值没变不去重由调用方负责 |
 * | `restartInterpolation` | 写 `interpolation_delay = 0` **并强制把该槽位标脏** |
 * | `setItem` | 换展示物品 |
 * | `showTo` | `visibleTo(player)`（`visibleToAll` 下是幂等空操作） |
 * | `showNearby` | 空操作（可见性由 hub 按「同世界 + viewRange」收敛） |
 * | `remove` | 发销毁包；幂等 |
 * | `isValid` | 未 remove、且仍登记在 hub 里 |
 *
 * ### 插值起点必须每帧重发
 *
 * 客户端只在收到 `interpolation_delay` 字段同步时才重开插值窗口，**光改变换不会**重开
 * （详见 [RotationVirtualSupport.forceInterpolationRestart]）。[VirtualDisplay] 的 setter 会去重，
 * 所以 [VirtualRotationHandle.restartInterpolation] 额外强制把该槽位标脏。
 * 少了这一步，齿轮会从"连续补间"退化成"一跳一跳的台阶"。
 *
 * ### 可见性口径
 *
 * 四个类统一用 `visibleToAll()`：hub 的收敛逻辑本身就会按「同世界 + 可见距离」筛玩家，
 * 而四个类的 `viewRange` 与各自的展示半径本来就是同一个值（旋转层/运动层 0.5 倍 = 32 格，
 * 外壳/方案 B 1.0 倍 = 64 格，见 `SpinLayerDisplay.VIEW_RADIUS_BLOCKS` 的注释），
 * 因此**实际可见集合逐格相同**。这样做还有一个硬理由：[VirtualDisplay.visibleTo] 每次
 * 调用都会触发 hub 遍历全部在线玩家重新收敛，而旋转层有上千个实例 —— 逐玩家 show 会变成
 * O(层数 × 玩家数) 的调度风暴，`visibleToAll()` 则是 O(1)。
 *
 * ### 线程
 *
 * [needsRegionThread] 是唯一的线程口径出口：虚拟实体的 setter 是纯内存写、发包由 hub 派发到
 * **每个玩家自己的**区域线程，因此**实现侧恒为 `false`**。ticker 用它决定是否省掉一次区域调度。
 *
 * @author linmumua
 */
internal interface RotationDisplayHandle {

    /** 是否已生成且仍可用。 */
    val isValid: Boolean

    /**
     * 写变换 / 展示 / 销毁是否**必须**在该坐标所属区域线程上做。
     *
     * 实现侧恒为 `false`（纯发包，setter 是内存写，发包由 hub 派发到玩家线程）。
     * 调用方读到的 `true` 只来自它自己的 `?: true` 默认值，含义是「**还没有**句柄」，
     * 不再代表「存在真实实体」。
     */
    val needsRegionThread: Boolean

    /** 当前变换（用于「只改平移、保留旋转缩放」这类增量写入）；已失效时 `null`。 */
    val transformation: Transformation?

    /** 整体写入变换。 */
    fun setTransformation(transformation: Transformation)

    /** 用矩阵写入变换（等价 `Display#setTransformationMatrix`）。 */
    fun setTransformationMatrix(matrix: Matrix4f)

    /** 写插值时长。调用方自己去重，这里不做判断。 */
    fun setInterpolationDuration(ticks: Int)

    /**
     * 重开客户端插值窗口，等价 `Display#setInterpolationDelay(0)`。
     *
     * **必须每帧调用**（哪怕值一直是 0），否则客户端不会重开插值窗口。
     */
    fun restartInterpolation()

    /** 换展示物品。 */
    fun setItem(stack: ItemStack)

    /** 对单个玩家展示（`visibleToAll` 下是幂等空操作）。 */
    fun showTo(player: Player)

    /** 对附近玩家展示（空操作，hub 自己按可见距离收敛）。 */
    fun showNearby()

    /** 销毁。可重复调用；任意线程安全。 */
    fun remove()
}

/**
 * 纯发包实现：服务端不存在实体，因此不会被 `/kill` 清掉、也不占实体表。
 *
 * 所有 setter 都是纯内存写 + 标脏，[VirtualEntityHub] 每 tick 把脏槽位合并成
 * **一个** `ENTITY_METADATA`，并在**每个玩家自己的**区域线程上发出。
 */
internal class VirtualRotationHandle(
    private val display: VirtualDisplay,
) : RotationDisplayHandle {

    override val isValid: Boolean get() = display.isValid

    override val needsRegionThread: Boolean get() = false

    override val transformation: Transformation?
        get() = if (display.isValid) display.transformation else null

    override fun setTransformation(transformation: Transformation) {
        display.transformation = transformation
    }

    override fun setTransformationMatrix(matrix: Matrix4f) {
        display.setTransformationMatrix(matrix)
    }

    override fun setInterpolationDuration(ticks: Int) {
        display.interpolationDuration = ticks
    }

    override fun restartInterpolation() {
        // 先写 0（首次会发、之后被去重），再强制把该槽位标脏 —— 每帧都要重发，见接口注释。
        display.interpolationDelay = 0
        RotationVirtualSupport.forceInterpolationRestart(display)
    }

    override fun setItem(stack: ItemStack) {
        display.itemStack = stack
    }

    override fun showTo(player: Player) {
        // visibleToAll 下是幂等空操作；保留是为了「有人显式点名展示」时不丢语义。
        display.visibleTo(player)
    }

    override fun showNearby() {
        // 空操作：可见性由 hub 按「同世界 + viewRange」在每个玩家自己的区域线程上收敛，
        // 这里再去遍历 world.players 只会制造跨区读 + O(层数×玩家数) 的调度。
    }

    override fun remove() {
        display.remove()
    }
}

/**
 * 创建虚拟展示实体的统一入口：**纯发包，没有任何真实实体兜底**。
 *
 * 现存四个展示类在各自 `spawnNow()` 里直接构造 [VirtualRotationHandle]（等价，
 * 因为每类的 `configure` 与 `createChunkBound*` 入口不同）；新建依赖此视觉的代码
 * 应经由 [virtualItem]，以便「可用性检查 + `visibleToAll` 口径」只有一处。
 */
internal object RotationDisplayHandles {

    /** hub 是否可用（ProtocolLib + NMS 探测都通过）。 */
    fun virtualAvailable(): Boolean = runCatching { VirtualEntityHub.isAvailable() }.getOrDefault(false)

    /**
     * 建一个虚拟物品展示实体。
     *
     * [configure] 在首次下发**之前**跑完，与 `world.spawn(loc, cls) { ... }` 的 consumer 同语义
     * —— 区别只是服务端不会生成实体。
     *
     * @return 句柄；发包后端不可用或创建失败时 `null`。
     *         `null` 是**明确失败**：调用方必须拒绝建立依赖该视觉的结构
     *         （不扣物品、不移除原方块），并把 [VirtualEntityHub.unavailableReason] 记入诊断；
     *         **不得**改为生成真实 `ItemDisplay` 兜底。
     */
    fun virtualItem(
        world: World,
        location: Location,
        item: ItemStack,
        configure: VirtualDisplay.() -> Unit,
    ): RotationDisplayHandle? {
        if (!virtualAvailable()) return null
        val display = runCatching { VirtualDisplay.item(world, location, item, configure) }.getOrNull()
            ?: return null
        // 四个类的可见性统一交给 hub 按「同世界 + viewRange」收敛（见接口 KDoc 的可见性口径）。
        display.visibleToAll()
        return VirtualRotationHandle(display)
    }
}
