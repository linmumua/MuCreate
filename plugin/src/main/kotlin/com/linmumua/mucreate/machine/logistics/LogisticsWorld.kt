package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.TrackerRegistry
import com.linmumua.mucreate.virtual.DisplayHandle
import com.linmumua.mucreate.virtual.DisplayLook
import com.linmumua.mucreate.virtual.LogisticsVirtualSupport
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.Container
import org.bukkit.entity.Display
import org.bukkit.entity.Item
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import org.bukkit.util.Transformation
import org.bukkit.util.Vector
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 物流四件的世界读写工具：容器、置物台、带上物品、置物台展示实体。
 *
 * 所有函数都假设调用方已在**拥有该格的区域线程**上（Folia），自身不做调度。
 *
 * @author linmumua
 */
object LogisticsWorld {

    const val DEPOT_PREFIX = "depot"
    const val ARM_PREFIX = "arm"

    /** 置物台展示实体的可见半径（格），与旋转层 `SpinLayerDisplay.VIEW_RADIUS_BLOCKS` 同口径。 */
    const val VIEW_RADIUS = 32.0

    /** 置物台台面高度（模型台板顶 13/16，与带面同高）：物品摆放的基准。 */
    const val DEPOT_SURFACE_Y = DepotDisplayMath.SURFACE_Y

    /** 展示缩放：与传送带同口径（原版 Depot `scale(0.5f)`）。 */
    const val DEPOT_ITEM_SCALE = DepotDisplayMath.ITEM_SCALE

    /** 方块类物品的抬升（格）：物品中心 = 台面 + 缩放/4，与传送带一致。 */
    val DEPOT_BLOCK_LIFT: Double get() = DepotDisplayMath.BLOCK_LIFT

    /** 平面（非方块）物品的抬升（格）：与传送带一致。 */
    const val DEPOT_FLAT_LIFT = DepotDisplayMath.FLAT_LIFT

    /** 置物台吸附掉落物的最大水平距离（格）：Q 丢出去落在台面附近也要能摆上去。 */
    const val DEPOT_PICKUP_RADIUS = DepotDisplayMath.PICKUP_RADIUS

    /** 吸附的高度窗口（格，相对置物台格底）：覆盖台面之上与上方半格。 */
    const val DEPOT_PICKUP_HEIGHT = DepotDisplayMath.PICKUP_HEIGHT

    /** 机械臂作用范围（Create `mechanicalArmRange` 默认 5）。 */
    const val ARM_RANGE = 5

    /** 带上物品禁止拾取的 tick 数（每轮刷新，离开传送带后恢复为 0）。 */
    private const val BELT_PICKUP_DELAY = 10

    private val depotDisplays = ConcurrentHashMap<BPos, DepotPile>()

    /**
     * 一个置物台当前的展示实体组。
     *
     * 「一堆显示一堆」要求同一台面同时存在 1~4 个展示实体（见
     * [DepotDisplayMath.pileCopies]），所以按台保存一组，而不是单个实体。
     * [copies] 记下当前画了几件：数量跨档（1~3 / 4~15 / 16~63 / 64）时才重建实体，
     * 否则每 tick 只做「比一下 stack」的空转，不反复实体增删。
     *
     * 实体本身优先是**虚拟**（发包）实体：虚拟实体服务端不存在，`isValid` 不会因为
     * 区块卸载而变 false，所以重载后同一堆会被直接复用、连重建都省了。
     */
    private class DepotPile(
        val displays: MutableList<DisplayHandle> = ArrayList(4),
        var copies: Int = 0,
        var stack: ItemStack? = null,
        var yawDegrees: Float = 0f,
    )

    // ---------------------------------------------------------------- 线程 / 转速

    /** 该格区块已加载且归当前线程所有（跨区域的格本轮跳过）。 */
    fun owned(world: World, x: Int, z: Int): Boolean {
        if (!world.isChunkLoaded(x shr 4, z shr 4)) return false
        if (!RegionDispatcher.isFolia) return true
        return runCatching { Bukkit.isOwnedByCurrentRegion(world, x shr 4, z shr 4) }.getOrDefault(false)
    }

