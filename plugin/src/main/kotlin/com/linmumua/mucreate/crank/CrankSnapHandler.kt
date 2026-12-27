package com.linmumua.mucreate.crank

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.model.AnimationAnchor
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import net.momirealms.craftengine.bukkit.api.event.FurnitureInteractEvent
import net.momirealms.craftengine.core.entity.player.InteractionHand
import net.momirealms.craftengine.core.util.Key
import net.momirealms.craftengine.core.world.Vec3d
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.util.Vector
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 手摇曲柄的「轴心吸附」处理器。
 *
 * ## 两个入口
 *
 * 1. **[onFurnitureClick]（主入口）**：齿轮/传动杆/齿轮箱都是 CE 家具，碰撞箱只存在于客户端，
 *    服务端那一格是空气。右键它只会触发 CE 的 `FurnitureInteractEvent`（已验 `InteractListener`
 *    字节码），而这些碰撞箱的 `can_use_item_on` 为 false，CE 在该事件之后也不会再走物品放置。
 *    所以「手持曲柄右键齿轮」只能在这里接住；事件里只有命中点，格子与点击面由
 *    [CrankSnapGeometry] 换算。
 * 2. **[handle]（兜底）**：视线穿过宿主那一格、落到后面的真实方块时，服务端会派发一个
 *    指向**后面那个方块**的 RIGHT_CLICK_BLOCK，它的「外侧一格」正是宿主。不接住的话，
 *    CE 会往宿主那一格再放一个曲柄外壳，MONITOR 的常规登记还会用曲柄锚点把宿主锚点顶掉。
 *    这一路的事件常常天生就是已取消状态（Paper 的 `handleUseItem` 以 cancelledBlock = true 派发），
 *    所以这里**不看** `isCancelled`。
 *
 * 同一次点击两个入口都可能触发，且先后不固定（CE 的家具事件是调度到区域线程执行的），
 * 所以用 [isDuplicate] 按「玩家 + 宿主格」去重：先到的那一路处理，后到的只取消、不再重复执行。
 *
 * ## 结局（B 方案：轴端对接，见 [trySnap]）
 * - **对接**：在宿主沿轴、靠玩家一侧的相邻格放出曲柄家具 → 登记锚点 → 整网重算 → 扣物品；
 * - **拒绝**：宿主本身是曲柄 / 那一格被占 / CE 放置失败 —— 静默放弃（不向玩家输出任何文字），
 *   不消耗物品；
 * - **不接管**：点的不是已登记转动件，交回 CE 与常规放置流程。
 *
 * 所有分支都不发聊天提示：右键的反馈只来自「曲柄有没有真的落地」。
 *
 * 线程：两类事件都在拥有宿主位置的区域线程上执行（玩家在交互距离内，与宿主同属一个区域）；
 * 锚点登记与实体创建走 [com.linmumua.mucreate.model.TrackerRegistry] 内部的区域调度。
 *
 * @author linmumua
 */
class CrankSnapHandler {

    /** 去重键：宿主所在的世界 + 方块坐标。 */
    private data class HostKey(val world: String, val x: Int, val y: Int, val z: Int)

    /** 某玩家最近一次处理过的宿主格与时刻。 */
    private data class Handled(val key: HostKey, val at: Long)

    /** 玩家 → 最近一次处理记录；每个玩家只留一条，不会累积。 */
    private val recent = ConcurrentHashMap<UUID, Handled>()

    /** CE 命中面读取失败时只告警一次，避免每次点击刷屏。 */
    @Volatile
    private var clipWarned = false

    /**
     * 右键 CE 家具时调用。
     *
     * @param ceId 玩家主手物品的 CE id（不含命名空间）；非 `create:*` 物品为 null
     * @return true 表示已接管（吸附、拒绝或去重），调用方应取消事件
     */
    fun onFurnitureClick(event: FurnitureInteractEvent, ceId: String?): Boolean {
        if (event.hand() != InteractionHand.MAIN_HAND) return false
        if (!isCrank(ceId)) return false

        val player = event.player
        val point = event.interactionPoint()
        val world = point.world ?: return false
        val eye = player.eyeLocation
        val direction = eye.direction

        // 命中点在碰撞箱表面上，沿视线推进一点再取整，才是碰撞箱所在的那一格
        val inside = CrankSnapGeometry.insideHit(point.toVector(), direction)
        val host = resolveFurnitureHost(world.name, inside) ?: return false

        // 轴向口径与普通放置一致：由点击的面决定（顶/底面 → Y，东西面 → X，南北面 → Z）
        val face = hitFace(event, eye.toVector(), direction)
        return trySnap(player, world.name, host.x, host.y, host.z, GearAxis.of(face))
    }

