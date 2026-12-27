package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.virtual.RotationVirtualSupport
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.logging.Logger

/**
 * 「方案 B」：用一个 [ItemDisplay] 自己转，替代 模型 播放 `spin` clip。
 *
 * 存在意义：方案 A 靠 模型的 `addLocalRotModifier` 驱动骨骼。若那条路走不通
 * （例如 3.6.0 不给 modifier 想要的角度、或 `animate` 每次都从 0° 重启），
 * 这里是一个不依赖 模型 任何动画机制的替代：**角度完全自己算**，
 * 每 tick 把「绕轴旋转 × 基础矩阵」直接写进 display 的变换。
 *
 * 与 defCoreLib 的关系：tick 动画、`setInterpolationDelay(0)` 重设插值时钟这些做法
 * 参考了它（`CustomBlockRegistry.java` 2135-2153 行、`DisplayAnimation.java`），
 * 但**没有复制代码**（该项目为非商业许可证）。差别：这里的角度来自
 * 全局服务器 tick + 传动网给的转速/方向（[SpinMath.Timeline]），不是每个方块各自起算的固定速度。
 *
 * 线程约定（Folia 硬约束）：生成、改属性、移除**都只在本方块所属区域线程上做**，
 * 一律经 [RegionDispatcher]；因此本类的公开方法可以在任意线程调用。
 *
 * ## 零真实兜底（只有发包虚拟实体）
 *
 * 与旋转层/运动层一致：**只走**虚拟发包实体（见 [RotationDisplayHandle]）。
 * ProtocolLib / NMS 不可用时本类明确失败（记 warning、置 `dead`），**不再回退真实 [ItemDisplay]**。
 *
 * 区块生命周期：虚拟实体在服务端不存在，区块卸载不会让它失效，因此创建时通过
 * [RotationVirtualSupport.createChunkBoundItem] 绑定区块，由 [VirtualEntityHub]
 * 在 `ChunkUnloadEvent` 里统一摘除（否则区块卸载后它会继续每 tick 算角度）。
 *
 * @author linmumua
 */
