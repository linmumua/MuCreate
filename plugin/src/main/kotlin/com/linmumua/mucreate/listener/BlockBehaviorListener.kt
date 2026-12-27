package com.linmumua.mucreate.listener

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.behavior.BehaviorContext
import com.linmumua.mucreate.gear.CeItemId
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.placement.BlockPlacement
import com.linmumua.mucreate.placement.HeldBlockIntent
import com.linmumua.mucreate.preview.PlacementPreview
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot

// ---------------------------------------------------------------- 右键归属（纯判定，可单测）

/**
 * 一次右键方块该由谁负责。
 *
 * 拆成显式枚举而不是散落的布尔判断，是因为「手持物决定这一次右键是放置还是交互」
 * 是本类唯一的分叉点，历史上正是这里漏判导致「右键只有放置」与「右键放不下去」反复出现。
 */
internal enum class InteractRoute {
    /**
     * 手持 create 传动件：这一下右键**只**负责把方块放到预览显示的那一格。
     *
     * 不延伸、不派发方块行为，理由见 [placementItemTakesOver]。
     */
    PlaceByPreview,

    /**
     * 其余情况（空手 / 非 create 物品 / 非传动件的 create 物品）：
     * 先试放置引导的沿轴延伸，再派发方块自身的行为（摇曲柄 / 转速回显 / 打开存储 / 坐下）。
     */
    GuideThenBehavior,
}

/**
 * 手持物是「CE 传动件」时，右键的归属判定（纯函数，不依赖 Bukkit）。
 *
 * ## 为什么手持传动件必须整体接管
 * 传动件的落点由放置助手（[com.linmumua.mucreate.placement.PlacementHelper.resolve]）
 * 算，玩家眼前那份幽灵模型显示的就是它。而放置引导（
 * [com.linmumua.mucreate.placement.PlacementGuide.tryExtend]）有自己的独立口径 ——
 * 「沿轴延伸格」，两者在瞄准已放置的齿轮时**经常不是同一格**。
 * 若这一层先跑延伸，方块就落到沿轴格，玩家看到的却是助手格，即「没在预览的地方放」。
 *
 * 更糟的是引导拒绝之后还有第二道截断：被点的格子若是已登记的传动件，
 * [com.linmumua.mucreate.behavior.behaviors.DrivetrainBehavior.onInteract] 几乎总是
 * `return true`（摇曲柄 / 未接入传动网同样消费右键），本类据此 cancel 事件；
 * 而 CE 的放置入口是 `HIGHEST + ignoreCancelled = true`，被取消后一次都不会跑。
 * 两条叠加的现场表现就是「拿着齿轮对着预览格右键，什么都放不下」。
 *
 * 所以手持传动件时把整条链路让给 [PlaceByPreview]：预览快照 + CE 的放置链是唯一入口，
 * 与 [CustomBlockListener.onInteract] 里「手持传动件右键传动件 = 放置，不在这里摇」
 * 是同一口径（两处必须一致，否则一条入口放行、另一条入口吞掉）。
 *
 * ## 为什么判据是「是传动件」而不是「是 create 物品」
 * [CeItemId.of] 对**所有** create 物品都返回非空，其中还包含工具类物品；
 * 按它放行等于「手持任何 create 物品都无法摇曲柄」。取
 * [GearType.byId] 非空才是「这是一件可以放的传动件」。
 * 非传动件的 create 物品（存储箱 / 装饰 / 座椅）仍走 [InteractRoute.GuideThenBehavior]：
 * 它们由 CE 家具路径放置，不在本次改动的范围内。
 *
 * @param heldCeId 主手物品的 CE id（不含 `create:` 命名空间）；空手或非 create 物品为 null
 * @return [InteractRoute.PlaceByPreview] 表示只做快照放置；否则维持「延伸 + 行为派发」
 */
internal fun routeOf(heldCeId: String?): InteractRoute =
    if (heldCeId != null &&
        (GearType.byId(heldCeId) != null ||
            com.linmumua.mucreate.sail.SailIdentity.fromCeId(heldCeId) != null ||
            com.linmumua.mucreate.preserve.PreserveCatalog.familyOf(heldCeId) != null)
    ) {
        // 帆与传动件一样，必须走「预览快照 = 唯一放置链」：
        // 帆的 normal 是模型法线，CE 原生放置链不认识它，放行只会得到错向、不可见、
        // 且不在预览位置的载体（与「四邻全占不回退成翻面」直接冲突）。
        //
        // 保留家具（座椅/工具箱/邮箱/桌布/窗/栅栏，6 家族）同理：它们的载体/零碰撞语义 CE 原生放置不认识，
        // 放行会退回 CE 家具根 placement（桌布还会造出真实根），必须由 [PreserveCarrier] 独占。
        InteractRoute.PlaceByPreview
    } else {
        InteractRoute.GuideThenBehavior
    }

