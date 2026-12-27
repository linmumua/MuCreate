package com.linmumua.mucreate.listener

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.crank.CrankSnapGeometry
import com.linmumua.mucreate.placement.FurniturePlacementPlan
import com.linmumua.mucreate.placement.FurniturePlacementPlan.Route
import com.linmumua.mucreate.placement.FurniturePlacer
import com.linmumua.mucreate.preview.PlacementPreview
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import net.momirealms.craftengine.bukkit.api.event.FurnitureInteractEvent
import net.momirealms.craftengine.core.entity.player.InteractionHand
import net.momirealms.craftengine.core.util.Key
import net.momirealms.craftengine.core.world.Vec3d
import org.bukkit.block.BlockFace
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener

/**
 * 手持 `create:*` 家具物品右键**已登记的家具**：按面放置或沿轴延伸。
 *
 * 为什么需要：家具的碰撞箱是交互实体，右键只触发 CE 的 [FurnitureInteractEvent]，
 * 不会有 `PlayerInteractEvent`，所以 [PlacementListener] 的常规放置完全不生效：
 * - `can_use_item_on: false` 的家具（齿轮 / 传动杆 / 齿轮箱 / 座椅）：CE 直接不放，表现为"点了没反应"；
 * - `can_use_item_on: true` 的家具：CE 按碰撞箱命中点放，但我们不登记锚点，放出来的东西不转。
 *
 * 处理：命中后**取消事件**（CE 在 fireAndCheckCancel 后直接 return，不会再放一份），
 * 由 [FurniturePlacementPlan.route] 决定走延伸还是按面放置，两条路径互斥。
 *
 * 优先级 NORMAL + ignoreCancelled：曲柄吸附在 LOW 处理并取消，这里自然跳过；手持曲柄时路由也是 IGNORE。
 *
 * 线程：CE 在家具所在 region 线程派发本事件；放置前 [FurniturePlacer] 会确认目标格与玩家都归当前线程。
 *
 * @author linmumua
 */
class FurniturePlacementListener : Listener {

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    fun onFurnitureClick(event: FurnitureInteractEvent) {
        if (event.hand() != InteractionHand.MAIN_HAND) return
        val player = event.player
        val heldCeId = PlacementPreview.ceBlockId(player.inventory.itemInMainHand)
        val heldIsFurniture = heldCeId != null &&
            runCatching { CraftEngineFurniture.byId(Key.of("create", heldCeId)) != null }.getOrDefault(false)

        val point = event.interactionPoint()
        val world = point.world ?: return
        val eye = player.eyeLocation
        val direction = eye.direction
        val (cx, cy, cz) = CrankSnapGeometry.blockCoords(CrankSnapGeometry.insideHit(point.toVector(), direction))
        // 只接管本插件登记过的格子；未登记（其它插件的家具、雪层偏移等）交回 CE
        if (!MuCreatePlugin.isFurnitureCell(world.name, cx, cy, cz)) return

        val clickedCeId = MuCreatePlugin.loreProvider.idAt(world.name, cx, cy, cz)?.removePrefix("create:")
        val extend = runCatching { MuCreatePlugin.placementGuide.extendTargetFor(world, cx, cy, cz) }.getOrNull()
        when (FurniturePlacementPlan.route(heldCeId, heldIsFurniture, clickedCeId, extend != null)) {
            Route.IGNORE -> {
                // 不是放置：空手 / 扳手等点传动件 → 传动行为（曲柄 = 摇一下，其它 = 回显转速）。
                // 家具碰撞箱是交互实体，PlayerInteractEvent 不会触发，BlockBehaviorListener 收不到，
                // 只能在这里派发。手持曲柄时交给曲柄吸附（LOW 已处理或放行），不在这里摇。
                if (heldIsFurniture) return
                if (MuCreatePlugin.registry.gearAt(world.name, cx, cy, cz) == null) return
                val blockId = (clickedCeId ?: MuCreatePlugin.registry.gearAt(world.name, cx, cy, cz)?.type?.id) ?: return
                val behavior = MuCreatePlugin.behaviorRegistry.behaviorFor(blockId) ?: return
                val consumed = behavior.onInteract(
                    com.linmumua.mucreate.behavior.BehaviorContext(world.name, cx, cy, cz, blockId, player),
                )
                if (consumed) event.isCancelled = true
                MuCreatePlugin.plugin.logger.info(
                    "[crank] ${player.name} 右键传动件 $blockId 于 ${world.name}($cx,$cy,$cz)" +
                        "（手持 ${heldCeId ?: player.inventory.itemInMainHand.type}）→ 行为 ${behavior.javaClass.simpleName} consumed=$consumed",
                )
            }
            Route.EXTEND -> {
                event.isCancelled = true
                PlacementPreview.hide(player)
                MuCreatePlugin.placementGuide.extendAt(player, world, cx, cy, cz)
            }
            Route.FACE -> {
                event.isCancelled = true
                PlacementPreview.hide(player)
                val face = hitFace(event, direction)
                val (tx, ty, tz) = FurniturePlacementPlan.outside(cx, cy, cz, face)
                FurniturePlacer.place(player, world, tx, ty, tz, heldCeId ?: return, face, player.facing, extend = false)
            }
        }
    }

    /**
     * 点中的是碰撞箱的哪一面：优先 CE 自己的 `FurnitureHitBox.clip`（与 CE 判定点击同一算法），
     * 失败退回视线方向估算。口径同 `CrankSnapHandler.hitFace`。
     */
    private fun hitFace(event: FurnitureInteractEvent, direction: org.bukkit.util.Vector): BlockFace {
        val eye = event.player.eyeLocation.toVector()
        if (direction.lengthSquared() == 0.0) return CrankSnapGeometry.entryFace(direction)
        val exact = runCatching {
            val end = eye.clone().add(direction.clone().normalize().multiply(CLIP_REACH))
            val hit = event.hitBox().clip(Vec3d(eye.x, eye.y, eye.z), Vec3d(end.x, end.y, end.z)).orElse(null)
                ?: return@runCatching null
            CrankSnapGeometry.faceOf(hit.direction().name)
        }.getOrNull()
        return exact ?: CrankSnapGeometry.entryFace(direction)
    }

    private companion object {
        const val CLIP_REACH = 8.0
    }
}
