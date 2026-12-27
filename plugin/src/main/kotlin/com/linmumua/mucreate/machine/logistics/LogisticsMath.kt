package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import kotlin.math.abs
import kotlin.math.sign

/** 方块整数坐标（物流模块内部用，不带世界）。 */
data class LPos(val x: Int, val y: Int, val z: Int) {
    fun offset(dx: Int, dy: Int, dz: Int) = LPos(x + dx, y + dy, z + dz)
    fun distSq(o: LPos): Int {
        val dx = x - o.x; val dy = y - o.y; val dz = z - o.z
        return dx * dx + dy * dy + dz * dz
    }
}

/** 传送带连接被拒绝的原因（纯判定结果，文案由调用方决定）。 */
enum class BeltReject(val message: String) {
    SAME_POS("两端不能是同一根传动杆"),
    NOT_SHAFT("两端都必须是传动杆"),
    AXIS_MISMATCH("两根传动杆的轴向必须相同"),
    NOT_STRAIGHT("两根传动杆必须在同一直线或 45° 斜线上"),
    AXIS_ALONG_BELT("传动杆的轴不能沿传送带方向"),
    TOO_LONG("传送带过长（最多 ${BeltMath.MAX_LENGTH} 格）"),
    UNSUPPORTED("目前只支持水平直线传送带（竖直/斜向/侧立暂不支持）"),
    OPPOSITE_SPIN("两根传动杆转向相反"),
    BLOCKED("两根传动杆之间有方块阻挡"),
}

/**
 * 一条已连接的水平直线传送带：从 [start] 到 [end]（含两端），沿 [axis] 延伸。
 *
 * @author linmumua
 */
data class BeltLine(val start: LPos, val end: LPos) {
    /** 传送带走向（X 或 Z）；两端 x 不同即沿 X。 */
    val axis: GearAxis get() = if (start.x != end.x) GearAxis.X else GearAxis.Z

    val minAlong: Int get() = if (axis == GearAxis.X) minOf(start.x, end.x) else minOf(start.z, end.z)
    val maxAlong: Int get() = if (axis == GearAxis.X) maxOf(start.x, end.x) else maxOf(start.z, end.z)

    /** 从 start 到 end 的全部格子（含两端）。 */
    val cells: List<LPos>
        get() {
            val dx = (end.x - start.x).sign
            val dz = (end.z - start.z).sign
            val n = maxOf(abs(end.x - start.x), abs(end.z - start.z))
            return (0..n).map { start.offset(dx * it, 0, dz * it) }
        }

    val length: Int get() = cells.size

    fun contains(x: Int, y: Int, z: Int): Boolean {
        if (y != start.y) return false
        return if (axis == GearAxis.X) {
            z == start.z && x in minAlong..maxAlong
        } else {
            x == start.x && z in minAlong..maxAlong
        }
    }

    /**
     * 该格在带上的部位：start / end / middle_shaft / middle（对应 CE 家具变体）。
     *
     * `middle_shaft` 只给「中段**而且**插了传动杆」的格子：那里要套和两端同款的原木包环。
     * 原版 `BeltBlockEntity.hasPulley()` 是 `PART != MIDDLE`（中段本没有包环），而用户要求
     * 「中间的传动轴也要套和两边一样的」，所以单独出一族变体，而不是给所有 middle 都烘包环。
     *
     * 两端格永远返回 start / end：那两格本来就是驱动轴格，不因轴上有没有传动件改变外观。
     *
     * @param shaftAt 该格是否插着中段传动杆（`create:shaft`）。真实世界查询由调用方注入，
     *                本函数保持对世界无依赖，便于单测钉住「部位 → 变体名」的映射。
     */
    fun partOf(p: LPos, shaftAt: (LPos) -> Boolean = { false }): String = when {
        p == start -> "start"
        p == end -> "end"
        shaftAt(p) -> "middle_shaft"
        else -> "middle"
    }
}

