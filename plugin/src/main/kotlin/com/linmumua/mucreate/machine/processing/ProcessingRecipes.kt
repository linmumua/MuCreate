package com.linmumua.mucreate.machine.processing

import org.bukkit.Material

/**
 * 加工类机器的配方表（代码内常量，唯一来源）。
 *
 * 为什么写死在代码里而不读配置：本批四台机器（粉碎轮 / 石磨 / 辊压机 / 搅拌器）
 * 的配方是「机器能不能用」的一部分，不是服主调参项。配方一旦可配，
 * 任何一条写错都会让机器静默不工作，排查成本远高于改一行常量。
 * 真要外置配置，应当在这张表之上加一层覆盖，而不是把表搬走。
 *
 * 产物口径：粉碎轮 / 石磨照搬 Create 6.0.10 原配方（Create 物品走 CE，见 [Output.ce]）；
 * 辊压机 / 搅拌器仍是原版近似（见各表注释）。
 *
 * 纯数据 + 纯函数，不碰世界也不碰调度，便于单测。
 *
 * @author linmumua
 */
object ProcessingRecipes {

    /**
     * 一份产物。
     *
     * @param material 产出物品（CE 产物时为底材，见 [ceId]）
     * @param amount   个数（恒 ≥ 1）
     * @param chance   出现概率 (0,1]，即 Create 配方的 `chance` 字段；每条独立判定。
     */
    data class Output(
        val material: Material,
        val amount: Int = 1,
        val chance: Double = 1.0,
        /**
         * CE 物品 id（`create:<ceId>` 去掉命名空间）。非 null 时产出 CE 物品，
         * [material] 只是 CE 物品的底材（`paper`），不参与产出；
         * 取不到 CE 物品时该份产物跳过，不拿底材冒充。
         */
        val ceId: String? = null,
    ) {
        init {
            require(amount >= 1) { "产物个数必须 ≥ 1：$material x$amount" }
            require(chance > 0.0 && chance <= 1.0) { "产物概率必须落在 (0,1]：$material $chance" }
            require(ceId == null || ceId.isNotBlank()) { "CE 产物 id 不能为空白" }
        }

        /** 同一种产物（同 CE id，或同原版 Material）——用于合并与自产自销判定。 */
        fun sameItemAs(other: Output): Boolean =
            if (ceId != null || other.ceId != null) ceId == other.ceId else material == other.material

        companion object {
            /** CE 物品的底材，与 `items/processing_products.yml` 里的 `material: paper` 一致。 */
            val CE_BASE: Material = Material.PAPER

            /** Create 物品产物（走 CraftEngine 的 `create:<id>`）。 */
            fun ce(id: String, amount: Int = 1, chance: Double = 1.0): Output =
                Output(CE_BASE, amount, chance, id)
        }
    }

    /**
     * 按 Create 口径摇一次产物：每条 [Output] 独立判定 `random() < chance`，
     * 命中的条目按"同一种物品"合并个数后返回（合并后的 chance 恒为 1）。
     *
     * 合并的理由：Create 的配方常把"保底一份 + 概率再一份"写成两条同物品产物，
     * 不合并的话石磨产物槽会把它们当两次投放，堆叠判断也更容易出错。
     *
     * 纯函数：[random] 由调用方注入（驱动层传 `Math::random`，单测传固定序列）。
     */
    fun roll(outputs: List<Output>, random: () -> Double): List<Output> {
        val merged = ArrayList<Output>(outputs.size)
        outputs.forEach { output ->
            if (output.chance < 1.0 && random() >= output.chance) return@forEach
            val index = merged.indexOfFirst { it.sameItemAs(output) }
            if (index < 0) {
                merged += output.copy(chance = 1.0)
            } else {
                merged[index] = merged[index].copy(amount = merged[index].amount + output.amount)
            }
        }
        return merged
    }

    /** 一条配方单次处理的期望产出个数（按物品分组，供单测核对概率口径）。 */
    fun expectedAmount(recipe: Recipe, sample: Output): Double =
        recipe.outputs.filter { it.sameItemAs(sample) }.sumOf { it.amount * it.chance }

