package com.linmumua.mucreate.listener

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.placement.FurniturePlacementPlan
import com.linmumua.mucreate.placement.FurniturePlacer
import com.linmumua.mucreate.placement.StaleCellHealer
import net.momirealms.craftengine.bukkit.api.event.FurniturePlaceEvent
import org.bukkit.Location
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener

/**
 * CE 用物品放下家具后的**唯一**登记入口。
 *
 * 新口径：传动件改为 CE 方块后，本监听器只处理**非传动件家具**
 * （座椅、储物桌子等），传动件走 [CustomBlockListener]。
 *
 * 为什么以它为准：CE 26.10 的 `FurnitureItemBehavior.place` 先 `BukkitFurnitureManager.place`
 * 落地，再发 [FurniturePlaceEvent]（取消则 `destroy()` 且不扣物品），之后才扣物品、播音效
 * （字节码偏移 1096→1139→1147→1297）。事件里带着 CE 实际放出的家具实例：变体、原点、yaw 都从它取，
 * 所以锚点与 CE 外壳一定重合，不再依赖 `PlayerInteractEvent` 自己推算落点。
 *
 * 只有物品使用链会发这个事件（`BukkitFurnitureManager` 里没有，已验），本插件通过 API 放置
 * （按面放置 / 延伸 / 曲柄吸附）不会再触发一次，不会重复登记。
 *
 * - NORMAL：校验（被占 / 摆放规则），不通过就取消，CE 会把刚放的家具删掉、物品不消耗；
 *   拒绝原因只进控制台日志，**不再给玩家发文字**（右键不再输出任何提示）；
 * - MONITOR：登记锚点、整网重算。
 *
 * @author linmumua
 */
class FurniturePlaceListener : Listener {

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    fun onValidate(event: FurniturePlaceEvent) {
        val info = read(event) ?: return
        // 传动件家具由 CustomBlockListener 接管（物品改为 block_item 后不再发本事件，但兼容期保留判断）
        if (GearType.byId(info.ceId) != null) return
        val world = info.location.world ?: return
        // 占格自愈：该格若只剩脏登记（原占用者已被爆炸 / API 移除），先清掉再校验。
        // 刚落地的这件家具本身要排除，否则它会被当成"原占用者"而让脏记录逃过判定。
        StaleCellHealer.heal(
            world, info.placed.cellX, info.placed.cellY, info.placed.cellZ, "家具放置前校验",
            ignoreFurniture = runCatching { event.furniture().uuid() }.getOrNull(),
        )
        val reason = FurniturePlacer.validate(
            world, info.placed.cellX, info.placed.cellY, info.placed.cellZ,
            info.ceId, info.placed.face, info.placed.playerFacing, checkBlock = false,
        ) ?: return
        event.isCancelled = true
        MuCreatePlugin.plugin.logger.info(
            "[place] 拒绝 ${event.player.name} 放置 ${info.ceId}(${info.variant}) 于 " +
                "${info.placed.cellX},${info.placed.cellY},${info.placed.cellZ}：$reason",
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlaced(event: FurniturePlaceEvent) {
        val info = read(event) ?: return
        if (GearType.byId(info.ceId) != null) return
        val world = info.location.world ?: return
        FurniturePlacer.register(
            event.player, world, info.placed.cellX, info.placed.cellY, info.placed.cellZ, info.ceId,
            info.placed.face, info.placed.playerFacing, info.placed.yOffset, info.variant, "CE 物品",
        )
    }

    private data class Info(
        val ceId: String,
        val variant: String,
        val location: Location,
        val placed: FurniturePlacementPlan.Placed,
    )

    /** 从事件里的家具实例取 id / 变体 / 原点；不是 create 家具返回 null。 */
    private fun read(event: FurniturePlaceEvent): Info? {
        val furniture = event.furniture()
        val key = runCatching { furniture.id() }.getOrNull() ?: return null
        if (key.namespace() != "create") return null
        val loc = runCatching { furniture.location() }.getOrNull() ?: event.location()
        val variant = runCatching { furniture.currentVariant().name() }.getOrNull() ?: FurniturePlacementPlan.GROUND
        val placed = FurniturePlacementPlan.placedFrom(variant, loc.x, loc.y, loc.z, loc.yaw)
        return Info(key.value(), variant, loc, placed)
    }
}
