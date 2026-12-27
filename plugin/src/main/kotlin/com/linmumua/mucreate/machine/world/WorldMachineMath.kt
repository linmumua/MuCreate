package com.linmumua.mucreate.machine.world

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min

/**
 * 世界交互类机器（钻头 / 锯 / 鼓风机 / 机械手）的纯逻辑。
 *
 * 不碰 Bukkit 运行时：材质一律按 `Material.name` 字符串判定，便于在没有服务器的单测里跑。
 *
 * ## 朝向口径（推断依据）
 * 这些部件都是 `ShaftEnds.BACK` 单向件，锚点只存 clip（`spin` / `spin_up` / `spin_x` …），
 * 由 `GearType.shaftDirOfClip(clip)` 反推出**接轴端（背面）**单位向量；
 * 传动求解（`TrackerRegistry.gearNodes`）用的就是这一份，所以它是唯一可靠的朝向来源。
 * 工作面 = 背面的反方向（Create 的 `DirectionalKineticBlock`：FACING 为工作面，轴从背面接入）。
 *
 * @author linmumua
 */
object WorldMachineMath {

    /** 低于此转速视为停转（任务要求 |rpm| <= 0.001 不工作）。 */
    const val MIN_RPM = 0.001

    /** Create `CKinetics.fanPushDistance` / `fanPullDistance` 默认值：20 格。 */
    const val FAN_MAX_DISTANCE = 20

    /** 转速为 0+ 时的最短风程（Create `EncasedFanBlockEntity.getMaxDistance` 的 lerp 起点 3）。 */
    const val FAN_MIN_DISTANCE = 3

    /** Create `CKinetics.fanRotationArgmax` 默认值：达到 256 RPM 时风程取满。 */
    const val FAN_RPM_ARGMAX = 256.0

    /** Create 钻头：破坏进度满 10 档时方块碎掉。 */
    private const val BREAK_STAGES = 10

    /** 钻/锯每次推进之间的最长等待（防止极低转速下 int 溢出式的超长等待）。 */
    private const val MAX_WAIT_TICKS = 20 * 60

    fun isRunning(rpm: Double): Boolean = abs(rpm) > MIN_RPM

    /** 工作面朝向 = 接轴端（背面）的反方向；背面未知时返回 null，调用方不工作。 */
    fun frontOf(shaftDir: Triple<Int, Int, Int>?): Triple<Int, Int, Int>? =
        shaftDir?.let { Triple(-it.first, -it.second, -it.third) }

    /** 机器坐标沿 [front] 走 [distance] 格后的目标格。 */
    fun targetCell(x: Int, y: Int, z: Int, front: Triple<Int, Int, Int>, distance: Int = 1): Triple<Int, Int, Int> =
        Triple(x + front.first * distance, y + front.second * distance, z + front.third * distance)

    /**
     * 钻头/锯破坏一个方块需要的游戏 tick 数（含首次推进前的等待）。
     *
     * 对齐 Create `BlockBreakingKineticBlockEntity.tick`（按记忆复刻，非逐字节核对）：
     * - `breakSpeed = |rpm| / 100`；
     * - 每次推进 `progress += clamp((int)(breakSpeed / hardness), 1, 10 - progress)`；
     * - 推进后等待 `(int)(hardness / breakSpeed)` tick 再推进下一档；
     * - 硬度 0（草、花）一次推进即碎。
     *
     * @return 转速为 0 时返回 [Int.MAX_VALUE]（永不破坏）
     */
    fun breakTicks(hardness: Float, rpm: Double): Int {
        if (!isRunning(rpm)) return Int.MAX_VALUE
        if (hardness <= 0f) return 1
        val breakSpeed = abs(rpm) / 100.0
        val step = (breakSpeed / hardness).toInt()
        val wait = min((hardness / breakSpeed).toInt(), MAX_WAIT_TICKS)
        var progress = 0
        var ticks = 0
        while (progress < BREAK_STAGES) {
            progress += step.coerceIn(1, BREAK_STAGES - progress)
            ticks += 1
            if (progress < BREAK_STAGES) ticks += wait
        }
        return ticks
    }

    /**
     * 钻头可破坏判定。
     *
     * 业务口径：空气没东西可钻；液体不是方块实体（Create 钻头也跳过流体）；
     * 硬度 < 0 是基岩 / 屏障 / 末地传送门框架等不可破坏方块，钻掉会破坏地图。
     */
    fun canDrill(materialName: String, isAir: Boolean, isLiquid: Boolean, hardness: Float): Boolean {
        if (isAir || isLiquid) return false
        if (hardness < 0f) return false
        if (materialName in UNBREAKABLE) return false
        return true
    }

    /**
     * 锯可砍判定：原木 / 木头 / 菌柄 / 菌核 / 树叶，以及 Create 锯额外认的竹子、甘蔗、仙人掌、海带等植物。
     */
    fun canSaw(materialName: String): Boolean {
        val n = materialName
        if (n.endsWith("_LOG") || n.endsWith("_WOOD") || n.endsWith("_STEM") || n.endsWith("_HYPHAE")) return true
        if (n.endsWith("_LEAVES")) return true
        return n in SAW_EXTRA
    }

