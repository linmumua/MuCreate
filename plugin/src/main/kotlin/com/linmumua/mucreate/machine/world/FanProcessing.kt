package com.linmumua.mucreate.machine.world

/**
 * 鼓风机「风流加工」的纯逻辑：判定风穿过的介质决定加工类型，再按类型把物品变成产物。
 *
 * 与原版 Create 的对应关系（`EncasedFanBlockEntity` / `FanProcessingType`）：
 * - 风吹过 **岩浆 / 火** → [Kind.SMELTING]（熔炼，原版 `FanProcessingTypes.SMELTING`）；
 * - 风吹过 **水** → [Kind.WASHING]（批量洗涤，原版 `FanProcessingTypes.SPLASHING`）；
 * - 风吹过 **灵魂火 / 灵魂营火** → [Kind.HAUNTING]（缠魂，原版 `FanProcessingTypes.HAUNTING`）；
 * - 风吹过 **营火** → [Kind.SMOKING]（烟熏，原版 `FanProcessingTypes.SMOKING`）。
 *
 * 本类**不碰 Bukkit 运行时**：介质与物品一律按 `Material.name` 字符串判定，便于离线单测。
 * 加工表为「基础游戏可验证」的简化集合（原版完整的 fan 配方是数据包驱动的，
 * 这里只保留无流体、无自定义物品依赖的条目），并非逐条照抄数据包。
 *
 * @author linmumua
 */
object FanProcessing {

    /** 风流加工类型。 */
    enum class Kind {
        /** 熔炼（岩浆 / 火）。 */
        SMELTING,

        /** 批量洗涤（水）。 */
        WASHING,

        /** 缠魂（灵魂火 / 灵魂营火）。 */
        HAUNTING,

        /** 烟熏（营火）。 */
        SMOKING,
    }

    /**
     * 风穿过的方块材质 → 加工类型；不是介质返回 null。
     *
     * 只认「风可以继续穿过、且会给风附魔」的方块。顺序无关（按名字精确匹配）。
     * 注意 `SOUL_CAMPFIRE` / `CAMPFIRE` 必须分开匹配，不能用 `endsWith("CAMPFIRE")` 混为一类。
     */
    fun kindOfMedium(materialName: String): Kind? = when (materialName) {
        "LAVA", "FIRE" -> Kind.SMELTING
        "SOUL_FIRE", "SOUL_CAMPFIRE" -> Kind.HAUNTING
        "CAMPFIRE" -> Kind.SMOKING
        "WATER" -> Kind.WASHING
        else -> null
    }

    /**
     * 风流里的一段（对齐 Create `AirCurrent.AirCurrentSegment`）。
     *
     * `startOffset` / `endOffset` 都是「距风扇工作面」的整数格偏移；
     * 查表只用 `endOffset`（见 [kindAt]），`startOffset` 保留是为了让区间关系可读、可测。
     */
    data class Segment(val startOffset: Int, val endOffset: Int, val kind: Kind?)

    /**
     * 按 Create `AirCurrent.rebuild` 的规则把整根风柱切成介质区间。
     *
     * 原版行为（逐行对齐 `.tmp_r20/.../kinetics/fan/AirCurrent.java` 的 `rebuild`）：
     * - **推风**（`pushing`，原版 `getAirFlowDirection() == FACING`）从近到远扫（i: 1→reach，步长 +1），
     *   介质类型随气流**向远端**携带：`[风机, 第一处介质]` 之间没有类型；
     * - **拉风**（`!pushing`）从远到近扫（i: reach→1，步长 -1），介质类型随气流**向近端**携带：
     *   `[最后一处介质, 风柱远端]` 之间没有类型；
     * - 每遇到一个介质格就更新「当前类型」，类型一变就切段；
     * - 类型初值为 `null`，所以**气流还没穿过任何介质的区间不得加工**。
     *
     * 这就是「反转时介质优先级错」的根因：拉风必须从远端开始扫，
     * 而不是像推风那样只认离风机最近的那个介质。
     *
     * @param reach 实际风程（可通风格数，1 起算）
     * @param mediumAt 第 i 格（1 起）的介质类型，非介质返回 `null`
     */
    fun segments(reach: Int, pushing: Boolean, mediumAt: (Int) -> Kind?): List<Segment> {
        if (reach <= 0) return emptyList()
        val step = if (pushing) 1 else -1
        val searchStart = if (pushing) 1 else reach
        val searchEnd = if (pushing) reach else 1
        // 原版 toOffset：推风段起点前移一格（风机工作面本身算偏移 0），拉风不移。
        val toOffset = if (pushing) -1 else 0
        val out = ArrayList<Segment>()
        var kind: Kind? = null
        var segStart = 0
        var segKind: Kind? = null
        var started = false
        var i = searchStart
        while (i * step <= searchEnd * step) {
            mediumAt(i)?.let { kind = it }
            if (!started) {
                started = true
                segStart = i + toOffset
                segKind = kind
            } else if (segKind != kind) {
                out += Segment(segStart, i + toOffset, segKind)
                segStart = i + toOffset
                segKind = kind
            }
            i += step
        }
        if (started) out += Segment(segStart, searchEnd + step + toOffset, segKind)
        return out
    }