    /**
     * 右键真实方块时调用（`EventPriority.LOWEST`）。
     *
     * 命中宿主时一律取消事件：成功、拒绝、去重三种情况下 CE 都不应该再往宿主那一格放曲柄。
     *
     * @param ceId 玩家手持物品的 CE id（不含命名空间）；非 `create:*` 物品为 null
     */
    fun handle(event: PlayerInteractEvent, ceId: String?) {
        if (event.hand != EquipmentSlot.HAND) return
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        if (!isCrank(ceId)) return
        val clicked = event.clickedBlock ?: return
        val host = hostBlockOf(clicked, event.blockFace) ?: return

        trySnap(event.player, clicked.world.name, host.x, host.y, host.z, GearAxis.of(event.blockFace))
        event.isCancelled = true
    }

    /**
     * 这次方块右键是否命中了曲柄吸附场景（供 MONITOR 的常规登记路径跳过）。
     *
     * 判定与 [handle] 完全一致：手持曲柄，且被点方块本身或它的外侧一格是已登记转动件。
     * MONITOR 不跳过的话，会按 `block.getRelative(face)` 把曲柄锚点写进宿主那一格。
     */
    fun isSnapClick(event: PlayerInteractEvent, ceId: String?): Boolean {
        if (event.hand != EquipmentSlot.HAND) return false
        if (event.action != Action.RIGHT_CLICK_BLOCK) return false
        if (!isCrank(ceId)) return false
        val clicked = event.clickedBlock ?: return false
        return hostBlockOf(clicked, event.blockFace) != null
    }

    private fun isCrank(ceId: String?): Boolean =
        ceId != null && GearType.byId(ceId) == GearType.CRANK

    /**
     * 由「碰撞箱内部的一点」找宿主格。
     *
     * 正常情况就是该点所在的格子。雪层是例外：宿主锚点带负的 [AnimationAnchor.yOffset]，
     * 锚点登记在上面一格、CE 外壳却被压低了，命中点会落在锚点**下面**那格；
     * 只有当该点确实落在「上一格锚点 + 偏移」的范围内时才认上一格。
     */
    private fun resolveFurnitureHost(world: String, inside: Vector): HostKey? {
        val registry = MuCreatePlugin.registry
        val (x, y, z) = CrankSnapGeometry.blockCoords(inside)
        if (registry.gearAt(world, x, y, z) != null) return HostKey(world, x, y, z)

        val above = y + 1
        if (registry.gearAt(world, x, above, z) != null &&
            inside.y >= above + registry.hostYOffset(world, x, above, z)
        ) {
            return HostKey(world, x, above, z)
        }
        return null
    }

    /**
     * 方块右键时的宿主格：被点方块本身，或它被点那一面外侧的一格。
     *
     * 外侧一格是常见情形（视线穿过宿主落到后面的方块上）；被点方块本身是宿主的情形
     * 很少见（锚点建在实心方块里），但同样属于「点了一个转动件」。
     */
    private fun hostBlockOf(clicked: Block, face: BlockFace): Block? {
        val registry = MuCreatePlugin.registry
        val world = clicked.world.name
        if (registry.gearAt(world, clicked.x, clicked.y, clicked.z) != null) return clicked
        val front = clicked.getRelative(face)
        if (registry.gearAt(world, front.x, front.y, front.z) != null) return front
        return null
    }

