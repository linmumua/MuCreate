package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.sail.SailIdentity
import com.linmumua.mucreate.sail.SailNormal
import com.linmumua.mucreate.sail.SailPlacement
import org.bukkit.block.BlockFace

/**
 * Create 式**放置助手**（placement helper）的纯函数实现。
 *
 * 单一职责：给定「手持哪个部件 + 准星瞄到了哪一格 + 玩家的水平朝向 + 这一格/邻格有什么」，
 * 算出**应该放在哪一格、朝哪个轴、用哪个 clip、等效点击面是什么**。
 * 预览（[com.linmumua.mucreate.preview.PlacementPreview]）与真实放置（由 batch1-kotlin 接线）
 * 都只调用 [resolve]，因此两边永远指向同一格。
 *
 * ## 规则来源
 * 逐条对照 Create 6.0.10（`create-1.21.1-6.0.10.jar`）里
 * `com.simibubi.create.content.kinetics.simpleRelays.CogwheelBlockItem` 的内部类：
 *
 * | Create | 本类 | 触发条件 | 落点 |
 * |---|---|---|---|
 * | `SmallCogHelper` | [smallCogTarget] | 手持小齿轮，瞄到**小齿轮** | 正交相邻一格，轴沿用被点齿轮 |
 * | `LargeCogHelper` | [largeCogTarget] | 手持大齿轮，瞄到**大齿轮** | 正交一格 + 沿自身轴外推一格，新轴取正交方向的轴 |
 * | `DiagonalCogHelper` | [diagonalCogTarget] | 手持与被点齿轮**尺寸不同** | 两个正交方向各错一格的斜位，轴沿用被点齿轮 |
 * | `IntegratedSmall/LargeCogHelper` | 不实现 | 瞄准「非专用齿轮的小齿轮」（Create 里的泵/转速控制器等） | 本项目没有这类混合方块，见下 |
 *
 * 三条与 Create 一致的关键细节：
 * 1. **点在中轴上时助手让位**（[hitOnShaft]）：Create 的 `hitOnShaft` 判的是「命中点落在
 *    6 像素宽的中轴柱里」，也就是玩家点在齿轮盘面正中。这时助手返回失败，退回**普通放置**
 *    （即点击面外侧一格）——对小齿轮沿轴放一颗就是"同轴延伸"，两者自然一致；
 * 2. **候选方向按命中点排序**：Create 的 `IPlacementHelper.orderedByDistanceExceptAxis`
 *    按「命中点相对格子中心的偏移」与各面法线的接近程度排序，我们按点积降序实现
 *    （两者等价：`|hit−n/2|² = |hit|² − hit·n + 1/4`，升序即点积降序）；
 * 3. **合法性判定复用 [PlacementRules.validate]**：它已经是 `CogWheelBlock.isValidCogwheelPosition`
 *    的逐条翻译，这里不再写第二份。
 *
 * ## 与 Create 的差异（刻意为之）
 * - Create 的 `DiagonalCogHelper` 做合法性判定时传的是**被点齿轮**的尺寸；这里传**即将放置**的
 *   齿轮尺寸。两者只在「斜位四周已经摆着异尺寸齿轮」时才有分歧，取将要放的那颗更保守
 *   （大齿轮占两格，用小的尺码去判会漏掉穿插）。
 * - Create 没有"沿轴延伸"这个助手规则（它靠普通放置实现）；本项目原有的
 *   [PlacementGuide] 延伸规则并入 [extendTarget]，优先级排在上面的齿轮助手之后。
 *
 * ## 啮合判定
 * - "这算不算齿轮（吃不吃小/大齿轮助手规则）"由 [isCogwheel] 判定：`SMALL` / `LARGE`，
 *   与 Create 的 `ICogWheel` 小/大齿轮口径一致，**不含齿轮箱**（Create 的齿轮箱不是 ICogWheel）。
 * - "哪几个格子才算大-小啮合位"由 crank-decel 的纯函数
 *   [GearKinematics.largeSmallMeshOffsets] 给出（按 `RotationPropagator.isLargeToSmallCog` 实现），
 *   [diagonalCogTarget] 直接用它当候选集合，不再自己推导坐标。
 * - 相邻合法性与穿插判定仍走 [PlacementRules.validate]（= `isValidCogwheelPosition`）。
 *
 * 纯函数：不读方块、不碰 World，所有"这一格是什么"都通过 [cellAt] 回调问调用方，
 * 因此单测不需要起服务器。
 *
 * 帆不走 [resolve]：传动件的成果物是"轴 + clip"，帆的成果物是"六向法线 + 身份"，
 * 两者字段不通用。帆的规则本体在 A4 的 [SailPlacement.resolve]，本类只提供
 * [resolveSail] 这一层"认身份 + 翻译结果"的薄封装，见文件末尾的「帆」段。
 *
 * @author linmumua
 */