/**
 * 传送带纯逻辑，口径取自 Create 6.0.10 反编译：
 * - 连接：`BeltConnectorItem.canConnect`（同轴、轴分量为 0、恰好一对绝对值相等、`closerThan(maxBeltLength=20)`）；
 * - 速度：`BeltBlockEntity.getBeltMovementSpeed = speed / 480`（格/tick）；
 * - 方向：`getMovementFacing`：`(speed < 0) xor (axis == X)` 为真取负向，否则正向。
 *
 * @author linmumua
 */
object BeltMath {

    /** Create `maxBeltLength` 默认值；判据是 `closerThan`，即两端距离 < 20。 */
    const val MAX_LENGTH = 20

    /** 物品表面高度（模型顶面 13/16）。 */
    const val SURFACE_Y = 13.0 / 16.0

    /**
     * 校验两根传动杆能否连成一条传送带。
     *
     * @param axisA / axisB 两端传动杆的轴；不是传动杆传 null
     * @param rpmA / rpmB   两端带符号转速（Create：同时非零且符号相反时拒绝）
     * @param blocked       中间格是否被方块占用（只对中间格调用）
     * @return null 表示可以连接
     */
    fun validate(
        a: LPos, axisA: GearAxis?, b: LPos, axisB: GearAxis?,
        rpmA: Double = 0.0, rpmB: Double = 0.0,
        blocked: (LPos) -> Boolean = { false },
    ): BeltReject? {
        if (axisA == null || axisB == null) return BeltReject.NOT_SHAFT
        if (a == b) return BeltReject.SAME_POS
        if (a.distSq(b) >= MAX_LENGTH * MAX_LENGTH) return BeltReject.TOO_LONG
        if (axisA != axisB) return BeltReject.AXIS_MISMATCH
        val dx = b.x - a.x; val dy = b.y - a.y; val dz = b.z - a.z
        val along = when (axisA) { GearAxis.X -> dx; GearAxis.Y -> dy; GearAxis.Z -> dz }
        if (along != 0) return BeltReject.AXIS_ALONG_BELT
        val sames = (if (abs(dx) == abs(dy)) 1 else 0) + (if (abs(dy) == abs(dz)) 1 else 0) +
            (if (abs(dz) == abs(dx)) 1 else 0)
        if (sames != 1) return BeltReject.NOT_STRAIGHT
        if (axisA == GearAxis.Y && dx != 0 && dz != 0) return BeltReject.NOT_STRAIGHT
        // 本插件只实现水平直线、横轴传动杆的传送带
        if (dy != 0 || axisA == GearAxis.Y) return BeltReject.UNSUPPORTED
        if (rpmA != 0.0 && rpmB != 0.0 && rpmA.sign != rpmB.sign) return BeltReject.OPPOSITE_SPIN
        val line = BeltLine(a, b)
        if (line.cells.drop(1).dropLast(1).any(blocked)) return BeltReject.BLOCKED
        return null
    }

    /**
     * 物品在带上的速度（格/tick，恒非负）；停转为 0。
     *
     * 原版 `BeltBlockEntity.getBeltMovementSpeed() = getSpeed() / 480`（格/tick），
     * **线性、无下限**：1 RPM = 1/480 格每 tick（480 tick 正好走 1 格），转速降到多少速度就降到多少。
     * 这里绝不加 `coerceAtLeast`：任何下限都会让「低速带」永远比原版快。
     */
    fun itemSpeed(rpm: Double): Double = abs(rpm) / 480.0

    /**
     * clip 播放方向的带符号转速 → 世界带符号转速（Create `getSpeed()` 口径：正 = 绕轴正方向右手转）。
     * 与 [com.linmumua.mucreate.model.TrackerRegistry] 里 `rpmToSignedMultiplier × clipDirectionSign` 互逆
     * （clipDirectionSign 恒为 ±1，乘一次即还原）。
     */
    fun worldSignedRpm(clipSignedRpm: Double, clip: String, type: GearType?): Double =
        clipSignedRpm * GearKinematics.clipDirectionSign(clip, type)

