package com.linmumua.mucreate.machine.processing

import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.machine.core.ProcessingKey
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualDisplayKind
import com.linmumua.mucreate.virtual.VirtualEntityHub
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.ItemDisplay
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Vector3f
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 压头下压动画：把行程映射到压机**静态层**展示实体（`mechanical_press_static_layer`，含压杆 + 压头，
 * 对应原版 partial `MECHANICAL_PRESS_HEAD`）的竖直平移。
 *
 * - 原版 `MechanicalPressRenderer` 整个 head partial 平移 `-offset × mode.headOffset`，这里同样整体下移；
 * - 静态层由 `SpinLayerTicker` 生成后永不更新变换，本类只改 translation、保留旋转与缩放，二者不冲突；
 * - 每 [STEP_TICKS] tick 在**压机所在 region 线程**写一次目标位移，插值同为 [STEP_TICKS]，客户端平滑；
 * - 行程走完 / 停转 / 实体找不到 → 回到顶部（translation 0）并结束。
 *
 * ## 静态层是真实实体还是发包实体
 *
 * 本类**不创建**实体，只驱动 `SpinLayerTicker` 建好的那一份。那个层正在迁往发包虚拟实体
 * （`/kill` 打不到、不占实体表），迁移后服务端世界里没有实体可查。因此这里通过 [HeadTarget]
 * 同时支持两种实现，并在 [findHead] 里先查虚拟实体登记表、再回退世界实体 ——
 * 静态层最终用哪种实现，本类都不需要改。
 *
 * 时间用 50ms 墙钟 tick（与 [BeltPressTracker] 同口径：Folia 各区域没有统一 tick 计数）。
 *
 * @author linmumua
 */
object PressHeadAnimator {

    private const val STEP_TICKS = 2

    private val HEAD_MODEL = NamespacedKey("create", "mechanical_press_static_layer")

    /** 压头展示实体的匹配半径（格）。与 `getNearbyEntities(loc, 0.5, 0.5, 0.5)` 同口径。 */
    private const val HEAD_RADIUS = 0.5

    /**
     * 压头展示实体的**写入面**：真实 [ItemDisplay] 与虚拟 [VirtualDisplay] 各一份实现。
     *
     * 为什么需要这一层：静态层的所有者是 `rotation/display/SpinLayerTicker`，本类只是"借用"它做下压。
     * 那个层正在被迁到发包实体，迁移后服务端世界里**没有实体**，`getNearbyEntities` 会恒为空、
     * 动画静默停掉。所以这里把"怎么读写一个压头"抽象出来，两种实现并存：
     * 谁先被找到就用谁（见 [findHead]），本类不需要知道静态层到底是不是虚拟的。
     */
    private interface HeadTarget {

        /** 实体是否仍然可用（虚拟实体被摘除 / 真实实体被区块卸载时转 false）。 */
        val alive: Boolean

        /** 当前 `translation.y`；[PressHeadMath.needsUpdate] 用它判断"目标没变就别写"。 */
        val translationY: Float

        /**
         * 写一次目标位移。
         *
         * @param translationY 新的 `translation.y`（向下为负）
         * @param duration     插值时长（tick），与调用方的步长一致
         */
        fun apply(translationY: Float, duration: Int)
    }

    /** 真实实体：`/kill` 与区块卸载都会让它失效，因此每次使用前都要 `isValid`。 */
    private class RealHead(private val display: ItemDisplay) : HeadTarget {

        override val alive: Boolean get() = runCatching { display.isValid }.getOrDefault(false)

        override val translationY: Float get() = display.transformation.translation.y

        override fun apply(translationY: Float, duration: Int) {
            val t = display.transformation
            if (display.interpolationDuration != duration) display.interpolationDuration = duration
            display.interpolationDelay = 0
            display.transformation = Transformation(
                Vector3f(0f, translationY, 0f), t.leftRotation, t.scale, t.rightRotation,
            )
        }
    }

    /** 虚拟实体：写入全部是内存操作，只在值真的变化时才发包（见 `VirtualTransformDiff`）。 */
    private class VirtualHead(private val display: VirtualDisplay) : HeadTarget {

        override val alive: Boolean get() = display.isValid

        override val translationY: Float get() = display.transformation.translation.y

        override fun apply(translationY: Float, duration: Int) {
            val t = display.transformation
            if (display.interpolationDuration != duration) display.interpolationDuration = duration
            display.interpolationDelay = 0
            display.transformation = Transformation(
                Vector3f(0f, translationY, 0f), t.leftRotation, t.scale, t.rightRotation,
            )
        }
    }

    private class Anim(val startTick: Long, val rpm: Double, val modeOffset: Double) {
        /** 已解析到的压头；失效后下一帧重新解析（见 [findHead]）。 */
        var head: HeadTarget? = null
    }

    private val active = ConcurrentHashMap<ProcessingKey, Anim>()

    fun nowTick(): Long = System.currentTimeMillis() / 50L

    /** 该压机是否正在播放动画。 */
    fun isAnimating(key: ProcessingKey): Boolean = active.containsKey(key)