    /**
     * 某格宿主锚点的**世界**带符号转速（正 = 绕该轴 +X/+Y/+Z 右手正转，即 Create `getSpeed() > 0`）；
     * 没有锚点 / 停转为 0。
     *
     * `appliedMultiplierOf` 的符号是「clip 播放方向」，已乘过 [GearKinematics.clipDirectionSign]
     * （`spin_x` 等为 -1），不是世界转向；这里用 [BeltMath.worldSignedRpm] 乘回去。
     * 不乘的话 X 轴传动杆（南北走向的带）转向符号反了，同一转向下南北带与东西带方向相反。
     */
    fun signedRpm(reg: TrackerRegistry, world: String, x: Int, y: Int, z: Int): Double {
        val a = reg.hostAnchorAt(world, x, y, z) ?: return 0.0
        val m = reg.appliedMultiplierOf(a)
        if (m != null && m == 0f) return 0.0
        val magnitude = reg.currentRpm(world, x, y, z)
            ?: m?.let { abs(it) * GearKinematics.SPIN_CLIP_RPM }
            ?: 0.0
        val clipSigned = if (m != null && m < 0f) -magnitude else magnitude
        return BeltMath.worldSignedRpm(clipSigned, a.clip, GearType.byModelId(a.modelId))
    }

    // ---------------------------------------------------------------- 容器

    /** 该格的原版容器（箱子 / 木桶 / 漏斗等）；不是容器返回 null。 */
    fun inventoryAt(world: World, x: Int, y: Int, z: Int): Inventory? =
        (world.getBlockAt(x, y, z).getState(false) as? Container)?.inventory

    fun firstStack(inv: Inventory): Int = inv.contents.indexOfFirst { it != null && !it.type.isAir && it.amount > 0 }

    /** 能否至少放进一个。 */
    fun canInsert(inv: Inventory, stack: ItemStack): Boolean =
        inv.storageContents.any { it == null || it.type.isAir || (it.isSimilar(stack) && it.amount < it.maxStackSize) }

    /** 插入，返回放不下的余量（null = 全放下）。 */
    fun insert(inv: Inventory, stack: ItemStack): ItemStack? =
        inv.addItem(stack.clone()).values.firstOrNull()?.takeIf { it.amount > 0 }

    /** 从第一个非空槽取出最多 [max] 个。 */
    fun extract(inv: Inventory, max: Int): ItemStack? {
        val slot = firstStack(inv)
        if (slot < 0) return null
        val s = inv.getItem(slot) ?: return null
        val n = minOf(max, s.amount)
        val out = s.clone().also { it.amount = n }
        if (s.amount <= n) inv.setItem(slot, null) else s.amount = s.amount - n
        return out
    }

    // ---------------------------------------------------------------- 置物台

    fun depotItem(world: World, p: BPos): ItemStack? = LogisticsStore.peekItem(world, DEPOT_PREFIX, p.x, p.y, p.z)

    fun setDepotItem(world: World, p: BPos, stack: ItemStack?) {
        LogisticsStore.putItem(world, DEPOT_PREFIX, p.x, p.y, p.z, stack)
        refreshDepotDisplay(world, p)
    }

    /** 往置物台放物品（原版置物台一格最多一组），返回余量。 */
    fun insertDepot(world: World, p: BPos, stack: ItemStack): ItemStack? {
        val cur = depotItem(world, p)
        if (cur == null) {
            val cap = BeltStacking.capOf(stack.maxStackSize)
            val take = minOf(stack.amount, cap)
            setDepotItem(world, p, stack.clone().also { it.amount = take })
            return if (take >= stack.amount) null else stack.clone().also { it.amount = stack.amount - take }
        }
        if (!cur.isSimilar(stack)) return stack
        val cap = BeltStacking.capOf(cur.maxStackSize)
        val (merged, rest) = BeltStacking.merge(cur.amount, stack.amount, cap)
        if (merged == cur.amount) return stack
        setDepotItem(world, p, cur.clone().also { it.amount = merged })
        return if (rest <= 0) null else stack.clone().also { it.amount = rest }
    }

