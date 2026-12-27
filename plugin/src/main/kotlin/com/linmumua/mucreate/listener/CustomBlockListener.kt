package com.linmumua.mucreate.listener

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.behavior.BehaviorContext
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.CeItemId
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.placement.AimTrace
import com.linmumua.mucreate.placement.BlockPlacement
import com.linmumua.mucreate.placement.PlacementHelper
import com.linmumua.mucreate.placement.StaleCellHealer
import com.linmumua.mucreate.placement.SurfaceOffset
import com.linmumua.mucreate.preview.PlacementPreview
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import net.momirealms.craftengine.bukkit.api.event.CustomBlockAttemptPlaceEvent
import net.momirealms.craftengine.bukkit.api.event.CustomBlockBreakEvent
import net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent
import net.momirealms.craftengine.bukkit.api.event.CustomBlockPlaceEvent
import net.momirealms.craftengine.core.entity.player.InteractionHand
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * CE 方块事件 → 传动件放置 / 破坏 / 交互。
 *
 * 传动件是 CE 透明方块（id = `create:<ceId>`，见 batch1-ce），这里是它们唯一的流程入口：
 * - [CustomBlockAttemptPlaceEvent]（NORMAL）：**优先**复用预览快照（
 *   [PlacementPreview.targetOf]），没有可用快照才用 [PlacementHelper.resolve] 自己算；
 *   落点格 ≠ CE 将要放的格、或摆放规则不过 → 取消。落点格不一致时先由 [BlockPlacement.placeAt]
 *   尝试放置，**放成功了才**取消（顺序理由见 [onAttemptPlace]）。通过则把结果暂存到 [pending]。
 * - [CustomBlockPlaceEvent]（MONITOR）：取回暂存结果，登记锚点 + 外壳 + 重算（[BlockPlacement.register]）。
 *   PlaceEvent 本身不带点击面，所以必须由 AttemptPlace 传过来。
 * - [CustomBlockBreakEvent]（MONITOR）：移除锚点、外壳、登记，重算。掉落由 CE loot 决定。
 * - [CustomBlockInteractEvent]（NORMAL）：右键派发方块行为（曲柄摇动等）。
 *
 * 线程：CE 在方块所在 region 线程派发，Attempt 与 Place 在同一次调用链里，[pending] 不跨线程。
 *
 * 为什么读预览快照不会读到过期值：CraftEngine 处理「右键方块」的入口是
 * `ItemEventListener#onInteractBlock(PlayerInteractEvent)`，注解为
 * `@EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)`，
 * 由 `BukkitItemManager#delayedInit` 里的 `registerEvents` 注册（CE 26.8.2 已核：
 * 该类在 `item/listener/`，**不在** `plugin/` 下，所以只在 `plugin/` 里找会误判成"没有这个监听"）。
 * 整条放置链（`BlockItemBehavior.place` → AttemptPlace → 放方块 → BlockPlaceEvent →
 * CustomBlockPlaceEvent）都在那一次处理里同步跑完；而
 * [com.linmumua.mucreate.listener.PlacementListener] 在 `MONITOR` 才收起预览。
 * 也就是说本监听读快照时，预览实体与快照都还在，收起发生在这之后，
 * 不会反过来把快照提前清掉。
 *
 * 同一处 `ignoreCancelled = true` 也是 [BlockBehaviorListener] 新增的「按快照放置」入口
 * 能够成立的前提：它在 `NORMAL` 放置成功后才 cancel，CE 那个 `HIGHEST` 处理随即被跳过，
 * 因此同一次右键不会有两个入口各放一颗。
 *
 * @author linmumua
 */
class CustomBlockListener : Listener {

    /** AttemptPlace → Place 之间暂存的落点（同一次放置调用链，按玩家区分）。 */
    private val pending = ConcurrentHashMap<UUID, PlacementHelper.PlacementTarget>()

