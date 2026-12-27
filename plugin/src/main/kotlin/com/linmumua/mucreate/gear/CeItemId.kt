package com.linmumua.mucreate.gear

import org.bukkit.Material
import org.bukkit.inventory.ItemStack

/**
 * 取 CE 物品的原始身份（`create:<id>` 去掉命名空间），所有监听 / 预览 / 引导共用这一处。
 *
 * 为什么不再用 `item.serialize()["components"]["minecraft:custom_data"] as Map`：
 * Paper 26.3 的 `CraftItemStack.serialize()` 把每个组件写成 **SNBT 字符串**
 * （`lambda$serialize$2` 里 `Tag.toString()` 后 `Map.put`，已验字节码），
 * 转 Map 恒为 null，于是放置、预览、曲柄吸附全部在第一步就 return 了。
 *
 * 现行口径：
 * 1. CE 公开 API `CraftEngineItems.getCustomItemId`（与 CE 自己判定物品用的是同一个工厂方法
 *    `BukkitItemFactory.customIdFromMinecraft`，读的就是 custom_data 里的 `craftengine:id`）；
 * 2. API 不可用时退回解析 SNBT 字符串（[parseSnbt]）。
 *
 * @author linmumua
 */
object CeItemId {

    /** 只认 `create` 命名空间；不是 CE 物品或不是 create 的返回 null。 */
    fun of(item: ItemStack?): String? {
        if (item == null || item.type == Material.AIR || item.amount <= 0) return null
        runCatching {
            val key = net.momirealms.craftengine.bukkit.api.CraftEngineItems.getCustomItemId(item)
            if (key != null) return if (key.namespace() == NAMESPACE) key.value().takeIf { it.isNotBlank() } else null
        }
        runCatching {
            val components = item.serialize()["components"] as? Map<*, *> ?: return@runCatching
            val raw = components["minecraft:custom_data"] ?: return@runCatching
            parseSnbt(raw.toString())?.let { return it }
        }
        return null
    }

    /**
     * 从 custom_data 的 SNBT（或旧版 Map 的 toString）里取 `craftengine:id`，只认 `create:`。
     *
     * 兼容两种引号：`"craftengine:id":"create:cogwheel"` 与 `'craftengine:id':'create:cogwheel'`，
     * 以及 Map.toString 的 `craftengine:id=create:cogwheel`。
     */
    fun parseSnbt(text: String): String? {
        val m = PATTERN.find(text) ?: return null
        val full = m.groupValues[1]
        val parts = full.split(":", limit = 2)
        if (parts.size != 2 || parts[0] != NAMESPACE || parts[1].isBlank()) return null
        return parts[1]
    }

    private const val NAMESPACE = "create"

    private val PATTERN = Regex("""["']?craftengine:id["']?\s*[:=]\s*["']?([a-z0-9_.\-]+:[a-z0-9_./\-]+)""")
}
