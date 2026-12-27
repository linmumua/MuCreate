package com.linmumua.mucreate.sail

import com.linmumua.mucreate.gear.GearAxis

/**
 * 六向帆的**几何换算**：碰撞薄板、帆布面、模型姿态。
 *
 * ## 一张图说清三个东西
 *
 * 一格被切成 16 份。对某个 `normal`：
 *
 * - **碰撞薄板**（[plateBox]）恒占 `-normal` 一侧的 3/16 厚板 —— 这就是载体
 *   `minecraft:iron_trapdoor` 那六个固定原版状态的真实 AABB（见 [SailCarrier]）；
 * - **帆布面**（[canvasBox]）是 1/16 厚的一片，贴在薄板**朝 +normal 的那一面**，
 *   也就是薄板的内表面。它不越出格子：帆框从帆布往 +normal 方向延伸约 4/16，
 *   全部落在格子内部，不会伸进相邻方块（见类尾的「未验证」）。
 * - **包视觉的目标平面**（[canvasPlane]）：载体方块 `transparent: true` 客户端不画几何，
 *   所以静态帆 / 预览 / 风车装配都由插件发包画帆布，它们要落到的就是这条平面。
 *   另有 [modelRotationX] / [modelYawDegrees] 给出"帆布朝 +normal"的模型朝向表。
 *
 * ## 为什么帆布贴内表面而不是外表面
 *
 * 外表面（`-normal` 那一侧、贴相邻方块）看起来更"外露"，但会把帆框推到相邻方块里；
 * 贴内表面时帆布正好落在玩家能站/能碰的那个面上（例如 `normal=UP` 时帆布顶面恰在
 * `y=3/16`，与碰撞板顶面重合），帆框则朝格内展开。视觉与碰撞在**玩家真正接触的那个面**
 * 上对齐，这是本轮要求的"不许差半格"的可检验形式。
 *
 * ## 未验证 / 刻意允许（本轮无法离线取证）
 *
 * 1. **帆框允许超出薄板**。帆模型 `y 5..9` 的框宽 4/16，比 3/16 的薄板厚，所以帆框
 *    **必然**有一部分落在薄板之外 —— 这是允许的：要求是"帆布不居中漂移、与碰撞面重合"，
 *    不是"整片帆塞进 3/16"。帆框仍留在格子内，不会伸进相邻方块。
 *    **不要**为了"塞进薄板"去压扁模型或改 [canvasBox]。
 * 2. 载体方块是 `transparent: true`（`blocks/carriers.yml` 头注：客户端不画任何几何），
 *    所以视觉是**包显示**而不是方块模型。[canvasPlane] 给的是目标平面（中心 + 三基向量），
 *    具体 ItemDisplay 姿态由 [SailDisplay] 用已验证的 CE 客户端链给出。
 *
 * @author linmumua
 */
object SailGeometry {

    /** 薄板厚度：3/16 格（`iron_trapdoor` 的真实板厚）。 */
    const val PLATE_THICKNESS: Double = 3.0 / 16.0

    /** 帆布厚度：1/16 格。 */
    const val CANVAS_THICKNESS: Double = 1.0 / 16.0

    /**
     * 一格内的轴对齐盒（单位：格）。
     *
     * 刻意不复用 `org.bukkit.util.BoundingBox`：那是可变对象，且 Bukkit 类在纯单测里
     * 需要服务端桩；这里的几何要能在没有任何服务端的环境下直接算。
     */
    data class Box(
        val minX: Double, val minY: Double, val minZ: Double,
        val maxX: Double, val maxY: Double, val maxZ: Double,
    ) {

        /** 点是否在盒内（含边界）。 */
        fun contains(x: Double, y: Double, z: Double): Boolean =
            x >= minX - EPS && x <= maxX + EPS &&
                y >= minY - EPS && y <= maxY + EPS &&
                z >= minZ - EPS && z <= maxZ + EPS

        /** 另一盒是否完全落在本盒内（用于「视觉必须落在薄板内」这类断言）。 */
        fun containsAll(other: Box): Boolean =
            other.minX >= minX - EPS && other.maxX <= maxX + EPS &&
                other.minY >= minY - EPS && other.maxY <= maxY + EPS &&
                other.minZ >= minZ - EPS && other.maxZ <= maxZ + EPS

        /** 整体平移。 */
        fun offset(dx: Double, dy: Double, dz: Double): Box =
            Box(minX + dx, minY + dy, minZ + dz, maxX + dx, maxY + dy, maxZ + dz)

        /** 中心点。 */
        val centerX: Double get() = (minX + maxX) / 2
        val centerY: Double get() = (minY + maxY) / 2
        val centerZ: Double get() = (minZ + maxZ) / 2
    }

