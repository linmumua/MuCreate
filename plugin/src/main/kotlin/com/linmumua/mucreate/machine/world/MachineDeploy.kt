package com.linmumua.mucreate.machine.world

/**
 * 机械手的「物品涂抹（item application）」配方表（纯逻辑）。
 *
 * 逐条照搬 Create 6.0.10 `data/create/recipe/item_application/`：
 * - 安山机壳：`create:andesite_alloy` 涂到**去皮原木 / 去皮木头**上 → `create:andesite_casing`
 * - 铜机壳：`minecraft:copper_ingot` 涂到去皮原木 / 木头上 → `create:copper_casing`
 * - 黄铜机壳：`create:brass_ingot` 涂到去皮原木 / 木头上 → `create:brass_casing`
 *
 * 原版用 `#c:stripped_logs` / `#c:stripped_woods` 两个约定标签；Paper 上没有 `#c:` 标签，
 * 这里按方块 Material 名判定（`STRIPPED_` + `_LOG/_WOOD/_STEM/_HYPHAE`），等价覆盖原版标签内容。
 *
 * 不碰 Bukkit 运行时（材质一律按 `Material.name` 字符串），便于单测。
 *
 * @author linmumua
 */
object MachineDeploy {

    /** 一条涂抹配方：目标方块判定 + 手持物品 id + 产出的 CE 方块 id（不含 `create:` 前缀）。 */
    data class Recipe(
        val targetMatches: (blockName: String) -> Boolean,
        val heldItemId: String,
        val resultCeBlock: String,
    )

    /** 去皮原木 / 木头 / 菌柄 / 菌核（原版 c:stripped_logs ∪ c:stripped_woods 的 Material 口径）。 */
    fun isStrippedWood(blockName: String): Boolean =
        blockName.startsWith("STRIPPED_") &&
            (blockName.endsWith("_LOG") || blockName.endsWith("_WOOD") ||
                blockName.endsWith("_STEM") || blockName.endsWith("_HYPHAE"))

    val RECIPES: List<Recipe> = listOf(
        Recipe(::isStrippedWood, "create:andesite_alloy", "andesite_casing"),
        Recipe(::isStrippedWood, "minecraft:copper_ingot", "copper_casing"),
        Recipe(::isStrippedWood, "create:brass_ingot", "brass_casing"),
    )

    /**
     * 判定「机械手持 [heldCreateId]/[heldMaterialName] 涂到 [targetBlockName] 方块上」是否命中配方。
     *
     * @param targetBlockName 目标方块 `Material.name`（如 `STRIPPED_OAK_LOG`）
     * @param heldCreateId    手持物品若是 CE 物品则为 `create:<id>` 去掉命名空间（否则 null）
     * @param heldMaterialName 手持物品的 `Material.name`（如 `COPPER_INGOT` / `PAPER`）
     * @return 命中的产物 CE 方块 id（不含命名空间，如 `andesite_casing`）；不命中返回 null
     */
    fun match(targetBlockName: String, heldCreateId: String?, heldMaterialName: String): String? {
        val heldId = if (heldCreateId != null) "create:$heldCreateId" else "minecraft:" + heldMaterialName.lowercase()
        return RECIPES.firstOrNull { it.targetMatches(targetBlockName) && it.heldItemId == heldId }?.resultCeBlock
    }
}