    fun canInsertDepot(world: World, p: BPos, stack: ItemStack): Boolean {
        val cur = depotItem(world, p) ?: return true
        return cur.isSimilar(stack) && BeltStacking.roomOf(cur.amount, BeltStacking.capOf(cur.maxStackSize)) > 0
    }

    /**
     * 台面展示实体：有物品就保证存在且同步物品，没有就移除。
     *
     * 两件事必须同时成立，否则玩家一眼就觉得「不对」：
     * 1. 姿态与传送带**完全同口径**（[spawnDepotPile]，见 [DepotDisplayMath] 的注释）；
     * 2. 数量要看得见 —— 按 [DepotDisplayMath.pileCopies] 画 1~4 件，同一堆里每件再按
     *    [DepotDisplayMath.pileOffsets] 散开一点（复刻原版 DepotRenderer）。
     *
     * 本函数每轮（[LogisticsModule.PERIOD] tick）被调用一次，所以除了「档位变了要重建」
     * 与「物品变了要同步」以外不做任何实体操作。
     */
    fun refreshDepotDisplay(world: World, p: BPos) {
        val item = depotItem(world, p)
        if (item == null) {
            depotDisplays.remove(p)?.let { removePile(it) }
            return
        }
        val copies = DepotDisplayMath.pileCopies(item.amount)
        var pile = depotDisplays[p]
        if (pile == null || pile.copies != copies || pile.displays.any { !it.isValid }) {
            pile?.let { removePile(it) }
            pile = spawnDepotPile(world, p, item, copies)
            if (pile.displays.isEmpty()) return // 实体没造出来（区块未就绪）：下轮再试
            depotDisplays[p] = pile
            return
        }
        // 同档位：只同步物品（同种合并后 amount 变了也要刷，否则看着还是旧数量）
        val shown = pile.stack
        if (shown == null || shown.amount != item.amount || !shown.isSimilar(item)) {
            pile.displays.forEach { runCatching { it.setItemStack(item.clone()) } }
            pile.stack = item.clone()
        }
    }

    private fun depotDisplayLocation(world: World, p: BPos, dx: Double, dz: Double, isBlock: Boolean) =
        Location(
            world,
            p.x + 0.5 + dx,
            p.y + DepotDisplayMath.displayY(isBlock),
            p.z + 0.5 + dz,
        )