    private const val EPS = 1.0e-9

    // ---------------------------------------------------------------- 碰撞薄板

    /**
     * 该法线对应的碰撞薄板（格内局部坐标 0..1）。
     *
     * 数值逐条来自 P0 实测的原版 `iron_trapdoor` 六个固定状态的真实 AABB：
     *
     * | normal | 原版状态要点 | 薄板 |
     * |---|---|---|
     * | UP | `half=bottom,open=false` | `y 0..3/16` |
     * | DOWN | `half=top,open=false` | `y 13/16..1` |
     * | NORTH | `facing=north,open=true` | `z 13/16..1` |
     * | SOUTH | `facing=south,open=true` | `z 0..3/16` |
     * | WEST | `facing=west,open=true` | `x 13/16..1` |
     * | EAST | `facing=east,open=true` | `x 0..3/16` |
     *
     * 规律：**板恒在 `-normal` 一侧**。`normal` 是模型可见面法线，不是板所在侧。
     */
    fun plateBox(normal: SailNormal): Box = when (normal) {
        SailNormal.UP -> Box(0.0, 0.0, 0.0, 1.0, PLATE_THICKNESS, 1.0)
        SailNormal.DOWN -> Box(0.0, 1.0 - PLATE_THICKNESS, 0.0, 1.0, 1.0, 1.0)
        SailNormal.NORTH -> Box(0.0, 0.0, 1.0 - PLATE_THICKNESS, 1.0, 1.0, 1.0)
        SailNormal.SOUTH -> Box(0.0, 0.0, 0.0, 1.0, 1.0, PLATE_THICKNESS)
        SailNormal.WEST -> Box(1.0 - PLATE_THICKNESS, 0.0, 0.0, 1.0, 1.0, 1.0)
        SailNormal.EAST -> Box(0.0, 0.0, 0.0, PLATE_THICKNESS, 1.0, 1.0)
    }

    /** 世界坐标下的碰撞薄板。 */
    fun plateBoxAt(normal: SailNormal, x: Int, y: Int, z: Int): Box =
        plateBox(normal).offset(x.toDouble(), y.toDouble(), z.toDouble())

    // ---------------------------------------------------------------- 帆布面

    /**
     * 帆布片（1/16 厚）在格内的位置：贴在薄板**朝 +normal 的内表面**上。
     *
     * 六个值（全部落在格子内部，不越界）：
     * `UP y2..3`、`DOWN y13..14`、`NORTH z13..14`、`SOUTH z2..3`、
     * `WEST x13..14`、`EAST x2..3`（单位 1/16 格）。
     */
    fun canvasBox(normal: SailNormal): Box {
        val plate = plateBox(normal)
        // normal 沿其轴的正负决定帆布贴在薄板的哪一面：正方向 → 贴 max 面，负方向 → 贴 min 面
        return when (normal.axis) {
            GearAxis.Y ->
                if (normal == SailNormal.UP) {
                    Box(0.0, plate.maxY - CANVAS_THICKNESS, 0.0, 1.0, plate.maxY, 1.0)
                } else {
                    Box(0.0, plate.minY, 0.0, 1.0, plate.minY + CANVAS_THICKNESS, 1.0)
                }
            GearAxis.X ->
                if (normal == SailNormal.EAST) {
                    Box(plate.maxX - CANVAS_THICKNESS, 0.0, 0.0, plate.maxX, 1.0, 1.0)
                } else {
                    Box(plate.minX, 0.0, 0.0, plate.minX + CANVAS_THICKNESS, 1.0, 1.0)
                }
            GearAxis.Z ->
                if (normal == SailNormal.SOUTH) {
                    Box(0.0, 0.0, plate.maxZ - CANVAS_THICKNESS, 1.0, 1.0, plate.maxZ)
                } else {
                    Box(0.0, 0.0, plate.minZ, 1.0, 1.0, plate.minZ + CANVAS_THICKNESS)
                }
        }
    }