    /** 水平四邻偏移：竖十字齿轮箱判「已有水平轴邻居」用（原版只看水平方向）。 */
    private val HORIZONTAL_NEIGHBOURS = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)

    /**
     * 右键放置传动件：定落点 → （落点不是 CE 的格就自己放）→ 摆放校验 → 暂存给 Place 事件。
     *
     * ## 为什么这里必须是"先放、后 cancel"
     * 落点与 CE 自己要放的格不一致时（齿轮助手的斜位 / 沿轴延伸），本插件会调
     * [BlockPlacement.placeAt] 自己把方块放到落点格，再取消 CE 的原生放置。
     * 历史上这两步是反的：先 `event.isCancelled = true`，再调 `placeAt`。
     * 而 `placeAt` 会**自己先做区域校验**（[RegionDispatcher.ownsCurrentThread]）：目标格不在当前区域线程时
     * 立刻早退并返回 false —— 于是事件已经取消、方块又没放出去，这一下右键完全无效。
     *
     * 改用预览快照的落点后这条路径更常被踩到：落点来自**玩家**区域的解算结果，
     * 而事件按**被点方块**的区域派发，两者在区域边界上本来就可能不是同一个区域。
     *
     * [BlockPlacement.placeAt] 的返回值语义是「**有没有真的把方块放下去**」：
     * - `true`：已经调过 `CraftEngineBlocks.place`、扣过物品、登记过锚点，此时**必须** cancel，
     *   否则 CE 还会在自己算的格上再放一颗；
     * - `false`：跨区域早退 / 摆放规则不过 / CE 放置失败 —— 世界一个字节都没被改。
     *   这种情况下**不 cancel**：让 CE 的原生流程继续走，玩家至少还能按老行为放下一个方块，
     *   而不是"事件已经被取消、却什么都没发生"（三条分支都不再输出任何文字）。
     *
     * 例外说明：落点与 CE 的格相同时（`pending` 那条正常路径）不需要 cancel —— 让 CE 放它自己那一格，
     * 我们在 [onPlaced] 里补登记。
     */
    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    fun onAttemptPlace(event: CustomBlockAttemptPlaceEvent) {
        val blockId = BlockPlacement.partId(event.customBlock().id().asString()) ?: return
        val type = GearType.byId(blockId) ?: return
        val player = event.player()
        val world = event.location().world ?: return
        // 占格自愈：CE 想放的这一格若还挂着脏登记（爆炸 / 活塞 / API 移除没有发破坏事件），
        // 先清掉再判定；否则 cellAt 永远说"被占"，这格再也放不了机械动力方块。
        val evLoc = event.location()
        val healed = StaleCellHealer.heal(world, evLoc.blockX, evLoc.blockY, evLoc.blockZ, "放置前校验")
        // 落点优先取预览快照：预览显示哪一格，这一下右键就放到哪一格。
        // 不再重做射线 / resolve —— 那是两份独立的计算，输入只要差一点就会错位。
        // 刚自愈过时预览快照是按脏数据算的，改走射线重算。
        val target = (if (healed) null else previewTarget(player, world, blockId))
            ?: resolveByRay(player, world, blockId, event)
        val loc = event.location()
        if (target == null || !BlockPlacement.sameCell(target, loc.blockX, loc.blockY, loc.blockZ)) {
            // resolve 指向别的格（齿轮助手的斜位 / 延伸）或没有落点：
            // 不让 CE 放在它自己算的格，转由 BlockPlacement.placeAt 放到 resolve 的格。
            pending.remove(player.uniqueId)
            // **先放、后 cancel**（理由见上面的 KDoc）：
            // placeAt 返回 false 表示它一个方块都没放出去，此时若已经 cancel，
            // 这一下右键就彻底没反应了 —— 区域边界上尤其容易踩到。
            if (target != null && BlockPlacement.placeAt(player, world, blockId, target)) {
                event.isCancelled = true
            }
            return
        }
        val verdict = PlacementRules.validate(type, target.axis) { dx, dy, dz ->
            MuCreatePlugin.registry.gearAt(world.name, target.x + dx, target.y + dy, target.z + dz)
        }
        if (!verdict.allowed) {
            event.isCancelled = true
            pending.remove(player.uniqueId)
            // 拒绝原因只参与上面的判定，不再发给玩家（右键不再输出任何文字）
            return
        }
        // 竖十字齿轮箱：物品 `create:vertical_gearbox` 放的仍是 `create:gearbox` 方块，
        // CE 的 gearbox 方块**没有 axis 属性**（state.auto_state 固定），所以"竖型"只能由
        // 插件侧的锚点轴表达。原版 `VerticalGearboxItem.updateCustomBlockEntityTag` 会把
        // AXIS 从 Y 改写成「垂直于已有水平轴邻居 / 玩家朝向」的水平轴 —— 在这里改写
        // pending 落点，让随后的 onPlaced 按改写后的轴登记，预览与实放才不会一个躺一个立。
        // 判据取**手持物品身份**（blockId 到这里已经统一成 `gearbox`，拿不到竖型信息）。
        val heldCeId = CeItemId.of(player.inventory.itemInMainHand)
        val vertical = heldCeId != null &&
            heldCeId in GearType.GEARBOX_ITEM_IDS &&
            heldCeId != GearType.GEARBOX.id
        pending[player.uniqueId] = if (vertical) {
            val (clip, axis) = GearType.verticalGearboxPlacement(
                player.facing,
                HORIZONTAL_NEIGHBOURS.mapNotNull { (dx, dz) ->
                    MuCreatePlugin.registry.gearAt(
                        world.name, target.x + dx, target.y, target.z + dz,
                    )?.axis
                },
            )
            target.copy(axis = axis, clip = clip)
        } else {
            target
        }
    }

    /**
     * 复用预览快照算出的落点（首选路径）。
     *
     * 只在「同一世界 + 同一件物品」时复用：换世界会收起预览（快照随之作废），
     * ceId 不同则说明手里已经不是预览那一件了。任一项不符都返回 null 交给回退路径 ——
     * 宁可重算一次，也不拿一份对不上的落点去写世界。
     *
     * 线程：本方法在 CE 的方块事件里调用，已是玩家/目标格所在区域线程；
     * [PlacementPreview.targetOf] 内部只读线程安全快照。
     */
    private fun previewTarget(
        player: Player,
        world: World,
        blockId: String,
    ): PlacementHelper.PlacementTarget? =
        PlacementPreview.targetOf(player.uniqueId, System.currentTimeMillis())
            ?.takeIf { it.world == world.name && it.ceId == blockId }
            ?.placement

    /**
     * 回退路径：没有可用的预览快照时，用自己的射线重算落点。
     *
     * 什么时候会走到这里：预览任务还没跑到这一 tick（刚登录 / 区域线程刚迁走）、
     * 快照已过期、或玩家根本没开预览。这条路径必须保留，否则这些场景会完全无法放置。
     *
     * 射线距离取 [PlacementPreview.AIM_DISTANCE]（与预览同一个常量）：
     * 历史上这里用 12.0、预览用 8.0，8~12 格之间就会出现"预览看不见、却能放下去"的错位。
     *
     * 齿轮助手按真实命中点排序方向（hitOnShaft / 斜位东西侧），必须走与预览同一条射线；
     * AttemptPlace 不带交互点，射线没命中时才退回 CE 给的点击格。
     */
    private fun resolveByRay(
        player: Player,
        world: World,
        blockId: String,
        event: CustomBlockAttemptPlaceEvent,
    ): PlacementHelper.PlacementTarget? {
        val trace = AimTrace.aim(player, PlacementPreview.AIM_DISTANCE) { x, y, z ->
            MuCreatePlugin.isFurnitureCell(world.name, x, y, z)
        }
        val layers = trace?.block?.let { SurfaceOffset.snowLayersAt(it) }
        val snap = trace != null && layers != null && SurfaceOffset.shouldSnapToSnow(trace.face, true, layers)
        val clicked = event.clickedBlock()
        val aim = trace?.let {
            PlacementHelper.Aim(it.x, it.y, it.z, it.face, it.hitX, it.hitY, it.hitZ, snap)
        } ?: PlacementHelper.Aim(x = clicked.x, y = clicked.y, z = clicked.z, face = event.clickedFace())
        return PlacementHelper.resolve(blockId, aim, player.facing, BlockPlacement.cellAt(world))
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlaced(event: CustomBlockPlaceEvent) {
        val blockId = BlockPlacement.partId(event.customBlock().id().asString()) ?: return
        if (GearType.byId(blockId) == null) return
        val player = event.player()
        val world: World = event.location().world ?: return
        val loc = event.location()
        val target = pending.remove(player.uniqueId)
            ?.takeIf { BlockPlacement.sameCell(it, loc.blockX, loc.blockY, loc.blockZ) }
            ?: BlockPlacement.fallbackTarget(blockId, loc.blockX, loc.blockY, loc.blockZ, player.facing)
        BlockPlacement.register(player, world, blockId, target, "CE 方块")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBreak(event: CustomBlockBreakEvent) {
        val blockId = BlockPlacement.partId(event.customBlock().id().asString()) ?: return
        val type = GearType.byId(blockId) ?: return
        val loc = event.location()
        val world = loc.world ?: return
        // 竖十字齿轮箱要掉回 `vertical_gearbox`：CE 的 loot 是 `self`（恒掉 gearbox 物品），
        // 且 gearbox 方块没有 axis 属性可读，所以判据只能取**插件侧锚点的轴**（放置时已按竖型改写）。
        // 做法：关掉 CE 的默认掉落（`setDropItems(false)`，合法且不影响方块移除与其它事件），
        // 再按轴自己掉一件 —— 这样 `gearbox` 与 `vertical_gearbox` 能 1:1 换回去。
        if (type == GearType.GEARBOX) {
            val axis = MuCreatePlugin.registry.gearAt(world.name, loc.blockX, loc.blockY, loc.blockZ)?.axis
            if (axis != null && axis != com.linmumua.mucreate.gear.GearAxis.Y) {
                val dropId = GearType.gearboxItemIdFor(axis)
                val item = runCatching {
                    net.momirealms.craftengine.bukkit.api.CraftEngineItems
                        .byId(net.momirealms.craftengine.core.util.Key.of("create", dropId))
                        ?.buildBukkitItem()
                }.getOrNull()
                if (item != null) {
                    event.setDropItems(false)
                    val center = org.bukkit.Location(world, loc.blockX + 0.5, loc.blockY + 0.5, loc.blockZ + 0.5)
                    runCatching { world.dropItemNaturally(center, item) }
                        .onFailure { MuCreatePlugin.plugin.logger.warning("[gear] 竖型齿轮箱掉落失败: ${it.message}") }
                } else {
                    MuCreatePlugin.plugin.logger.warning(
                        "[gear] 竖型齿轮箱拆掉时取不到物品 create:$dropId，回退为 CE 默认掉落（会变成 gearbox）",
                    )
                }
            }
        }
        BlockPlacement.unregister(world.name, loc.blockX, loc.blockY, loc.blockZ)
        // 数值框设定值跟着方块走：不清的话，同格再放一个创造马达会继承旧转速
        com.linmumua.mucreate.valuebox.ValueBoxStore.remove(world.name, loc.blockX, loc.blockY, loc.blockZ)
    }

    /**
     * 爆炸（TNT / 苦力怕 / 床 / 重生锚）不发 [CustomBlockBreakEvent]：被炸掉的传动件只剩登记。
     * MONITOR 时方块还没被移除，延后 1 tick 在该格所属 region 上做占格自愈。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityExplode(event: org.bukkit.event.entity.EntityExplodeEvent) = scheduleHeal(event.blockList(), "爆炸")

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockExplode(event: org.bukkit.event.block.BlockExplodeEvent) = scheduleHeal(event.blockList(), "爆炸")

    /**
     * 活塞推 / 拉：被搬运的格原位置可能留下登记（CE 方块被推走或被破坏）。
     *
     * **不再走"到位后自愈"**：活塞会把 `event.blocks` 里的方块搬到相邻格，而 CE 的方块状态 /
     * 锚点 / 方块登记都不会跟着搬运 —— 被推走的 CE 传动件会在目的格变成"脱管的哑方块"，
     * 事后自愈只能清掉原格的脏记录，目的格的幽灵方块无法还原。所以只要被搬运的方块里有
     * create 命名空间的 CE 自定义方块（或本插件登记过的格），就**直接取消整次活塞事件**。
     *
     * 爆炸路径（[onEntityExplode] / [onBlockExplode]）不同：方块是被彻底移除、不存在"搬走"，
     * 仍保留占格自愈。
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPistonExtend(event: org.bukkit.event.block.BlockPistonExtendEvent) {
        if (cancelPistonIfProtected(event.blocks, "推动")) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    fun onPistonRetract(event: org.bukkit.event.block.BlockPistonRetractEvent) {
        if (cancelPistonIfProtected(event.blocks, "拉动")) event.isCancelled = true
    }

    /**
     * 活塞要搬运的方块里若含 create 传动方块或本插件登记格，返回 true 交由调用方取消事件。
     *
     * 判据与 [scheduleHeal] / 占格自愈同口径：先看锚点 / lore 登记（[StaleCellHealer.hasRecord]，
     * 任意线程可读），再看该格是不是 create 命名空间的 CE 自定义方块。
     */
    private fun cancelPistonIfProtected(blocks: Collection<Block>, action: String): Boolean {
        val hit = blocks.firstOrNull { isCreateCustomBlockOrRegistered(it) } ?: return false
        MuCreatePlugin.plugin.logger.info(
            "[piston] 取消活塞$action：被搬运的方块含 create 传动方块或本插件登记格，例如 " +
                "${hit.world.name}(${hit.x},${hit.y},${hit.z})",
        )
        return true
    }

    /** 该格是否为 create 命名空间的 CE 自定义方块，或带本插件锚点 / 方块登记。 */
    private fun isCreateCustomBlockOrRegistered(block: Block): Boolean {
        if (StaleCellHealer.hasRecord(block.world.name, block.x, block.y, block.z)) return true
        val state = runCatching { CraftEngineBlocks.getCustomBlockState(block) }.getOrNull() ?: return false
        val namespace = runCatching { state.owner().value().id().namespace() }.getOrNull()
        return namespace == "create"
    }

    private fun scheduleHeal(blocks: Collection<org.bukkit.block.Block>, reason: String) {
        for (b in blocks) {
            val world = b.world
            if (!StaleCellHealer.hasRecord(world.name, b.x, b.y, b.z)) continue
            val x = b.x
            val y = b.y
            val z = b.z
            RegionDispatcher.runLaterAt(
                MuCreatePlugin.plugin, org.bukkit.Location(world, x + 0.5, y + 0.5, z + 0.5), 1L,
            ) { StaleCellHealer.heal(world, x, y, z, reason) }
        }
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    fun onInteract(event: CustomBlockInteractEvent) {
        if (event.hand() != InteractionHand.MAIN_HAND) return
        if (event.action() != CustomBlockInteractEvent.Action.RIGHT_CLICK) return
        val blockId = BlockPlacement.partId(event.customBlock().id().asString()) ?: return
        if (GearType.byId(blockId) == null) return
        // 手持传动件右键传动件 = 放置，不在这里摇。
        // 放置有两个入口，都在这条规则之下：能进到 CE 的放置链时由 [onAttemptPlace] 执行；
        // CE 因为 `BlockItemBehavior.place` 开头的 `canPlace()` 早退而根本没触发 AttemptPlace 时，
        // 由 [BlockBehaviorListener] 在 PlayerInteractEvent(NORMAL) 上按预览快照放置。
        val held = com.linmumua.mucreate.gear.CeItemId.of(event.item())
        if (held != null && GearType.byId(held) != null) return
        // 手持普通方块：右键属于放置，不摇、不 cancel（cancel 会让 CE 连带取消原版放置）。
        if (com.linmumua.mucreate.placement.HeldBlockIntent.placesPlainBlock(event.item())) return
        val loc = event.location()
        val world = loc.world ?: return
        val behavior = MuCreatePlugin.behaviorRegistry.behaviorFor(blockId) ?: return
        val ctx = BehaviorContext(world.name, loc.blockX, loc.blockY, loc.blockZ, blockId, event.player())
        val consumed = behavior.onInteract(ctx)
        MuCreatePlugin.plugin.logger.info(
            "[crank] ${event.player().name} 右键 $blockId 于 ${world.name}(${loc.blockX},${loc.blockY},${loc.blockZ}) consumed=$consumed",
        )
        if (consumed) event.isCancelled = true
    }
}