    /**
     * 点中的是碰撞箱的哪一面。
     *
     * 优先用 CE 自己的 `FurnitureHitBox.clip` 求精确命中面（与 CE 判定点击时用的是同一个算法）；
     * 读取失败（CE 版本差异等）才退回只看视线方向的估算 [CrankSnapGeometry.entryFace]。
     * `clip` 与它用到的 `Vec3d` / `EntityHitResult` 在编译期 26.8.2 与运行期 26.10 的签名一致（已验）。
     */
    private fun hitFace(event: FurnitureInteractEvent, eye: Vector, direction: Vector): BlockFace {
        if (direction.lengthSquared() == 0.0) return CrankSnapGeometry.entryFace(direction)
        val exact = runCatching {
            val end = eye.clone().add(direction.clone().normalize().multiply(CLIP_REACH))
            val hit = event.hitBox()
                .clip(Vec3d(eye.x, eye.y, eye.z), Vec3d(end.x, end.y, end.z))
                .orElse(null) ?: return@runCatching null
            CrankSnapGeometry.faceOf(hit.direction().name)
        }.onFailure {
            if (!clipWarned) {
                clipWarned = true
                MuCreatePlugin.plugin.logger.warning(
                    "[crank] 读取 CE 命中面失败，改用视线方向估算：${it.javaClass.simpleName}: ${it.message}"
                )
            }
        }.getOrNull()
        return exact ?: CrankSnapGeometry.entryFace(direction)
    }

    /**
     * 判定并执行一次对接（B 方案：轴端对接，与 Create 原版一致）。
     *
     * 曲柄放在宿主**沿自转轴**的相邻格、靠玩家那一侧，对接端朝向宿主；两者同轴，
     * 传动由 [GearKinematics.ratio] 的「同轴直线对接 +1」接上。曲柄是独立的 CE 家具，
     * 有自己的碰撞箱，可以单独摇动和拆除。
     *
     * 轴向永远取宿主的轴，所以点哪个面都不会「轴向不一致」；`clickedAxis` 只用于日志。
     *
     * @return false 表示该格已不是登记过的转动件（两次查询之间被拆掉），调用方不接管
     */
    private fun trySnap(player: Player, world: String, x: Int, y: Int, z: Int, clickedAxis: GearAxis): Boolean {
        val registry = MuCreatePlugin.registry
        val host = registry.gearAt(world, x, y, z) ?: return false

        // 同一次点击的另一个入口：已经处理过了，只让调用方取消事件，不再重复执行
        if (isDuplicate(player.uniqueId, HostKey(world, x, y, z))) return true

        if (host.type == GearType.CRANK) {
            // 拒绝是静默的：不输出任何聊天文字，只让调用方取消事件
            return true
        }

        // 放在宿主轴线上靠近玩家的那一端
        val eye = player.eyeLocation
        val dir: BlockFace = when (host.axis) {
            GearAxis.Y -> if (eye.y >= y + 0.5) BlockFace.UP else BlockFace.DOWN
            GearAxis.X -> if (eye.x >= x + 0.5) BlockFace.EAST else BlockFace.WEST
            GearAxis.Z -> if (eye.z >= z + 0.5) BlockFace.SOUTH else BlockFace.NORTH
        }
        mount(player, world, x, y, z, host.type, host.axis, dir, clickedAxis)
        return true
    }

    /**
     * 记下本次处理，并判断它是不是刚处理过的同一格。
     *
     * 窗口 [DEDUP_MILLIS] 覆盖「家具事件被调度到下一 tick」的先后差；按住右键的连发
     * 也会落在窗口里被静默吞掉，避免同一次吸附被重复执行。
     */
    private fun isDuplicate(playerId: UUID, key: HostKey): Boolean {
        val now = System.currentTimeMillis()
        val last = recent.put(playerId, Handled(key, now))
        return last != null && last.key == key && now - last.at <= DEDUP_MILLIS
    }

