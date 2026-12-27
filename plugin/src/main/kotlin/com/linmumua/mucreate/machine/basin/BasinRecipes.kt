package com.linmumua.mucreate.machine.basin

import com.linmumua.mucreate.machine.heat.HeatCondition
import com.linmumua.mucreate.machine.heat.HeatLevel

/**
 * 工作盆配方表：搅拌（mechanical_mixer）与压缩（mechanical_press）。
 *
 * ## 来源与收录口径
 *
 * 逐条核对 create-1.21.1-6.0.10.jar 的 `data/create/recipe/mixing/<name>.json`（11 条）与
 * `data/create/recipe/compacting/<name>.json`（7 条），只收录**输入输出全是原版物品或资源包已有 CE 物品**、
 * 且**不涉及流体**的配方（本项目没有流体系统）。未收录的条目与原因见 [SKIPPED]，
 * 单测会对照 jar 校验「收录 + 跳过 = jar 全部」。
 *
 * 物品 id 统一写成带命名空间的字符串（`minecraft:ice` / `create:cinder_flour`），
 * 标签展开成候选列表；匹配时一个原料只消耗 1 个，重复原料就写重复条目（同 Create JSON）。
 *
 * 纯数据 + 纯函数，不碰 Bukkit。
 *
 * @author linmumua
 */
object BasinRecipes {

    enum class Kind { MIXING, COMPACTING }

    /** 一个原料槽：[options] 中任一物品 1 个。 */
    data class Ingredient(val options: List<String>) {
        init {
            require(options.isNotEmpty()) { "原料候选不能为空" }
        }
    }

    data class Output(val id: String, val count: Int = 1) {
        init {
            require(count >= 1) { "产物个数必须 ≥ 1：$id" }
        }
    }

    data class Recipe(
        /** 与 jar 内 JSON 路径对应：`create:<kind>/<name>`。 */
        val id: String,
        val kind: Kind,
        val ingredients: List<Ingredient>,
        val outputs: List<Output>,
        val heat: HeatCondition = HeatCondition.NONE,
        /** 基准时长（tick），按转速缩放，口径同 `ProcessingSpeed.durationTicks`。 */
        val durationTicks: Int,
    )

    /** 一次匹配结果：命中的配方 + 要从盆里扣掉的物品与数量。 */
    data class Match(val recipe: Recipe, val consume: Map<String, Int>)

    /** 搅拌基准时长：与 `ProcessingRecipes.MIXING` 同档。 */
    const val MIXING_TICKS = 100

    /** 压缩基准时长：与 `ProcessingRecipes.PRESSING` 同档（压一下就完）。 */
    const val COMPACTING_TICKS = 30

    /** `c:eggs`：1.21.5 起原版多了蓝蛋 / 棕蛋，一并收下。 */
    private val EGGS = listOf("minecraft:egg", "minecraft:blue_egg", "minecraft:brown_egg")

    private fun item(id: String) = Ingredient(listOf(id))

    val RECIPES: List<Recipe> = listOf(
        // mixing/andesite_alloy.json：andesite + c:nuggets/iron(=iron_nugget) 1+1 → create:andesite_alloy
        // （机器合成树的根：机壳 ← 安山合金 ← 此配方；原版无流体，忠实照搬）
        Recipe(
            "create:mixing/andesite_alloy", Kind.MIXING,
            listOf(item("minecraft:andesite"), item("minecraft:iron_nugget")),
            listOf(Output("create:andesite_alloy")),
            durationTicks = MIXING_TICKS,
        ),
        // compacting/blaze_cake.json：c:eggs + sugar + create:cinder_flour → create:blaze_cake_base
        Recipe(
            "create:compacting/blaze_cake", Kind.COMPACTING,
            listOf(Ingredient(EGGS), item("minecraft:sugar"), item("create:cinder_flour")),
            listOf(Output("create:blaze_cake_base")),
            durationTicks = COMPACTING_TICKS,
        ),
        // compacting/ice.json：9 × snow_block → ice
        Recipe(
            "create:compacting/ice", Kind.COMPACTING,
            List(9) { item("minecraft:snow_block") },
            listOf(Output("minecraft:ice")),
            durationTicks = COMPACTING_TICKS,
        ),
    )

    /** jar 内未收录的配方 → 原因。 */
    val SKIPPED: Map<String, String> = mapOf(
        // 安山合金另一条：需要锌（zinc_nugget）。锌矿是 CE 方块/CE 物品、本表按 id 匹配但锌无来源，见缺口报告
        "create:mixing/andesite_alloy_from_zinc" to "需要锌（锌矿无世界来源/CE 方块处理，见缺口）",
        "create:mixing/brass_ingot" to "原料 c:ingots/zinc 无来源（锌链缺口），且需加热",
        "create:mixing/cardboard_pulp" to "需要流体（水）",
        "create:mixing/chocolate" to "需要流体（牛奶），产物是流体",
        "create:mixing/chocolate_melting" to "产物是流体（巧克力）",
        "create:mixing/dough_by_mixing" to "需要流体（水）",
        "create:mixing/honey" to "产物是流体（蜂蜜）",
        "create:mixing/lava_from_cobble" to "产物是流体（熔岩）",
        "create:mixing/mud_by_mixing" to "需要流体（水）",
        "create:mixing/tea" to "需要流体（水、牛奶），产物是流体",
        "create:compacting/andesite_from_flint" to "需要流体（熔岩）",
        "create:compacting/chocolate" to "原料是流体（巧克力）",
        "create:compacting/diorite_from_flint" to "需要流体（熔岩）",
        "create:compacting/granite_from_flint" to "需要流体（熔岩）",
        "create:compacting/honey" to "原料是流体（蜂蜜）",
    )

    /**
     * [available]（物品 id → 盆里的个数）能否凑齐 [recipe] 的全部原料。
     *
     * 逐个原料按候选顺序贪心取：本表里的标签互不重叠，贪心即最优。
     * 必须全部凑齐才算匹配，半份原料不开工（理由同 `ProcessingRecipes.mixing`）。
     *
     * @return 要扣掉的物品与数量；凑不齐返回 null
     */
    fun match(recipe: Recipe, available: Map<String, Int>): Map<String, Int>? {
        val left = HashMap(available)
        val consume = LinkedHashMap<String, Int>()
        for (ingredient in recipe.ingredients) {
            val pick = ingredient.options.firstOrNull { (left[it] ?: 0) > 0 } ?: return null
            left[pick] = left.getValue(pick) - 1
            consume[pick] = (consume[pick] ?: 0) + 1
        }
        return consume
    }

    /**
     * 按 [kind] 在 [recipes] 里找第一条「加热满足 + 原料齐备」的配方。
     *
     * 加热不够的配方直接跳过（不是"降速"）：Create 里没加热时 heated 配方根本不会开始。
     */
    fun find(
        kind: Kind,
        available: Map<String, Int>,
        heat: HeatLevel,
        recipes: List<Recipe> = RECIPES,
    ): Match? {
        for (recipe in recipes) {
            if (recipe.kind != kind) continue
            if (!recipe.heat.test(heat)) continue
            val consume = match(recipe, available) ?: continue
            return Match(recipe, consume)
        }
        return null
    }
}