    /**
     * 鼓风机满风程（格）：Create `getMaxDistance` = `lerp(min(|rpm|/256, 1), 3, 20)`，上限 20 格。
     * 停转返回 0。
     */
    fun fanMaxDistance(rpm: Double): Int {
        if (!isRunning(rpm)) return 0
        val factor = min(abs(rpm) / FAN_RPM_ARGMAX, 1.0)
        return ceil(FAN_MIN_DISTANCE + (FAN_MAX_DISTANCE - FAN_MIN_DISTANCE) * factor).toInt()
            .coerceIn(FAN_MIN_DISTANCE, FAN_MAX_DISTANCE)
    }

    /**
     * 实际风程：从工作面第 1 格起逐格检查，遇到第一格实心方块即截断（该格不计入）。
     *
     * @param passable 第 i 格（1 起）是否可通风
     */
    fun fanReach(maxDistance: Int, passable: (Int) -> Boolean): Int {
        for (i in 1..maxDistance) if (!passable(i)) return i - 1
        return maxDistance
    }

    /**
     * 风对实体每次（每 2 tick）施加的速度增量（格/tick）：随转速线性增强，越远越弱。
     * Create 的 `AirCurrent` 同样按距离衰减；这里取简化线性形式。
     */
    fun fanAcceleration(rpm: Double, distance: Double, reach: Int): Double {
        if (!isRunning(rpm) || reach <= 0) return 0.0
        val speedFactor = min(abs(rpm) / FAN_RPM_ARGMAX, 1.0)
        val falloff = (1.0 - (distance / (reach + 1)).coerceIn(0.0, 1.0)) * 0.7 + 0.3
        return 0.04 + 0.12 * speedFactor * falloff
    }

    /**
     * 机械手一个动作周期（tick）。
     * Create `DeployerBlockEntity`：计时器 1000，每 tick 减 `|rpm|/2`（简化口径），即约 `2000/|rpm|` tick。
     * 下限 4 tick，避免高转速下每 tick 放一个方块。
     */
    fun deployerCycleTicks(rpm: Double): Int {
        if (!isRunning(rpm)) return Int.MAX_VALUE
        return ceil(2000.0 / abs(rpm)).toInt().coerceIn(4, 20 * 60)
    }

    /** 鼓风机穿过岩浆/火后对掉落物做的熔炼（材质名 → 产物材质名）；不在表中返回 null。 */
    fun smeltResult(materialName: String): String? = SMELT[materialName]

    /** 鼓风机熔炼一组掉落物所需 tick（Create 风扇加工默认约 150 tick，这里取同量级）。 */
    const val FAN_SMELT_TICKS = 150

    /** 能让风变成"熔炼风"的方块。 */
    fun isHeatSource(materialName: String): Boolean =
        materialName == "LAVA" || materialName == "FIRE" || materialName == "SOUL_FIRE" ||
            materialName == "CAMPFIRE" || materialName == "SOUL_CAMPFIRE"

    private val UNBREAKABLE = setOf(
        "BEDROCK", "BARRIER", "END_PORTAL_FRAME", "END_PORTAL", "END_GATEWAY", "NETHER_PORTAL",
        "COMMAND_BLOCK", "CHAIN_COMMAND_BLOCK", "REPEATING_COMMAND_BLOCK", "STRUCTURE_BLOCK",
        "STRUCTURE_VOID", "JIGSAW", "LIGHT", "REINFORCED_DEEPSLATE", "MOVING_PISTON",
    )

    private val SAW_EXTRA = setOf(
        "BAMBOO", "SUGAR_CANE", "CACTUS", "KELP", "KELP_PLANT", "CHORUS_PLANT", "CHORUS_FLOWER",
        "MELON", "PUMPKIN", "MANGROVE_ROOTS",
    )

    private val SMELT = mapOf(
        "IRON_ORE" to "IRON_INGOT", "DEEPSLATE_IRON_ORE" to "IRON_INGOT", "RAW_IRON" to "IRON_INGOT",
        "GOLD_ORE" to "GOLD_INGOT", "DEEPSLATE_GOLD_ORE" to "GOLD_INGOT", "RAW_GOLD" to "GOLD_INGOT",
        "COPPER_ORE" to "COPPER_INGOT", "DEEPSLATE_COPPER_ORE" to "COPPER_INGOT", "RAW_COPPER" to "COPPER_INGOT",
        "SAND" to "GLASS", "RED_SAND" to "GLASS", "COBBLESTONE" to "STONE", "STONE" to "SMOOTH_STONE",
        "CLAY_BALL" to "BRICK", "NETHERRACK" to "NETHER_BRICK", "WET_SPONGE" to "SPONGE",
        "BEEF" to "COOKED_BEEF", "PORKCHOP" to "COOKED_PORKCHOP", "CHICKEN" to "COOKED_CHICKEN",
        "MUTTON" to "COOKED_MUTTON", "RABBIT" to "COOKED_RABBIT", "COD" to "COOKED_COD",
        "SALMON" to "COOKED_SALMON", "POTATO" to "BAKED_POTATO", "KELP" to "DRIED_KELP",
    )
}
