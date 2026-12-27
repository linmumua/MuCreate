package com.linmumua.mucreate.hover

import com.linmumua.mucreate.gear.CeItemId
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

/**
 * 护目镜判定：只有玩家**头部装备**是工程师护目镜时才渲染悬停面板。
 *
 * ## 物品 id 的确认
 * 护目镜是 CE 物品 **`create:goggles`**（工程师护目镜，头盔槽可佩戴；定义见
 * `craftengine/create/configuration/items/equipment.yml`）。该 id 写在
 * `messages/hover.yml` 的 `goggles.item`，[GogglesRule] 对 CE 物品按 [CeItemId]
 * 取到的 path（`goggles`）比对，因此戴上 `create:goggles` 即可命中。
 *
 * ## 线程（Folia）
 * [worn] 会读玩家头盔槽，只能在**玩家所属区域线程**上调用。[HoverPanelRenderer.tick]
 * 已经由 `HoverTicker` 派发到玩家区域线程，这里沿用同一上下文，不新开线程。
 *
 * @author linmumua
 */
object GogglesGate {

    /** 玩家头部（头盔槽）是否装备了配置指定的护目镜物品。 */
    fun worn(player: Player): Boolean {
        // Folia：在玩家区域线程读头盔槽（调用方已在正确线程上下文内）；只读一次避免两次取槽
        val helmet = player.inventory.helmet
        return GogglesRule.matches(
            ceId = CeItemId.of(helmet),
            materialName = helmet?.type?.name,
            targetId = HoverText.gogglesItemId(),
        )
    }

    /** ItemStack 便捷重载（供非 Player 场景复用）。 */
    fun matches(item: ItemStack?, targetId: String = HoverText.gogglesItemId()): Boolean {
        if (item == null) return false
        return GogglesRule.matches(
            ceId = CeItemId.of(item),
            materialName = item.type.name,
            targetId = targetId,
        )
    }
}

/**
 * 护目镜匹配的**纯规则**（不碰 Bukkit，便于单测）。
 *
 * 支持两类 id：
 * - `minecraft:<path>`：比对物品 [Material] 名（`GOLDEN_HELMET` ↔ `golden_helmet`）；
 * - `<namespace>:<path>`（CE 物品，如 `create:goggles`）：比对 [CeItemId] 取到的 path。
 */
object GogglesRule {

    /**
     * @param ceId CE 物品 id 的 path 段（`create:<path>` 的 path），非 CE 物品为 null
     * @param materialName 原版物品 Material 名（如 `GOLDEN_HELMET`），空手为 null
     * @param targetId 目标护目镜 id（含命名空间，如 `create:goggles` / `minecraft:golden_helmet`）
     */
    fun matches(ceId: String?, materialName: String?, targetId: String): Boolean {
        val target = targetId.trim().lowercase()
        if (target.isEmpty()) return false
        val namespace = target.substringBefore(':', "minecraft")
        val path = target.substringAfter(':')
        if (path.isEmpty()) return false
        return if (namespace == "minecraft") {
            materialName != null && materialName.equals(path.replace('-', '_').uppercase(), ignoreCase = true)
        } else {
            ceId != null && ceId.equals(path, ignoreCase = true)
        }
    }
}

/**
 * 面板可见性决策（纯函数）：**戴护目镜**且**有可渲染内容**时才显示。
 *
 * 把「护目镜门槛」和「无参数不弹」收敛到一处，供渲染侧与单测共用：
 * - [worn] 为 false（没戴护目镜）→ 连「无参数不弹」也一并满足，永远不显示；
 * - [content] 为 null / 空（无参数件、未命中）→ 不显示。
 */
object HoverGate {

    fun visible(worn: Boolean, content: LoreContent?): Boolean =
        worn && content != null && !content.isEmpty
}