    /**
     * 在宿主 [dir] 方向的相邻格放出曲柄家具，并登记锚点接入传动网。
     *
     * CE 变体与原点口径与 FurnitureItemBehavior 一致（见 hand_crank.yml 注释）：
     * - 宿主在下（dir = UP）→ ground，原点在曲柄格底面中心；
     * - 宿主在上（dir = DOWN）→ ceiling，原点在曲柄格顶面中心；
     * - 宿主在侧面 → wall，原点在两格共用的那个面上、高度取格心，yaw 让家具局部 +Z 指向曲柄格。
     */
    private fun mount(
        player: Player,
        world: String,
        hx: Int,
        hy: Int,
        hz: Int,
        hostType: GearType,
        hostAxis: GearAxis,
        dir: BlockFace,
        clickedAxis: GearAxis,
    ) {
        val registry = MuCreatePlugin.registry
        val bukkitWorld = player.server.getWorld(world) ?: return
        val tx = hx + dir.modX
        val ty = hy + dir.modY
        val tz = hz + dir.modZ

        val occupied = !bukkitWorld.getBlockAt(tx, ty, tz).isReplaceable ||
            registry.gearAt(world, tx, ty, tz) != null ||
            MuCreatePlugin.loreProvider.idAt(world, tx, ty, tz) != null
        if (occupied) {
            // 轴端被占：静默放弃（不输出文字、不消耗物品）
            return
        }

        val (variant, origin) = when (dir) {
            BlockFace.UP -> "ground" to Location(bukkitWorld, tx + 0.5, ty.toDouble(), tz + 0.5)
            BlockFace.DOWN -> "ceiling" to Location(bukkitWorld, tx + 0.5, ty + 1.0, tz + 0.5)
            else -> "wall" to Location(
                bukkitWorld,
                hx + 0.5 + dir.modX * 0.5, hy + 0.5, hz + 0.5 + dir.modZ * 0.5,
                wallYaw(dir), 0f,
            )
        }
        val placed = runCatching {
            CraftEngineFurniture.place(origin, Key.of("create", GearType.CRANK.id), variant)
        }.onFailure {
            MuCreatePlugin.plugin.logger.warning(
                "[crank] CE 放置曲柄 $variant 于 $world($tx,$ty,$tz) 抛异常: ${it.javaClass.simpleName}: ${it.message}"
            )
        }.getOrNull()
        if (placed == null) {
            // CE 没放出来：不扣物品、不登记锚点，玩家可以重试（静默，不输出文字）
            return
        }

        val anchor = AnimationAnchor(
            world = world,
            x = tx, y = ty, z = tz,
            modelId = GearType.orientedModelId(GearType.CRANK.id, hostAxis),
            // 曲柄对接端朝向宿主；同一轴向两端姿态互为镜像，必须按方向取 clip
            clip = GearType.crankClipFor(dir.oppositeFace),
            rate = GearKinematics.rpmToSpeedMultiplier(GearType.CRANK.baseRpm).toDouble(),
            axis = hostAxis,
        )
        val ok = registry.add(anchor)
        val nodes = if (ok) registry.recomputeGearNetwork(world) else 0
        MuCreatePlugin.loreProvider.register(world, tx, ty, tz, "create:${GearType.CRANK.id}")
        consumeHeldItem(player)

        if (!ok) {
            // 家具已落地，只是没接上动画/传动：与延伸放置同口径，记警告不回滚（不再给玩家发提示）
            MuCreatePlugin.plugin.logger.warning(
                "[crank] 曲柄已放置但模型 ${anchor.modelId} 不可用：$world($tx,$ty,$tz)"
            )
            return
        }
        MuCreatePlugin.plugin.logger.info(
            "[crank] ${player.name} 将曲柄对接到 ${hostType.id}($hx,$hy,$hz) 的 $dir 端 → $tx,$ty,$tz" +
                "（变体 $variant，clip ${anchor.clip}，点击面轴向 $clickedAxis，传动网节点=$nodes）"
        )
    }

    /** 贴墙家具的 yaw：与 CE `Direction.getYaw` 同口径（南 0、西 90、北 180、东 270）。 */
    private fun wallYaw(outward: BlockFace): Float = when (outward) {
        BlockFace.SOUTH -> 0f
        BlockFace.WEST -> 90f
        BlockFace.NORTH -> 180f
        else -> 270f
    }

    /**
     * 扣掉一个手持曲柄。
     *
     * 两个入口都取消了事件，CE 的放置链不会再扣物品，必须自己扣（与延伸放置同一口径）。
     * 创造模式豁免。
     */
    private fun consumeHeldItem(player: Player) {
        if (player.gameMode == GameMode.CREATIVE) return
        val hand = player.inventory.itemInMainHand
        if (hand.amount <= 1) {
            player.inventory.setItemInMainHand(null)
        } else {
            hand.amount = hand.amount - 1
        }
    }

    private companion object {
        /** 同一次点击两个入口的去重窗口：5 tick，覆盖家具事件被调度到下一 tick 的情况。 */
        const val DEDUP_MILLIS = 250L

        /** 求命中面时射线的长度（格）：只要够得着碰撞箱即可，比交互距离长不影响结果。 */
        const val CLIP_REACH = 8.0
    }
}
