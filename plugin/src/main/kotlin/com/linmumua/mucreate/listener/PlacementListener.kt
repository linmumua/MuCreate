package com.linmumua.mucreate.listener

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.crank.CrankSnapHandler
import com.linmumua.mucreate.gear.CeItemId
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.placement.BlockPlacement
import com.linmumua.mucreate.placement.placementTarget
import com.linmumua.mucreate.preview.PlacementPreview
import org.bukkit.Material
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot

/**
 * 放置即接入旋转 + 摆放校验。
 *
 * 三件事：
 * 1. **识别**：读 CE 物品的数据组件（`minecraft:model` → `create:block/<id>`），
 *    拿不到再退回显示名匹配；
 * 2. **校验**：正交相邻必须同尺寸（大/小齿轮不能并排），斜向不限；
 * 3. **接入**：在落点建 DummyTracker 并播 `spin`，倍率按齿轮比换算。
 *
 * 为什么不接 CE 的家具事件：CE 的 `模型FurnitureElement` 把 DummyTracker
 * 存成私有字段且无 getter，拿不到 tracker 就没法驱动动画（知识库 17-无人机插件 已验字节码）。
 * 所以 CE 只负责静态壳体，动画由本插件自己 spawn。
 *
 * @author linmumua
 */
class PlacementListener : Listener {

    /**
     * 诊断开关：设为 true 时对所有右键打一行日志。
     * 定位期已结束（CE 物品身份已确认为 custom_data 里的 craftengine:id），默认关闭避免刷屏。
     */
    private val DEBUG_ALL_CLICKS = false

    /** 曲柄轴心吸附：判定与落地都在这里（见 [CrankSnapHandler]）。 */
    private val crankSnap = CrankSnapHandler()

    /**
     * 曲柄吸附的抢跑入口。
     *
     * 为什么是 [EventPriority.LOWEST]：CraftEngine 的家具放置监听在 `HIGHEST`，
     * 且入口第一步就判断 `event.isCancelled()`（已验字节码）。在 LOWEST 判定吸附并取消事件，
     * CE 就不会再按「点击面外侧一格」放出一个多余的曲柄外壳；等到 MONITOR 再处理就已经晚了。
     *
     * 只接管「手持曲柄 + 点击已登记转动件」这一种场景，其余事件原样放行，
     * 非曲柄物品与曲柄的普通放置（地面/墙面/未登记方块）都不受影响。
     */
    @EventHandler(priority = EventPriority.LOWEST)
    fun onCrankSnap(event: PlayerInteractEvent) {
        // 先做零成本的过滤，避免每次右键都去解析 CE 物品组件（serialize 不便宜）。
        if (event.hand != EquipmentSlot.HAND) return
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        crankSnap.handle(event, event.item?.let(::ceBlockId))
    }

