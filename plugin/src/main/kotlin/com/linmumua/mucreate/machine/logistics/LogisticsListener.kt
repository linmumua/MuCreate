package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.CeItemId
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.machine.MachineBaseDisplay
import com.linmumua.mucreate.machine.MachineCarrier
import com.linmumua.mucreate.machine.MachinePose
import com.linmumua.mucreate.message.LogisticsMessages
import com.linmumua.mucreate.placement.BlockPlacement
import com.linmumua.mucreate.placement.FurniturePlacementPlan
import com.linmumua.mucreate.placement.PlacementHelper
import com.linmumua.mucreate.placement.StaleCellHealer
import net.kyori.adventure.text.format.NamedTextColor
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.bukkit.api.event.CustomBlockBreakEvent
import net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent
import net.momirealms.craftengine.bukkit.api.event.CustomBlockPlaceEvent
import net.momirealms.craftengine.bukkit.api.event.FurnitureBreakEvent
import net.momirealms.craftengine.bukkit.api.event.FurnitureHitEvent
import net.momirealms.craftengine.bukkit.api.event.FurnitureInteractEvent
import net.momirealms.craftengine.bukkit.api.event.FurniturePlaceEvent
import net.momirealms.craftengine.bukkit.entity.furniture.BukkitFurniture
import net.momirealms.craftengine.core.entity.player.InteractionHand
import net.momirealms.craftengine.core.util.Key
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 物流四件的玩家交互：传送带连接、置物台放取、机械臂选点、漏斗切换模式、放置/拆除登记。
 *
 * 优先级 LOW：要抢在 [com.linmumua.mucreate.listener.FurniturePlacementListener]（NORMAL，手持家具物品会"按面放置"）
 * 与 [com.linmumua.mucreate.listener.BlockBehaviorListener]（NORMAL，沿轴延伸 / 回显转速）之前；
 * 消费了就 cancel，它们都 `ignoreCancelled` 或自检 `isCancelled`，自然让位。
 *
 * 线程：这些事件都在玩家 / 家具所在区域线程派发；跨区的格子一律拒绝或切线程。
 *
 * @author linmumua
 */
class LogisticsListener : Listener {

    private val pendingBelt = ConcurrentHashMap<UUID, BPos>()
    // 机械臂待选点不再由本类保管：统一在 ArmPointSelectionStore（唯一状态机），
    // 否则「列表里是输出点、框还是蓝的」这类分叉会再次出现。