object PlacementHelper {

    // ---------------------------------------------------------------- 输入

    /**
     * 一次瞄准（纯值）。
     *
     * 与 [AimTrace.Aim] 的区别：这里没有 `Block` 引用，只有坐标与命中点，
     * 因此可以在单测里随意构造。转换见 [toPlacementAim]。
     *
     * @param x / y / z   被瞄准的格子（真实方块格，或已登记的家具格）
     * @param face        命中面（从被瞄准格指向玩家来处）
     * @param hitX / hitY / hitZ 命中点的世界坐标；缺省取格子中心。
     *                    齿轮助手要用它决定"离哪个面最近"，务必传真实值
     * @param snapToSnow  1~7 层雪顶面：落点吸附到雪格自身（见 [SurfaceOffset]）
     */
    data class Aim(
        val x: Int,
        val y: Int,
        val z: Int,
        val face: BlockFace,
        val hitX: Double = x + 0.5,
        val hitY: Double = y + 0.5,
        val hitZ: Double = z + 0.5,
        val snapToSnow: Boolean = false,
    )

    /**
     * 一格的世界状态（纯值）。
     *
     * 为什么必须是"一整格"而不是只给齿轮：助手既要问"这格是什么传动件"（合法性校验），
     * 也要问"这格能不能被换掉"（被占格不能作为落点）。分成两个回调会让调用方在两处
     * 各读一次同样的方块，还容易忘掉家具登记表。
     *
     * @param ceId        该格登记的 CE id（不含 `create:` 命名空间）；不是 CE 方块为 null
     * @param gear        该格登记的传动件（类型 + 轴）；不是传动件为 null
     * @param replaceable 这一格能否被新方块替换：真空格 / 可替换方块，**且**没有被
     *                    CE 方块或家具登记占住。Folia 下跨区域读不到时按 `false` 处理
     */
    data class Cell(
        val ceId: String? = null,
        val gear: PlacementRules.Placed? = null,
        val replaceable: Boolean = true,
    )

    // ---------------------------------------------------------------- 输出

    /** 这次落点由哪条规则算出（诊断 + 单测断言用，不影响放置结果）。 */
    enum class Rule {
        /** 手持小齿轮 + 瞄到小齿轮：正交相邻。 */
        SMALL_TO_SMALL,

        /** 手持大齿轮 + 瞄到大齿轮：正交一格 + 沿轴外推。 */
        LARGE_TO_LARGE,

        /** 尺寸不同：斜向啮合。 */
        DIAGONAL,

        /** 同名传动件沿自身轴向延伸（原 PlacementGuide 规则）。 */
        EXTEND,

        /** 没有助手规则：点击面外侧一格（原有普通放置规则）。 */
        FACE,
    }

    /**
     * 解算结果。
     *
     * @param x / y / z 落点格（方块最小角坐标，与 [org.bukkit.block.Block.getX] 同口径）
     * @param axis 自转轴
     * @param clip 模型 / CE 锚点的 clip 名（见 [GearType.clipFor]）
     * @param face 等效点击面：助手规则给的是「沿结果轴的那个面」，供 CE 变体 / 外壳姿态使用；
     *             [Rule.EXTEND] 给的是延伸方向，[Rule.FACE] 给的是真实命中面
     * @param rule 命中的规则
     */
    data class PlacementTarget(
        val x: Int,
        val y: Int,
        val z: Int,
        val axis: GearAxis,
        val clip: String,
        val face: BlockFace,
        val rule: Rule,
    )

    // ---------------------------------------------------------------- 主入口

