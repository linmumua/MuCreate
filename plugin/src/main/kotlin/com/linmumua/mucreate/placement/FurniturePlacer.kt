package com.linmumua.mucreate.placement

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.DrivetrainText
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.AnimationAnchor
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import net.momirealms.craftengine.core.util.Key
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player

/**
 * 由本插件自己落地一件 CE 家具（点击家具时的按面放置、沿轴延伸都走这里）。
 *
 * 为什么不交给 CE：这两种场景下玩家点的是家具的交互实体，CE 不会走它的
 * `FurnitureItemBehavior.place`（`can_use_item_on: false` 时直接跳过；为 true 时用的是
 * 碰撞箱命中点，落点与我们的锚点口径不一致），所以由这里补齐：校验 → CE 落地 → 扣物品 → 登记。
 *
 * 线程：调用方必须在目标格所属 region 线程上，且该线程同时拥有玩家（扣物品）。
 * 不满足时直接拒绝，不跨线程写。
 *
 * @author linmumua
 */
object FurniturePlacer {

    /**
     * 在 (tx, ty, tz) 放置 `create:<ceId>`。
     *
     * @param face 点击面（从被点格指向目标格），决定 CE 变体与传动件朝向
     * @param playerFacing 玩家水平朝向，水平轴件 / 合成器用
     * @param extend 是否为沿轴延伸（决定 yaw 口径与日志里的来源标记，不产生玩家提示）
     * @return true 表示家具已落地；任一拒绝分支静默返回 false，不向玩家输出文字
     */
    fun place(
        player: Player,
        world: World,
        tx: Int, ty: Int, tz: Int,
        ceId: String,
        face: BlockFace,
        playerFacing: BlockFace,
        extend: Boolean,
    ): Boolean {
        val logger = MuCreatePlugin.plugin.logger
        val center = Location(world, tx + 0.5, ty + 0.5, tz + 0.5)
        if (!RegionDispatcher.ownsCurrentThread(center) || !RegionDispatcher.ownsCurrentThread(player.location)) {
            // 跨区域：世界一个字节都没改，静默返回 false（不输出文字）
            return false
        }

        // 占格自愈：目标格若只剩脏登记（原占用者已被爆炸 / 活塞 / API 移除却没发破坏事件），
        // 残留的 lore / 锚点会让下面的 validate 直接判"被占"，这一格再也放不了。
        // 与另两处（CE 方块 AttemptPlace、家具 FurniturePlaceEvent 校验）同口径，先清再判。
        StaleCellHealer.heal(world, tx, ty, tz, "放置前校验")

        // 校验不过（格子被占 / 摆放规则）：静默返回 false，不输出文字
        if (validate(world, tx, ty, tz, ceId, face, playerFacing, checkBlock = true) != null) return false

        val key = Key.of("create", ceId)
        val definition = runCatching { CraftEngineFurniture.byId(key) }.getOrNull()
        if (definition == null) {
            // CE 里查不到这件家具：静默返回 false（不输出文字）
            return false
        }
        val variants = runCatching { definition.variants().keys }.getOrDefault(emptySet())
        // 该件没有匹配点击面的变体：静默返回 false（不输出文字）
        val variant = FurniturePlacementPlan.chooseVariant(face, variants) ?: return false
        // 延伸时 yaw 按等效朝向算（与预览同口径），按面放置用玩家真实 yaw
        val yaw = if (extend) FurniturePlacementPlan.yawOfFacing(playerFacing) else player.location.yaw
        val pose = FurniturePlacementPlan.pose(variant, tx, ty, tz, face, yaw)
        val origin = Location(world, pose.x, pose.y, pose.z, pose.yaw, 0f)
        val placed = runCatching { CraftEngineFurniture.place(origin, key, variant) }
            .onFailure { logger.warning("[place] CE 放置 $ceId($variant) 于 $tx,$ty,$tz 抛异常: ${it.message}") }
            .getOrNull()
        if (placed == null) {
            // CE 没放出来：静默返回 false（异常已在上面的 onFailure 里记了控制台日志）
            return false
        }
        // 本插件确认"这一格是我放的"：保留家具托管层只认这个确认（或已有持久归属），
        // 不认 CE 的通用放置事件本身 —— 那是所有插件的家具都会触发的事件。
        com.linmumua.mucreate.listener.FurnitureMigrationListener
            .confirm(world.name, tx, ty, tz)

        consumeHeldItem(player)
        register(player, world, tx, ty, tz, ceId, face, playerFacing, 0.0, variant, if (extend) "延伸" else "按面")
        return true
    }