    /**
     * 检查"保底产物"（`chance == 1`）是否都能构建成功。
     *
     * 业务原因：`chance == 1` 的产物恒产出，是配方的保底。若它构建失败
     * （例如 CE 物品 id 写错、资源包没装、`create:<id>` 取不到），机器会产出空 ——
     * **绝不能因此扣掉输入**，否则玩家的东西就凭空消失了。所以驱动层必须在扣料前
     * 先用本函数判定：只要有一个保底产物构建失败，就"不扣料、不产出"。
     *
     * `chance < 1` 的产物构建失败等同于"这次没摇中"，不算错误，不在此列（它们本就可能不出）。
     *
     * 纯函数：[canBuild] 由调用方注入（驱动层传 `{ toStack(it) != null }`，单测传固定集合）。
     *
     * @return 构建失败的保底产物标识（CE id，或原版 Material 名）；空表示全部可构建
     */
    fun missingGuaranteed(outputs: List<Output>, canBuild: (Output) -> Boolean): List<String> =
        outputs.filter { it.chance >= 1.0 && !canBuild(it) }
            .map { it.ceId ?: it.material.name }

    /**
     * 单输入配方（粉碎轮 / 石磨 / 辊压机都是单输入）。
     *
     * @param durationTicks 基准处理时长（tick）。实际时长随转速缩放，见 [ProcessingSpeed]。
     */
    data class Recipe(
        val input: Material,
        val outputs: List<Output>,
        val durationTicks: Int,
    ) {
        init {
            require(outputs.isNotEmpty()) { "配方必须有产物：$input" }
            require(durationTicks >= 1) { "基准时长必须 ≥ 1 tick：$input" }
        }
    }

    /**
     * 多输入配方（搅拌器）。
     *
     * @param inputs 每种输入所需个数；匹配时**必须全部齐备**才消耗。
     */
    data class MixingRecipe(
        val inputs: Map<Material, Int>,
        val outputs: List<Output>,
        val durationTicks: Int,
    ) {
        init {
            require(inputs.isNotEmpty()) { "混合配方必须有输入" }
            require(inputs.values.all { it >= 1 }) { "混合配方每种输入个数必须 ≥ 1" }
            require(outputs.isNotEmpty()) { "混合配方必须有产物" }
            require(durationTicks >= 1) { "基准时长必须 ≥ 1 tick" }
        }
    }