    /**
     * 偏移 [offset]（距风扇工作面的格数）处的加工类型，对齐原版 `AirCurrent.getTypeAt`：
     * 推风取「已经吹过的介质」，拉风取「气流从远端带下来的介质」。
     *
     * 越界（`offset < 0` 或 `offset > maxDistance`）或该区间没有介质时返回 `null`，调用方不得加工。
     */
    fun kindAt(segments: List<Segment>, pushing: Boolean, offset: Double, maxDistance: Double): Kind? {
        if (offset < 0.0 || offset > maxDistance) return null
        for (s in segments) {
            val hit = if (pushing) offset <= s.endOffset else offset >= s.endOffset
            if (hit) return s.kind
        }
        return null
    }

    /**
     * 一个物品当前的加工进度：绑定「介质 + 原物料」，两者任一变化进度即作废。
     */
    data class Progress(val kind: Kind, val itemName: String, val ticks: Int)

    /**
     * 推进一次加工进度：与上一段**同介质且同原物料**才接着累加，否则从 0 重新计时。
     *
     * 为什么必须重置：风柱是按介质分段的（见 [segments]），同一件物品被推/吸着穿过
     * 「水 → 岩浆」时，前一段的洗涤时长不能算进后一段的熔炼时长，否则等于凭空缩短加工时间。
     *
     * @param previous 上一次记录的进度，首次加工传 `null`
     * @param period 本次累计的 tick 数
     */
    fun advance(previous: Progress?, kind: Kind, itemName: String, period: Int): Progress {
        val carried = if (previous != null && previous.kind == kind && previous.itemName == itemName) previous.ticks else 0
        return Progress(kind, itemName, carried + period)
    }

    /**
     * 加工一个物品：返回产物材质名；无对应配方返回 null（调用方应保留原物品，绝不静默销毁）。
     *
     * 熔炼委托给 [WorldMachineMath.smeltResult]（保持与既有熔炼表同源，避免两份表漂移）；
     * 其余三类用本类的简化表。
     */
    fun transform(kind: Kind, itemName: String): String? = when (kind) {
        Kind.SMELTING -> WorldMachineMath.smeltResult(itemName)
        Kind.WASHING -> WASHING[itemName]
        Kind.HAUNTING -> HAUNTING[itemName]
        Kind.SMOKING -> SMOKING[itemName]
    }

    /**
     * 洗涤表（原版 splashing 的基础可验证子集）：砾石洗出燧石、沙子洗出黏土球。
     * 完整表还含「粉碎矿石 → 金属粒」，本项目没有粉碎矿石物品，故不收。
     */
    private val WASHING = mapOf(
        "GRAVEL" to "FLINT",
        "SAND" to "CLAY_BALL",
        "RED_SAND" to "CLAY_BALL",
    )

    /**
     * 缠魂表（原版 haunting 的基础可验证子集）：主世界方块被灵魂火「缠魂」成下界对应物。
     * 只收两三条无争议的（沙子→灵魂沙、砾石→灵魂土），避免臆造生僻转换。
     */
    private val HAUNTING = mapOf(
        "SAND" to "SOUL_SAND",
        "GRAVEL" to "SOUL_SOIL",
    )

    /**
     * 烟熏表（原版 smoking）：生食 → 熟食。与熔炼的食物条目结果一致，但只有食物受影响
     * （熔炼表里的矿石条目不会在营火上出现）。
     */
    private val SMOKING = mapOf(
        "BEEF" to "COOKED_BEEF",
        "PORKCHOP" to "COOKED_PORKCHOP",
        "CHICKEN" to "COOKED_CHICKEN",
        "MUTTON" to "COOKED_MUTTON",
        "RABBIT" to "COOKED_RABBIT",
        "COD" to "COOKED_COD",
        "SALMON" to "COOKED_SALMON",
        "POTATO" to "BAKED_POTATO",
        "KELP" to "DRIED_KELP",
    )
}