    /**
     * 放置前校验：格子被占 / 传动件摆放规则。
     *
     * 返回值仍是"拒绝原因"：调用方只用它做**是否通过**的判定与**控制台日志**
     * （见 [FurniturePlaceListener.onValidate]），不再把它当作给玩家的提示发出去。
     *
     * @param checkBlock CE 自己放的家具已经通过了 CE 的碰撞检测，且那一格可能是台阶本身，不再查方块
     */
    fun validate(
        world: World, tx: Int, ty: Int, tz: Int, ceId: String,
        face: BlockFace, playerFacing: BlockFace, checkBlock: Boolean,
    ): String? {
        val registry = MuCreatePlugin.registry
        val worldName = world.name
        val occupied = (checkBlock && !world.getBlockAt(tx, ty, tz).isReplaceable) ||
            MuCreatePlugin.loreProvider.idAt(worldName, tx, ty, tz) != null ||
            registry.gearAt(worldName, tx, ty, tz) != null
        if (occupied) return DrivetrainText.get("place.occupied")
        val type = GearType.byId(ceId) ?: return null
        val orientation = FurniturePlacementPlan.orientation(type, face, playerFacing)
        val verdict = PlacementRules.validate(type, orientation.axis) { dx, dy, dz ->
            registry.gearAt(worldName, tx + dx, ty + dy, tz + dz)
        }
        return if (verdict.allowed) null else (verdict.reason ?: DrivetrainText.get("place.rejected"))
    }

    /**
     * 登记一件**已经落地**的家具：传动件建锚点并整网重算，其它家具只登记坐标 -> id。
     *
     * 两个入口共用：CE 自己放的（`FurniturePlaceEvent`）与本插件调 API 放的（[place]）。
     *
     * @param yOffset 家具原点相对格子底面的高度差，传给锚点让旋转模型与 CE 外壳对齐
     * @param source 日志用的来源标记
     */
    fun register(
        player: Player?, world: World, tx: Int, ty: Int, tz: Int, ceId: String,
        face: BlockFace, playerFacing: BlockFace, yOffset: Double, variant: String, source: String,
    ) {
        val logger = MuCreatePlugin.plugin.logger
        val registry = MuCreatePlugin.registry
        val lore = MuCreatePlugin.loreProvider
        val worldName = world.name
        val who = player?.name ?: "-"
        val type = GearType.byId(ceId)
        if (type == null) {
            // 非传动件：只登记坐标 -> id（悬停面板 / 行为派发用），不提示
            lore.register(worldName, tx, ty, tz, "create:$ceId")
            logger.info("[place] $who $source 登记非传动件 create:$ceId($variant) 于 $worldName($tx,$ty,$tz)")
            return
        }
        val orientation = FurniturePlacementPlan.orientation(type, face, playerFacing)
        val axis = if (type.fixedShaftDir != null) GearAxis.Y else orientation.axis
        // 与 BlockPlacement.register 同一口径补上外壳 yaw：地面 / 挂顶的绕竖轴朝向来自玩家朝向、
        // clip 表达不了，必须写进锚点（casingYaw）持久化，否则重启 / 区块重载后外壳转回 yaw 0。
        // 这里直接 new AnimationAnchor（不走 BlockPlacement.register），若不填 casingYaw 就会把
        // 已有正确 yaw 的锚点覆盖成 null（registry.add 按同坐标同槽位替换）。
        val casingYaw = BlockPlacement.casingOrientation(ceId, orientation.clip, axis, playerFacing).second
        val anchor = AnimationAnchor(
            world = worldName,
            x = tx, y = ty, z = tz,
            modelId = GearType.orientedModelId(ceId, axis),
            clip = orientation.clip,
            rate = GearKinematics.rpmToSpeedMultiplier(type.baseRpm).toDouble(),
            axis = axis,
            yOffset = yOffset,
            casingYaw = casingYaw,
        )
        lore.register(worldName, tx, ty, tz, "create:$ceId")
        if (registry.add(anchor)) {
            val nodes = registry.recomputeGearNetwork(worldName)
            logger.info(
                "[place] $who $source 放置 $ceId($variant, clip=${anchor.clip}, axis=${anchor.axis}" +
                    (if (yOffset != 0.0) ", yOffset=$yOffset" else "") +
                    ") 于 $worldName($tx,$ty,$tz)；传动网节点=$nodes",
            )
        } else {
            // 家具已经落地：只记警告不回滚
            logger.warning("[place] 家具 $ceId 已放置但未能接入传动网（模型 ${anchor.modelId} 不可用）：$worldName($tx,$ty,$tz)")
        }
    }

    /** CE 的 `place()` 只 spawn 实体、不扣物品；创造模式豁免。 */
    private fun consumeHeldItem(player: Player) {
        if (player.gameMode == GameMode.CREATIVE) return
        val hand = player.inventory.itemInMainHand
        if (hand.amount <= 1) player.inventory.setItemInMainHand(null) else hand.amount = hand.amount - 1
    }
}