    /**
     * 造一组台面展示实体：第一件在台面正中，其余按原版散开量微偏。
     *
     * 姿态逐项对齐传送带（[com.linmumua.mucreate.machine.logistics.BeltItems]）：
     * - `itemDisplayTransform = FIXED`：物品以**原点 = 物品中心**摆放，不受 GROUND 那套
     *   额外位移/缩放的干扰（旧实现用 GROUND + 0.75，所以看着和带上不一样）；
     * - `billboard = FIXED`：不朝向玩家，跟着台子转；
     * - `scale = 0.5`：与带上同尺寸；
     * - 非方块物品 rotateX(90°) 平躺（带上同款，原版 `ItemDisplayContext.FIXED` + `rotateXDegrees(90)`）。
     *
     * 实体优先走**虚拟**（发包）实体（台面上 1~4 件，去掉真实实体后 `kill @e` 也清不掉），
     * 不可用时退化为真实实体，可见性仍按 [showNearby] 的距离裁剪。
     *
     * 档位不变时本函数不会被调用（见 [refreshDepotDisplay]），所以这里可以放心「按档位重建」。
     */
    private fun spawnDepotPile(world: World, p: BPos, item: ItemStack, copies: Int): DepotPile {
        val pile = DepotPile(copies = copies, stack = item.clone(), yawDegrees = (Math.random() * 360.0).toFloat())
        val yawRad = Math.toRadians(pile.yawDegrees.toDouble())
        val offsets = DepotDisplayMath.pileOffsets(copies)
        val isBlock = item.type.isBlock
        for (i in 0 until copies) {
            val off = offsets.getOrNull(i - 1)?.let {
                DepotDisplayMath.rotateOffset(it.dx, it.dz, yawRad)
            }
            val loc = depotDisplayLocation(world, p, off?.dx ?: 0.0, off?.dz ?: 0.0, isBlock)
            val look = DisplayLook(
                itemDisplayTransform = ItemDisplay.ItemDisplayTransform.FIXED,
                billboard = Display.Billboard.FIXED,
                viewRange = (VIEW_RADIUS / 64.0).toFloat(),
                interpolationDuration = 0,
                interpolationDelay = 0,
                teleportDuration = 0,
                transformation = depotTransform(pile.yawDegrees, isBlock),
                // 虚拟：全局可见 + 32 格裁剪（等价于下面按距离 showEntity 的口径）
                visibleToAll = true,
                // 真实：仍是 isVisibleByDefault = false + showNearby
                realVisibleByDefault = false,
            )
            val spawned = LogisticsVirtualSupport.spawn(world, loc, item.clone(), look) ?: break
            pile.displays += spawned
            spawned.real?.let { showNearby(world, it) }
        }
        return pile
    }

    /** 与传送带 `BeltItems.transformOf` 同构：yaw + 非方块平躺 + 0.5 缩放，无位移。 */
    private fun depotTransform(yawDegrees: Float, isBlock: Boolean): Transformation {
        val rot = Quaternionf().rotateY(Math.toRadians(yawDegrees.toDouble()).toFloat())
        if (!isBlock) rot.rotateX((Math.PI / 2).toFloat())
        val s = DEPOT_ITEM_SCALE
        return Transformation(Vector3f(), rot, Vector3f(s, s, s), Quaternionf())
    }

    /**
     * 只对 [VIEW_RADIUS] 内的玩家显示，外面的隐藏（按需发包）。
     *
     * 只用于**真实实体**降级路径：虚拟实体的可见性由
     * [com.linmumua.mucreate.virtual.VirtualEntityHub] 按 `viewRange`（= [VIEW_RADIUS]/64）
     * 在该玩家所属区域线程收敛。
     */
    private fun showNearby(world: World, display: ItemDisplay) {
        val plugin = LogisticsModule.plugin ?: return
        val r2 = VIEW_RADIUS * VIEW_RADIUS
        val at = display.location
        for (pl in world.players) {
            runCatching {
                val near = pl.location.distanceSquared(at) <= r2
                if (near && !pl.canSee(display)) pl.showEntity(plugin, display)
                else if (!near && pl.canSee(display)) pl.hideEntity(plugin, display)
            }
        }
    }

    private fun removePile(pile: DepotPile) {
        pile.displays.forEach { runCatching { it.remove() } }
        pile.displays.clear()
        pile.stack = null
    }

    fun removeDepotDisplay(p: BPos) {
        depotDisplays.remove(p)?.let { removePile(it) }
    }