    /** 世界坐标下的帆布片。 */
    fun canvasBoxAt(normal: SailNormal, x: Int, y: Int, z: Int): Box =
        canvasBox(normal).offset(x.toDouble(), y.toDouble(), z.toDouble())

    /** 帆布面中心（格内局部坐标）。模型 / 预览把它当作要落到的目标点。 */
    fun canvasCenter(normal: SailNormal): Triple<Double, Double, Double> {
        val c = canvasBox(normal)
        return Triple(c.centerX, c.centerY, c.centerZ)
    }

    // ---------------------------------------------------------------- 模型姿态

    /**
     * 模型绕 X 的旋转（度）。`0` = 帆布水平朝上，`180` = 帆布水平朝下，`90` = 帆布竖直。
     *
     * 竖向两态是**确定值**：与本项目既有 CE 家具变体完全一致
     * （`ground` = 无旋转，`ceiling` = `rotation: 180,0,0`，由 `WindmillVariantPoseTest` 锁定），
     * 所以 `normal=UP` 取 0、`normal=DOWN` 取 180 有既有实现作证。
     */
    fun modelRotationX(normal: SailNormal): Int = if (normal == SailNormal.DOWN) 180 else if (normal.isVertical) 0 else 90

    /**
     * 模型绕 Y 的旋转（度），**只对横向四态有意义**；竖向两态恒 0。
     *
     * 取值直接采用项目既有口径（[com.linmumua.mucreate.placement.FurniturePlacementPlan.wallYaw]）：
     * 南 0 / 西 90 / 北 180 / 东 270。CE 家具正是用「元素 `rotation: 90,0,0` + 家具 yaw」
     * 摆出贴墙帆，所以这里沿用同一套 yaw 数值，A3 / A7 拿到就能直接喂进既有姿态链。
     *
     * **注意**：这是项目内部 yaw，不等于 Minecraft 方块模型 JSON 的 `y` 字段
     * （后者与 CE 元素 `Ry(−yaw)` 的复合方向差一个符号）。包显示侧要用它时，
     * 需与 A1/A3 既有的显示约定对一次，见类尾「未验证」第 2 条。
     */
    fun modelYawDegrees(normal: SailNormal): Int = when (normal) {
        SailNormal.UP, SailNormal.DOWN -> 0
        SailNormal.SOUTH -> 0
        SailNormal.WEST -> 90
        SailNormal.NORTH -> 180
        SailNormal.EAST -> 270
    }

    /**
     * 竖向帆的**模型位移**（格为单位），把模型里的帆布摆到 [canvasBox] 上。
     *
     * 推导：帆模型 `create:block/<color>_sail` 里帆布元素是
     * `from [0,9,0] to [16,10,16]`（1 像素厚、满格宽），即帆布在模型坐标里恒占
     * `y 9/16..10/16`，中心 `y=9.5/16`。
     *
     * - `normal=UP`（模型不旋转）：帆布中心 `9.5/16` → 目标 `2.5/16`，`dy = -7/16 = -0.4375`；
     * - `normal=DOWN`（绕 X 转 180）：帆布翻到 `y 6/16..7/16`，中心 `6.5/16` →
     *   目标 `13.5/16`，`dy = +7/16 = +0.4375`。
     *
     * 横向四态需要同样的 `±7/16`，但方向落在 X / Z 轴上，且与模型 `y` 字段的符号耦合，
     * 因此这里**只返回竖向两态的确定值**，横向返回 null 而不是猜一个数。
     *
     * @return `(dx, dy, dz)`；横向四态返回 null
     */
    fun modelTranslation(normal: SailNormal): Triple<Double, Double, Double>? = when (normal) {
        SailNormal.UP -> Triple(0.0, -7.0 / 16.0, 0.0)
        SailNormal.DOWN -> Triple(0.0, 7.0 / 16.0, 0.0)
        else -> null
    }