    // ================================================================ 粉碎轮
    /**
     * 粉碎轮：逐条照搬 Create 6.0.10 `data/create/recipe/crushing/ 下的 json`。
     *
     * - 产物 / 个数 / `chance` / `processing_time` 与上游一致；
     * - Create 物品（碎矿、经验颗粒、粒、粉）走 [Output.ce]，对应
     *   `craftengine/create/configuration/items/processing_products.yml`；
     * - tag 输入已展开为原版 Material（`#minecraft:wool` → 16 色羊毛，
     *   `#c:raw_materials/x` → `raw_x`，`#c:storage_blocks/raw_x` → `raw_x_block`，
     *   `#create:stone_types/…` 只保留其中的原版方块）；
     * - 输入为 Create 方块（锌矿、岩石变种等）或需外部模组的条目未移植——
     *   本表键是 [Material]，CE 方块没有独立 Material。
     *
     * 本段由脚本从 jar 读出后生成（行尾注释为上游文件名），改动请对照上游 JSON。
     */
    val CRUSHING: Map<Material, Recipe> = buildTable(
        Recipe(Material.AMETHYST_BLOCK, listOf(Output(Material.AMETHYST_SHARD, 3), Output(Material.AMETHYST_SHARD, 1, 0.5)), 150),  // amethyst_block
        Recipe(Material.AMETHYST_CLUSTER, listOf(Output(Material.AMETHYST_SHARD, 7), Output(Material.AMETHYST_SHARD, 1, 0.5)), 150),  // amethyst_cluster
        Recipe(Material.BLAZE_ROD, listOf(Output(Material.BLAZE_POWDER, 3), Output(Material.BLAZE_POWDER, 3, 0.25)), 100),  // blaze_rod
        Recipe(Material.COAL_ORE, listOf(Output(Material.COAL), Output(Material.COAL, 1, 0.75), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLESTONE, 1, 0.125)), 150),  // coal_ore
        Recipe(Material.COPPER_ORE, listOf(Output.ce("crushed_raw_copper", 5), Output.ce("crushed_raw_copper", 1, 0.25), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLESTONE, 1, 0.125)), 250),  // copper_ore
        Recipe(Material.DEEPSLATE_COAL_ORE, listOf(Output(Material.COAL, 2), Output(Material.COAL, 1, 0.25), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLED_DEEPSLATE, 1, 0.125)), 300),  // deepslate_coal_ore
        Recipe(Material.DEEPSLATE_COPPER_ORE, listOf(Output.ce("crushed_raw_copper", 7), Output.ce("crushed_raw_copper", 1, 0.25), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLED_DEEPSLATE, 1, 0.125)), 350),  // deepslate_copper_ore
        Recipe(Material.DEEPSLATE_DIAMOND_ORE, listOf(Output(Material.DIAMOND, 2), Output(Material.DIAMOND, 1, 0.25), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLED_DEEPSLATE, 1, 0.125)), 450),  // deepslate_diamond_ore
        Recipe(Material.DEEPSLATE_EMERALD_ORE, listOf(Output(Material.EMERALD, 2), Output(Material.EMERALD, 1, 0.25), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLED_DEEPSLATE, 1, 0.125)), 450),  // deepslate_emerald_ore
        Recipe(Material.DEEPSLATE_GOLD_ORE, listOf(Output.ce("crushed_raw_gold", 2), Output.ce("crushed_raw_gold", 1, 0.25), Output.ce("experience_nugget", 2, 0.75), Output(Material.COBBLED_DEEPSLATE, 1, 0.125)), 350),  // deepslate_gold_ore
        Recipe(Material.DEEPSLATE_IRON_ORE, listOf(Output.ce("crushed_raw_iron", 2), Output.ce("crushed_raw_iron", 1, 0.25), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLED_DEEPSLATE, 1, 0.125)), 350),  // deepslate_iron_ore
        Recipe(Material.DEEPSLATE_LAPIS_ORE, listOf(Output(Material.LAPIS_LAZULI, 12), Output(Material.LAPIS_LAZULI, 1, 0.5), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLED_DEEPSLATE, 1, 0.125)), 350),  // deepslate_lapis_ore
        Recipe(Material.DEEPSLATE_REDSTONE_ORE, listOf(Output(Material.REDSTONE, 7), Output(Material.REDSTONE, 1, 0.5), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLED_DEEPSLATE, 1, 0.125)), 350),  // deepslate_redstone_ore
        Recipe(Material.DIAMOND_HORSE_ARMOR, listOf(Output(Material.DIAMOND), Output(Material.LEATHER, 2, 0.5), Output(Material.DIAMOND, 3, 0.1), Output(Material.STRING, 2, 0.25)), 200),  // diamond_horse_armor
        Recipe(Material.DIAMOND_ORE, listOf(Output(Material.DIAMOND), Output(Material.DIAMOND, 1, 0.75), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLESTONE, 1, 0.125)), 350),  // diamond_ore
        Recipe(Material.DIORITE, listOf(Output(Material.QUARTZ, 1, 0.25)), 350),  // diorite
        Recipe(Material.EMERALD_ORE, listOf(Output(Material.EMERALD), Output(Material.EMERALD, 1, 0.75), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLESTONE, 1, 0.125)), 350),  // emerald_ore
        Recipe(Material.GILDED_BLACKSTONE, listOf(Output(Material.GOLD_NUGGET, 18), Output.ce("experience_nugget", 1, 0.75), Output(Material.BLACKSTONE, 1, 0.125)), 400),  // gilded_blackstone
        Recipe(Material.GLOWSTONE, listOf(Output(Material.GLOWSTONE_DUST, 3), Output(Material.GLOWSTONE_DUST, 1, 0.5)), 150),  // glowstone
        Recipe(Material.GOLD_ORE, listOf(Output.ce("crushed_raw_gold"), Output.ce("crushed_raw_gold", 1, 0.75), Output.ce("experience_nugget", 2, 0.75), Output(Material.COBBLESTONE, 1, 0.125)), 250),  // gold_ore
        Recipe(Material.GOLDEN_HORSE_ARMOR, listOf(Output(Material.GOLD_INGOT, 2), Output(Material.LEATHER, 2, 0.5), Output(Material.GOLD_INGOT, 2, 0.5), Output(Material.STRING, 2, 0.25), Output(Material.GOLD_NUGGET, 8, 0.25)), 200),  // golden_horse_armor
        Recipe(Material.GRAVEL, listOf(Output(Material.SAND), Output(Material.FLINT, 1, 0.1), Output(Material.CLAY_BALL, 1, 0.05)), 250),  // gravel
        Recipe(Material.IRON_HORSE_ARMOR, listOf(Output(Material.IRON_INGOT, 2), Output(Material.LEATHER, 1, 0.5), Output(Material.IRON_INGOT, 1, 0.5), Output(Material.STRING, 2, 0.25), Output(Material.IRON_NUGGET, 4, 0.25)), 200),  // iron_horse_armor
        Recipe(Material.IRON_ORE, listOf(Output.ce("crushed_raw_iron"), Output.ce("crushed_raw_iron", 1, 0.75), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLESTONE, 1, 0.125)), 250),  // iron_ore
        Recipe(Material.LAPIS_ORE, listOf(Output(Material.LAPIS_LAZULI, 10), Output(Material.LAPIS_LAZULI, 1, 0.5), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLESTONE, 1, 0.125)), 250),  // lapis_ore
        Recipe(Material.LEATHER_HORSE_ARMOR, listOf(Output(Material.LEATHER, 2), Output(Material.LEATHER, 2, 0.5)), 200),  // leather_horse_armor
        Recipe(Material.NETHER_GOLD_ORE, listOf(Output(Material.GOLD_NUGGET, 18), Output.ce("experience_nugget", 1, 0.75), Output(Material.NETHERRACK, 1, 0.125)), 350),  // nether_gold_ore
        Recipe(Material.NETHER_QUARTZ_ORE, listOf(Output(Material.QUARTZ, 2), Output(Material.QUARTZ, 1, 0.25), Output.ce("experience_nugget", 1, 0.75), Output(Material.NETHERRACK, 1, 0.125)), 350),  // nether_quartz_ore
        Recipe(Material.NETHER_WART_BLOCK, listOf(Output(Material.NETHER_WART, 1, 0.25)), 150),  // nether_wart_block
        Recipe(Material.NETHERRACK, listOf(Output.ce("cinder_flour"), Output.ce("cinder_flour", 1, 0.5)), 250),  // netherrack
        Recipe(Material.OBSIDIAN, listOf(Output.ce("powdered_obsidian"), Output(Material.OBSIDIAN, 1, 0.75)), 500),  // obsidian
        Recipe(Material.PRISMARINE_CRYSTALS, listOf(Output(Material.QUARTZ), Output(Material.QUARTZ, 2, 0.5), Output(Material.GLOWSTONE_DUST, 2, 0.1)), 150),  // prismarine_crystals
        Recipe(Material.RAW_COPPER, listOf(Output.ce("crushed_raw_copper"), Output.ce("experience_nugget", 1, 0.75)), 400),  // raw_copper
        Recipe(Material.RAW_COPPER_BLOCK, listOf(Output.ce("crushed_raw_copper", 9), Output.ce("experience_nugget", 9, 0.75)), 400),  // raw_copper_block
        Recipe(Material.RAW_GOLD, listOf(Output.ce("crushed_raw_gold"), Output.ce("experience_nugget", 2, 0.75)), 400),  // raw_gold
        Recipe(Material.RAW_GOLD_BLOCK, listOf(Output.ce("crushed_raw_gold", 9), Output.ce("experience_nugget", 18, 0.75)), 400),  // raw_gold_block
        Recipe(Material.RAW_IRON, listOf(Output.ce("crushed_raw_iron"), Output.ce("experience_nugget", 1, 0.75)), 400),  // raw_iron
        Recipe(Material.RAW_IRON_BLOCK, listOf(Output.ce("crushed_raw_iron", 9), Output.ce("experience_nugget", 9, 0.75)), 400),  // raw_iron_block
        Recipe(Material.REDSTONE_ORE, listOf(Output(Material.REDSTONE, 6), Output(Material.REDSTONE, 1, 0.5), Output.ce("experience_nugget", 1, 0.75), Output(Material.COBBLESTONE, 1, 0.125)), 250),  // redstone_ore
        Recipe(Material.TUFF, listOf(Output(Material.FLINT, 1, 0.25), Output(Material.GOLD_NUGGET, 1, 0.1), Output.ce("copper_nugget", 1, 0.1), Output.ce("zinc_nugget", 1, 0.1), Output(Material.IRON_NUGGET, 1, 0.1)), 350),  // tuff
        Recipe(Material.WHITE_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.ORANGE_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.MAGENTA_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.LIGHT_BLUE_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.YELLOW_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.LIME_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.PINK_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.GRAY_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.LIGHT_GRAY_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.CYAN_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.PURPLE_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.BLUE_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.BROWN_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.GREEN_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.RED_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
        Recipe(Material.BLACK_WOOL, listOf(Output(Material.STRING, 2), Output(Material.STRING, 1, 0.5)), 100),  // wool
    )

    // ================================================================ 石磨
    /**
     * 石磨：逐条照搬 Create 6.0.10 `data/create/recipe/milling/ 下的 json`，口径同 [CRUSHING]。
     */
    val MILLING: Map<Material, Recipe> = buildTable(
        Recipe(Material.ALLIUM, listOf(Output(Material.MAGENTA_DYE, 2), Output(Material.PURPLE_DYE, 2, 0.1), Output(Material.PINK_DYE, 1, 0.1)), 50),  // allium
        Recipe(Material.ANDESITE, listOf(Output(Material.COBBLESTONE)), 200),  // andesite
        Recipe(Material.AZURE_BLUET, listOf(Output(Material.LIGHT_GRAY_DYE, 2), Output(Material.WHITE_DYE, 2, 0.1)), 50),  // azure_bluet
        Recipe(Material.BEETROOT, listOf(Output(Material.RED_DYE, 2), Output(Material.BEETROOT_SEEDS, 1, 0.1)), 70),  // beetroot
        Recipe(Material.BLUE_ORCHID, listOf(Output(Material.LIGHT_BLUE_DYE, 2), Output(Material.LIGHT_GRAY_DYE, 1, 0.05)), 50),  // blue_orchid
        Recipe(Material.BONE, listOf(Output(Material.BONE_MEAL, 3), Output(Material.WHITE_DYE, 1, 0.25), Output(Material.BONE_MEAL, 3, 0.25)), 100),  // bone
        Recipe(Material.BONE_MEAL, listOf(Output(Material.WHITE_DYE, 2), Output(Material.LIGHT_GRAY_DYE, 1, 0.1)), 70),  // bone_meal
        Recipe(Material.CACTUS, listOf(Output(Material.GREEN_DYE, 2), Output(Material.GREEN_DYE, 1, 0.1)), 50),  // cactus
        Recipe(Material.CALCITE, listOf(Output(Material.BONE_MEAL, 1, 0.75)), 250),  // calcite
        Recipe(Material.CHARCOAL, listOf(Output(Material.BLACK_DYE), Output(Material.GRAY_DYE, 2, 0.1)), 100),  // charcoal
        Recipe(Material.CLAY, listOf(Output(Material.CLAY_BALL, 4)), 50),  // clay
        Recipe(Material.COAL, listOf(Output(Material.BLACK_DYE, 2), Output(Material.GRAY_DYE, 1, 0.1)), 100),  // coal
        Recipe(Material.COBBLESTONE, listOf(Output(Material.GRAVEL)), 250),  // cobblestone
        Recipe(Material.COCOA_BEANS, listOf(Output(Material.BROWN_DYE, 2), Output(Material.BROWN_DYE, 1, 0.1)), 70),  // cocoa_beans
        Recipe(Material.CORNFLOWER, listOf(Output(Material.BLUE_DYE, 2)), 50),  // cornflower
        Recipe(Material.DANDELION, listOf(Output(Material.YELLOW_DYE, 2), Output(Material.YELLOW_DYE, 1, 0.05)), 50),  // dandelion
        Recipe(Material.DRIPSTONE_BLOCK, listOf(Output(Material.CLAY_BALL)), 250),  // dripstone_block
        Recipe(Material.FERN, listOf(Output(Material.GREEN_DYE), Output(Material.WHEAT_SEEDS, 1, 0.1)), 50),  // fern
        Recipe(Material.GRANITE, listOf(Output(Material.RED_SAND)), 200),  // granite
        Recipe(Material.GRAVEL, listOf(Output(Material.FLINT)), 250),  // gravel
        Recipe(Material.INK_SAC, listOf(Output(Material.BLACK_DYE, 2), Output(Material.GRAY_DYE, 1, 0.1)), 100),  // ink_sac
        Recipe(Material.LAPIS_LAZULI, listOf(Output(Material.BLUE_DYE, 2), Output(Material.BLUE_DYE, 1, 0.1)), 100),  // lapis_lazuli
        Recipe(Material.LARGE_FERN, listOf(Output(Material.GREEN_DYE, 2), Output(Material.GREEN_DYE, 1, 0.5), Output(Material.WHEAT_SEEDS, 1, 0.1)), 50),  // large_fern
        Recipe(Material.LILAC, listOf(Output(Material.MAGENTA_DYE, 3), Output(Material.MAGENTA_DYE, 1, 0.25), Output(Material.PURPLE_DYE, 1, 0.25)), 100),  // lilac
        Recipe(Material.LILY_OF_THE_VALLEY, listOf(Output(Material.WHITE_DYE, 2), Output(Material.LIME_DYE, 1, 0.1), Output(Material.WHITE_DYE, 1, 0.1)), 50),  // lily_of_the_valley
        Recipe(Material.ORANGE_TULIP, listOf(Output(Material.ORANGE_DYE, 2), Output(Material.LIME_DYE, 1, 0.1)), 50),  // orange_tulip
        Recipe(Material.OXEYE_DAISY, listOf(Output(Material.LIGHT_GRAY_DYE, 2), Output(Material.WHITE_DYE, 1, 0.2), Output(Material.YELLOW_DYE, 1, 0.05)), 50),  // oxeye_daisy
        Recipe(Material.PEONY, listOf(Output(Material.PINK_DYE, 3), Output(Material.MAGENTA_DYE, 1, 0.25), Output(Material.PINK_DYE, 1, 0.25)), 100),  // peony
        Recipe(Material.PINK_PETALS, listOf(Output(Material.PINK_DYE, 2), Output(Material.LIME_DYE, 1, 0.1)), 50),  // pink_petals
        Recipe(Material.PINK_TULIP, listOf(Output(Material.PINK_DYE, 2), Output(Material.LIME_DYE, 1, 0.1)), 50),  // pink_tulip
        Recipe(Material.PITCHER_PLANT, listOf(Output(Material.CYAN_DYE, 4), Output(Material.PURPLE_DYE, 1, 0.1)), 50),  // pitcher_plant
        Recipe(Material.POPPY, listOf(Output(Material.RED_DYE, 2), Output(Material.GREEN_DYE, 1, 0.05)), 50),  // poppy
        Recipe(Material.RED_TULIP, listOf(Output(Material.RED_DYE, 2), Output(Material.LIME_DYE, 1, 0.1)), 50),  // red_tulip
        Recipe(Material.ROSE_BUSH, listOf(Output(Material.RED_DYE, 3), Output(Material.GREEN_DYE, 2, 0.05), Output(Material.RED_DYE, 2, 0.25)), 50),  // rose_bush
        Recipe(Material.SADDLE, listOf(Output(Material.LEATHER, 2), Output(Material.LEATHER, 2, 0.5)), 200),  // saddle
        Recipe(Material.SANDSTONE, listOf(Output(Material.SAND)), 150),  // sandstone
        Recipe(Material.SEA_PICKLE, listOf(Output(Material.LIME_DYE, 2), Output(Material.GREEN_DYE, 1, 0.1)), 50),  // sea_pickle
        Recipe(Material.SHORT_GRASS, listOf(Output(Material.WHEAT_SEEDS, 1, 0.25)), 50),  // short_grass
        Recipe(Material.SUGAR_CANE, listOf(Output(Material.SUGAR, 2), Output(Material.SUGAR, 1, 0.1)), 50),  // sugar_cane
        Recipe(Material.SUNFLOWER, listOf(Output(Material.YELLOW_DYE, 3), Output(Material.ORANGE_DYE, 1, 0.25), Output(Material.YELLOW_DYE, 1, 0.25)), 100),  // sunflower
        Recipe(Material.TALL_GRASS, listOf(Output(Material.WHEAT_SEEDS, 1, 0.5)), 100),  // tall_grass
        Recipe(Material.TERRACOTTA, listOf(Output(Material.RED_SAND)), 200),  // terracotta
        Recipe(Material.TORCHFLOWER, listOf(Output(Material.ORANGE_DYE, 2), Output(Material.GREEN_DYE, 1, 0.1)), 50),  // torchflower
        Recipe(Material.WHEAT, listOf(Output.ce("wheat_flour"), Output.ce("wheat_flour", 2, 0.25), Output(Material.WHEAT_SEEDS, 1, 0.25)), 150),  // wheat
        Recipe(Material.WHITE_TULIP, listOf(Output(Material.WHITE_DYE, 2), Output(Material.LIME_DYE, 1, 0.1)), 50),  // white_tulip
        Recipe(Material.WITHER_ROSE, listOf(Output(Material.BLACK_DYE, 2), Output(Material.BLACK_DYE, 1, 0.1)), 50),  // wither_rose
        Recipe(Material.WHITE_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.ORANGE_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.MAGENTA_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.LIGHT_BLUE_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.YELLOW_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.LIME_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.PINK_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.GRAY_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.LIGHT_GRAY_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.CYAN_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.PURPLE_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.BLUE_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.BROWN_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.GREEN_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.RED_WOOL, listOf(Output(Material.STRING)), 100),  // wool
        Recipe(Material.BLACK_WOOL, listOf(Output(Material.STRING)), 100),  // wool
    )

    // ================================================================ 辊压机
    /**
     * 辊压机：锭 → 板（金属板材）。
     *
     * 逐条照搬 Create 6.0.10 `data/create/recipe/pressing/`：
     * - `iron_ingot`（`c:ingots/iron`）→ `create:iron_sheet`；
     * - `copper_ingot`（`c:ingots/copper`）→ `create:copper_sheet`。
     *
     * 板材产物走 [Output.ce]（`create:iron_sheet` / `create:copper_sheet`，物品定义见
     * `items/intermediates.yml`）。锭是原版 Material，故按 Material 建表即可。
     *
     * **未收 brass_sheet**：`c:ingots/brass` 对应 `create:brass_ingot` 是 CE 物品（底材 paper），
     * 本表按 Bukkit `Material` 匹配，无法把它与其它 paper 底材物品区分——需要「按 CE 物品 id
     * 匹配」的输入机制才能忠实压黄铜板，见缺口报告。
     *
     * 基准时长 30 tick：Create 辊压机是全机器里最快的一档（压一下就完）。
     */
    val PRESSING: Map<Material, Recipe> = buildTable(
        Recipe(Material.IRON_INGOT, listOf(Output.ce("iron_sheet")), 30),
        Recipe(Material.COPPER_INGOT, listOf(Output.ce("copper_sheet")), 30),
        // 金板 golden_sheet 本包无此物品（贴图缺失），暂保留近似占位（待补 golden_sheet 后改 Output.ce）
        Recipe(Material.GOLD_INGOT, listOf(Output(Material.LIGHT_WEIGHTED_PRESSURE_PLATE)), 30),
        // Create: 辊压机压砾石/沙做路面；原版无对应方块，取"压实"近似
        Recipe(Material.CLAY_BALL, listOf(Output(Material.BRICK)), 30),
        Recipe(Material.WHEAT, listOf(Output(Material.BREAD)), 30),
    )

    // ================================================================ 搅拌器
    /**
     * 搅拌器：多输入合成（无工作盆时对下方容器 / 掉落物的退化路径）。
     *
     * Create 的搅拌几乎都要流体（水、熔岩、糖浆），本项目没有流体系统，只保留**纯固体**配方。
     * 其中 **安山合金**逐字照搬 `data/create/recipe/mixing/andesite_alloy.json`：
     * `minecraft:andesite` + `c:nuggets/iron`（= `minecraft:iron_nugget`）→ `create:andesite_alloy`。
     * 这是整条机器合成树的根（机床壳 → 机箱 → 机器都从它起）。
     *
     * 基准时长 100 tick：与粉碎轮同档。
     */
    val MIXING: List<MixingRecipe> = listOf(
        // Create mixing/andesite_alloy：安山岩 + 铁粒 → 安山合金（原版无流体，忠实照搬）
        MixingRecipe(
            mapOf(Material.ANDESITE to 1, Material.IRON_NUGGET to 1),
            listOf(Output.ce("andesite_alloy")),
            100,
        ),
        // Create: 搅拌器可替代工作台做"均质混合"类配方，这几条是原版合成的无序版
        MixingRecipe(mapOf(Material.GUNPOWDER to 1, Material.SAND to 1), listOf(Output(Material.TNT)), 100),
        MixingRecipe(mapOf(Material.CLAY_BALL to 4), listOf(Output(Material.CLAY)), 100),
        MixingRecipe(mapOf(Material.BLAZE_POWDER to 1, Material.ENDER_PEARL to 1), listOf(Output(Material.ENDER_EYE)), 100),
    )

    // ================================================================ 查询
    /** 粉碎轮能否处理 [material]；null 表示不能。 */
    fun crushing(material: Material): Recipe? = CRUSHING[material]

    /** 石磨能否研磨 [material]；null 表示不能。 */
    fun milling(material: Material): Recipe? = MILLING[material]

    /** 辊压机能否压制 [material]；null 表示不能。 */
    fun pressing(material: Material): Recipe? = PRESSING[material]

    /**
     * 在 [available]（物品 → 可用个数）里找第一条**全部输入齐备**的混合配方。
     *
     * 为什么要"全部齐备"才算匹配：半份输入就开工等于白吃材料 ——
     * 玩家把两种料里的一种丢进去，机器转一圈把它吃掉又产不出东西，
     * 是最难排查的那类"机器坏了"。
     *
     * @return 匹配到的配方，没有则 null
     */
    fun mixing(available: Map<Material, Int>): MixingRecipe? =
        MIXING.firstOrNull { recipe ->
            recipe.inputs.all { (material, need) -> (available[material] ?: 0) >= need }
        }

    /**
     * 按表建 Map，并在建表期就拦住重复 input。
     *
     * 重复 key 用 `associateBy` 会**静默保留最后一条**，于是"我明明加了配方却没生效"
     * 变成一个没有任何报错的谜。开服即炸比上线后猜要便宜得多。
     */
    private fun buildTable(vararg recipes: Recipe): Map<Material, Recipe> {
        val table = LinkedHashMap<Material, Recipe>(recipes.size)
        recipes.forEach { recipe ->
            val old = table.put(recipe.input, recipe)
            require(old == null) { "配方表存在重复输入：${recipe.input}" }
        }
        return table
    }
}