    /**
     * 解算落点。
     *
     * 优先级（与 Create 的行为一一对应）：
     * 1. 手持与被点格**都是齿轮**（小/大）→ 齿轮放置助手（[smallCogTarget] / [largeCogTarget] /
     *    [diagonalCogTarget]）；点在中轴上时助手不接管，落到第 2 步（等价于 Create 的
     *    "退回普通放置"）；
     * 2. 手持 id 与被点格**同名**的传动件 → 沿自身轴向延伸（原 [PlacementGuide] 规则）；
     * 3. 其余 → 回退到原有普通放置规则：点击面外侧一格 + [GearType.placementClip]。
     *
     * 每一层都会校验落点「可以替换」且「满足 [PlacementRules]」，找不到合法格就返回 null
     * （预览据此收起、放置据此拒绝）。
     *
     * @param heldCeId     手持物品的 CE id（不含 `create:` 命名空间），见 [com.linmumua.mucreate.gear.CeItemId]
     * @param aim          瞄准结果
     * @param playerFacing 玩家水平朝向（`Player.getFacing()`，只取四向）
     * @param cellAt       查询任意一格的世界状态；只应被传入**绝对坐标**
     * @return 落点；没有可放位置、或手持物不是已知传动件时返回 null
     */
    fun resolve(
        heldCeId: String,
        aim: Aim,
        playerFacing: BlockFace,
        cellAt: (x: Int, y: Int, z: Int) -> Cell,
    ): PlacementTarget? {
        val held = GearType.byId(heldCeId) ?: return null
        val clicked = cellAt(aim.x, aim.y, aim.z)
        val clickedGear = clicked.gear

        // 1. Create 式齿轮放置助手
        if (clickedGear != null && isCogwheel(held) && isCogwheel(clickedGear.type)) {
            cogwheelTarget(held, clickedGear, aim, cellAt)?.let { return it }
        }

        // 2. 同名传动件沿轴延伸
        extendTarget(held, heldCeId, clicked, aim, playerFacing, cellAt)?.let { return it }

        // 3. 回退：点击面外侧一格
        return faceTarget(held, heldCeId, aim, playerFacing, cellAt)
    }

    /**
     * 是否齿轮（**有齿圈、能啮合、参与 Create 放置助手**的那一类）。
     *
     * 口径对齐 Create 的 `ICogWheel.isSmallCog / isLargeCog`：只有小齿轮与大齿轮。
     * 齿轮箱虽然 [GearType.meshes] 为 true（它是转向节点），但 Create 的齿轮箱
     * 不是 `ICogWheel`，不吃小/大齿轮助手规则，所以这里不含它。
     *
     * 注意与 crank-decel 的分工：那边回答的是"两颗齿轮**怎么啮合**"
     * （[GearKinematics.isLargeToSmallCog] / [GearKinematics.largeSmallMeshOffsets] / 转速比），
     * 本函数回答的是"**这块东西是不是齿轮**"，两者互补、不重复。
     */
    fun isCogwheel(type: GearType): Boolean = type == GearType.SMALL || type == GearType.LARGE

    // ---------------------------------------------------------------- 齿轮助手

    /**
     * 齿轮对齿轮：按尺寸分派到 [smallCogTarget] / [largeCogTarget] / [diagonalCogTarget]。
     *
     * 命中中轴时返回 null（Create 的 `hitOnShaft` 语义：助手不接管，退回普通放置）。
     */
    private fun cogwheelTarget(
        held: GearType,
        clickedGear: PlacementRules.Placed,
        aim: Aim,
        cellAt: (Int, Int, Int) -> Cell,
    ): PlacementTarget? {
        val axis = clickedGear.axis
        if (hitOnShaft(aim, axis)) return null
        return when {
            held == GearType.SMALL && clickedGear.type == GearType.SMALL ->
                smallCogTarget(axis, aim, cellAt)

            held == GearType.LARGE && clickedGear.type == GearType.LARGE ->
                largeCogTarget(axis, aim, cellAt)

            else -> diagonalCogTarget(held, axis, aim, cellAt)
        }
    }

    /**
     * Create `SmallCogHelper` 的非大齿轮分支：小齿轮贴小齿轮，放**正交相邻**一格、**同轴**。
     *
     * 两个同尺寸齿轮盘面并排、轴相同，齿圈正好咬合。
     */
    private fun smallCogTarget(
        axis: GearAxis,
        aim: Aim,
        cellAt: (Int, Int, Int) -> Cell,
    ): PlacementTarget? {
        for (dir in orderedDirections(aim, exceptAxis = axis)) {
            val (x, y, z) = step(aim.x, aim.y, aim.z, dir)
            if (!cellAt(x, y, z).replaceable) continue
            if (!allowed(GearType.SMALL, axis, x, y, z, cellAt)) continue
            return target(x, y, z, axis, faceAlong(dir, axis), Rule.SMALL_TO_SMALL)
        }
        return null
    }