    /**
     * 把落在置物台附近的掉落物**摆到台上**（用户要求：Q 丢出的物品也要正确摆上去）。
     *
     * 口径：
     * - 只吸附**水平 [DEPOT_PICKUP_RADIUS] 格内**、且在台面高度窗口里的掉落物，远处的自然滚走；
     * - 台上已有物品时必须同种且没堆满才吸（原版置物台一格一组）；
     * - 整堆吸进去，吸不完的留在原地（不吞）；
     * - 吸走之后刷新展示实体，于是它变成"摆在台面上"，而不是继续当掉落物乱滚。
     *
     * @return 本次吸进来的物品堆（空 = 没吸到）
     */
    fun absorbDepotDrops(world: World, p: BPos): List<ItemStack> {
        if (p !in LogisticsStore.depots) return emptyList()
        val box = BoundingBox(
            p.x + 0.5 - DEPOT_PICKUP_RADIUS, p.y.toDouble(), p.z + 0.5 - DEPOT_PICKUP_RADIUS,
            p.x + 0.5 + DEPOT_PICKUP_RADIUS, p.y + DEPOT_PICKUP_HEIGHT, p.z + 0.5 + DEPOT_PICKUP_RADIUS,
        )
        val got = ArrayList<ItemStack>()
        for (e in itemsIn(world, box)) {
            val stack = e.itemStack
            if (stack.amount <= 0) continue
            // 判据走纯函数（与单测同一套口径）：半径 / 高度窗口 / 同种 / 还有余量。
            val cur = depotItem(world, p)
            val cap = BeltStacking.capOf(stack.maxStackSize)
            val roomLeft = if (cur == null) cap else BeltStacking.roomOf(cur.amount, cap)
            val sameKind = cur == null || cur.isSimilar(stack)
            val loc = e.location
            if (!DepotDisplayMath.shouldAbsorb(
                    loc.x - (p.x + 0.5), loc.z - (p.z + 0.5), loc.y - p.y, sameKind, roomLeft,
                )
            ) continue
            val rest = insertDepot(world, p, stack)
            val moved = stack.amount - (rest?.amount ?: 0)
            if (moved <= 0) continue
            if (rest == null || rest.amount <= 0) e.remove() else e.itemStack = rest
            got += stack.clone().also { it.amount = moved }
        }
        return got
    }

    fun clearDisplays() {
        depotDisplays.values.forEach { removePile(it) }
        depotDisplays.clear()
    }

    // ---------------------------------------------------------------- 带上物品

    fun cellBox(p: BPos, height: Double = 1.0) =
        BoundingBox(p.x.toDouble(), p.y.toDouble(), p.z.toDouble(), p.x + 1.0, p.y + height, p.z + 1.0)

    /** 某格内归当前线程所有的掉落物。 */
    fun itemsIn(world: World, box: BoundingBox): List<Item> =
        world.getNearbyEntities(box) { it is Item && it.isValid }.mapNotNull { e ->
            if (RegionDispatcher.isFolia && !runCatching { Bukkit.isOwnedByCurrentRegion(e) }.getOrDefault(false)) null
            else e as Item
        }

    /** 放到传送带格中心（进带内库存）；整堆进不去、或只进去一部分时，剩下多少掉多少在格上方。 */
    fun spawnOnBelt(world: World, p: BPos, stack: ItemStack) {
        val moved = BeltItems.insert(world, p, stack)
        if (moved < stack.amount) {
            drop(world, p, stack.clone().also { it.amount = stack.amount - moved })
        }
    }

    /** 把掉落物"放上"传送带：关重力、禁拾取（每轮刷新）。 */
    fun holdOnBelt(item: Item) {
        item.setGravity(false)
        if (item.pickupDelay < BELT_PICKUP_DELAY) item.pickupDelay = BELT_PICKUP_DELAY
    }

    /** 离开传送带：恢复重力与拾取。 */
    fun release(item: Item, velocity: Vector = Vector()) {
        item.setGravity(true)
        item.pickupDelay = 0
        item.velocity = velocity
    }

    fun hasItemNear(world: World, p: BPos): Boolean = itemsIn(world, cellBox(p, 1.3)).isNotEmpty()

    /** 掉落到格心（跨区域交接失败时的兜底）。 */
    fun drop(world: World, p: BPos, stack: ItemStack) {
        world.dropItem(Location(world, p.x + 0.5, p.y + 1.0, p.z + 0.5), stack)
    }

    /** 在拥有 [p] 的区域线程执行（Folia 跨区交接用）。 */
    fun runAt(plugin: Plugin, world: World, p: BPos, body: () -> Unit) {
        RegionDispatcher.runAtSmart(plugin, p.center(world), Runnable { runCatching(body) })
    }
}
