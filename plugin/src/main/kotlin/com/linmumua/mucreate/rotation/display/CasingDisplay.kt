package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.MuCreatePlugin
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
import java.util.logging.Logger

/**
 * 静态外壳的展示实体：一个**不动的** [ItemDisplay]，姿态由 [CasingPose] 给定。
 *
 * 为什么外壳要由插件自己画：传动件现在是「CE 托管的透明方块 + 展示实体」，
 * 方块没有模型；转动部分由 模型 显示，外壳（`create:<id>_casing`）是静态的，
 * 但 CE 的单状态 `entity_renderer` 表达不了三轴朝向（同一个 id 要分 ground/wall/ceiling × 4 个 yaw），
 * 所以外壳改由本类按 [CasingPose] 摆放，姿态与原来 CE 家具的 `item_display` 元素逐项一致。
 *
 * 为什么不转动、不需要 ticker：外壳是静止的，变换只在生成时写一次。
 * 需要转的部分是 [SpinDisplay] 的事，两者叠在同一格上互不干扰。
 *
 * 实体设置（与 CE 原来那套对齐）：
 * - `ItemDisplayTransform.NONE`：对应 CE 配置里的 `display_transform: none`（原生模型，
 *   不套 firstperson/ground/fixed 的显示变换，否则外壳会被缩小、翻倒）；
 * - `billboard = FIXED`：对应 `billboard: fixed`，不随视角转；
 * - **不持久化**：跨重启/区块重载的重建由上层（放置、区块事件）负责，和 模型 侧一致；
 * - **不可交互**：`ItemDisplay` 本身没有可点击的判定框（`Interaction` 才有），
 *   所以外壳不会挡右键 —— 点击穿透到承载的 CE 方块上，这正是要的行为；
 * - `viewRange = 1.0`：与原版最大可见距离（64 格）一致，也就与 模型的
 *   `max-sight: -1`（= 服务器视距）同一口径；
 * - 亮度：默认**固定全亮 15/15**。承载外壳的是 `transparent: true` 的透明方块，
 *   客户端按周围光照着色时，处在暗处/被透明方块包住的外壳会发黑，
 *   固定亮度是最稳的口径；需要跟世界光照时把 [spawn] 的 brightness 传 null。
 *
 * 线程约定（Folia）：生成/移除都在该坐标所属区域线程上做（经 [RegionDispatcher]），
 * 因此 [spawn] / [remove] 可以在任意线程调用。
 *
 * ## 虚拟实体（发包）唯一路径
 *
 * 外壳**只走虚拟发包实体**（见 [RotationDisplayHandle]）：服务端不生成实体，只发包，
 * 因此不占实体表、不进存档、`/kill` 清不掉。
 *
 * **不再回退真实 [ItemDisplay]**：按「本插件展示范围零真实 Display」的要求，
 * 发包后端不可用时外壳就是**不显示**（连续失败后记一条 warning 并置 `dead`），
 * 而不是悄悄生成一个真实实体把实体数又加回去。
 *
 * @author linmumua
 */