/**
 * 右键方块 → 按手持物分流处理。
 *
 * 两个入口（都有实测理由）：
 *
 * 1. **手持 create 传动件 → [placeFromPreview]**：把方块放到幽灵模型显示的那一格，
 *    成功才 cancel。这是本次新增的入口，也是传动件放置的**唯一**入口；
 * 2. **其余情况 → 放置引导 + 方块行为**：先 [com.linmumua.mucreate.placement.PlacementGuide.tryExtend]
 *    做沿轴延伸，它没放下东西时继续派发 [com.linmumua.mucreate.behavior.BlockBehavior]。
 *
 * 三个口径（都有实测理由）：
 * 1. **只认我们记录过的坐标**：方块身份来自本插件自己的登记表
 *    （`BlockLoreProvider` 的放置记录，锚点表作为二次兜底），查不到就**静默返回**。
 *    不去读 CE 的家具实体 —— 那需要 CE 内部 API，而且每次右键都查一遍实体代价太高；
 * 2. **只处理主手、只处理 RIGHT_CLICK_BLOCK**：副手会重复触发一次同一交互；
 * 3. **已取消的事件不再处理**：别的插件（含 CE、含 LOWEST 的曲柄吸附）已经消费掉的交互
 *    不该被我们再插一层。曲柄吸附正是在 `LOWEST` 无条件 cancel，这里因此天然让位。
 *
 * 线程：本事件在玩家所属 region 线程派发，而被点的方块必然同属该 region，
 * 所以 [RegionDispatcher.runAtSmart] 实际是同步执行，返回值可以当场用来取消事件。
 * 若将来出现跨 region 的情形，`onInteract` 的返回值会来不及生效 ——
 * 那时影响只是"提示出现但事件没取消"，不会破坏数据。
 *
 * 唯一的例外是 [placeFromPreview]：它**故意不**进 `runAtSmart`。放置一旦被延后到别的线程，
 * 本次事件就已经放行、CE 会在它自己算的格上放一颗，延后的任务再放一颗 —— 同一次右键两个方块。
 * 所以那条路径只在「当前就是玩家所在区域线程」时才执行，否则整段让给 CE 的原生流程。
 *
 * @author linmumua
 */
class BlockBehaviorListener : Listener {

