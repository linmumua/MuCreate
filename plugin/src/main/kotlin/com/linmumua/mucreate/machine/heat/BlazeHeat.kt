package com.linmumua.mucreate.machine.heat

/**
 * 烈焰人燃烧室的加热模型（纯数据 + 纯函数，不碰 Bukkit，便于单测）。
 *
 * 全部口径取自 Create 6.0.10 反编译（create-1.21.1-6.0.10.jar）：
 * - `BlazeBurnerBlock$HeatLevel`：NONE / SMOULDERING / FADING / KINDLED / SEETHING；
 * - `BlazeBurnerBlockEntity.getHeatLevel`：无燃料 = SMOULDERING，SPECIAL = SEETHING，
 *   NORMAL 时 `remaining / 10000 < 0.0125`（即 < 125 tick）为 FADING，否则 KINDLED；
 * - `BlazeBurnerBlockEntity.tick`：每 tick 剩余时间 -1；归零时 SPECIAL 降为 NORMAL 并补 5000 tick，
 *   NORMAL 降为 NONE；
 * - `BlazeBurnerBlockEntity.tryUpdateFuel`：低档燃料不能顶替高档；同档只有剩余 ≤ 500 时才能续；
 *   `forceOverflow`（玩家右键时为 false）才允许 NORMAL 超量续到 10000 上限；
 * - `HeatCondition.testBlazeBurner`：HEATED 要求不是 NONE/SMOULDERING，SUPERHEATED 要求 SEETHING。
 *
 * @author linmumua
 */
enum class HeatLevel {
    /** 下方没有燃烧室。 */
    NONE,

    /** 有烈焰人但没燃料：不算加热。 */
    SMOULDERING,

    /** 普通燃料快烧完（< 125 tick）：仍算加热。 */
    FADING,

    /** 普通燃料：加热。 */
    KINDLED,

    /** 特殊燃料（烈焰蛋糕）：超级加热。 */
    SEETHING,
}

/** 配方的加热需求（Create `HeatCondition`）。 */
enum class HeatCondition {
    NONE,
    HEATED,
    SUPERHEATED,
    ;

    /** 当前加热等级 [level] 能否满足本需求。 */
    fun test(level: HeatLevel): Boolean = when (this) {
        NONE -> true
        HEATED -> level != HeatLevel.NONE && level != HeatLevel.SMOULDERING
        SUPERHEATED -> level == HeatLevel.SEETHING
    }

    companion object {
        /** 配方 JSON 里的 `heat_requirement` 字段；缺省为 NONE。 */
        fun parse(raw: String?): HeatCondition = when (raw?.lowercase()) {
            null, "", "none" -> NONE
            "heated" -> HEATED
            "superheated" -> SUPERHEATED
            else -> throw IllegalArgumentException("未知 heat_requirement：$raw")
        }
    }
}

/** 燃料档位（Create `FuelType`，顺序即优先级，不可调换）。 */
enum class BurnerFuel { NONE, NORMAL, SPECIAL }

/**
 * 一台燃烧室的燃料状态。
 *
 * @param remaining 剩余燃烧时间（tick），[fuel] 为 NONE 时恒为 0
 */
data class BurnerState(val fuel: BurnerFuel, val remaining: Int) {

    fun heatLevel(): HeatLevel = when (fuel) {
        BurnerFuel.NONE -> HeatLevel.SMOULDERING
        BurnerFuel.SPECIAL -> HeatLevel.SEETHING
        BurnerFuel.NORMAL ->
            if (remaining / MAX_HEAT_CAPACITY.toDouble() < FADING_RATIO) HeatLevel.FADING else HeatLevel.KINDLED
    }

    /**
     * 经过 [ticks] tick 后的状态，等价于连续调用 [ticks] 次 Create 的 `tick()`。
     *
     * SPECIAL 烧完那一 tick 立刻转 NORMAL 补 [SPECIAL_FALLBACK_TICKS]，
     * 多出来的时间接着从这 5000 里扣。
     */
    fun advance(ticks: Long): BurnerState {
        if (ticks <= 0 || fuel == BurnerFuel.NONE) return this
        val left = remaining.toLong() - ticks
        if (left > 0) return copy(remaining = left.toInt())
        if (fuel == BurnerFuel.SPECIAL) {
            val fallback = SPECIAL_FALLBACK_TICKS + left
            return if (fallback > 0) BurnerState(BurnerFuel.NORMAL, fallback.toInt()) else EMPTY
        }
        return EMPTY
    }

    /**
     * 投入一份燃料（档位 [newFuel]、时长 [burnTime]）。
     *
     * @return 投入后的状态；null 表示原版会拒收（燃料档位更低，或同档且剩余 > 500）
     */
    fun tryInsert(newFuel: BurnerFuel, burnTime: Int, forceOverflow: Boolean = false): BurnerState? {
        if (newFuel == BurnerFuel.NONE || burnTime <= 0) return null
        if (newFuel.ordinal < fuel.ordinal) return null
        var next = burnTime
        if (newFuel == fuel) {
            next = when {
                remaining <= INSERTION_THRESHOLD -> next + remaining
                forceOverflow && newFuel == BurnerFuel.NORMAL ->
                    if (remaining < MAX_HEAT_CAPACITY) minOf(remaining + next, MAX_HEAT_CAPACITY) else remaining
                else -> return null
            }
        }
        return BurnerState(newFuel, next)
    }