    /**
     * Create `LargeCogHelper` 的大齿轮分支：大齿轮贴大齿轮。
     *
     * 落点 = 正交一格 + **沿自身轴向外推一格**，新齿轮的轴取正交方向的轴 ——
     * 两颗大齿轮盘面互相垂直、齿圈在棱上咬合（Create 里就是这种"直角大齿轮"）。
     */
    private fun largeCogTarget(
        axis: GearAxis,
        aim: Aim,
        cellAt: (Int, Int, Int) -> Cell,
    ): PlacementTarget? {
        // 先定"往哪一侧的外层"：命中点在盘面正面还是背面（Create 的 orderedByDistanceOnlyAxis）
        val side = orderedAlongAxis(aim, axis).firstOrNull() ?: return null
        for (dir in orderedDirections(aim, exceptAxis = axis)) {
            val newAxis = axisOf(dir)
            val (x, y, z) = step(aim.x, aim.y, aim.z, dir, side)
            if (!cellAt(x, y, z).replaceable) continue
            if (!allowed(GearType.LARGE, newAxis, x, y, z, cellAt)) continue
            return target(x, y, z, newAxis, dir, Rule.LARGE_TO_LARGE)
        }
        return null
    }

    /**
     * Create `DiagonalCogHelper`：尺寸不同时摆到**斜位**。
     *
     * 斜位 = 先沿"离命中点最近的正交方向"错一格（`closest`），再沿另一个正交方向的某一格错开；
     * 轴沿用被点齿轮的轴。大齿轮半径是小齿轮的两倍，正好空出一个斜角给小齿轮咬合。
     *
     * **候选集合来自 [GearKinematics.largeSmallMeshOffsets]**（crank-decel 的啮合纯函数，
     * 按 Create 6.0 `RotationPropagator.isLargeToSmallCog` 实现）：那里定义的 4 个斜位才是
     * 真正会啮合的格子，本方法不自己推导坐标，只负责按"玩家瞄向哪一侧"排序并做合法性校验。
     * 与命中点同一侧的两个斜位优先（与 Create 的 `orderedByDistanceExceptAxis` 一致），
     * 两个都不可用时返回 null，让上层按"没有助手规则"处理。
     *
     * @param placing 即将放下的齿轮（决定尺寸校验，见类注释里的差异说明）
     */
    private fun diagonalCogTarget(
        placing: GearType,
        axis: GearAxis,
        aim: Aim,
        cellAt: (Int, Int, Int) -> Cell,
    ): PlacementTarget? {
        val closest = orderedDirections(aim, exceptAxis = axis).firstOrNull() ?: return null
        val dx = aim.hitX - (aim.x + 0.5)
        val dy = aim.hitY - (aim.y + 0.5)
        val dz = aim.hitZ - (aim.z + 0.5)
        val candidates = GearKinematics.largeSmallMeshOffsets(axis)
            // 只保留"命中点所在一侧"的那两个斜位（Create 的 closest + 另一正交方向）
            .filter { it.first * closest.modX + it.second * closest.modY + it.third * closest.modZ == 1 }
            // 离命中点近的先试；完全并列时按坐标字典序，保证结果确定（不依赖上层集合的迭代顺序）
            .sortedWith(
                compareByDescending<Triple<Int, Int, Int>> { it.first * dx + it.second * dy + it.third * dz }
                    .thenBy { it.first * 100 + it.second * 10 + it.third },
            )
        for ((ox, oy, oz) in candidates) {
            val x = aim.x + ox
            val y = aim.y + oy
            val z = aim.z + oz
            if (!cellAt(x, y, z).replaceable) continue
            if (!allowed(placing, axis, x, y, z, cellAt)) continue
            return target(x, y, z, axis, faceAlong(closest, axis), Rule.DIAGONAL)
        }
        return null
    }

    // ---------------------------------------------------------------- 延伸 / 回退