    /**
     * 物品沿传送带走向的世界移动符号：+1 / -1；停转为 0。[rpm] 必须是世界带符号转速（见 [worldSignedRpm]）。
     *
     * 原版 `BeltBlockEntity.getMovementFacing`：`(speed < 0) xor (axis == X)` 取负向，否则正向；
     * 只看带走向轴，与 HORIZONTAL_FACING 的正负、首尾无关。物品 / 实体 / 滚动贴图都只从这里取方向。
     */
    fun movementSign(beltAxis: GearAxis, rpm: Double): Int {
        if (rpm == 0.0) return 0
        return if ((rpm < 0) != (beltAxis == GearAxis.X)) -1 else 1
    }

    /** 沿走向的坐标推进 [ticks] tick 后的值。 */
    fun advance(coord: Double, beltAxis: GearAxis, rpm: Double, ticks: Int): Double =
        coord + movementSign(beltAxis, rpm) * itemSpeed(rpm) * ticks

    /**
     * 带面滚动的一个档位：每帧平移 [step] 像素、帧时长 [frameTicks] tick，即 [pxPerTick] 像素/tick。
     *
     * CE 家具只能切「预生成的动画贴图」，没法像原版 `BeltRenderer` 那样对 `belt_scroll` 做连续 UV 平移，
     * 所以要用「平移像素 / 帧时长」两个自由度把连续滚动速度离散化。
     */
    data class ScrollRung(val step: Int, val frameTicks: Int) {
        /** 带面滚动速度（贴图像素/tick）。 */
        val pxPerTick: Double get() = step.toDouble() / frameTicks

        /** 变体后缀：`1` = 1 px/tick，`1x32` = 1 px / 32 tick（帧时长 1 时不写后缀）。 */
        val suffix: String get() = if (frameTicks == 1) step.toString() else "${step}x$frameTicks"

        /** 动画贴图帧数：平移 step 像素走完一圈 16 行需要 16/step 帧。 */
        val frames: Int get() = 16 / step
    }

    /**
     * 带面滚动档位阶梯（**单一事实来源**：`tools/gen_belt_scroll.py` 按同一张表生成贴图/模型/变体）。
     *
     * 为什么必须是一条几何阶梯而不是旧的 1/2/4 三档：原版带面滚动位移每 tick 恒为
     * `|rpm| / 30` 像素（1 RPM = 16/480 像素），旧的「< 48 RPM 一律 1 px/tick」等于把
     * 0.001~48 RPM 全都按 30 RPM 播——转速降到 8 RPM，带面看起来还是 30 RPM，这就是
     * 用户报的「低速降不下来」。相邻档位比值 ≤ 1.5后，8 RPM 会落到 `1x4`（0.25 px/tick）。
     */
    val SCROLL_RUNGS: List<ScrollRung> = listOf(
        ScrollRung(1, 48), ScrollRung(1, 32), ScrollRung(1, 24), ScrollRung(1, 16), ScrollRung(1, 12),
        ScrollRung(1, 8), ScrollRung(1, 6), ScrollRung(1, 4), ScrollRung(1, 3), ScrollRung(1, 2),
        ScrollRung(2, 3), ScrollRung(1, 1), ScrollRung(4, 3), ScrollRung(2, 1), ScrollRung(4, 1),
        ScrollRung(8, 1),
    ).sortedBy { it.pxPerTick }

    /** 带面应有的滚动速度（贴图像素/tick）= |rpm| / 30，与 [itemSpeed] × 16 同源。 */
    fun scrollPxPerTick(rpm: Double): Double = abs(rpm) / 30.0