    companion object {
        const val MAX_HEAT_CAPACITY = 10_000
        const val INSERTION_THRESHOLD = 500
        const val SPECIAL_FALLBACK_TICKS = 5_000
        const val FADING_RATIO = 0.0125

        val EMPTY = BurnerState(BurnerFuel.NONE, 0)
    }
}

/**
 * 燃料表：物品 id（`minecraft:coal` / `create:blaze_cake`）→ 档位 + 时长。
 *
 * - `create:blaze_cake`：Create `superheated_blaze_burner_fuels` 数据映射，SPECIAL 3200；
 * - 原版物品：Create 用 `ItemStack.getBurnTime`（熔炉燃烧时间）判 NORMAL。Paper API 不提供
 *   这个查询，所以按原版熔炉燃料表手抄（常用燃料 + 木制品通配）。表外的冷门燃料不收，
 *   右键时燃烧室不吃，不会吞物品。
 */
object BlazeFuels {

    const val BLAZE_CAKE = "create:blaze_cake"
    const val BLAZE_CAKE_TICKS = 3_200

    private val EXPLICIT: Map<String, Int> = mapOf(
        "lava_bucket" to 20_000,
        "coal_block" to 16_000,
        "dried_kelp_block" to 4_001,
        "blaze_rod" to 2_400,
        "coal" to 1_600,
        "charcoal" to 1_600,
        "bamboo_mosaic" to 300,
        "bamboo_mosaic_stairs" to 300,
        "bamboo_mosaic_slab" to 150,
        "bamboo_block" to 300,
        "stripped_bamboo_block" to 300,
        "crafting_table" to 300,
        "cartography_table" to 300,
        "fletching_table" to 300,
        "smithing_table" to 300,
        "loom" to 300,
        "bookshelf" to 300,
        "chiseled_bookshelf" to 300,
        "lectern" to 300,
        "composter" to 300,
        "chest" to 300,
        "trapped_chest" to 300,
        "barrel" to 300,
        "daylight_detector" to 300,
        "jukebox" to 300,
        "note_block" to 300,
        "ladder" to 300,
        "bow" to 300,
        "crossbow" to 300,
        "fishing_rod" to 300,
        "wooden_sword" to 200,
        "wooden_shovel" to 200,
        "wooden_pickaxe" to 200,
        "wooden_axe" to 200,
        "wooden_hoe" to 200,
        "stick" to 100,
        "bowl" to 100,
        "bamboo" to 50,
        "scaffolding" to 50,
        "dead_bush" to 100,
        "azalea" to 100,
        "flowering_azalea" to 100,
        "mangrove_roots" to 300,
    )

    /** 木材种类（不含绯红 / 诡异：下界木不能当燃料）。 */
    private val WOODS = listOf(
        "oak", "spruce", "birch", "jungle", "acacia", "dark_oak", "mangrove", "cherry", "pale_oak", "bamboo",
    )

    /** 木制品后缀 → 时长（原版 `AbstractFurnaceBlockEntity` 燃料表）。 */
    private val WOOD_SUFFIX: Map<String, Int> = mapOf(
        "log" to 300, "wood" to 300, "planks" to 300, "stairs" to 300, "slab" to 150,
        "fence" to 300, "fence_gate" to 300, "trapdoor" to 300, "door" to 200, "button" to 100,
        "pressure_plate" to 300, "sign" to 200, "hanging_sign" to 800, "sapling" to 100,
        "boat" to 1_200, "chest_boat" to 1_200, "raft" to 1_200, "chest_raft" to 1_200, "shelf" to 300,
    )

    private val COLORED_SUFFIX: Map<String, Int> = mapOf("wool" to 100, "carpet" to 67, "banner" to 300)

    /** @return 档位与时长；null 表示燃烧室不收这件物品 */
    fun fuelOf(itemId: String): Pair<BurnerFuel, Int>? {
        if (itemId == BLAZE_CAKE) return BurnerFuel.SPECIAL to BLAZE_CAKE_TICKS
        if (!itemId.startsWith("minecraft:")) return null
        val path = itemId.removePrefix("minecraft:")
        EXPLICIT[path]?.let { return BurnerFuel.NORMAL to it }
        woodBurnTime(path)?.let { return BurnerFuel.NORMAL to it }
        COLORED_SUFFIX.entries.firstOrNull { path.endsWith("_${it.key}") }?.let { return BurnerFuel.NORMAL to it.value }
        return null
    }

    private fun woodBurnTime(path: String): Int? {
        val bare = path.removePrefix("stripped_")
        for (wood in WOODS) {
            if (!bare.startsWith("${wood}_")) continue
            val suffix = bare.removePrefix("${wood}_")
            return WOOD_SUFFIX[suffix]
        }
        return null
    }
}