    @EventHandler(priority = EventPriority.NORMAL)
    fun onInteract(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        if (event.hand != EquipmentSlot.HAND) return
        if (event.isCancelled) return
        val block = event.clickedBlock ?: return
        val player = event.player

        val world = block.world
        val location = Location(world, block.x.toDouble(), block.y.toDouble(), block.z.toDouble())

        // 手持 create 传动件：唯一入口是「预览快照 → 放置」。
        // 不进 runAtSmart（理由见类注释末段），也不派发方块行为：
        // 拿着传动件时右键不可能是摇曲柄，这一条与 CustomBlockListener.onInteract 同口径。
        val heldCeId = CeItemId.of(player.inventory.itemInMainHand)
        if (routeOf(heldCeId) == InteractRoute.PlaceByPreview) {
            // routeOf 返回 PlaceByPreview 的充要条件是 heldCeId 非空且是传动件或帆；
            // 这里再判一次只是为了让类型收敛，不改变判定口径。
            if (heldCeId == null) return
            // 保留家具（6 家族，见 PreserveCatalog.familyOf）：唯一放置链是 PreserveCarrier。
            // **fail-closed**：无论成功失败都消费这次右键 —— 放行给 CE 只会退回真实家具根
            // （桌布正是"零碰撞、零根"要求最严的一类）；扣物品只在本模块返回 Placed 时做。
            val preserveFamily = com.linmumua.mucreate.preserve.PreserveCatalog.familyOf(heldCeId)
            if (preserveFamily != null) {
                val result = runCatching {
                    com.linmumua.mucreate.preserve.PreserveCarrier
                        .placeFromPreview(player, world, heldCeId, System.currentTimeMillis())
                }.getOrElse { e ->
                    MuCreatePlugin.plugin.logger.warning("[preserve] 放置 ${heldCeId} 异常: ${e.message}")
                    com.linmumua.mucreate.preserve.PreserveCarrier.PlaceResult.Refused("放置异常：${e.message}")
                }
                when (result) {
                    is com.linmumua.mucreate.preserve.PreserveCarrier.PlaceResult.Placed -> {
                        // 只有真正落地才扣物品（PreserveCarrier 内部不扣）
                        consumeOneFromHand(player)
                        MuCreatePlugin.markGuideConsumed(player)
                        PlacementPreview.hide(player)
                        event.isCancelled = true
                    }
                    else -> {
                        // 失败也要消费事件（不落到 CE 原生放置），但**不扣物品**
                        val reason = when (result) {
                            is com.linmumua.mucreate.preserve.PreserveCarrier.PlaceResult.Occupied -> result.reason
                            is com.linmumua.mucreate.preserve.PreserveCarrier.PlaceResult.NotRegistered -> result.reason
                            is com.linmumua.mucreate.preserve.PreserveCarrier.PlaceResult.VisualUnavailable -> result.reason
                            is com.linmumua.mucreate.preserve.PreserveCarrier.PlaceResult.Refused -> result.reason
                            else -> "不在该格所属区域线程"
                        }
                        MuCreatePlugin.plugin.logger.info("[preserve] 未放置 $heldCeId：$reason")
                        MuCreatePlugin.markGuideConsumed(player)
                        PlacementPreview.hide(player)
                        event.isCancelled = true
                    }
                }
                return
            }
            val isSail = com.linmumua.mucreate.sail.SailIdentity.fromCeId(heldCeId) != null
            val placed = if (isSail) {
                // 帆：走 A7 的统一收尾入口（快照校验 + 扣物品 + 隐藏预览），
                // **任何结果都消费这次右键**（fail-closed）：放行给 CE 只会得到
                // 错向 / 不可见的载体，比"没反应"更糟。
                com.linmumua.mucreate.preview.SailPreviewPlacement
                    .place(player, world, heldCeId, System.currentTimeMillis())
                    .let { it is com.linmumua.mucreate.preview.SailPreviewPlacement.Result.Placed }
            } else {
                placeFromPreview(player, world, heldCeId)
            }
            if (isSail) {
                // 帆无论成败都由本链路消费（见上），不再落到 CE 原生放置
                MuCreatePlugin.markGuideConsumed(player)
                PlacementPreview.hide(player)
                event.isCancelled = true
                return
            }
            if (placed) {
                // 与引导成功时同一套收尾：打「本次右键已被消费」的短时标记，
                // 让 MONITOR 的 PlacementListener 跳过它自己那套 getRelative(face) 登记
                // （否则会在点击面的外侧再写一条游离锚点）。
                MuCreatePlugin.markGuideConsumed(player)
                // 预览立刻让位给真实方块：MONITOR 的收起被上面的标记跳过了，
                // 不在这里收的话幽灵模型会在刚落地的方块上多停一个 tick。
                PlacementPreview.hide(player)
                event.isCancelled = true
            }
            // placeAt 返回 false：世界一个字节都没改，**不 cancel** ——
            // 让 CE 的原生流程继续走，玩家至少还能按老行为放下一个方块。
            return
        }

        // 手持普通方块（原版方块 / CE block_item，非传动件）：这一下右键是放置，
        // 不派发方块行为、不 cancel，交给原版 / CE 放到点击面外侧相邻格（见 HeldBlockIntent）。
        if (HeldBlockIntent.placesPlainBlock(player.inventory.itemInMainHand)) return

        // 零碰撞桌布：世界里没有方块、也没有实体，Bukkit 不会为它产生任何点击事件，
        // 只能由本插件按**持久位置（Host 记录）+ 射线盒相交**自己判定。
        // 只在真的命中已登记桌布时消费事件；未登记的格永远不命中（不扫世界、不猜归属）。
        runCatching {
            val hit = com.linmumua.mucreate.preserve.PreserveCarrier.rayClick(player)
            if (hit is com.linmumua.mucreate.preserve.PreserveCarrier.ClickResult.TableCloth) {
                // 桌布当前没有既有业务（座/存行为原为空实现），这里只消费点击避免误穿到别的逻辑，
                // 不伪造任何交互结果。
                event.isCancelled = true
                return
            }
        }.onFailure {
            MuCreatePlugin.plugin.logger.fine("[preserve] 桌布射线判定失败: ${it.message}")
        }

        // 整段处理一次性包进区域线程：引导的延伸放置与方块行为都要读/写区域数据，
        // 分开包会多一次调度，也更容易在"引导已改世界、行为还在旧假设上"之间留缝。
        var consumed = false
        RegionDispatcher.runAtSmart(MuCreatePlugin.plugin, location) {
            // 放置引导优先：点击的是锚点齿轮 / 箭头位时，先交给 guide 处理（延伸放置）。
            // 只有它**真的放下去了**才返回 true，此时才取消事件并返回；
            // 返回 false 说明这次点击没产生任何世界变更，必须继续往下走行为派发，
            // 否则玩家在传动件上的右键（摇曲柄 / 转速回显 / 打开存储）会被这一层静默吞掉。
            if (MuCreatePlugin.placementGuide.tryExtend(player, block)) {
                consumed = true
                // 打「本次右键已被引导消费」的短时标记：本监听是 NORMAL、且会取消事件，
                // 而 PlacementListener 是 MONITOR 且故意不 ignoreCancelled，
                // 没有这个标记它会在 block.getRelative(face) 再登记一次锚点（同坐标重复登记）。
                // 标记与 consumed 同生共死：只有真的放置成功才允许设置，拒绝分支绝不能打到下一跳。
                MuCreatePlugin.markGuideConsumed(player)
                return@runAtSmart
            }

            // 登记表优先（放置时写入的完整 CE id），锚点表兜底（命令建立的锚点）
            // 锚点表返回的是「类型 + 轴向」，这里只要类型 id
            val ceId = MuCreatePlugin.loreProvider.idAt(world.name, block.x, block.y, block.z)
                ?: MuCreatePlugin.registry.gearAt(world.name, block.x, block.y, block.z)?.type?.id
                    ?.let { "create:$it" }
                ?: return@runAtSmart

            val blockId = ceId.substringAfter(':')
            val behavior = MuCreatePlugin.behaviorRegistry.behaviorFor(blockId) ?: return@runAtSmart
            val ctx = BehaviorContext(world.name, block.x, block.y, block.z, blockId, player)
            consumed = behavior.onInteract(ctx)
        }
        if (consumed) event.isCancelled = true
    }