    /**
     * 同名传动件沿**自身轴向**延伸一格（原 [PlacementGuide] 的箭头规则，现并入此处）。
     *
     * 为什么不看点击面：延伸是"这条传动链继续往前长"，方向由**锚点的轴**决定，
     * 与玩家点到了哪一面无关；候选顺序固定为轴的正方向优先，被占则退到反方向。
     *
     * @return 落点；被点格没有传动件、手持 id 与之不同名、或两侧都被占时返回 null
     */
    private fun extendTarget(
        held: GearType,
        heldCeId: String,
        clicked: Cell,
        aim: Aim,
        playerFacing: BlockFace,
        cellAt: (Int, Int, Int) -> Cell,
    ): PlacementTarget? {
        val clickedGear = clicked.gear ?: return null
        if (clicked.ceId != heldCeId) return null
        val cell = axisExtension(aim.x, aim.y, aim.z, clickedGear.axis, cellAt) ?: return null
        val (x, y, z) = cell
        val face = FurniturePlacementPlan.extendFace(aim.x, aim.y, aim.z, x, y, z)
        val facing = FurniturePlacementPlan.extendFacing(face, playerFacing)
        val orientation = FurniturePlacementPlan.orientation(
            held, face, facing,
            heldCeId = heldCeId,
            neighbourAxes = horizontalNeighbourAxes(x, y, z, cellAt),
        )
        if (!allowed(held, orientation.axis, x, y, z, cellAt)) return null
        return PlacementTarget(x, y, z, orientation.axis, orientation.clip, face, Rule.EXTEND)
    }

    /**
     * 轴向延伸的落点：轴的正方向优先，被占则反方向，都没有返回 null。
     *
     * 与 [resolve] 里的延伸分支同一套判定，单独暴露给 [PlacementGuide]
     * （箭头 / 点击延伸需要"只算落点、不关心 clip"）。
     */
    fun axisExtension(
        fromX: Int,
        fromY: Int,
        fromZ: Int,
        axis: GearAxis,
        cellAt: (x: Int, y: Int, z: Int) -> Cell,
    ): Triple<Int, Int, Int>? {
        for (sign in SIGNS) {
            val (x, y, z) = step(fromX, fromY, fromZ, axis, sign)
            if (cellAt(x, y, z).replaceable) return Triple(x, y, z)
        }
        return null
    }

    /**
     * 回退规则（= 本项目一直以来的普通放置口径）：
     * 1~7 层雪顶面吸附到雪格本身，其余取**点击面外侧一格**；
     * clip / 轴仍由 [GearType.placementClip] 家族按点击面决定。
     *
     * 这一条必须与 `PlacementListener` 的落点、`FurniturePlacementPlan.orientation` 完全一致，
     * 否则预览会指向一个真正放置时并不落在的格子。
     */
    private fun faceTarget(
        held: GearType,
        heldCeId: String,
        aim: Aim,
        playerFacing: BlockFace,
        cellAt: (Int, Int, Int) -> Cell,
    ): PlacementTarget? {
        val face = aim.face
        val (x, y, z) = if (aim.snapToSnow) {
            Triple(aim.x, aim.y, aim.z)
        } else {
            step(aim.x, aim.y, aim.z, face)
        }
        if (!cellAt(x, y, z).replaceable) return null
        val orientation = FurniturePlacementPlan.orientation(
            held, face, playerFacing,
            heldCeId = heldCeId,
            neighbourAxes = horizontalNeighbourAxes(x, y, z, cellAt),
        )
        return PlacementTarget(x, y, z, orientation.axis, orientation.clip, face, Rule.FACE)
    }

    /**
     * 落点格**水平四邻**已登记传动件的轴。
     *
     * 与 `CustomBlockListener.onAttemptPlace` 的 `HORIZONTAL_NEIGHBOURS` 顺序、内容逐字一致
     * （`+X / -X / +Z / -Z`），轴也只取自同一张内存登记表（`registry.gearAt`，经 `cellAt` 的
     * `Cell.gear` 暴露）—— 预览与实放因此不可能算出不同的竖型轴。
     *
     * 本方法只读 `Cell.gear`，**不看方块本身**；但 `cellAt` 的实现（预览侧
     * `PlacementPreview.cellAt`）为填 `replaceable` 会读一次方块，那是调用方既有的行为，
     * 不因本方法新增：预览的 `tickDrivetrain` 本来就在玩家区域线程上跑，
     * 且那次读取已由 `runCatching` 兜住跨区异常。
     *
     * 顺序保留重复项：`verticalGearboxPlacement` 内部会过滤竖直轴并去重，
     * 这里提前去重会让"两个水平轴都有"的歧义判定与实放不一致。
     */
    private fun horizontalNeighbourAxes(
        x: Int,
        y: Int,
        z: Int,
        cellAt: (Int, Int, Int) -> Cell,
    ): List<GearAxis> = HORIZONTAL_NEIGHBOUR_OFFSETS.mapNotNull { (dx, dz) ->
        cellAt(x + dx, y, z + dz).gear?.axis
    }