    /**
     * 与 [scrollPxPerTick] 最接近的档位。阶梯是几何级数，按**比值**取最近（对数距离），
     * 这样 0.03 附近不会因为线性距离而偏向大档位。
     */
    fun scrollRungFor(rpm: Double): ScrollRung {
        val want = scrollPxPerTick(rpm)
        if (want <= 0.0) return SCROLL_RUNGS.first()
        return SCROLL_RUNGS.minBy { abs(kotlin.math.ln(it.pxPerTick / want)) }
    }

    /**
     * 带面滚动档位（对应 CE 家具变体后缀，见 [SCROLL_RUNGS] / tools/gen_belt_scroll.py）：
     * `still` 静止；`p*` 带面朝 end 走，`n*` 朝 start 走；后缀见 [ScrollRung.suffix]。
     *
     * 速度线性跟随转速（[scrollPxPerTick]），只有「停转」这一个不连续点。
     */
    fun scrollState(line: BeltLine, rpm: Double): String {
        val sign = movementSign(line.axis, rpm)
        if (sign == 0) return "still"
        val towardEnd = sign * startToEndSign(line) > 0
        return (if (towardEnd) "p" else "n") + scrollRungFor(rpm).suffix
    }

    /** start→end 沿走向是正向（+1）还是负向（-1）。 */
    fun startToEndSign(line: BeltLine): Int =
        if (line.axis == GearAxis.X) (line.end.x - line.start.x).sign else (line.end.z - line.start.z).sign

    /** 家具变体名：部位 + 滚动档位（still 不带后缀，兼容旧变体名）。 */
    fun variantOf(part: String, state: String): String = if (state == "still") part else "${part}_$state"

    /**
     * 传送带中段传动杆的轴向要求：必须是**垂直于带走向的水平轴**（原版带的滑轮轴就是这一根：
     * 带沿 X 走 → 滑轮轴沿 Z）。
     *
     * 为什么不能沿走向：`validate` 里 `AXIS_ALONG_BELT` 已经把「轴沿带方向」判成非法连接，
     * 中段轴若沿走向就成了顺着带躺的一根轴，既不可能是滑轮轴，也会把带面戳穿。
     */
    fun middleShaftAxis(beltAxis: GearAxis): GearAxis =
        if (beltAxis == GearAxis.X) GearAxis.Z else GearAxis.X

    /** 这根轴能否当某条带的**中段**传动杆：[candidate] 必须等于滑轮轴（见 [middleShaftAxis]）。 */
    fun middleShaftAxisOk(beltAxis: GearAxis, candidate: GearAxis?): Boolean =
        candidate != null && candidate == middleShaftAxis(beltAxis)

    /**
     * 传动网的额外 1:1 同向连边：每条带两端传动杆一对（Create 两端 pulley 同速同向），
     * 中间若插了传动杆，则按「A → 中段1 → 中段2 → B」串成一条链。
     *
     * 只串成链、不再额外补 A↔B 直连：三者同时连会构成闭环，求解器虽然能判成一致，
     * 但一旦某格转速有微小差异就会报「方向冲突」把整网判卡死，串联没有这个风险。
     *
     * @param shaftAt 查某格的中段传动杆轴向（非传动杆 / 位置没轴返回 null），实际实现读传动网登记表
     */
    fun beltLinks(
        world: String,
        belts: Collection<Belt>,
        shaftAt: (String, Int, Int, Int) -> GearAxis? = { _, _, _, _ -> null },
    ): List<Pair<Triple<Int, Int, Int>, Triple<Int, Int, Int>>> =
        belts.filter { it.world == world }.flatMap { b ->
            val line = b.line
            // 中段轴：按带上序号排序，保证链是顺着带走的（不依赖 List 顺序）；
            // 轴向必须垂直于走向（[middleShaftAxisOk]），斜插的轴不参与联动
            val mids = line.cells.withIndex()
                .filter { (i, c) -> i != 0 && i != line.cells.lastIndex }
                .mapNotNull { (i, c) ->
                    shaftAt(b.world, c.x, c.y, c.z)
                        ?.takeIf { middleShaftAxisOk(line.axis, it) }
                        ?.let { i to c }
                }
                .sortedBy { it.first }
                .map { it.second }
            val chain = listOf(line.start) + mids + listOf(line.end)
            chain.zipWithNext { a, c ->
                Triple(a.x, a.y, a.z) to Triple(c.x, c.y, c.z)
            }
        }