class CasingDisplay private constructor(
    /** 标识（一般用 `ceId@x,y,z`），仅用于日志与诊断。 */
    val key: String,
    private val plugin: Plugin,
    private val logger: Logger,
    private val world: World,
    /** 姿态（纯数据，含实体世界坐标与 yaw）。 */
    val pose: CasingPose,
    private val itemStack: ItemStack,
    private val viewRange: Float,
    private val brightness: Display.Brightness?,
) {

    /** 实体位置副本：Folia 下不能读 `entity.location`（跨区读会抛异常）。 */
    val location: Location = pose.location(world)

    /**
     * 背后的展示实体：**优先虚拟发包实体**，ProtocolLib 不可用时降级为真实 [ItemDisplay]
     * （见 [RotationDisplayHandle]）。外壳是静止的，生成时写一次变换，之后不再动。
     */
    @Volatile
    private var handle: RotationDisplayHandle? = null

    @Volatile
    private var removed = false

    @Volatile
    private var dead = false

    @Volatile
    private var spawnFailures = 0

    /** 实体是否已生成。 */
    val isSpawned: Boolean get() = handle != null

    /** 是否已失效（被移除、生成失败放弃、或实体被外力清掉）。上层据此重建。 */
    val isDead: Boolean get() = removed || dead

    /** 永久移除这个外壳；可重复调用。 */
    fun remove() {
        if (removed) return
        removed = true
        val h = handle ?: return
        handle = null
        runCatching { h.remove() }
    }

    override fun toString(): String = "CasingDisplay($key $pose)"

    /**
     * 虚拟实体的外观设置。
     *
     * 原先还有一份 `configure(d: ItemDisplay)` 用于真实实体降级路径；该路径已按
     * 「本插件展示范围零真实 Display」的要求移除，因此这里不再需要「两套参数必须同步改」的约束。
     */
    private fun configureVirtual(d: VirtualDisplay) {
        d.producer = com.linmumua.mucreate.virtual.VirtualProducer.GEAR
        d.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
        d.billboard = Display.Billboard.FIXED
        d.viewRange = viewRange
        d.brightness = brightness
        d.interpolationDuration = 0
        d.teleportDuration = 0
        d.setTransformationMatrix(pose.matrix4f())
    }

    companion object {

        /** 固定全亮亮度：防止透明方块下的外壳发黑。 */
        @JvmField
        val FULL_BRIGHT: Display.Brightness = Display.Brightness(15, 15)

        /** 连续生成失败多少次后放弃（区块长期未加载时常走这条）。 */
        private const val MAX_SPAWN_ATTEMPTS = 5

        /**
         * 在锚点格上生成一个静态外壳。
         *
         * @param world 目标世界
         * @param x / y / z 方块整数坐标（只用于标识与日志；实体位置以 [pose] 为准）
         * @param item 展示物品。**必须是带客户端模型键的副本**：CE 开着
         *        `client-bound-model: true`，服务端物品里只有 `custom_data`，模型组件由 CE
         *        在发给客户端的物品包里才补上；而展示实体的物品走实体 metadata，不经过 CE 改写，
         *        直接拿 `create:<id>_casing` 物品会渲染成一张没有模型的纸。用 [displayItem] 处理一次。
         * @param pose 姿态（[CasingPose.of] / [CasingPose.resolve] 得到）
         * @param viewRange 可见距离倍率（1.0 = 原版最大 64 格，与 模型 口径一致）
         * @param brightness 亮度；默认 null = 跟随世界光照（不再固定全亮）
         * @return 句柄（实体异步生成）；世界无效或物品为空时返回 null
         */
        fun spawn(
            world: World,
            x: Int,
            y: Int,
            z: Int,
            item: ItemStack,
            pose: CasingPose,
            viewRange: Float = 1.0f,
            brightness: Display.Brightness? = null,
        ): CasingDisplay? {
            if (item.type.isAir) return null
            val plugin = runCatching { MuCreatePlugin.plugin }.getOrNull() ?: return null
            val logger = plugin.logger
            val display = CasingDisplay(
                key = "${pose.ceId}@$x,$y,$z/${pose.variant}",
                plugin = plugin,
                logger = logger,
                world = world,
                pose = pose,
                itemStack = item.clone().also { it.amount = 1 },
                viewRange = viewRange,
                brightness = brightness,
            )
            display.spawnNow()
            return display
        }

        /**
         * 把 CE 物品变成「展示实体能渲染出模型」的副本。
         *
         * 与 `preview/PreviewEntity.asDisplayItem` 同一口径：数量 1 + 显式写
         * `minecraft:item_model = create:<ceId>`（CE 资源包里 `assets/create/items/<id>.json`
         * 就是以这个键为名，所以客户端一定认得）。
         */
        fun displayItem(item: ItemStack, ceId: String): ItemStack = item.clone().also {
            it.amount = 1
            val meta = it.itemMeta ?: return@also
            meta.itemModel = org.bukkit.NamespacedKey("create", ceId)
            it.itemMeta = meta
        }
    }

    /**
     * 生成实体。失败（后端不可用 / 区块未加载等）只是跳过：外壳会在下一次上层重建时再出现，
     * 不在这里强行载入区块，**也不会回退真实 [ItemDisplay]**（见类注释「零真实展示」）。
     */
    private fun spawnNow() {
        if (removed || dead || handle != null) return
        if (spawnFailures >= MAX_SPAWN_ATTEMPTS) {
            dead = true
            return
        }
        // 唯一路径：纯发包虚拟实体。后端不可用就是失败，没有降级分支。
        val display = RotationVirtualSupport.createChunkBoundItem(world, location, itemStack, "casing") {
            configureVirtual(this)
        }
        if (display != null) {
            handle = VirtualRotationHandle(display)
            return
        }
        spawnFailures++
        if (spawnFailures >= MAX_SPAWN_ATTEMPTS) {
            dead = true
            logger.warning(
                "[casing] 外壳 $key 连续 $MAX_SPAWN_ATTEMPTS 次无法创建发包实体，已放弃" +
                    "（该格外壳不显示；原因：${VirtualEntityHub.unavailableReason ?: "未知"}）",
            )
        } else {
            logger.fine("[casing] $key 发包实体创建失败($spawnFailures)：${VirtualEntityHub.unavailableReason ?: "未知"}")
        }
    }

    /** 供上层诊断：当前变换（未生成时返回 null）。 */
    fun transformationOrNull(): Transformation? = runCatching { handle?.transformation }.getOrNull()
}