    /**
     * 按预览快照放置：把 [heldCeId] 这件传动件放到幽灵模型此刻显示的那一格。
     *
     * 为什么不复用 CE 的 `CustomBlockAttemptPlaceEvent`（[CustomBlockListener.onAttemptPlace]）：
     * 那条链只在 **CE 自己决定要放** 时才触发 —— `BlockItemBehavior.place` 开头
     * `if (!context.canPlace()) return PASS`，而 `canPlace()` 是
     * `replaceClicked || 目标格 canBeReplaced()`。玩家瞄准已放置的齿轮时，「点击面外侧一格」
     * 基本都是有方块的一格，`canPlace()` 直接返回 false，`AttemptPlace` 一次都不派发。
     * 于是预览里明明有落点、右键却什么都放不下。本方法把入口提前到
     * [PlayerInteractEvent]，不再受 CE 的 `canPlace` 约束。
     *
     * 线程：**必须**在玩家所在区域线程上同步执行（见类注释末段），否则会与 CE 双重放置。
     * Folia 下本事件本就派发在玩家区域线程，`ownsCurrentThread` 为 true 时直接往下走。
     *
     * @return true 表示方块**已经落地并登记**，调用方应 cancel 事件阻止 CE 再放一次
     */
    private fun placeFromPreview(player: Player, world: World, heldCeId: String): Boolean {
        // 先确认线程：CE 的放置入口是 HIGHEST + ignoreCancelled=true，
        // 我们 cancel 得掉它；但如果此刻不是玩家区域线程，`placeAt` 会被自己的区域校验挡回来，
        // 返回 false 后事件放行 → 交给 CE 原生流程，不会出现「两个入口各放一颗」。
        if (!RegionDispatcher.ownsCurrentThread(player.location)) return false

        // 快照 = 玩家眼睛里的那个落点；过期或不存在等同于「当前没有预览」，直接让给 CE。
        val snapshot = PlacementPreview.targetOf(player.uniqueId, System.currentTimeMillis()) ?: return false
        // 世界 / 手持件必须都对得上：换世界会收起预览，ceId 不同说明手里已经不是预览那一件了。
        if (snapshot.world != world.name || snapshot.ceId != heldCeId) return false

        // 落点、轴、clip、等效点击面全部来自快照，不再自己算一遍射线 —— 两边各算一次
        // 正是「预览在这、放到那」的来源。摆放规则与物品扣除都在 placeAt 内部完成。
        return BlockPlacement.placeAt(player, world, heldCeId, snapshot.placement)
    }
    /**
     * 扣 1 个主手物品（创造模式跳过）。
     *
     * 与 `BlockPlacement.consumeHeldItem` 同口径；**只在 PreserveCarrier 返回 Placed 后调用**。
     */
    private fun consumeOneFromHand(player: org.bukkit.entity.Player) {
        if (player.gameMode == org.bukkit.GameMode.CREATIVE) return
        val hand = player.inventory.itemInMainHand
        if (hand.amount <= 1) player.inventory.setItemInMainHand(null) else hand.amount = hand.amount - 1
    }

}