    /**
     * 家具朝向：让模型的 +Z（start→end）对齐传送带 start→end。
     * 口径同 [com.linmumua.mucreate.placement.FurniturePlacementPlan.wallYaw]（南 0、西 90、北 180、东 270）。
     */
    fun yawOf(line: BeltLine): Float = when {
        line.end.z > line.start.z -> 0f
        line.end.x < line.start.x -> 90f
        line.end.z < line.start.z -> 180f
        else -> 270f
    }

    /**
     * 一段传送带里「每个格子」的落地计划：落点 + 朝向 + 部位。
     *
     * **单一来源**：真正的落地方 ([LogisticsListener.spawnBelt]) 只按这里返回的计划生成家具，
     * 将来若加客户端预览也只读这一处，避免「预览在这、放到那」再次出现。
     * 目前所有格子共用同一条带的 yaw（模型 +Z = start→end），部位由 [BeltLine.partOf] 给出。
     *
     * @param shaftAt 该格是否插着中段传动杆（决定中段格用 `middle` 还是 `middle_shaft`）
     */
    data class BeltSegment(val x: Int, val y: Int, val z: Int, val yaw: Float, val part: String)

    fun segmentPlans(line: BeltLine, shaftAt: (LPos) -> Boolean = { false }): List<BeltSegment> {
        val yaw = yawOf(line)
        return line.cells.map { c -> BeltSegment(c.x, c.y, c.z, yaw, line.partOf(c, shaftAt)) }
    }

    /**
     * 会被误当成「中间阻挡」的传送带自身/连接器占位 lore id（含 `create:` 命名空间）。
     *
     * 为什么需要：`belt_connector` 是纯逻辑物品（不落地任何方块/家具），但历史实现里
     * 放置监听会把它当普通 create 物品，在点击面外侧往 `loreProvider` 写一条
     * `create:belt_connector` 的「占位」记录。这条记录没有对应的 CE 方块/家具，却在
     * `idAt != null` / `isFurnitureCell` 里被当成「这格被占」，于是：
     * - 传送带连接把空气判成「中间有方块」；
     * - 准星射线/预览在这格停下，预览指着一格空气、实际放置却落在别处。
     * 这些 id 都代表「传送带自身」，不构成本条新传送带的阻挡。
     */
    val BELT_GHOST_LORE_IDS: Set<String> = setOf(
        "create:belt_connector",
        "create:belt",
        "create:belt_segment_start",
        "create:belt_segment_middle",
        "create:belt_segment_end",
    )

    fun isBeltGhostLore(loreId: String?): Boolean = loreId != null && loreId in BELT_GHOST_LORE_IDS

    /**
     * 传送带**中间格**是否算「被阻挡」的纯判定（真正的世界读写在 [blocked] 里做，这里只做决策）。
     *
     * 口径与 Create 一致，并额外剔除传送带自身的幽灵占位：
     * 1. `belt_connector` / `belt` 等传送带自身的占位 lore → **不算阻挡**（bug：曾被算成方块）；
     * 2. 已登记传动件 → 只有**同轴**的传动杆允许穿过，其余传动件算阻挡；
     * 3. 其它 CE 家具（有 lore 登记）→ 阻挡；
     * 4. 真实方块不可替换 → 阻挡；否则不阻挡。
     *
     * 纯函数：不读世界，便于单测覆盖「空气 / 幽灵占位 / 真方块 / 传动杆 / 家具」各种组合。
     */
    fun middleCellBlocks(
        beltAxis: GearAxis,
        gearType: GearType?,
        gearAxis: GearAxis?,
        loreId: String?,
        replaceable: Boolean,
    ): Boolean {
        if (isBeltGhostLore(loreId)) return false
        if (gearType != null) return !(gearType == GearType.SHAFT && gearAxis == beltAxis)
        if (loreId != null) return true
        return !replaceable
    }