    /**
     * 开始一轮动画（已在播放则忽略）。任意线程可调用：实体读写派到压机所在 region 线程
     * （传送带回调可能跑在带起点的 region 上）。
     *
     * @param elapsedTicks 本轮行程已走的游戏 tick（让画面与出货时刻对齐）
     */
    fun start(plugin: Plugin, world: World, key: ProcessingKey, elapsedTicks: Long, rpm: Double, modeOffset: Double) {
        if (PressHeadMath.isStrokeOver(elapsedTicks.toDouble(), rpm)) return
        val anim = Anim(nowTick() - elapsedTicks, rpm, modeOffset)
        if (active.putIfAbsent(key, anim) != null) return
        val loc = Location(world, key.x + 0.5, key.y + 0.5, key.z + 0.5)
        RegionDispatcher.runAtSmart(plugin, loc) {
            runCatching { stepOnce(plugin, loc, key, anim) }.onFailure { active.remove(key, anim) }
        }
    }

    private fun stepOnce(plugin: Plugin, loc: Location, key: ProcessingKey, anim: Anim) {
        if (active[key] !== anim) return
        val world = loc.world ?: run { active.remove(key, anim); return }
        if (!world.isChunkLoaded(key.x shr 4, key.z shr 4)) { active.remove(key, anim); return }
        val head = anim.head?.takeIf { it.alive } ?: findHead(loc)?.also { anim.head = it }
        if (head == null) { active.remove(key, anim); return }
        // 前视一个步长：插值结束时正好落在该时刻的位移上
        val elapsed = (nowTick() - anim.startTick + STEP_TICKS).toDouble()
        val over = PressHeadMath.isStrokeOver(elapsed, anim.rpm)
        val drop = if (over) 0.0 else PressHeadMath.headDropBlocks(elapsed, anim.rpm, anim.modeOffset)
        applyDrop(head, drop)
        if (over) { active.remove(key, anim); return }
        RegionDispatcher.runLaterAt(plugin, loc, STEP_TICKS.toLong()) {
            runCatching { stepOnce(plugin, loc, key, anim) }.onFailure { active.remove(key, anim) }
        }
    }

    /**
     * 找这台压机的静态层（压杆 + 压头）。
     *
     * 两条来源，**顺序有意义**：先查虚拟实体登记表，再查世界里的真实实体。
     * 静态层被迁成发包实体后世界里就没有实体了，只查后者会让动画静默停掉；
     * 反过来若静态层还是真实实体，虚拟表里自然找不到，落到第二条分支即可。
     * 两者不会同时命中（同一个静态层只会是其中一种）。
     */
    private fun findHead(loc: Location): HeadTarget? {
        virtualHead(loc)?.let { return VirtualHead(it) }
        return realHead(loc)?.let { RealHead(it) }
    }

    /**
     * 在虚拟实体登记表里找压头。
     *
     * 判据与 [realHead] 逐项对应：同世界 + 半径 [HEAD_RADIUS] 的**方盒**（`getNearbyEntities` 也是方盒）
     * + `itemModel` 命中 [HEAD_MODEL]。
     *
     * 只在缓存失效时才会被调用（见 [stepOnce]），所以不会每步遍历整张登记表。
     * `VirtualDisplay.location` 每次读都会 clone，所以每个候选只取一次。
     */
    private fun virtualHead(loc: Location): VirtualDisplay? {
        if (!VirtualEntityHub.isAvailable()) return null
        val world = loc.world ?: return null
        return VirtualEntityHub.snapshot().firstOrNull { d ->
            if (d.kind != VirtualDisplayKind.ITEM || !d.isValid) return@firstOrNull false
            val at = d.location
            at.world === world &&
                abs(at.x - loc.x) <= HEAD_RADIUS &&
                abs(at.y - loc.y) <= HEAD_RADIUS &&
                abs(at.z - loc.z) <= HEAD_RADIUS &&
                d.itemStack.itemMeta?.itemModel == HEAD_MODEL
        }
    }

    private fun realHead(loc: Location): ItemDisplay? = runCatching {
        loc.world.getNearbyEntities(loc, HEAD_RADIUS, HEAD_RADIUS, HEAD_RADIUS) { it is ItemDisplay }
            .firstOrNull { (it as ItemDisplay).itemStack.itemMeta?.itemModel == HEAD_MODEL } as ItemDisplay?
    }.getOrNull()

    private fun applyDrop(head: HeadTarget, drop: Double) {
        // 目标未变（触底停留 / 已在顶部）→ 不写：重设 delay 会让客户端从上一段起点重新补间，底部抽搐
        if (!PressHeadMath.needsUpdate(head.translationY, drop)) return
        // 实体 yaw/pitch 为 0，translation 在实体坐标系 = 世界坐标系，-Y 即向下
        head.apply((-drop).toFloat(), STEP_TICKS)
    }

    /** 插件停用：结束全部动画（排队中的步骤看到自己已不在表里就退出）。 */
    fun clear() = active.clear()
}