    /**
     * 手持曲柄右键已放置的齿轮/传动杆/齿轮箱。
     *
     * 这些家具的碰撞箱是交互实体（`interaction_entity: true`、`can_use_item_on: false`），
     * 右键命中的是实体，[PlayerInteractEvent] 不会触发，只有 CE 的 FurnitureInteractEvent。
     * 不加 ignoreCancelled：理由见 [CrankSnapHandler] 类注释。
     */
    @EventHandler(priority = EventPriority.LOW)
    fun onFurnitureCrankSnap(event: net.momirealms.craftengine.bukkit.api.event.FurnitureInteractEvent) {
        val ceId = ceBlockId(event.player.inventory.itemInMainHand)
        if (crankSnap.onFurnitureClick(event, ceId)) {
            event.isCancelled = true
            PlacementPreview.hide(event.player)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onUse(event: PlayerInteractEvent) {
        if (DEBUG_ALL_CLICKS) {
            MuCreatePlugin.plugin.logger.info(
                "[place] 右键 type=${event.action} hand=${event.hand} " +
                    "item=${event.item?.type} cancelled=${event.isCancelled} " +
                    "block=${event.clickedBlock?.type}"
            )
        }
        // 注意：这里**不加** ignoreCancelled。
        // CE 的家具放置会在其它监听里取消事件，但物品模型仍会被消费；
        // 加 ignoreCancelled 会让我们的接入逻辑永远不执行（实测：一条 [place] 都没有）。
        if (event.hand != EquipmentSlot.HAND) return
        if (event.action != Action.RIGHT_CLICK_BLOCK) return

        // 先看「这次右键是否已被放置引导消费」（箭头延伸放置）：
        // BlockBehaviorListener（NORMAL）命中 tryExtend 后既完成延伸登记、又取消了事件，
        // 而本监听是 MONITOR 且不忽略已取消事件，若继续往下走就会按自己的口径
        // 在 block.getRelative(face) 再登记一个锚点 —— 同一次点击放两个齿轮（同坐标重复锚点）。
        //
        // 判定放在手/动作过滤**之后**是刻意为之：副手事件同样会进本方法，
        // 若在最前面就取走标记，副手那个事件会把本应留给主手的标记先吃掉。
        // 标记在 take 时即被取走，且带 50ms 有效期（见 MuCreatePlugin.takeGuideConsumed）。
        if (MuCreatePlugin.takeGuideConsumed(event.player)) return

        val block = event.clickedBlock ?: return
        val item = event.item ?: return
        if (item.type == Material.AIR) return

        // 先取 CE 原始身份：任何 create:* 物品都要登记，否则行为框架查不到方块 id
        val ceId = ceBlockId(item)
        val type = ceId?.let { GearType.byId(it) }

        // 曲柄吸附：命中「已登记的转动件」时已由 [CrankSnapHandler] 在 LOWEST 全权接管
        // （成功与拒绝都会取消事件）。这里必须跳过，否则本监听会按自己的口径
        // 在 block.getRelative(face) 再登记一个游离曲柄，吸附就变成了"放两个"。
        // 预览也要在这里收回：吸附不经过下面的真实放置分支，否则会留下指向外侧格的重影。
        if (crankSnap.isSnapClick(event, ceId)) {
            PlacementPreview.hide(event.player)
            return
        }

        if (ceId == null) {
            if (DEBUG_ALL_CLICKS) {
                MuCreatePlugin.plugin.logger.info(
                    "[place] 非 Create 物品：material=${item.type} " +
                        "name=${runCatching { item.itemMeta?.itemName }.getOrNull()}"
                )
            }
            return
        }

        // 这是一次真正的放置：预览立即让位给真实家具（下一 tick 若仍瞄准会重新出现）
        PlacementPreview.hide(event.player)

        // CE 家具一律由 FurniturePlaceListener 按 CE 实际放出的实例登记：
        // 这里再按 getRelative(face) 登记会与 CE 落点不一致（台阶 / 雪层 / 被 CE 拒绝放置），还会重复登记。
        // 本路径只保留给非家具的 CE 方块（例如外壳方块），它们没有家具放置事件。
        val isFurniture = runCatching {
            net.momirealms.craftengine.bukkit.api.CraftEngineFurniture.byId(
                net.momirealms.craftengine.core.util.Key.of("create", ceId),
            ) != null
        }.getOrDefault(false)
        if (isFurniture) return

        // 落点口径与预览共用：1~7 层雪顶面吸附到雪格本身，其余取点击面外侧。
        // CE 家具与动画锚点必须落在同一格底面，否则 CE 在雪面、锚点在雪格上方，
        // 会出现模型抬高/重叠（详见 SurfaceOffset）。
        val target = placementTarget(block, event.blockFace)

        // 非传动件（存储/座椅/装饰）：只登记坐标 -> id，交给 BlockBehaviorListener 派发行为，
        // 不进齿轮传动链。这一步是让"所有方块能作用起来"的前提。
        if (type == null) {
            MuCreatePlugin.loreProvider.register(
                target.world.name, target.x, target.y, target.z, "create:$ceId",
            )
            MuCreatePlugin.plugin.logger.info(
                "[place] ${event.player.name} 登记非传动件 create:$ceId 于 " +
                    "${target.x},${target.y},${target.z}"
            )
            return
        }

        // 自转轴与 clip 由被点击的面决定（贴顶/底面→Y 立式，贴东西面→X，贴南北面→Z）。
        // 单向部件：背面（接轴端）朝向点击面，用 6 方向 clip；mixer / millstone 轴固定为 Y。
        // 压机 / 滑轮 / 转速控制器 / 钢梁包轴只能放地面、轴水平（GearType.horizontalByFacing）：
        // CE 外壳按 `rotation: four` 随玩家朝向转，轴跟着玩家朝向走。
        // 动力合成器（GearType.backByFacing）只能放地面、正面朝玩家：接轴端取玩家朝向那一侧。
        val (clip, axis) = if (type.horizontalByFacing) {
            GearType.horizontalClipFor(event.player.facing)
        } else if (type.backByFacing) {
            GearType.facingBackClipFor(event.player.facing)
        } else {
            GearType.placementClip(type, event.blockFace)
        }

        // 摆放校验：沿 6 个正交方向读已登记的相邻传动件（Block 无 clone，直接用整数偏移）
        val verdict = PlacementRules.validate(type, axis) { dx, dy, dz ->
            MuCreatePlugin.registry.gearAt(
                target.world.name, target.x + dx, target.y + dy, target.z + dz,
            )
        }
        if (!verdict.allowed) {
            event.isCancelled = true
            MuCreatePlugin.plugin.logger.info(
                "[place] 拒绝 ${event.player.name} 放置 ${type.id}: ${verdict.reason}"
            )
            return
        }

        // 先以基准转速落地，再由整网重算覆盖（链路源与下游转速都要重算）
        //
        // 说明：传动件现在是 CE 家具 + 方块双轨，凡是 CE 家具都会在上面的 `if (isFurniture) return`
        // 提前返回 —— 所以本段对"作为家具的传动件"其实是**死分支**，只有极少数"是 GearType 却不是
        // CE 家具"的方块会走到这里。即便走到，也必须补上 casingYaw：本类是直接 new AnimationAnchor
        // （不走 BlockPlacement.register），若不带 casingYaw，registry.add 的同坐标同槽位替换会把
        // 已有正确的 casingYaw 覆盖成 null，重启后地面 / 挂顶外壳朝向丢失。这里按同一口径现算，保证不覆盖。
        val anchor = AnimationAnchor(
            world = target.world.name,
            x = target.x, y = target.y, z = target.z,
            // 按轴向选朝向：一个模型覆盖三个轴向，轴向由 clip 里的父骨骼旋转表达
            // 传 ceId 而不是基础类型：encased 变体必须用各自的模型，退回基础件会显示成裸齿轮
            modelId = GearType.orientedModelId(ceId, axis),
            // 曲柄 / 单向件只有一端有轴：对接端朝向被点击的那个面（点地面 → 朝下，点东墙的西面 → 朝东）
            clip = clip,
            rate = GearKinematics.rpmToSpeedMultiplier(type.baseRpm).toDouble(),
            axis = axis,
            casingYaw = BlockPlacement.casingOrientation(ceId, clip, axis, event.player.facing).second,
        )
        val ok = MuCreatePlugin.registry.add(anchor)

        // 整条传动链重算：插入新齿轮会改变下游全部转速与方向
        val nodes = if (ok) MuCreatePlugin.registry.recomputeGearNetwork(target.world.name) else 0

        // 登记该方块，供悬停面板读取 lore（指向此处时会浮出信息）。
        // 必须写**真实 CE id**（ceId）而不是基础类型：encased 变体（如 andesite_encased_cogwheel）
        // 与基础件是不同的家具，拿 type.id 拼会把悬停面板显示成"小齿轮"，与延伸放置口径也不一致。
        if (ok) {
            MuCreatePlugin.loreProvider.register(
                target.world.name, target.x, target.y, target.z, "create:$ceId",
            )
        }

        MuCreatePlugin.plugin.logger.info(
            "[place] ${event.player.name} 放置 ${type.id} 于 " +
                "${target.x},${target.y},${target.z} -> " +
                (if (ok) "已接入旋转" else "未接入（模型 ${type.modelId} 不可用）") +
                "；传动网节点=$nodes"
        )
        // 放置成功不再回显转速：右键只负责放置，转速不打印（唯一反馈是方块本身已出现）
    }

    /** 取 CE 物品的原始身份（不含命名空间），口径见 [com.linmumua.mucreate.gear.CeItemId]。 */
    private fun ceBlockId(item: org.bukkit.inventory.ItemStack): String? = CeItemId.of(item)
}