    /** 水平四邻偏移，与 `CustomBlockListener.HORIZONTAL_NEIGHBOURS` 同源。 */
    private val HORIZONTAL_NEIGHBOUR_OFFSETS: List<Pair<Int, Int>> =
        listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)

    // ---------------------------------------------------------------- 帆

    /**
     * 帆的落点由哪条规则算出（诊断 + 单测断言用，不参与结果）。
     */
    enum class SailRule {
        /** 点在**已有帆**上：同一平面内的四邻格，新帆继承被点帆的法线。 */
        EXTEND,

        /** 点在其他方块上：点击面外侧一格，法线 = 点击面。 */
        FACE,
    }

    /**
     * 一格帆的落点。
     *
     * 与 [PlacementTarget] 并列而不是复用它：传动件的成果物是「轴 + clip」，帆的成果物是
     * 「六向法线 + 身份」，两者没有一个能表达对方的字段。硬塞进 [PlacementTarget] 会让
     * `axis` 同时承担"自转轴"和"帆面法线"两种语义，而那正是本轮要消灭的那类混淆。
     *
     * @param identity 帆的身份（16 色之一或帆框），决定放下哪个 CE 方块
     * @param normal   模型可见面的法线（**不是**安装侧、**不是**活版门 facing）
     */
    data class SailTarget(
        val x: Int,
        val y: Int,
        val z: Int,
        val identity: SailIdentity,
        val normal: SailNormal,
        val rule: SailRule,
    )

    /**
     * 帆的解算结果。
     *
     * 失败分支逐个可区分，调用方据此决定「不放 / 不扣物品 / 提示什么」——
     * 尤其 [NoRoom] 与 [Occupied] 必须分开：前者是"平面里四格都满了"，
     * 后者是"这一格被别的东西占了"，玩家看到的提示与处理都不同。
     */
    sealed interface SailResolution {
        /** 放到 [target]。 */
        data class Placed(val target: SailTarget) : SailResolution

        /** 手持物不是帆（不是 16 色，也不是帆框）：本次不归帆链路管。 */
        data object NotSail : SailResolution

        /** 点击面不是六向（`SELF` / 非法值），定不出法线：不放。正常游戏不可达。 */
        data object NotFacing : SailResolution

        /**
         * 被点帆所在平面内的四邻格全占：**不放**。
         *
         * 这里绝不回退成"按点击面放"—— 那会让新帆的法线从平面法线变成某个侧面，
         * 表现就是帆翻面。这条正是本轮要修的错。
         */
        data object NoRoom : SailResolution

        /** 目标格被别的方块/家具占着：不放、不覆盖原方块、不扣物品。 */
        data object Occupied : SailResolution
    }

    /**
     * 瞄准结果 → A4 帆域的 [SailPlacement.Click]。
     *
     * 为什么放在这里而不是各自在预览 / 放置里 `SailPlacement.Click(...)` 拼一遍：
     * 命中点（[Aim.hitX]/[Aim.hitY]/[Aim.hitZ]）决定四邻格的排序，**抄错一个分量**
     * 就会"往右瞄却放到左边"，而这种错在服务端只表现为"顺序不对"，很难发现。
     * 两个入口共用这一个换算，排序输入就不可能不一致。
     *
     * 帆不看 [Aim.snapToSnow]：雪层吸附是传动件"落在台阶顶面"的口径，帆有自己的薄板几何。
     */
    fun sailClick(aim: Aim): SailPlacement.Click = SailPlacement.Click(
        cell = SailPlacement.Cell(aim.x, aim.y, aim.z),
        face = aim.face,
        hitX = aim.hitX,
        hitY = aim.hitY,
        hitZ = aim.hitZ,
    )

    /**
     * 解算一次帆的放置 —— 本体就是 A4 的 [SailPlacement.resolve]，这里只做两件事：
     * 认出"手持的是哪一种帆"，以及把 `Plan` 翻译成带身份与规则标签的 [SailResolution]。
     *
     * **不复制任何一条放置规则**：平面内四邻、按命中点排序、继承法线、四格全占不回退、
     * 目标被占不覆盖，全部只在 [SailPlacement.resolve] 里存在一份。预览与实际放置
     * 共用它，因此"预览摆哪、落下去就在哪"是结构性的，不靠两边各自算对。
     *
     * @param heldCeId 手持物品的 CE id（可带可不带 `create:` 命名空间）
     * @param click    瞄准（见 [sailClick]）
     * @param view     候选格查询：**只读**、必须在拥有该格的区域线程上调用。
     *                 每次解算最多问 5 次（被点格 + 平面四邻），这里做记忆化，
     *                 保证同一个格在同一次解算里只读一次 —— 世界在读与读之间会变，
     *                 读两次就可能出现"判定用的是一个状态、排序用的是另一个"。
     */
    fun resolveSail(
        heldCeId: String?,
        click: SailPlacement.Click,
        view: (x: Int, y: Int, z: Int) -> SailPlacement.CellView,
    ): SailResolution {
        val identity = SailIdentity.fromCeId(heldCeId) ?: return SailResolution.NotSail

        val memo = HashMap<Triple<Int, Int, Int>, SailPlacement.CellView>(8)
        val memoView: (Int, Int, Int) -> SailPlacement.CellView = { x, y, z ->
            memo.getOrPut(Triple(x, y, z)) { view(x, y, z) }
        }

        val clicked = memoView(click.cell.x, click.cell.y, click.cell.z)
        // 点在其他方块上时，法线只能来自点击面；非六向必须在进 resolve 之前单独报出来，
        // 否则会被 resolve 归到 Occupied，日志会把"面读不出来"误报成"格子被占"。
        if (clicked !is SailPlacement.CellView.Sail && SailNormal.fromBlockFace(click.face) == null) {
            return SailResolution.NotFacing
        }
        val rule = if (clicked is SailPlacement.CellView.Sail) SailRule.EXTEND else SailRule.FACE

        return when (val plan = SailPlacement.resolve(click, memoView)) {
            is SailPlacement.Plan.Place -> SailResolution.Placed(
                SailTarget(plan.cell.x, plan.cell.y, plan.cell.z, identity, plan.normal, rule),
            )
            SailPlacement.Plan.NoRoom -> SailResolution.NoRoom
            SailPlacement.Plan.Occupied -> SailResolution.Occupied
        }
    }

    // ---------------------------------------------------------------- 内部工具

    /** 候选方向顺序固定，仅用于"点积相同"时给出确定性结果。 */
    private val DIRECTIONS: List<BlockFace> = listOf(
        BlockFace.EAST, BlockFace.WEST,
        BlockFace.SOUTH, BlockFace.NORTH,
        BlockFace.UP, BlockFace.DOWN,
    )

    /** 轴向候选顺序：先正方向，再反方向。 */
    private val SIGNS = intArrayOf(1, -1)

    /**
     * 除 [exceptAxis] 之外的方向，按**离命中点由近到远**排序。
     *
     * 等价于 Create 的 `IPlacementHelper.orderedByDistanceExceptAxis`：那里比较的是
     * 命中点偏移到「面法线 × 0.5」的距离，展开后就是本方法的点积降序。
     */
    private fun orderedDirections(
        aim: Aim,
        exceptAxis: GearAxis,
    ): List<BlockFace> {
        val dx = aim.hitX - (aim.x + 0.5)
        val dy = aim.hitY - (aim.y + 0.5)
        val dz = aim.hitZ - (aim.z + 0.5)
        return DIRECTIONS
            .filter { axisOf(it) != exceptAxis }
            .sortedByDescending { it.modX * dx + it.modY * dy + it.modZ * dz }
    }

    /** 沿 [axis] 的两个方向（正、反），按离命中点由近到远排序。 */
    private fun orderedAlongAxis(aim: Aim, axis: GearAxis): List<BlockFace> {
        val dx = aim.hitX - (aim.x + 0.5)
        val dy = aim.hitY - (aim.y + 0.5)
        val dz = aim.hitZ - (aim.z + 0.5)
        return DIRECTIONS
            .filter { axisOf(it) == axis }
            .sortedByDescending { it.modX * dx + it.modY * dy + it.modZ * dz }
    }

    /**
     * Create 的 `DiagonalCogHelper.hitOnShaft`：命中点是否落在**中轴柱**里。
     *
     * `AllShapes.SIX_VOXEL_POLE` 是 6 像素宽（0.375 格）的中轴，垂直于轴向的另外两个
     * 坐标都必须落在 `[0.3125, 0.6875]` 之内。点在盘面正中时助手让位，
     * 于是"沿轴再放一颗"由普通放置接手（这就是 Create 的同轴延伸）。
     */
    private fun hitOnShaft(aim: Aim, axis: GearAxis): Boolean {
        val fx = fraction(aim.hitX - aim.x)
        val fy = fraction(aim.hitY - aim.y)
        val fz = fraction(aim.hitZ - aim.z)
        val (a, b) = when (axis) {
            GearAxis.X -> fy to fz
            GearAxis.Y -> fx to fz
            GearAxis.Z -> fx to fy
        }
        return a >= SHAFT_MIN - EPSILON && a <= SHAFT_MAX + EPSILON &&
            b >= SHAFT_MIN - EPSILON && b <= SHAFT_MAX + EPSILON
    }

    /** 格内小数部分，夹到 `[0, 1)`：命中点正好落在格边界时不会得到 1.0。 */
    private fun fraction(v: Double): Double {
        val f = v - kotlin.math.floor(v)
        return if (f >= 1.0) 0.0 else f
    }

    /**
     * 落点合法性：复用 [PlacementRules.validate]（= Create `isValidCogwheelPosition` 的翻译）。
     *
     * 邻居只通过 [cellAt] 问"这一格是什么传动件"，不读方块。
     */
    private fun allowed(
        placing: GearType,
        placingAxis: GearAxis,
        x: Int,
        y: Int,
        z: Int,
        cellAt: (Int, Int, Int) -> Cell,
    ): Boolean = PlacementRules.validate(placing, placingAxis) { dx, dy, dz ->
        cellAt(x + dx, y + dy, z + dz).gear
    }.allowed

    /** (x,y,z) 沿 [dir] 走一格。 */
    private fun step(x: Int, y: Int, z: Int, dir: BlockFace): Triple<Int, Int, Int> =
        Triple(x + dir.modX, y + dir.modY, z + dir.modZ)

    /** (x,y,z) 沿 [first] 与 [second] 各走一格（斜位）。 */
    private fun step(
        x: Int, y: Int, z: Int,
        first: BlockFace,
        second: BlockFace,
    ): Triple<Int, Int, Int> =
        Triple(x + first.modX + second.modX, y + first.modY + second.modY, z + first.modZ + second.modZ)

    /** 轴向正负各走一格。 */
    private fun step(x: Int, y: Int, z: Int, axis: GearAxis, sign: Int): Triple<Int, Int, Int> =
        when (axis) {
            GearAxis.X -> Triple(x + sign, y, z)
            GearAxis.Y -> Triple(x, y + sign, z)
            GearAxis.Z -> Triple(x, y, z + sign)
        }

    /**
     * 助手结果对外报告用的"等效点击面"：沿结果轴的那个面。
     *
     * [dir] 已经就在结果轴上时直接用它（保留方向，例如大齿轮的 `dir`），
     * 否则取轴的正向面 —— 只为 CE 变体 / 外壳姿态服务，[PlacementTarget.axis] 才是权威。
     */
    private fun faceAlong(dir: BlockFace, axis: GearAxis): BlockFace =
        if (axisOf(dir) == axis) dir else positiveFace(axis)

    private fun positiveFace(axis: GearAxis): BlockFace = when (axis) {
        GearAxis.X -> BlockFace.EAST
        GearAxis.Y -> BlockFace.UP
        GearAxis.Z -> BlockFace.SOUTH
    }

    private fun target(
        x: Int, y: Int, z: Int,
        axis: GearAxis,
        face: BlockFace,
        rule: Rule,
    ): PlacementTarget = PlacementTarget(x, y, z, axis, GearType.clipFor(axis), face, rule)

    private fun axisOf(face: BlockFace): GearAxis = when (face) {
        BlockFace.EAST, BlockFace.WEST -> GearAxis.X
        BlockFace.UP, BlockFace.DOWN -> GearAxis.Y
        else -> GearAxis.Z
    }

    /** 中轴柱（6 像素 = 0.375 格）在格内的范围，见 [hitOnShaft]。 */
    private const val SHAFT_MIN = 0.3125
    private const val SHAFT_MAX = 0.6875

    /** 命中点比较容差（Create 用的是 0.001 的 inflate）。 */
    private const val EPSILON = 0.001
}

/**
 * 瞄准结果 → [PlacementHelper.Aim]。
 *
 * @param snapToSnow 该次瞄准的落点是否需要吸附到雪格自身（由调用方按 [SurfaceOffset] 判定）
 */
fun AimTrace.Aim.toPlacementAim(snapToSnow: Boolean = false): PlacementHelper.Aim = PlacementHelper.Aim(
    x = x, y = y, z = z,
    face = face,
    hitX = hitX, hitY = hitY, hitZ = hitZ,
    snapToSnow = snapToSnow,
)