class SpinDisplay internal constructor(
    /** 调用方给的标识（一般用锚点 label），只用于日志与诊断。 */
    val key: String,
    private val plugin: Plugin,
    private val logger: Logger,
    /** 方块中心坐标的**副本**：Folia 下不能读 `entity.location`（跨区读会抛异常）。 */
    val anchor: Location,
    private val axis: SpinAxis,
    /** 基础矩阵（列主序，含位移 × 旋转 × 缩放），生成时抓一次，之后每 tick 只做 R × base。 */
    private val base: FloatArray,
    initial: SpinMath.Timeline,
    @Volatile private var itemStack: ItemStack,
    private val viewRange: Float,
) {

    /** 当前时间线；变速时整体替换（不可变对象），读路径无锁。 */
    @Volatile
    private var timeline: SpinMath.Timeline = initial

    /** 每 tick 复用的工作区：矩阵数组与 JOML 视图对象（避免热路径分配）。 */
    private val work = FloatArray(SpinMath.MATRIX_SIZE)
    private val workMatrix = Matrix4f()

    /**
     * 背后的展示实体：**优先虚拟发包实体**，ProtocolLib 不可用时降级为真实 [ItemDisplay]
     * （见 [RotationDisplayHandle]）。null 表示「还没生成」或「已失效等生成」。
     */
    @Volatile
    private var handle: RotationDisplayHandle? = null

    /** 是否已生成。 */
    val isSpawned: Boolean get() = handle != null

    /**
     * 写变换是否必须在该坐标所属区域线程上做。
     * 虚拟实体为 `false`；真实实体与「尚未生成」为 `true`。
     */
    val needsRegionThread: Boolean get() = handle?.needsRegionThread ?: true

    /** ticker 每 tick 写入后投递 [tickTask]，任务里读它（省掉每 tick 新建 Runnable）。 */
    @Volatile
    internal var pendingTick: Long = 0L

    /** 复用的每 tick 任务：真实实体上只在 display 所属区域线程跑；虚拟实体线程无约束。 */
    internal val tickTask: Runnable = Runnable { update(pendingTick) }

    @Volatile
    private var removed = false

    /** 生成失败次数：连续失败到 [MAX_SPAWN_ATTEMPTS] 就放弃，避免每 tick 重试刷屏。 */
    @Volatile
    private var spawnFailures = 0

    /** 实体被外力干掉（区块卸载 / 别人 remove）：标死，交给 ticker 回收。 */
    @Volatile
    private var dead = false

    /** 是否还能继续转：已移除、已失效都算死。 */
    val isDead: Boolean get() = removed || dead

    /** 当前有符号转速（度 / tick），诊断用。 */
    val rate: Double get() = timeline.rate

    /**
     * 变速 / 换向：以**当前 tick 的角度**作为新相位基准继续转，角度连续、不跳回 0°。
     *
     * @param degreesPerTick 转速大小（恒正）
     * @param direction 方向（负数 = 反转）
     */
    fun speed(degreesPerTick: Double, direction: Int) =
        speedAt(plugin.server.currentTick.toLong(), degreesPerTick, direction)

    /** [speed] 的显式 tick 版本（ticker 内部或需要与某一 tick 严格对齐时用）。 */
    fun speedAt(tick: Long, degreesPerTick: Double, direction: Int) {
        timeline = timeline.retime(tick, degreesPerTick, direction)
    }

    /** 换展示物品（真实实体派发区域线程；虚拟实体直接改槽位）。 */
    fun setItem(stack: ItemStack) {
        itemStack = stack
        val h = handle ?: return
        h.setItem(stack)
    }

    /** 展示物品的一份快照（诊断用）。 */
    fun itemSnapshot(): ItemStack = itemStack.clone()

    /**
     * 把当前角度写进实体变换。**只允许在 [anchor] 所属区域线程上调用**（ticker 负责）。
     *
     * 顺序有讲究：先 `setInterpolationDelay(0)` 再 `setTransformationMatrix`。
     * 只改变换不重设 delay 的话，客户端的插值时钟不会刷新（它只在 delay 字段同步时
     * 重算起始 tick），进度会一直钳在 1.0，画面就变成一跳一跳的台阶；
     * 而 `setInterpolationDelay` 走的是 force=true 的同步，重写 0 也一定会发包。
     *
     * @param tick 全局服务器 tick（所有实例同源，所以同转速的两个实例角度必然相同）
     */
    fun update(tick: Long) {
        if (removed) return
        val h = handle ?: return
        if (!h.isValid) {
            // 实体没了（区块卸载 / 被别的插件清了）：不在这里重建（会强行载入区块），
            // 标死后由 ticker 摘掉，重建交给上层（TrackerRegistry 的 respawnChunk 那一套）。
            handle = null
            dead = true
            return
        }
        SpinMath.rigidRotateInto(base, axis, timeline.angleAt(tick), work)
        h.restartInterpolation()
        h.setTransformationMatrix(workMatrix.set(work))
    }

    /** 确保实体已生成；已生成、正在生成、已移除都是幂等空操作。 */
    internal fun ensureSpawned() {
        if (removed || dead || handle != null) return
        if (spawnFailures >= MAX_SPAWN_ATTEMPTS) {
            dead = true
            logger.fine("[spin] $key 连续生成失败 $spawnFailures 次，放弃（不再每 tick 重试）")
            return
        }
        val world = anchor.world
        if (world == null) {
            spawnFailures = MAX_SPAWN_ATTEMPTS
            dead = true
            logger.warning("[spin] $key 的锚点没有世界，无法创建发包实体，已放弃")
            return
        }
        // 唯一路径：纯发包虚拟实体。后端不可用就是失败，没有降级分支。
        val display = RotationVirtualSupport.createChunkBoundItem(world, anchor, itemStack, "spin") {
            configureVirtual(this)
        }
        if (display != null) {
            handle = VirtualRotationHandle(display)
            // 生成后立刻写一次变换：否则客户端看到的是单位变换（贴地朝北）
            update(plugin.server.currentTick.toLong())
            return
        }
        spawnFailures++
        if (spawnFailures >= MAX_SPAWN_ATTEMPTS) {
            dead = true
            logger.warning(
                "[spin] $key 连续 $MAX_SPAWN_ATTEMPTS 次无法创建发包实体，已放弃" +
                    "（原因：${VirtualEntityHub.unavailableReason ?: "未知"}）",
            )
        } else {
            logger.fine("[spin] $key 发包实体创建失败($spawnFailures)：${VirtualEntityHub.unavailableReason ?: "未知"}")
        }
    }

    /** 永久移除实体。可在任意线程调用。 */
    fun remove() {
        if (removed) return
        removed = true
        val h = handle ?: return
        handle = null
        runCatching { h.remove() }
    }

    /**
     * 虚拟实体的外观设置。
     *
     * 原先还有一份 `configure(d: ItemDisplay)` 用于真实实体降级路径；该路径已按
     * 「本插件展示范围零真实 Display」的要求移除。
     */
    private fun configureVirtual(d: VirtualDisplay) {
        d.producer = com.linmumua.mucreate.virtual.VirtualProducer.GEAR
        d.viewRange = viewRange
        d.billboard = Display.Billboard.FIXED
        d.teleportDuration = 0
        d.interpolationDuration = 1
        d.interpolationDelay = 0
    }

    override fun toString(): String = "SpinDisplay($key @ ${anchor.blockX},${anchor.blockY},${anchor.blockZ} axis=$axis $timeline)"

    companion object {

        /** 连续生成失败多少次后放弃（区块长期未加载时常走这条）。 */
        internal const val MAX_SPAWN_ATTEMPTS = 5

        /**
         * 生成一个 [SpinDisplay]。
         *
         * 坐标口径：传**方块整数坐标**，内部自己 +0.5 落到方块中心
         * （`setTransformationMatrix` 的旋转绕实体自身原点，实体必须在方块中心，
         * 才能让「绕方块中心刚体旋转」成立）。
         *
         * 返回的对象立刻可用（[speed]、[remove] 等都可在任意线程调用），
         * 实体本身由 [RegionDispatcher] 派发到区域线程异步生成，下一个 tick 就能看到。
         *
         * @param world 目标世界
         * @param x/y/z 方块坐标
         * @param item 展示物品（调用方给，例如 CraftEngine 渲染出的模型 ItemStack）
         * @param axis 自转轴
         * @param degreesPerTick 转速大小（度 / tick，恒正；1 倍速 = 9°/tick = 2 秒一圈）
         * @param direction 方向：负数反转
         * @param phaseDegrees 相位（度），编码啮合半齿错位
         * @param base 基础矩阵来源（位移 × 左旋 × 缩放 × 右旋），通常用模型自身的偏移/缩放
         * @param yOffset 竖直修正（格，纯表现，与 `AnimationAnchor.yOffset` 同口径）
         * @param viewRange 可见距离倍率（1.0 = 原版默认）
         */
        fun create(
            plugin: Plugin,
            logger: Logger,
            key: String,
            world: World,
            x: Int,
            y: Int,
            z: Int,
            item: ItemStack,
            axis: SpinAxis,
            degreesPerTick: Double,
            direction: Int,
            phaseDegrees: Double = 0.0,
            base: Transformation? = null,
            yOffset: Double = 0.0,
            viewRange: Float = 1.0f,
        ): SpinDisplay {
            val center = Location(world, x + 0.5, y + 0.5 + yOffset, z + 0.5, 0f, 0f)
            val display = SpinDisplay(
                key = key,
                plugin = plugin,
                logger = logger,
                anchor = center,
                axis = axis,
                base = toMatrix(base ?: DEFAULT_BASE),
                initial = SpinMath.start(degreesPerTick, direction, phaseDegrees),
                itemStack = item.clone(),
                viewRange = viewRange,
            )
            display.ensureSpawned()
            return display
        }

        /** 默认基础矩阵来源：物品居中、无额外旋转/缩放。 */
        val DEFAULT_BASE = Transformation(
            Vector3f(),
            Quaternionf(),
            Vector3f(1f, 1f, 1f),
            Quaternionf(),
        )

        /**
         * Bukkit 的 [Transformation] 展开成 4×4 矩阵（列主序）。
         *
         * 原版 Display 的变换就是 `T × R_left × S × R_right`，与客户端算法同序，
         * 这样基础矩阵既保留模型偏移/缩放，又能被前面的旋转整体刚体带动。
         */
        fun toMatrix(t: Transformation): FloatArray {
            val m = Matrix4f().translationRotateScale(
                t.translation,
                t.leftRotation,
                t.scale,
            )
            if (t.rightRotation.x != 0f || t.rightRotation.y != 0f ||
                t.rightRotation.z != 0f || t.rightRotation.w != 1f
            ) {
                m.mul(Matrix4f().rotation(t.rightRotation))
            }
            val out = FloatArray(SpinMath.MATRIX_SIZE)
            m.get(out)
            return out
        }
    }
}

/**
 * 与既有传动代码的唯一桥接点：`gear/GearAxis` → 本包的 [SpinAxis]。
 *
 * 刻意只在这一处依赖 `gear` 包：纯数学层（[SpinMath]）与轴类型都不受传动模块改动影响。
 */
fun GearAxis.toSpinAxis(): SpinAxis = when (this) {
    GearAxis.X -> SpinAxis.X
    GearAxis.Y -> SpinAxis.Y
    GearAxis.Z -> SpinAxis.Z
}