    // ---------------------------------------------------------------- 方块右键（传动杆 / 原版容器）

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = false)
    fun onBlockInteract(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.hand != EquipmentSlot.HAND) return
        if (event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return
        val block = event.clickedBlock ?: return
        val player = event.player
        val held = CeItemId.of(player.inventory.itemInMainHand) ?: return
        val pos = BPos(block.world.name, block.x, block.y, block.z)
        when (held) {
            BELT_CONNECTOR -> {
                // belt_connector 是**纯逻辑物品**（不落地任何方块/家具）。若不在这次点击里声明
                // 「已由物流处理」，[com.linmumua.mucreate.listener.PlacementListener]（MONITOR，不忽略取消）
                // 会把它当普通 create 物品，在点击面外侧写一条 `create:belt_connector` 的「占位」lore。
                // 那条记录没有对应 CE 方块/家具，却让 blocked()/isFurnitureCell 把空气判成「被占」——
                // 正是「中间一直有方块」+「预览指空气、放到别处」的根因。这里把它标记为已消费，跳过通用放置。
                MuCreatePlugin.markGuideConsumed(player)
                if (connectBelt(player, block.world, pos)) event.isCancelled = true
            }
            MECHANICAL_ARM -> {
                // ⚠ 载体格（本批 5 台）**不在这里选点**：它们由 `CustomBlockInteractEvent`
                // 独占处理（见 [onMachineBlockInteract]）。两条链都调 selectArmPoint 时，
                // 循环会被点两次 = 玩家看到"点一下跳到黄"；而这种重复**不能靠监听器注册顺序**
                // 掩盖（顺序会随装配/热重载变化）。第二道保险在状态机里：
                // ArmPointSelection.click 对"同一 tick + 同一格"只前进一次（主副手同理）。
                if (MachineCarrier.isCarrierAt(block)) return
                // 真的消费了才声明"已由物流处理"：selectArmPoint 是纯逻辑动作（不落地物品），
                // 不声明的话 PlacementListener 会在点击面外侧写一条游离占位记录。
                // 只在消费时声明，避免吞掉"手持机械臂右键普通方块 → 正常放置方块"的合法路径。
                if (selectArmPoint(player, block.world, pos)) {
                    MuCreatePlugin.markGuideConsumed(player)
                    event.isCancelled = true
                }
            }
        }
    }

    /**
     * 传送带载体方块（真实 1×1×1 透明方块）的右键路由。
     *
     * 传送带从「CE 家具 + FurnitureInteractEvent」改成「真实方块 + PlayerInteractEvent」之后，
     * 右键不再经过 [onFurnitureInteract]，所以取物 / 插轴 / 选点必须在方块事件这条路上补回来。
     * 先后顺序**不在这里判断**：交给 [BeltVisuals.routeRightClick] 的纯函数，
     * 保证与 CE 家具时代逐条一致（机械臂 > 传动杆 > 空手取物），不会出现
     * 「拿着轴右键变成取走物品」这类静默错业务。
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = false)
    fun onBeltBlockInteract(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.hand != EquipmentSlot.HAND) return
        if (event.isCancelled) return
        val block = event.clickedBlock ?: return
        val world = block.world
        val pos = BPos(world.name, block.x, block.y, block.z)
        // 只接管真正登记为带的载体格（普通方块、普通活版门一律放手）
        if (LogisticsStore.beltAt(pos) == null) return
        if (!BeltCollision.isCarrierAt(world, pos)) return
        if (!LogisticsWorld.owned(world, pos.x, pos.z)) return
        val player = event.player
        val hand = player.inventory.itemInMainHand
        val held = CeItemId.of(hand)
        val route = BeltVisuals.routeRightClick(
            emptyHand = hand.type.isAir,
            holdingShaft = held == GearType.SHAFT.id,
            holdingArm = held == MECHANICAL_ARM,
            hasItems = BeltItems.itemsAt(world, pos).isNotEmpty(),
        )
        val handled = when (route) {
            BeltVisuals.Interaction.SELECT_ARM_POINT -> selectArmPoint(player, world, pos)
            BeltVisuals.Interaction.INSERT_SHAFT -> placeMiddleShaft(player, world, pos)
            BeltVisuals.Interaction.TAKE_ITEMS -> {
                val got = BeltItems.take(world, pos)
                got.forEach { s -> player.inventory.addItem(s).values.forEach { world.dropItem(player.location, it) } }
                got.isNotEmpty()
            }
            BeltVisuals.Interaction.NONE -> false
        }
        if (handled) event.isCancelled = true
    }

    // ---------------------------------------------------------------- 置物台右键摆放

    /**
     * 手持物品右键**置物台台面那一格**时，把物品直接摆到台面上，而不是把方块放进台子的格子。
     *
     * 为什么需要这条（用户实测：「右键台子上方直接摆上去而不是放置方块」）：
     * 置物台是 CE 家具，**它自己的格子是空气**。玩家从上方/侧面瞄台面时，客户端射线更常落到
     * 台子下面那块实心方块上，`UseItemOn` 的「点击面外侧」正好是置物台格 —— 原版就会把方块
     * 放进这个空气格里，看起来就是「方块摆到了台子上」。CE 的家具碰撞箱只在射线**命中实体**
     * 时拦得住（走 [onFurnitureInteract]），这条路拦不住，所以在这里补一刀。
     *
     * 命中判据见 [DepotDisplayMath.shouldPlaceOnDepot]：点到置物台格、或点击面外侧是置物台格，
     * 都算。空手（取回）、手持 create:* 物品（CE 放置 / 机械臂选点）、潜行（强制放置方块）
     * 一律不接管，所以机械臂、传送带连接、家具放置都不受影响。
     *
     * 只取消事件不写方块：`setCancelled(true)` 会让原版放置链在
     * `PlayerInteractEvent` 之后就停住（CE 的物品放置监听也是先看 `isCancelled`）。
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = false)
    fun onDepotPlace(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK || event.hand != EquipmentSlot.HAND) return
        if (event.isCancelled) return
        val player = event.player
        val hand = player.inventory.itemInMainHand
        val block = event.clickedBlock ?: return
        val face = event.blockFace
        val world = block.world
        val clicked = BPos(world.name, block.x, block.y, block.z)
        val target = BPos(world.name, block.x + face.modX, block.y + face.modY, block.z + face.modZ)
        val clickedIsDepot = clicked in LogisticsStore.depots
        val targetIsDepot = target in LogisticsStore.depots
        // 廉价前置过滤：绝大多数右键都落在与置物台无关的格子上，先走掉，
        // 免得每次右键都去解析物品的 CE 组件（serialize 不便宜）。
        if (!clickedIsDepot && !targetIsDepot) return
        val heldCe = CeItemId.of(hand)
        if (!DepotDisplayMath.shouldPlaceOnDepot(
                clickedIsDepot = clickedIsDepot,
                targetIsDepot = targetIsDepot,
                holdingItem = !hand.type.isAir,
                heldIsCreateItem = heldCe != null,
                sneaking = player.isSneaking,
            )
        ) return
        val depot = if (clickedIsDepot) clicked else target
        // Folia：置物台所在的区域不归本线程就放手，交给下一 tick 的吸附 / 手工交互
        if (!LogisticsWorld.owned(world, depot.x, depot.z)) return
        if (interactDepot(player, world, depot, heldCe)) event.isCancelled = true
    }

    // ---------------------------------------------------------------- 家具右键

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onFurnitureInteract(event: FurnitureInteractEvent) {
        if (event.hand() != InteractionHand.MAIN_HAND) return
        val f = event.furniture()
        val id = createId(f) ?: return
        val player = event.player
        val world = f.location().world ?: return
        val pos = cellOf(f, world) ?: return
        val held = CeItemId.of(player.inventory.itemInMainHand)
        if (held == MECHANICAL_ARM) {
            if (selectArmPoint(player, world, pos)) event.isCancelled = true
            return
        }
        // 空手右键机械臂：打开「分配方法」界面（原版贴在侧面那块数值框，见 ArmModeFeature）
        if (id == MECHANICAL_ARM && player.inventory.itemInMainHand.type.isAir) {
            if (ArmModeFeature.open(player, pos)) event.isCancelled = true
            return
        }
        when (id) {
            "depot" -> if (interactDepot(player, world, pos, held)) event.isCancelled = true
            BELT_FURNITURE -> when {
                // 手持传动杆点带中段：把轴插进这一格（原版带中段的滑轮轴就是这根，见 BeltMath.middleShaftAxis）
                held == GearType.SHAFT.id -> if (placeMiddleShaft(player, world, pos)) event.isCancelled = true
                // Create BeltBlock.use：空手右键取回该格上的物品
                player.inventory.itemInMainHand.type.isAir -> {
                    val got = BeltItems.take(world, pos)
                    if (got.isNotEmpty()) {
                        got.forEach { s -> player.inventory.addItem(s).values.forEach { world.dropItem(player.location, it) } }
                        event.isCancelled = true
                    }
                }
            }
            in FUNNELS -> if (held == null && player.inventory.itemInMainHand.type.isAir) {
                val info = LogisticsStore.funnels[pos] ?: return
                val next = if (info.mode == FunnelMode.PULL) FunnelMode.PUSH else FunnelMode.PULL
                LogisticsStore.funnels[pos] = info.copy(mode = next)
                LogisticsStore.markDirty()
                // 走统一出口（仲裁器），否则常驻指针的低优先清屏会把它擦掉
                tell(player, if (next == FunnelMode.PULL) "漏斗：吸入" else "漏斗：吐出", NamedTextColor.GOLD)
                event.isCancelled = true
            }
        }
    }

    // ---------------------------------------------------------------- 新载体方块右键（本批）

    /**
     * 新载体方块（`create:depot` / `create:chute` / `create:mechanical_arm`）的右键。
     *
     * 与旧家具路径**共用**同一套业务函数（[interactDepot] / [selectArmPoint] / [ArmModeFeature.open]），
     * 判据也逐条对齐：机械臂优先（手持机械臂选点 > 空手开面板 > 置物台取放）。
     *
     * ## 四条硬约束
     *
     * 1. 副手早退（[InteractionHand.MAIN_HAND]）—— 与旧路径一致，避免主副手各消费一次；
     * 2. 只认 `RIGHT_CLICK`；
     * 3. **只在业务真的消费时取消**，未消费不取消（拿方块右键不该被"粘住"）；
     * 4. **尊重已取消**（`ignoreCancelled = true` + 显式自查），理由见下。
     *
     * ## 为什么这里必须尊重取消（CE 语义已实读，不是猜）
     *
     * CE 的派发点是 `ItemEventListener`（反编译：`.tmp_merge_research/decomp_bukkit/.../ItemEventListener.java:366-370`）：
     * 它 `new CustomBlockInteractEvent(...)` 之后**立刻** `fireAndCheckCancel(event)`，取消就
     * `event.setCancelled(true); return`。该事件是标准 `Cancellable`（`javap` 已核：字段 `cancelled` 默认 false，
     * 构造器不预取消）。
     *
     * 因此 `ignoreCancelled = true` **不会漏掉任何本模块该处理的点击**，唯一被跳过的情况就是
     * "别人（领地保护 / 其它插件）已经取消了这次右键" —— 那正是我们该让开的场合。
     * 显式 `isCancelled` 自查是第二道保险：CE 事件经 Bukkit 派发，`ignoreCancelled` 由事件系统执行，
     * 但把"不处理已取消"写在函数首行，读者不必再回忆派发链。
     *
     * 漏斗**不在这里**：本批只有 5 台，漏斗仍是 CE 家具，走上面的 [onFurnitureInteract]。
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onMachineBlockInteract(event: CustomBlockInteractEvent) {
        // 显式自查（与 ignoreCancelled 双保险）：已取消 = 保护/别的插件已否决，不碰业务
        if (event.isCancelled) return
        if (event.hand() != InteractionHand.MAIN_HAND) return
        if (event.action() != CustomBlockInteractEvent.Action.RIGHT_CLICK) return
        val id = MachineCarrier.machineIdOf(event.customBlock().id().asString()) ?: return
        val player = event.player()
        val loc = event.location()
        val world = loc.world ?: return
        val pos = BPos(world.name, loc.blockX, loc.blockY, loc.blockZ)
        val held = CeItemId.of(event.item())
        if (held == MECHANICAL_ARM) {
            // 选点是纯逻辑动作（不落地物品）：消费时声明"已由物流处理"，
            // 避免 PlacementListener 在旧家具定义将来被删后写一条游离占位记录
            // （今天靠 `CraftEngineFurniture.byId` 早退挡住，但那是过渡期巧合，不能依赖）。
            if (selectArmPoint(player, world, pos)) {
                MuCreatePlugin.markGuideConsumed(player)
                event.isCancelled = true
            }
            return
        }
        if (id == MECHANICAL_ARM && event.item().type.isAir) {
            if (ArmModeFeature.open(player, pos)) event.isCancelled = true
            return
        }
        if (id == "depot" && interactDepot(player, world, pos, held)) event.isCancelled = true
    }

    /**
     * 手持机械臂左键载体方块（置物台 / 溜槽 / 机械臂）：删掉该格上的取放点。
     *
     * 方块形态下 CE 不会发 [FurnitureHitEvent]，左键走原版 [PlayerInteractEvent]
     * （`ArmPointFeature.onLeftClick` 已覆盖"容器类取放点"，这里补本批三台载体的判定）。
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onMachineBlockHit(event: PlayerInteractEvent) {
        if (event.action != Action.LEFT_CLICK_BLOCK) return
        if (event.hand != EquipmentSlot.HAND) return
        val block = event.clickedBlock ?: return
        if (!MachineCarrier.isCarrierAt(block)) return
        val pos = BPos(block.world.name, block.x, block.y, block.z)
        if (ArmPointFeature.deletePointAt(event.player, block.world, pos)) event.isCancelled = true
    }

    /**
     * 手持机械臂左键家具（置物台 / 传送带 / 漏斗 / 溜槽）：删掉该格上的取放点。
     *
     * 家具的碰撞箱是交互实体，左键走 CE 的 [FurnitureHitEvent]（[org.bukkit.event.player.PlayerInteractEvent]
     * 根本不会触发），所以删除家具类取放点必须挂在这里。
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    fun onFurnitureHit(event: FurnitureHitEvent) {
        val f = event.furniture()
        val world = runCatching { f.location().world }.getOrNull() ?: return
        val pos = cellOf(f, world) ?: return
        if (ArmPointFeature.deletePointAt(event.player, world, pos)) event.isCancelled = true
    }

    /** 空手取回，手持物品放上；手持可放置的 create 家具物品时不接管（让玩家能在旁边放家具）。 */
    private fun interactDepot(player: Player, world: World, pos: BPos, heldCe: String?): Boolean {
        if (pos !in LogisticsStore.depots) return false
        val hand = player.inventory.itemInMainHand
        val current = LogisticsWorld.depotItem(world, pos)
        if (hand.type.isAir) {
            current ?: return false
            LogisticsWorld.setDepotItem(world, pos, null)
            player.inventory.addItem(current).values.forEach { world.dropItem(player.location, it) }
            return true
        }
        if (heldCe != null && runCatching { CraftEngineFurniture.byId(Key.of("create", heldCe)) != null }.getOrDefault(false)) {
            return false
        }
        val rest = LogisticsWorld.insertDepot(world, pos, hand.clone())
        val moved = hand.amount - (rest?.amount ?: 0)
        if (moved <= 0) return false
        if (player.gameMode != GameMode.CREATIVE) {
            if (rest == null) player.inventory.setItemInMainHand(null) else hand.amount = rest.amount
        }
        return true
    }

    // ---------------------------------------------------------------- 传送带连接

    /** 点到传动杆才消费；返回 false 时交还其它监听器。 */
    private fun connectBelt(player: Player, world: World, pos: BPos): Boolean {
        val reg = MuCreatePlugin.registry
        val placed = reg.gearAt(pos.world, pos.x, pos.y, pos.z) ?: return false
        if (placed.type != GearType.SHAFT) return false
        val first = pendingBelt[player.uniqueId]
        if (first == null || first.world != pos.world || first == pos) {
            pendingBelt[player.uniqueId] = pos
            tell(player, "已选择第一根传动杆，再右键另一根", NamedTextColor.GRAY)
            return true
        }
        pendingBelt.remove(player.uniqueId)
        val axisA = reg.gearAt(first.world, first.x, first.y, first.z)?.takeIf { it.type == GearType.SHAFT }?.axis
        val reject = BeltMath.validate(
            first.local, axisA, pos.local, placed.axis,
            LogisticsWorld.signedRpm(reg, first.world, first.x, first.y, first.z),
            LogisticsWorld.signedRpm(reg, pos.world, pos.x, pos.y, pos.z),
        ) { c -> blocked(world, BPos.of(pos.world, c), placed.axis) }
        if (reject != null) { tell(player, reject.message, NamedTextColor.RED); return true }
        val belt = Belt(pos.world, BeltLine(first.local, pos.local))
        if (belt.cells.any { !LogisticsWorld.owned(world, it.x, it.z) || LogisticsStore.beltAt(it) != null }) {
            tell(player, "该位置已有传送带或跨越了未加载区域", NamedTextColor.RED)
            return true
        }
        if (!spawnBelt(world, belt)) {
            // 载体没铺成：世界可能已被部分改动，用 teardown 回滚（不扣连接器、不登记带）
            runCatching { BeltCollision.teardown(world, belt, MuCreatePlugin.plugin) }
                .onFailure { MuCreatePlugin.plugin.logger.warning("[belt] 回滚传送带载体失败：${it.message}") }
            tell(player, "传送带生成失败（碰撞载体未能铺开，已回滚）", NamedTextColor.RED)
            return true
        }
        LogisticsStore.addBelt(belt)
        // 新建的带必须清掉「已退过连接器」的闸门记录，否则这条带以后被拆时永远不再退连接器
        BeltCollision.onBeltCreated(belt.id)
        // 视觉成员随建带一起建立（BeltVisuals 不自己建，等模块叫 attach；不调就永远没有带面）。
        // 失败只报出来，不回滚带本身：搬运/碰撞不依赖视觉。
        val visuals = runCatching {
            BeltVisuals.attach(world, belt, LogisticsWorld.signedRpm(MuCreatePlugin.registry, belt.world, pos.x, pos.y, pos.z))
        }.onFailure { MuCreatePlugin.plugin.logger.warning("[belt] 建立带视觉失败：${it.message}") }.getOrNull()
        if (visuals != null && !visuals.ok) {
            MuCreatePlugin.plugin.logger.warning("[belt] 传送带视觉未全部建立：${visuals.failure}")
        }
        LogisticsModule.onBeltsChanged(belt, Location(world, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5))
        if (player.gameMode != GameMode.CREATIVE) {
            val hand = player.inventory.itemInMainHand
            if (hand.amount <= 1) player.inventory.setItemInMainHand(null) else hand.amount = hand.amount - 1
        }
        tell(player, "传送带已连接（${belt.line.length} 格）", NamedTextColor.GREEN)
        return true
    }

    /** 中间格：可替换方块或同轴传动杆不算阻挡（Create 同口径）；传送带自身的幽灵占位也不算。 */
    private fun blocked(world: World, c: BPos, axis: GearAxis): Boolean {
        if (!LogisticsWorld.owned(world, c.x, c.z)) return true
        // 载体自愈：该格若挂着"传送带载体"但其实已经没有（爆炸 / 活塞 / API 移除 / 上一次
        // 事务失败），先清掉再判，否则这格会被永久当成"被占"，带再也连不起来。
        // 与占格自愈同一时机，只在真正要判定这一格时调用（不是每 tick 全量扫）。
        runCatching { BeltCollision.clearStaleCarrier(world, c) }
        // 占格自愈：中间格若有登记（锚点 / lore）但世界里其实没有对应 CE 方块/家具，先清掉再判。
        // 与放置链其它入口（BlockPlacement / CustomBlockListener / FurniturePlacer）同口径，
        // 避免「爆炸 / 活塞 / API 移除」留下的脏登记让中间格永远判『有方块』（实际是空气）。
        runCatching { StaleCellHealer.heal(world, c.x, c.y, c.z, "传送带连接中间格") }
        val g = MuCreatePlugin.registry.gearAt(c.world, c.x, c.y, c.z)
        val lore = MuCreatePlugin.loreProvider.idAt(c.world, c.x, c.y, c.z)
        val replaceable = runCatching { world.getBlockAt(c.x, c.y, c.z).isReplaceable }.getOrDefault(false)
        // 决策全部走纯函数（与单测同一套口径），世界读写只在这里发生。
        val blocks = BeltMath.middleCellBlocks(axis, g?.type, g?.axis, lore, replaceable)
        // 幽灵占位清理：历史版本用 belt_connector 右键时会在点击面外侧写一条
        // `create:belt_connector` 的 lore，但没有 CE 方块/家具真正落地。判定为非阻挡时顺手摘掉它，
        // 让 isFurnitureCell / cellAt 不再把这格空气当成「被占」（否则预览会停在这格空气上）。
        // 只清 belt_connector（真正会被误写的幽灵）：create:belt 等即便存在也可能是有家具的合法格，不在此清。
        if (!blocks && g == null && replaceable && lore == BELT_CONNECTOR_LORE) {
            runCatching { MuCreatePlugin.loreProvider.unregister(c.world, c.x, c.y, c.z) }
        }
        return blocks
    }

    /**
     * 建带：**不再放置任何 CE 家具**。
     *
     * 传送带已改为「真实碰撞载体（[BeltCollision]）+ 纯包视觉（[BeltVisuals]）」：
     * - 碰撞：每格一个透明整格 CE 方块 `create:belt_cell`（1×1×1 真实碰撞，可站）；
     * - 视觉：按「部位 + 滚动档位」换物品，每格只有一个展示成员，**没有 CE 家具根**。
     *
     * 旧的 `CraftEngineFurniture.place(create:belt, 部位)` 路径随 `furniture/belt.yml` 退役而失效，
     * 继续留着只会在日志里刷「放置传送带分段失败」。
     *
     * 失败语义：载体没铺成就返回 false，调用方据此不扣物品、不登记带（见 [connectBelt]）。
     */
    private fun spawnBelt(world: World, belt: Belt): Boolean {
        val reg = MuCreatePlugin.registry
        // 中段格可能早就插着传动杆（同轴传动杆不拦连接）→ 该格保持 shaft、不铺载体。
        val report = runCatching {
            BeltCollision.ensure(world, belt) { c ->
                reg.gearAt(belt.world, c.x, c.y, c.z)?.type == GearType.SHAFT
            }
        }.onFailure {
            MuCreatePlugin.plugin.logger.warning("[belt] 铺传送带碰撞载体异常: ${it.message}")
        }.getOrNull() ?: return false
        if (!report.ok) {
            MuCreatePlugin.plugin.logger.warning("[belt] 铺传送带碰撞载体未全部成功：${report.failure}")
            return false
        }
        return true
    }

    /**
     * 往传送带**中段**格插一根传动杆（`create:shaft`），轴向必须是滑轮轴（垂直于带走向）。
     *
     * 为什么不能走通用放置链路：这一格被 `create:belt` 家具占着（还有 shulker 碰撞箱
     * `blocks_building: true`），`FurniturePlacer.validate` / CE 的碰撞检测都会判"被占"，
     * `PlacementRules` 也会因为"轴向两侧没有相邻传动件"拒绝。所以这里只做本功能相关的三项检查
     * （带中段 / 没插过 / 区域线程），然后直接 `CraftEngineBlocks.place` 落地并交给
     * [BlockPlacement.register] 建锚点 + 整网重算。
     *
     * 联动由 `LogisticsModule.install` 的 `extraLinks` 负责：中段轴按「A → 中段… → B」串进传动网，
     * 因此它会跟两端的驱动轴同速同向，转速与应力都进求解（见 [BeltMath.beltLinks]）。
     */
    private fun placeMiddleShaft(player: Player, world: World, pos: BPos): Boolean {
        val belt = LogisticsStore.beltAt(pos) ?: return false
        // 两端格本来就是轴格：那里已经有一根驱动轴，不重复插
        if (pos.local == belt.line.start || pos.local == belt.line.end) {
            tell(player, "传送带两端已经有驱动轴了", NamedTextColor.GRAY)
            return true
        }
        if (!LogisticsWorld.owned(world, pos.x, pos.z)) return false
        if (MuCreatePlugin.registry.gearAt(pos.world, pos.x, pos.y, pos.z) != null) return true
        val axis = BeltMath.middleShaftAxis(belt.line.axis)
        val ceId = GearType.SHAFT.id
        val target = PlacementHelper.PlacementTarget(
            pos.x, pos.y, pos.z,
            axis = axis,
            clip = GearType.clipFor(axis),
            face = if (axis == GearAxis.Z) BlockFace.NORTH else BlockFace.EAST,
            rule = PlacementHelper.Rule.FACE,
        )
        // 载体 ↔ 传动杆是**同格事务**：先预检（该格现在能不能换、换了能不能换回来），
        // 再执行互换。A2 的实现内部会回读方块状态 —— 不用 `CraftEngineBlocks.remove` 的返回值
        // 当"拆干净"的证据（那个方法无条件返回 true）。
        val blockedReason = BeltCollision.precheckShaftSwap(world, pos, ceId)
        if (blockedReason != null) {
            tell(player, "中段无法插轴：$blockedReason", NamedTextColor.RED)
            return true
        }
        val swapFailure = BeltCollision.swapToShaft(world, pos, ceId)
        if (swapFailure != null) {
            tell(player, "中段传动杆放置失败：$swapFailure", NamedTextColor.RED)
            return true
        }
        // 记账/登记失败要把格子换回载体，不能留下"有轴没带"的半截状态
        val registered = runCatching {
            BlockPlacement.register(player, world, ceId, target, "传送带中段")
            true
        }.getOrElse { e ->
            MuCreatePlugin.plugin.logger.warning("[logistics] 中段传动杆登记异常: ${e.message}")
            false
        }
        if (!registered) {
            val rollback = BeltCollision.rollbackShaftSwap(world, pos)
            tell(
                player,
                if (rollback == null) "中段传动杆登记失败，已换回载体" else "中段传动杆登记失败，换回载体也失败：$rollback",
                NamedTextColor.RED,
            )
            return true
        }
        if (player.gameMode != GameMode.CREATIVE) {
            val hand = player.inventory.itemInMainHand
            if (hand.amount <= 1) player.inventory.setItemInMainHand(null) else hand.amount = hand.amount - 1
        }
        // 这一格的部位由 middle 变成 middle_shaft：清掉视觉缓存，下一轮才会把包环换上。
        LogisticsModule.invalidateBeltScroll(belt.id)
        tell(player, "已在传送带中段插入传动杆（${axis} 轴，已接入传动网）", NamedTextColor.GREEN)
        return true
    }

    /** 拆整条带：清登记、移除各格家具（跨区的格切到对应区域）、退还一个连接器。 */
    private fun removeBelt(world: World, belt: Belt, dropAt: Location?) {
        LogisticsStore.removeBelt(belt)
        LogisticsModule.onBeltsChanged(belt, belt.startPos.center(world))
        val plugin = MuCreatePlugin.plugin
        // dropAll 内部依次做：摘带体视觉（BeltVisuals.detach）→ 掉物品 → 拆碰撞载体（BeltCollision.teardown）。
        // 因此这里**不再**遍历 destroyFurnitureAt：传送带已无 CE 家具根，那一层只会在每次拆带时
        // 空扫一遍附近实体。
        LogisticsWorld.runAt(plugin, world, belt.startPos) { BeltItems.dropAll(world, belt) }
        // 拆除入口有多个（拆端点轴 / 拆中段 / 拆带上一格 / 拆掉载体方块），
        // 任何一个都可能走到这里：用闸门保证**同一条带只退一个连接器**，重建前不再放行。
        if (dropAt != null && BeltCollision.claimConnectorRefund(belt.id)) {
            connectorItem()?.let { world.dropItem(dropAt, it) }
        }
    }

    private fun connectorItem(): ItemStack? =
        runCatching { CraftEngineItems.byId(Key.of("create", BELT_CONNECTOR))?.buildBukkitItem() }.getOrNull()

    // ---------------------------------------------------------------- 机械臂选点

    /**
     * 手持机械臂右键可选点：**两态循环**（未选 → TAKE 淡蓝 → DEPOSIT 淡黄 → TAKE，**不取消**）。
     * 点到不可选的格不消费，交给 CE 放下机械臂。
     *
     * **已登记的取放点**先交给 [ArmPointFeature.toggleRegisteredAt]（右键 = 切换角色）：
     * 不这样拦一下，右键会被待选逻辑吃掉，玩家永远点不到自己刚绑定的取放点。
     *
     * 两态口径的依据是官方 `ArmInteractionPointHandler` / `ArmInteractionPoint`
     * （本地 6.0.10 jar 已核）：只有「输入 ↔ 输出」两态，取消是左键的事。
     * 旧的三态（第三下删除）已按实机反馈删除。
     */
    private fun selectArmPoint(player: Player, world: World, pos: BPos): Boolean {
        if (ArmPointFeature.toggleRegisteredAt(player, world, pos)) return true
        if (!ArmPoints.isSelectable(world, pos)) return false
        ArmPointFeature.cyclePendingAt(player, world, pos)
        return true
    }

    // ---------------------------------------------------------------- 放置 / 拆除登记

    /**
     * 机械臂**放置成功**时的一次性绑定。
     *
     * ## 为什么只有这一个入口
     *
     * 旧家具（[FurniturePlaceEvent]）与新方块载体（[CustomBlockPlaceEvent]）两条放置链都走这里：
     * 上一次的双写导致「一次放置绑定两遍、点被清两次」。现在 [ArmPointSelectionStore.bind] 是
     * **取出并清空**（`remove` + 纯函数 `bind`），同一玩家第二次调用拿到的必然是空会话，
     * 因此重复事件不会把已绑定的点再覆盖一次。
     *
     * ## 失败语义
     *
     * 本方法只由 `MONITOR + ignoreCancelled = true` 的放置事件调用 —— 事件能到这里就代表
     * 方块/家具**真的落地了**。放置失败（被拒绝 / 被取消）根本不会到达这里，
     * 会话原样留在 [ArmPointSelectionStore] 里（对应 [ArmPointSelection.failed]），玩家不用重选。
     *
     * 超距的点不会绑定，按官方原文播报「因距离限制已移除 N 个」。
     */
    private fun bindArmPoints(player: Player, pos: BPos) {
        val binding = ArmPointSelectionStore.bind(player.uniqueId, pos, LogisticsWorld.ARM_RANGE)
        // 幂等：重复的放置事件（第二个链路 / 重入）拿到的是空会话，
        // 此时**不能**把已绑好的点覆盖成空（一次放置只绑定一次）。首次空放置仍然建空臂。
        val next = ArmPointSelection.applyBinding(LogisticsStore.arms[pos], binding)
        if (next == null) {
            // 保留原登记；只把"因超距被丢弃"这件事如实播报（不吞）
            if (binding.dropped.isNotEmpty()) LogisticsMessages.actionBar(
                player,
                LogisticsMessages.Source.OPERATION,
                LogisticsMessages.pointsOutsideRange(binding.dropped.size),
            )
            return
        }
        LogisticsStore.arms[pos] = next
        LogisticsModule.resetArm(pos)
        when {
            binding.dropped.isNotEmpty() -> LogisticsMessages.actionBar(
                player,
                LogisticsMessages.Source.OPERATION,
                LogisticsMessages.pointsOutsideRange(binding.dropped.size),
            )
            !next.isEmpty -> LogisticsMessages.actionBar(
                player,
                LogisticsMessages.Source.OPERATION,
                LogisticsMessages.pointsSummary(next.inputs.size, next.outputs.size),
            )
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFurniturePlaced(event: FurniturePlaceEvent) {
        val f = event.furniture()
        val id = createId(f) ?: return
        val world = f.location().world ?: return
        val pos = cellOf(f, world) ?: return
        val player = event.player
        val loc = f.location()
        when (id) {
            in MACHINE_IDS -> {
                // 旧家具形态：朝向从 CE 家具实例来（这是旧存量的真实来源）。
                // **不写机器朝向、不画基座**：这一格是"空气 + CE 根"，基座守卫会拒绝，
                // 而写朝向会让将来换根时读到一份并不属于方块形态的旧值。
                registerMachineLegacy(id, world, pos, player)
            }
            in FUNNELS -> registerFunnel(id, world, pos, player, loc)
            else -> return
        }
        LogisticsStore.markDirty()
    }

    /** 旧家具形态的登记：只用旧路径的业务表，不碰 [MachinePose] / [MachineBaseDisplay]。 */
    private fun registerMachineLegacy(id: String, world: World, pos: BPos, player: Player) {
        when (id) {
            "depot" -> LogisticsStore.depots += pos
            "chute" -> LogisticsStore.chutes += pos
            MECHANICAL_ARM -> bindArmPoints(player, pos)
            else -> return
        }
    }

    /** 漏斗登记（本批不改：漏斗仍是 CE 家具，朝向由 CE 家具实例决定）。 */
    private fun registerFunnel(id: String, world: World, pos: BPos, player: Player, loc: Location) {
        // ground 变体朝向玩家：背面（接容器）= 玩家朝向，正面 = 反方向。
        // 模式与原版同向：正常放置 = 吐出（EXTRACT），潜行放置 = 吸入（COLLECT）。见 [FunnelLogic.placementMode]。
        val facing = FurniturePlacementPlan.placedFrom(
            FurniturePlacementPlan.GROUND, loc.x, loc.y, loc.z, loc.yaw,
        ).playerFacing
        val mode = FunnelLogic.placementMode(player.isSneaking)
        LogisticsStore.funnels[pos] = FunnelInfo(mode, -facing.modX, -facing.modZ, id == "brass_funnel")
    }

    /**
     * depot / chute / mechanical_arm 的登记：**旧家具路径与新方块路径共用**。
     *
     * @param yaw 决定朝向的真实来源（旧家具 = 实例 yaw；新方块 = 放置玩家的朝向量化）
     */
    private fun registerMachine(id: String, world: World, pos: BPos, player: Player, yaw: Float) {
        when (id) {
            "depot" -> LogisticsStore.depots += pos
            "chute" -> LogisticsStore.chutes += pos
            MECHANICAL_ARM -> bindArmPoints(player, pos)
            else -> return
        }
        // 朝向与身份同一次写入：恢复链只认这一对，缺了它宁可不画也不按 0° 画
        MachinePose.put(world, pos.x, pos.y, pos.z, id, yaw)
        MachineBaseDisplay.ensure(world, pos.x, pos.y, pos.z, id, yaw)
    }

    /**
     * 注销业务登记。**只删登记 + 掉内容物**，不掉本体 —— 本体物品由 CE 的 loot
     * （方块 `default:loot_table/self` / 家具 `loot_table/furniture`）负责，这里再掉一次就是双掉落。
     *
     * @param blockForm `true` = 本批方块形态，顺带清机器朝向与基座视觉；
     *        `false` = 旧 CE 家具形态，**不碰** [MachinePose] / [MachineBaseDisplay]
     *        （旧家具格子里没有方块载体、也没有机器朝向记录）
     */
    private fun unregisterMachine(id: String, world: World, pos: BPos, drop: Location, blockForm: Boolean): Boolean {
        when (id) {
            "depot" -> {
                LogisticsWorld.depotItem(world, pos)?.let { world.dropItem(drop, it) }
                LogisticsWorld.setDepotItem(world, pos, null)
                LogisticsWorld.removeDepotDisplay(pos)
                LogisticsStore.depots -= pos
            }
            "chute" -> LogisticsModule.removeChute(world, pos)?.let { world.dropItem(drop, it) }
            MECHANICAL_ARM -> LogisticsModule.removeArm(world, pos)?.let { world.dropItem(drop, it) }
            else -> return false
        }
        if (blockForm) {
            MachinePose.clear(world, pos.x, pos.y, pos.z, id)
            MachineBaseDisplay.retract(world, pos.x, pos.y, pos.z)
        }
        return true
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFurnitureBroken(event: FurnitureBreakEvent) {
        val f = event.furniture()
        val id = createId(f) ?: return
        val world = f.location().world ?: return
        val pos = cellOf(f, world) ?: return
        val drop = Location(world, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
        when (id) {
            BELT_FURNITURE -> {
                event.setDropItems(false)
                LogisticsStore.beltAt(pos)?.let { removeBelt(world, it, drop) }
                return
            }
            "depot", "chute", MECHANICAL_ARM -> unregisterMachine(id, world, pos, drop, blockForm = false)
            in FUNNELS -> LogisticsStore.funnels.remove(pos)
            else -> return
        }
        LogisticsStore.markDirty()
    }

    // ---------------------------------------------------------------- 新载体方块放置 / 拆除（本批）

    /**
     * 新放置：CE 已落下 `create:<id>` 方块，这里补登记 + 持久朝向 + 基座视觉。
     *
     * 朝向取**放置玩家的朝向**（[com.linmumua.mucreate.machine.MachineCarrier.groundYaw]，
     * 与旧家具的 `snapYaw(playerYaw + 180°)` 同口径）—— 方块状态不承载朝向，这是唯一真实来源。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMachineBlockPlaced(event: CustomBlockPlaceEvent) {
        val id = MachineCarrier.machineIdOf(event.customBlock().id().asString()) ?: return
        if (id !in MACHINE_IDS) return
        val loc = event.location()
        val world = loc.world ?: return
        val pos = BPos(world.name, loc.blockX, loc.blockY, loc.blockZ)
        val yaw = MachineCarrier.groundYaw(event.player().location.yaw)
        registerMachine(id, world, pos, event.player(), yaw)
        LogisticsStore.markDirty()
    }

    /**
     * 拆新载体方块：掉内容物 + 清登记/朝向 + 摘基座视觉。
     *
     * 本体物品由 CE 方块 loot 掉，**不调 `setDropItems(false)`**（调了本体就不掉）。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMachineBlockBroken(event: CustomBlockBreakEvent) {
        val id = MachineCarrier.machineIdOf(event.customBlock().id().asString()) ?: return
        if (id !in MACHINE_IDS) return
        val loc = event.location()
        val world = loc.world ?: return
        val pos = BPos(world.name, loc.blockX, loc.blockY, loc.blockZ)
        val drop = Location(world, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
        if (!unregisterMachine(id, world, pos, drop, blockForm = true)) return
        LogisticsStore.markDirty()
    }

    /** 传动杆（CE 方块）被拆：以它为端点的传送带整条移除。 */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCustomBlockBreak(event: net.momirealms.craftengine.bukkit.api.event.CustomBlockBreakEvent) {
        val loc = event.location()
        val world = loc.world ?: return
        endBeltAt(world, BPos(world.name, loc.blockX, loc.blockY, loc.blockZ))
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockBreak(event: BlockBreakEvent) {
        val b = event.block
        endBeltAt(b.world, BPos(b.world.name, b.x, b.y, b.z))
    }

    private fun endBeltAt(world: World, pos: BPos) {
        val belt = LogisticsStore.beltAt(pos) ?: return
        if (pos != belt.startPos && pos != belt.endPos) {
            // 拆的是中段：整条带还在，但这一格可能刚失去中段传动杆（middle_shaft → middle），
            // 清掉档位缓存让下一轮重刷部位，否则包环会留在空格上。
            LogisticsModule.invalidateBeltScroll(belt.id)
            return
        }
        removeBelt(world, belt, Location(world, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5))
    }

    /** 区块卸载：带内物品落盘、展示实体移除（在该区块的区域线程派发）。 */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkUnload(event: org.bukkit.event.world.ChunkUnloadEvent) {
        runCatching { BeltItems.onChunkUnload(event.world, event.chunk.x, event.chunk.z) }
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        pendingBelt.remove(event.player.uniqueId)
        // 退出登录：待选会话与私有框一起清（不留给下一个上线的同名 UUID 复用）
        ArmPointFeature.clearSession(event.player)
    }

    // ---------------------------------------------------------------- 工具

    /**
     * 玩家操作播报：**统一走动作栏仲裁出口**（[LogisticsMessages.actionBar]），
     * 不再直接 `sendActionBar`。
     *
     * 为什么必须转：直接 `sendActionBar` 会绕过仲裁器 —— 玩家瞄着齿轮时，常驻指针的
     * 低优先级清屏会在 100ms 内把操作反馈擦掉（本轮要修的实机问题之一）。走
     * `Source.OPERATION` 后有优先权与寿命，指针清不掉它。
     *
     * 颜色用 `§` 传统码（[MuText.componentOf] 已支持）：这些文案里带玩家/世界拼出来的
     * 动态片段（轴名、失败原因），走 MiniMessage 解析反而有把 `<`、`>` 当标签的风险。
     * 控制台诊断保持原样（仍然打印完整文本）。
     */
    private fun tell(player: Player, text: String, color: NamedTextColor) {
        runCatching {
            LogisticsMessages.actionBar(
                player,
                LogisticsMessages.Source.OPERATION,
                "§${LEGACY_COLOR[color] ?: 'f'}$text",
            )
        }
        MuCreatePlugin.plugin.logger.info("[logistics] ${player.name}: $text")
    }

    private fun createId(f: BukkitFurniture): String? {
        val key = runCatching { f.id() }.getOrNull() ?: return null
        return if (key.namespace() == "create") key.value() else null
    }

    /** 家具实例 → 所在格（口径同 FurniturePlaceListener：由 CE 写进实例的变体 + 原点反推）。 */
    private fun cellOf(f: BukkitFurniture, world: World): BPos? {
        val loc = runCatching { f.location() }.getOrNull() ?: return null
        val variant = runCatching { f.currentVariant().name() }.getOrNull() ?: FurniturePlacementPlan.GROUND
        val p = FurniturePlacementPlan.placedFrom(variant, loc.x, loc.y, loc.z, loc.yaw)
        return BPos(world.name, p.cellX, p.cellY, p.cellZ)
    }

    companion object {
        const val BELT_CONNECTOR = "belt_connector"
        const val BELT_FURNITURE = "belt"

        /** belt_connector 被历史放置监听误写进 loreProvider 的幽灵占位 id（含命名空间）。 */
        const val BELT_CONNECTOR_LORE = "create:$BELT_CONNECTOR"
        const val MECHANICAL_ARM = "mechanical_arm"
        val FUNNELS = setOf("andesite_funnel", "brass_funnel")

        /**
         * 本批已改成 CE 方块载体的三台物流件（**漏斗不在内**：它仍是家具，走 Furniture* 路径）。
         *
         * 显式列举而不复用 `MachineCarrier.IDS`：那个集合包含 basin / blaze_burner，
         * 而这两台由 `BasinMachines` 负责登记，若这里按全集匹配会重复登记（同一格写两遍朝向）。
         */
        val MACHINE_IDS: Set<String> = setOf("depot", "chute", MECHANICAL_ARM)

        /**
         * 本类用到的几档动作栏颜色 → 传统码字符（与 [NamedTextColor] 一一对应）。
         *
         * 只列实际用到的：动作栏文案里带动态片段，走 `§` 码比走 MiniMessage 安全
         * （见 [tell] 的说明）。
         */
        private val LEGACY_COLOR: Map<NamedTextColor, Char> = mapOf(
            NamedTextColor.GRAY to '7',
            NamedTextColor.RED to 'c',
            NamedTextColor.GREEN to 'a',
            NamedTextColor.GOLD to '6',
            NamedTextColor.AQUA to 'b',
            NamedTextColor.YELLOW to 'e',
        )
    }
}
