package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.rotation.display.CasingDisplay
import com.linmumua.mucreate.virtual.DisplayLook
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.concurrent.ConcurrentHashMap

/**
 * 传送带**带体本身**的视觉：纯发包（[VirtualDisplay]），一格一个静止的 `ItemDisplay`，
 * 物品是资源包里已存在的分段物品（`create:belt_segment_<部位>_<档位>`）。
 *
 * ## 为什么不再用 CE 家具
 *
 * 带体原来是 `create:belt` 家具（每格一个 item_display 元素 + 一个 interaction 点击框），
 * 它带来一个真实根、把碰撞交给不参与物理的点击框，并且每换一档要 `setVariant` 去**重放**
 * 整个家具变体。现在：
 * - 碰撞由 [BeltCollision] 的透明方块载体负责（真实 1×1×1）；
 * - 视觉由本类按「部位 + 档位」换**物品**：物品已经在资源包里，不需要为 68 个组合
 *   生成动态 appearance，也不为每档位重放一遍方块/家具；
 * - 每格只有一个展示成员，没有 CE 家具根。
 *
 * ## 插轴只改部位
 *
 * 档位（[BeltMath.scrollState]）只由转速决定。插轴只让该格部位从 `middle` 变成
 * `middle_shaft`（模型多一圈原木包环），**不改**整条带的档位，也不影响别的格子的动画。
 * 该格自己的贴图帧计数会从 0 开始 —— 与 CE 时代 `setVariant` 换变体的行为完全相同
 * （换的就是那份带 `.mcmeta` 的物品模型），不是新增的退化。
 *
 * ## 失败语义（必须看）
 *
 * 发包后端不可用时 [attach] / [sync] 返回失败并且**什么都不假装**：不生成真实 Display 兜底，
 * 也不因为「视觉没建出来」去扣物品或移除结构。传送带的功能面（碰撞、搬运、漏斗/机械臂投取）
 * 不依赖视觉，所以视觉失败时带照常工作，但调用方必须把失败原因报出来，不能当成功。
 *
 * ## 线程
 *
 * 与 [VirtualDisplay] 一致：本类只做内存记录与标脏，发包由 [VirtualEntityHub] 派发到玩家
 * 所属区域线程。调用方仍须在该带所属区域线程上调用（与 [BeltItems] 的既有约定相同）。
 *
 * @author linmumua
 */
object BeltVisuals {

    /** 托管归属标记：这一格的纯包视觉属于传送带模块。 */
    const val OWNER_TAG = "logistics:belt"

    /** 交互路由键（A12 的监听器按它分派业务）。 */
    const val INTERACTION_KEY = "belt.use"

    /**
     * 右键一格传送带该进哪条**既有业务**（纯判定）。
     *
     * 传送带从「CE 家具 + FurnitureInteractEvent」变成「真实方块 + PlayerInteractEvent」之后，
     * 路由规则必须与原来的 `LogisticsListener.onFurnitureInteract` 逐条一致，否则会出现
     * 「拿着轴右键变成取走物品」这类静默错业务。这里把规则抽成纯函数，A12 的监听器只做
     * 「读手上物品 → 问这里 → 调对应既有方法」三件事，不再自己判断先后顺序。
     *
     * 优先级与旧实现一致：机械臂 > 传动杆 > 空手取物。
     */
    enum class Interaction {
        /** 选/删机械臂取放点。 */
        SELECT_ARM_POINT,

        /** 往中段插传动杆（端点格由既有方法自己拒绝并提示）。 */
        INSERT_SHAFT,

        /** 取走该格上的物品。 */
        TAKE_ITEMS,

        /** 不接管（交还其它监听器 / CE 原生流程）。 */
        NONE,
    }

    /**
     * @param emptyHand     主手是不是空
     * @param holdingShaft  主手是不是 `create:shaft`
     * @param holdingArm    主手是不是机械臂物品
     * @param hasItems      该格现在是否有物品可取
     */
    fun routeRightClick(emptyHand: Boolean, holdingShaft: Boolean, holdingArm: Boolean, hasItems: Boolean): Interaction =
        when {
            holdingArm -> Interaction.SELECT_ARM_POINT
            holdingShaft -> Interaction.INSERT_SHAFT
            emptyHand && hasItems -> Interaction.TAKE_ITEMS
            else -> Interaction.NONE
        }

