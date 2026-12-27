package com.linmumua.mucreate.virtual

import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Material
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `/mucreate virtualtest` 的装配层：**只为实机验证存在**，不属于后续迁移要用的 API。
 *
 * 后续三个迁移代理直接看 [VirtualDisplay] / [VirtualEntityHub]，
 * 不要把这里的「探测场景」逻辑当范例（它故意把每一步都拆开发消息，方便定位失败点）。
 *
 * @author linmumua
 */
internal object VirtualDisplaySetup {

    /** 本次会话创建的探测实体（`/mucreate virtualtest off` 一次清掉）。 */
    private val probes = CopyOnWriteArrayList<VirtualDisplay>()

    /**
     * 在玩家朝向前方 2 格、眼睛高度处放一个静态 item_display。
     *
     * @return 逐行的诊断信息（由命令原样发给玩家，所以带颜色码）
     */
    fun spawnProbe(player: Player): List<String> {
        val out = ArrayList<String>(8)
        val hubOk = VirtualEntityHub.isAvailable()
        out += "§7[virtual] ${VirtualEntityHub.statusLine()}"
        if (!hubOk) {
            out += "§c虚拟实体不可用 → 本次不创建。" +
                "原因：§f${VirtualEntityHub.unavailableReason ?: "未知"}"
            out += "§7（本插件已取消真实展示实体兜底：不可用时对应视觉就是不显示，不会改用 world.spawn）"
            return out
        }

        val world = player.world
        val at = player.location.clone()
        val direction = at.direction.clone().setY(0.0)
        if (direction.lengthSquared() > 1.0e-6) direction.normalize()
        val target = at.clone()
            .add(direction.multiply(2.0))
            .add(0.0, 1.4, 0.0)
        // 面向玩家：yaw 取玩家 yaw + 180，让物品正面朝着人
        target.yaw = (at.yaw + 180f) % 360f
        target.pitch = 0f

        val item = firstAvailableItem()
        if (item == null) {
            out += "§c拿不到任何可用物品（CE 与 minecraft:stone 都失败）"
            return out
        }
        out += "§7载荷物品：§f${item.type.key}"

        val display = VirtualDisplay.item(world, target, item) {
            label = "probe"
            billboard = org.bukkit.entity.Display.Billboard.FIXED
            itemDisplayTransform = ItemDisplay.ItemDisplayTransform.FIXED
            viewRange = 2.0f
            interpolationDuration = 0
            interpolationDelay = 0
            teleportDuration = 0
            // 放大 1.5 倍并抬到眼高附近，确保一眼能看见
            transformation = Transformation(
                Vector3f(),
                Quaternionf(),
                Vector3f(1.5f, 1.5f, 1.5f),
                Quaternionf(),
            )
        }
        if (display == null) {
            out += "§c创建失败（VirtualDisplay.item 返回 null，说明发包链路有问题）"
            return out
        }
        probes += display

        out += "§a已创建虚拟 item_display：id=§f${display.id}§a 位置=§f" +
            "${target.blockX}, ${target.blockY}, ${target.blockZ}"
        out += "§7对全部在线玩家可见（默认 visibleToAll）；World=${world.name}"
        out += "§e请看前方 2 格、约 1.4 格高处：应出现一个 1.5 倍大小的物品，静止不动。"
        out += "§7判定要点："
        out += "§7  1) 看得见 = 发包成功；"
        out += "§7  2) `/kill @e[type=item_display,limit=1]` 对它无效（服务端没有实体）→ 这就是「防止 kill」；"
        out += "§7  3) 走进/走出 §f${VirtualTransport.rangeOf(display).toInt()}§7 格会发生下发/销毁（见日志）。"
        out += "§7清理：§f/mucreate virtualtest off"
        return out
    }

    /**
     * 探测物品：优先 CE 的 `create:cogwheel`，失败退回 `minecraft:stone`。
     *
     * 为什么优先 CE 物品：CE 开着 `client-bound-model`，服务端物品只有 `custom_data`，
     * 模型组件是 CE 在**发物品包**时补的；而展示实体的物品走实体 metadata，
     * **不经过 CE 的改写**，所以直接拿 CE 物品大概率渲染成一张没有模型的纸。
     * 因此这里故意先试 CE、再退原版，并把实际用到的物品告诉玩家 ——
     * 若你看到的是"纸"而不是石头，就说明 CE 那条路需要像
     * `rotation/display/CasingDisplay.displayItem` 那样先补模型组件。
     */
    private fun firstAvailableItem(): ItemStack? {
        val ce = runCatching {
            CraftEngineItems.byId(Key.of("create", "cogwheel"))?.buildBukkitItem()
        }.getOrNull()
        if (ce != null && !ce.type.isAir) return ce
        return runCatching { ItemStack(Material.STONE) }.getOrNull()
    }

    /** 清掉本次会话建的全部探测实体。 */
    fun clearAll(): Int {
        var n = 0
        for (display in probes) {
            if (display.isValid) n++
            runCatching { display.remove() }
        }
        probes.clear()
        return n
    }

    fun status(): String = VirtualEntityHub.statusLine()
}