    // ---------------------------------------------------------------- 包视觉的目标平面

    /**
     * 帆布面在世界里的位置与朝向 —— **包显示（ItemDisplay）要落到的目标**。
     *
     * 载体方块是 `transparent: true`（客户端不画几何，见 `blocks/carriers.yml` 头注），
     * 所以静态帆、预览、风车装配都必须由插件发包画出帆布。它们唯一需要从几何层拿到的
     * 就是这条：帆布的中心在哪、法线朝哪、平面内的两个基向量是什么。
     * 这样"视觉落在薄板内"不再靠每处各调一个 translation 去凑。
     *
     * @property centerX / centerY / centerZ 帆布片中心（世界坐标）
     * @property normalX / normalY / normalZ 帆布面法线（单位向量，等于 `normal` 方向）
     * @property rightX / rightY / rightZ 平面内第一基向量（水平轴，`normal` 为竖直时取 +X）
     * @property upX / upY / upZ 平面内第二基向量（`normal × right` 归一化后的竖直分量）
     */
    data class CanvasPlane(
        val centerX: Double, val centerY: Double, val centerZ: Double,
        val normalX: Double, val normalY: Double, val normalZ: Double,
        val rightX: Double, val rightY: Double, val rightZ: Double,
        val upX: Double, val upY: Double, val upZ: Double,
    )

    /**
     * 该格该法线的帆布目标平面。
     *
     * 基向量按右手系给出（`right × up = normal`），渲染侧把模型的"右"对齐 [CanvasPlane.rightX]、
     * "上"对齐 [CanvasPlane.upX]，帆布就正落在薄板内。分档取基：
     *
     * - **竖向两态**（帆布水平）：`right = +X`，`up = normal × right`（UP 得 -Z、DOWN 得 +Z）；
     * - **横向四态**（帆布竖直）：`up = +Y`（帆布的"上"永远是世界的上），`right = up × normal`。
     *
     * 横向四态刻意不用"法线 × 固定右向量"：那样 NORTH/WEST 的 `up` 会算成朝下，
     * 帆布上下颠倒，而帆布纹理是有方向的（帆框在下方）。
     */
    fun canvasPlane(normal: SailNormal, x: Int, y: Int, z: Int): CanvasPlane {
        val box = canvasBoxAt(normal, x, y, z)
        val (nx, ny, nz) = when (normal) {
            SailNormal.UP -> Triple(0.0, 1.0, 0.0)
            SailNormal.DOWN -> Triple(0.0, -1.0, 0.0)
            SailNormal.NORTH -> Triple(0.0, 0.0, -1.0)
            SailNormal.SOUTH -> Triple(0.0, 0.0, 1.0)
            SailNormal.WEST -> Triple(-1.0, 0.0, 0.0)
            SailNormal.EAST -> Triple(1.0, 0.0, 0.0)
        }
        val rx: Double
        val ry: Double
        val rz: Double
        val ux: Double
        val uy: Double
        val uz: Double
        if (normal.isVertical) {
            // right = +X，up = normal × right
            rx = 1.0; ry = 0.0; rz = 0.0
            ux = ny * 0.0 - nz * 0.0
            uy = nz * 1.0 - nx * 0.0
            uz = nx * 0.0 - ny * 1.0
        } else {
            // up = +Y，right = up × normal
            ux = 0.0; uy = 1.0; uz = 0.0
            rx = uy * nz - uz * ny
            ry = uz * nx - ux * nz
            rz = ux * ny - uy * nx
        }
        return CanvasPlane(
            centerX = box.centerX, centerY = box.centerY, centerZ = box.centerZ,
            normalX = nx, normalY = ny, normalZ = nz,
            rightX = rx, rightY = ry, rightZ = rz,
            upX = ux, upY = uy, upZ = uz,
        )
    }
}