    /**
     * 一次视觉同步的结果。
     *
     * @param ok 全部在归属区内的格子都有视觉成员
     * @param cells 参与判定的格子数
     * @param spawned 本次新建的展示实体数
     * @param updated 本次换了物品的展示实体数
     * @param legacy 该格视觉仍由 CE 自己发包而跳过的格子数（迁移期）
     * @param failure 非空 = 有格子没出视觉（原因）
     */
    data class Result(
        val ok: Boolean,
        val cells: Int,
        val spawned: Int = 0,
        val updated: Int = 0,
        val legacy: Int = 0,
        val failure: String? = null,
    ) {
        override fun toString(): String =
            "BeltVisuals.Result(ok=$ok cells=$cells spawned=$spawned updated=$updated legacy=$legacy" +
                (failure?.let { " failure=$it" } ?: "") + ")"
    }

    /** 单格视觉成员。 */
    private class CellVisual(var variant: String, var display: VirtualDisplay)

    private class Runtime {
        val cells = HashMap<BPos, CellVisual>()

        /** 本模块已经接管这条带的视觉（[attach] 被调用过）。与「这次是否全成功」无关。 */
        var claimed = false

        /** 最近一次同步是否全部格子成功（只用于诊断，不阻止下一轮重试）。 */
        var lastOk = false
    }

    private val runtimes = ConcurrentHashMap<String, Runtime>()

    // ---------------------------------------------------------------- 对外

    /** 给整条带建视觉；已存在的成员保留、缺的补上。**幂等**，可反复调用。 */
    fun attach(world: World, belt: Belt, rpm: Double): Result {
        val rt = runtimes.getOrPut(belt.id) { Runtime() }
        // 先声明接管再建：建失败了后续 [sync] 也要继续重试，
        // 否则一次瞬时失败（格子所在区域还没归本线程）会让这条带永远没有视觉。
        rt.claimed = true
        return syncInternal(world, belt, rpm, rt)
    }

    /**
     * 每轮核对：部位/档位变了就换物品，成员丢了就重建。
     *
     * 只有走过一次 [attach] 的带才会被同步（避免「谁都没建过」的带在这里被偷偷建起来
     * 而掩盖掉建失败的原因）。
     */
    fun sync(world: World, belt: Belt, rpm: Double): Result {
        val rt = runtimes[belt.id]
            ?: return Result(ok = false, cells = belt.cells.size, failure = "尚未 attach")
        return syncInternal(world, belt, rpm, rt)
    }

    /**
     * 该带是否已经成功建过一次视觉（[attach] 全格成功过）。
     *
     * 给调用方（[BeltItems] 的周期核对）用来区分「没建过」和「建过但要更新」：
     * 没建过的带不该在周期核对里被偷偷建起来 —— 否则「谁负责建」就说不清了。
     */
    fun isAttached(beltId: String): Boolean = runtimes[beltId]?.claimed == true

    /** 拆整条带的视觉（释放成员与托管记录，不动方块）。 */
    fun detach(world: World, belt: Belt) {
        val rt = runtimes.remove(belt.id) ?: return
        for (cell in rt.cells.keys) releaseOwn(world, cell, rt.cells[cell])
        rt.cells.clear()
        rt.claimed = false
    }

    /**
     * 只摘**自己**在这一格的成员与托管记录。
     *
     * ## 为什么不能无校验 `release(cell)`
     *
     * [PacketFurnitureHost.release] 是「按格位无条件抹掉记录」的语义。传送带格位一旦和帆载体
     * （A4 的 `sail` 子包）、CE 自己发包的家具、或别的模块的托管记录重叠，无校验调用就等于
     * 用「拆传送带」把**别人的**记录抹掉：帆会失去碰撞与交互身份，CE 家具会从托管表里消失
     * （重启后 [com.linmumua.mucreate.resource.FurnitureHostStore] 也恢复不回来）。
     *
     * 所以这里先读记录再判 owner：
     * - 记录是我们的（`ownerTag == [OWNER_TAG]`）→ `release` 并把成员一并销毁；
     * - 记录不是我们的 → **绝不 release**，只销毁自己持有的那个展示成员句柄。
     *
     * @param own 我们为这一格持有的成员（可能是 `null`：登记了但成员建失败/已被别人接管）
     */
    private fun releaseOwn(world: World, cell: BPos, own: CellVisual?) {
        val host = PacketFurnitureHost.Cell.of(world, cell.x, cell.y, cell.z)
        val record = PacketFurnitureHost.lookup(host)
        if (record != null && record.ownerTag == OWNER_TAG) {
            PacketFurnitureHost.release(host).forEach { runCatching { it.remove() } }
        } else {
            own?.let { runCatching { it.display.remove() } }
        }
    }