    // ---------------------------------------------------------------- 真实碰撞载体

    /**
     * 中段真实碰撞载体的 CE 方块 id（不含命名空间）。
     *
     * 为什么需要它：传送带中段必须是**真实 1×1×1 方块碰撞**（用户要求「脚底位于格顶不下陷」）。
     * 家具的 `interaction` hitbox 只挡建造、不参与物理，`shulker`/活版门之类又会挡住自己的
     * 变体切换或让客户端与服务端碰撞不一致，都不采用。所以每格用一个「客户端空模型 +
     * 完整立方体原版状态」的 CE 透明方块承载碰撞（方块定义见 A5 的 `blocks/belt_cell.yml`）。
     *
     * 该方块**不是**玩家可获得物品、也不由玩家放置：只由 [BeltCollision] 按传送带登记表补/拆。
     */
    const val CARRIER_BLOCK_ID = "belt_cell"

    /**
     * 碰撞载体顶面相对格底的偏移。
     *
     * 载体是完整立方体（`non_tintable_leaves[transparent]` 的碰撞就是整格），所以顶面 =
     * 格底 + 1.0；实体站在带上时脚底就在这个高度，不再下陷。
     *
     * ⚠️ 与 [SURFACE_Y]（带面模型顶面 13/16）不是同一个量：模型顶面决定物品/带面的视觉高度，
     * 载体顶面决定玩家站在哪。两者相差 3/16 = 玩家看起来「浮在带面之上」一点点，
     * 这是「整格碰撞」这条硬要求的直接结果，不是错位。
     */
    const val CARRIER_TOP_Y = 1.0

    /** 传送带分段展示物品 id 前缀（资源包 `items/belt_segments.yml`）。 */
    const val SEGMENT_ITEM_PREFIX = "belt_segment_"

    /**
     * 部位 + 滚动档位 → 分段展示物品 id（不含命名空间）。
     *
     * 与 [variantOf] 同源：`still` 不带后缀（`belt_segment_middle`），
     * 其余带档位后缀（`belt_segment_middle_p1x8`）。物品已经在资源包里，
     * 视觉只需按部位/档位换物品，**不需要为每个档位生成一份动态 appearance**。
     */
    fun segmentItemId(part: String, state: String): String = SEGMENT_ITEM_PREFIX + variantOf(part, state)

    /** 变体名（= [variantOf] 的输出）→ 分段展示物品 id。 */
    fun segmentItemIdOfVariant(variant: String): String = SEGMENT_ITEM_PREFIX + variant

    /**
     * 一条带作为**整组提交结构**的身份（[com.linmumua.mucreate.virtual.PacketFrameCommitter] 用）。
     *
     * 两端的绝对坐标已经在 [Belt.id] 里，所以同一条带在同世界内身份唯一；
     * 带被拆掉重建时调用方应 `generation + 1`（见 A12 接线契约）。
     */
    fun structureId(belt: Belt): String = "belt@${belt.id}"

    /**
     * 该格由哪一族提供碰撞：端点格恒有驱动轴、中段插了传动杆的格子有轴。
     *
     * 纯判定：世界查询（该格到底是不是 `create:shaft`）由调用方注入，
     * 保证「不重复覆盖已有轴碰撞」这条规则可以在单测里钉住。
     *
     * @param part         [BeltLine.partOf] 给的部位
     * @param hasShaftBlock 该格世界里是否已经有传动杆方块（端点是驱动轴，中段是插进去的轴）
     */
    fun collisionFromShaft(part: String, hasShaftBlock: Boolean): Boolean =
        hasShaftBlock || part == "start" || part == "end"
}