    /**
     * 区块卸载：摘掉落在这个区块的成员。
     *
     * 只释放**自己**的（见 [releaseOwn]）：同一区块里可能还有帆/CE 的记录，
     * 它们由各自的模块在各自的区块事件里处理。
     *
     * 注意这里**不**清 `claimed`：[BeltItems] 的周期核对会在区块重新加载后
     * 继续调 [sync]，缺的成员会被重建（否则一次卸载就等于这条带永久没有带面）。
     */
    fun onChunkUnload(world: World, cx: Int, cz: Int) {
        for (rt in runtimes.values) {
            val gone = rt.cells.keys.filter { it.chunkX == cx && it.chunkZ == cz }
            for (cell in gone) {
                releaseOwn(world, cell, rt.cells.remove(cell))
            }
        }
    }

    /** 带被拆掉后丢掉残留运行时。 */
    fun retain(ids: Set<String>) {
        runtimes.keys.removeIf { it !in ids }
    }

    /** 插件关闭：成员全部摘掉（虚拟实体没有服务端实体，不摘就会在下次启动时残影）。 */
    fun shutdown() {
        for (rt in runtimes.values) {
            rt.cells.values.forEach { runCatching { it.display.remove() } }
            rt.cells.clear()
            rt.claimed = false
        }
        runtimes.clear()
    }

    /** 诊断行。 */
    fun statusLine(): String =
        "BeltVisuals(belts=${runtimes.size} attached=${runtimes.values.count { it.claimed }} " +
            "displays=${runtimes.values.sumOf { it.cells.size }})"

    // ---------------------------------------------------------------- 内部

    private fun syncInternal(world: World, belt: Belt, rpm: Double, rt: Runtime): Result {
        val line = belt.line
        val state = BeltMath.scrollState(line, rpm)
        val yaw = BeltMath.yawOf(line)
        val shaftAt: (LPos) -> Boolean = { c ->
            runCatching {
                MuCreatePlugin.registry.gearAt(belt.world, c.x, c.y, c.z)?.type == GearType.SHAFT
            }.getOrDefault(false)
        }
        var spawned = 0
        var updated = 0
        var legacy = 0
        var cells = 0
        val failures = ArrayList<String>()
        for (cell in belt.cells) {
            cells++
            val where = "${cell.world}(${cell.x},${cell.y},${cell.z})"
            if (!LogisticsWorld.owned(world, cell.x, cell.z)) {
                failures += "$where: 不属于当前区域"
                continue
            }
            val part = line.partOf(cell.local, shaftAt)
            val variant = BeltMath.variantOf(part, state)
            val host = PacketFurnitureHost.Cell.of(world, cell.x, cell.y, cell.z)

            // 迁移期：该格视觉仍由 CE 自己发包时不再造第二份（两层模型会互相闪）
            val existing = PacketFurnitureHost.lookup(host)
            if (existing != null && existing.ownerTag != OWNER_TAG) {
                // 这一格在我们建过成员之后才被别人接管（迁移回写 / 别的模块登记）：
                // 先把自己那份摘掉，否则「跳过新成员」只做到一半，旧成员还留着闪。
                rt.cells.remove(cell)?.let { runCatching { it.display.remove() } }
                if (existing.visualSource == PacketFurnitureHost.VisualSource.CRAFTENGINE) legacy++
                else failures += "$where: 该格已由 ${existing.ownerTag} 托管"
                continue
            }

            val current = rt.cells[cell]
            if (current != null && current.display.isValid) {
                if (current.variant != variant) {
                    val item = segmentItem(variant)
                    if (item == null) {
                        failures += "物品 create:${BeltMath.segmentItemIdOfVariant(variant)} 不存在（资源包未同步）"
                    } else {
                        current.display.itemStack = item
                        current.variant = variant
                        updated++
                    }
                }
                continue
            }
            current?.let { runCatching { it.display.remove() } }
            rt.cells.remove(cell)
            val item = segmentItem(variant)
            if (item == null) {
                failures += "物品 create:${BeltMath.segmentItemIdOfVariant(variant)} 不存在（资源包未同步）"
                continue
            }
            val display = spawn(world, cell, yaw, item)
            if (display == null) {
                failures += "$where: 发包后端不可用（${VirtualEntityHub.unavailableReason ?: "未知"}），视觉未建立"
                continue
            }
            PacketFurnitureHost.register(
                cell = host,
                furnitureId = "belt",
                variant = variant,
                pose = PacketFurnitureHost.Pose(yaw, 0f, 0.0),
                // 真实整格碰撞由 BeltCollision 的透明方块载体提供；这里登记「该格应有的碰撞与
                // 交互键」，供路由/诊断读取，展示实体本身不提供物理。
                collision = listOf(CARRIER_BOX),
                interaction = PacketFurnitureHost.Interaction(CARRIER_BOX, INTERACTION_KEY),
                visualSource = PacketFurnitureHost.VisualSource.PLUGIN_PACKET,
                ownerTag = OWNER_TAG,
            )
            PacketFurnitureHost.addDisplay(host, display)
            rt.cells[cell] = CellVisual(variant, display)
            spawned++
        }
        // 已不在带上的成员（拆过的格）
        val live = belt.cells.toSet()
        for (dead in rt.cells.keys.filter { it !in live }) {
            rt.cells.remove(dead)?.let { runCatching { it.display.remove() } }
        }
        val ok = failures.isEmpty()
        rt.lastOk = ok
        return Result(ok, cells, spawned, updated, legacy, if (ok) null else failures.joinToString("；"))
    }

    /** 整格碰撞盒（相对格最小角）。 */
    private val CARRIER_BOX = PacketFurnitureHost.Box(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)

    /**
     * 分段物品（已补上模型组件的那一份）。
     *
     * CE 开着 `client-bound-model`，服务端物品里只有 `custom_data`；展示实体的物品走实体
     * metadata、不经过 CE 改写，所以必须用 [CasingDisplay.displayItem] 显式写一次
     * `minecraft:item_model = create:<id>`，否则客户端渲染成一张空纸。
     */
    private fun segmentItem(variant: String): ItemStack? {
        val itemId = BeltMath.segmentItemIdOfVariant(variant)
        val base = runCatching { CraftEngineItems.byId(Key.of("create", itemId))?.buildBukkitItem() }
            .getOrNull() ?: return null
        return CasingDisplay.displayItem(base, itemId)
    }

    /** 建一个静止的物品展示实体（纯发包；失败返回 null，**没有**真实实体兜底）。 */
    private fun spawn(world: World, cell: BPos, yaw: Float, item: ItemStack): VirtualDisplay? {
        if (!VirtualEntityHub.requireAvailable("belt-visual")) return null
        val location = Location(world, cell.x + 0.5, cell.y.toDouble(), cell.z + 0.5, yaw, 0f)
        val look = DisplayLook(
            // CE 家具里是 `display_transform: none` → 原生模型，不套 firstperson/ground/fixed 的缩放
            itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE,
            billboard = Display.Billboard.FIXED,
            viewRange = (LogisticsWorld.VIEW_RADIUS / 64.0).toFloat(),
            interpolationDuration = 0,
            interpolationDelay = 0,
            teleportDuration = 0,
            transformation = transformOf(),
            visibleToAll = true,
        )
        return runCatching { VirtualDisplay.item(world, location, item) { look.applyToVirtual(this) } }.getOrNull()
    }

    /**
     * 与 CE 家具逐项对齐的变换：
     * - `translation: 0,0.5,0` → 抬高半格，让模型 0..16 落在本格（item_display 绕实体居中渲染）；
     * - `rotation: 0,180,0` → 原版 ItemDisplayRenderer 渲染物品前固定绕 Y 转 180°，
     *   不补这一下模型 +Z 会落到实体 -Z，整条带掉头。
     */
    private fun transformOf(): Transformation =
        Transformation(Vector3f(0f, 0.5f, 0f), Quaternionf().rotateY(Math.PI.toFloat()), Vector3f(1f, 1f, 1f), Quaternionf())
}
