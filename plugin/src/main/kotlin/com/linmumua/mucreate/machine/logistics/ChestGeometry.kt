package com.linmumua.mucreate.machine.logistics

/**
 * **原版箱子（单箱）的实体渲染几何**，逐条取自官方 1.21.1 客户端字节码。
 *
 * ## 为什么箱子必须单独一层
 *
 * 箱子不是 JSON 立方体：官方 `assets/minecraft/models/block/chest.json` 只有
 * `{"textures": {"particle": "minecraft:block/oak_planks"}}`，**没有任何 `elements`**。
 * 它的外形由 `ChestRenderer`（1.21.1 混淆名 `ghf`）里的 `LayerDefinition` 现场构造。
 * 所以「按模型 JSON 解析」这条路对箱子必然拿不到几何 —— 只能把字节码里的 cuboid 抄下来。
 *
 * ## 证据（`javap -c` 反汇编官方客户端 `ghf.b()`，单箱层定义）
 *
 * ```
 * CubeListBuilder.texOffs(0,19).addBox(1, 0, 1, 14, 10, 14)   → bottom
 * CubeListBuilder.texOffs(0, 0).addBox(1, 0, 0, 14,  5, 14)   → lid
 *      .with Pose PartPose.offset(0, 9, 1)
 * CubeListBuilder.texOffs(0, 0).addBox(7, -2, 14, 2, 4, 1)    → lock
 *      .with Pose PartPose.offset(0, 9, 1)
 * ```
 * `addBox(x, y, z, w, h, d)` 是「起点 + 尺寸」，所以三条 cuboid 展开为（像素，闭区间端点）：
 *
 * | 部件 | x | y | z |
 * |---|---|---|---|
 * | bottom | 1 .. 15 | 0 .. 10 | 1 .. 15 |
 * | lid（已加 offset 0,9,1） | 1 .. 15 | 9 .. 14 | 1 .. 15 |
 * | lock（已加 offset 0,9,1） | 7 .. 9 | 7 .. 11 | 15 .. 16 |
 *
 * 三者并集 = **x 1..15、y 0..14、z 1..16**。
 *
 * ## 朝向
 *
 * `ghf.render` 字节码：`translate(0.5,0.5,0.5)` → `mulPose(rotationDegrees(-facing.toYRot()))`
 * → `translate(-0.5,-0.5,-0.5)`，**没有 Y 翻转**。也就是「绕方块中心按 `-yaw` 转」，
 * 与本项目 yaw 约定（南 0 / 西 90 / 北 180 / 东 270，俯视顺时针）完全一致。
 * 且模型像素 y **向上**（底面 y=0 落在方块底），与箱子碰撞形状
 * `box(1,0,1,15,14,15)` 的 y 0..14 对得上 —— 这是「没有 Y 翻转」的独立交叉验证。
 *
 * ## 明确不支持的形态（返回 Unknown，不猜）
 *
 * **双箱（LEFT/RIGHT）**：层定义是 `c()` / `d()` 两份**不同**的 cuboid（宽 15、只盖半格，
 * 且内侧面剔除）。但「这格是不是双箱的一半、是哪一半」取决于 `ChestBlock.TYPE`，
 * 本模块的 `Target` 拿不到方块状态；拿单箱几何套双箱会明显画错，所以宁可 Unknown。
 *
 * ## 开合：采用「闭合静态几何」策略（这是刻意的，不是遗漏）
 *
 * 盖子的真实渲染是动态的：`lid.xRot = -open · π/2`，`lock` 跟随盖子，
 * 绕 pivot `(0, 9, 1)` 像素的 **X 轴**旋转，`open` 来自 `getOpenNess(partialTick)` ∈ [0,1]。
 *
 * 本模块**没有**开合进度输入，所以策略是：
 * **恒定返回「闭合」状态的静态几何**，并在 [CLOSED_POLICY_NOTE] 里写明。
 *
 * 为什么不用 `ChestBlock.getShape` 来"证明开合无所谓"：那是**碰撞/选取**口径，
 * 用户明确要求框跟随**真实渲染模型**。两者数值虽然接近，但语义不同 ——
 * 拿碰撞形状当渲染几何的真值是偷换。所以这里的数字**只来自 `ChestModel` 的 cuboid**。
 *
 * 代价（如实说明，不宣传实时贴合）：开盖瞬间盖子会抬出这个框，框不会跟着变大。
 * 这是可接受的静态选点几何，而不是"实时开盖贴合"。
 *
 * 本对象只做纯几何，实体/方块状态读取在调用方。
 *
 * @author linmumua
 */
object ChestGeometry {

    /** 开合策略的一句话说明，供日志/回显直接引用，避免各处口径不一。 */
    const val CLOSED_POLICY_NOTE: String =
        "箱子几何取『闭合』静态渲染 cuboid（ChestModel），不跟踪开盖动画"

    /** 一像素 = 1/16 格。 */
    private const val PX = 1.0 / 16.0

    /**
     * 单箱**闭合**状态的像素空间 AABB（三个 cuboid 的并集）。
     *
     * x 1..15 / y 0..14 / z 1..16。注意 z 上界 16 来自 `lock`：它比箱体
     * （z 1..15）向外凸出 1 像素，是真实几何，不是笔误。
     */
    val CLOSED_SINGLE_PIXELS: ModelBounds.Box = ModelBounds.Box(
        minX = 1.0, minY = 0.0, minZ = 1.0,
        maxX = 15.0, maxY = 14.0, maxZ = 16.0,
    )

    /** bottom cuboid（像素）：`addBox(1,0,1, 14,10,14)`。 */
    val BOTTOM_PIXELS: ModelBounds.Box = ModelBounds.Box(1.0, 0.0, 1.0, 15.0, 10.0, 15.0)

    /** lid cuboid（像素，已含 `PartPose.offset(0,9,1)`）：`addBox(1,0,0, 14,5,14)`。 */
    val LID_PIXELS: ModelBounds.Box = ModelBounds.Box(1.0, 9.0, 1.0, 15.0, 14.0, 15.0)

    /** lock cuboid（像素，已含 `PartPose.offset(0,9,1)`）：`addBox(7,-2,14, 2,4,1)`。 */
    val LOCK_PIXELS: ModelBounds.Box = ModelBounds.Box(7.0, 7.0, 15.0, 9.0, 11.0, 16.0)

    /** lid 的旋转 pivot（像素）：`PartPose.offset(0, 9, 1)`。开盖绕它转。 */
    val LID_PIVOT_PIXELS: ModelBounds.Vec3 = ModelBounds.Vec3(0.0, 9.0, 1.0)

    /**
     * 单箱闭合态的世界 AABB。
     *
     * 与 [ModelBounds.toWorldBlock] 的区别：箱子的旋转是**绕方块中心**
     * （字节码 `translate(0.5,0.5,0.5)·rotate·translate(-0.5,-0.5,-0.5)`），
     * 不是绕格最小角，所以不能直接复用方块模型那条路径。
     *
     * @param yawDegrees 放置朝向，本项目口径：南 0 / 西 90 / 北 180 / 东 270
     */
    fun closedSingleWorld(x: Int, y: Int, z: Int, yawDegrees: Double): ModelBounds.Box =
        rotateAboutCenter(CLOSED_SINGLE_PIXELS, x.toDouble(), y.toDouble(), z.toDouble(), yawDegrees)

    /**
     * 像素 AABB → 世界 AABB，按箱子渲染的真实位姿：绕**方块中心**、yaw 取 `-yaw`。
     *
     * 三步与字节码逐条对应：
     * 1. 像素 → 格（`/16`）；
     * 2. 平移到以方块中心为原点（`-0.5`），绕 Y 转 `-yaw`，再平移回来（`+0.5`）；
     * 3. 加上方块整数坐标。
     *
     * 八个角都变换后取 AABB：yaw 是 90° 的倍数时结果仍是精确 AABB，
     * 但保留通用实现，将来若接入非 90° 朝向也不会算错。
     */
    fun rotateAboutCenter(px: ModelBounds.Box, x: Double, y: Double, z: Double, yawDegrees: Double): ModelBounds.Box {
        val points = px.corners().map { corner ->
            var cx = corner.x * PX - 0.5
            val cy = corner.y * PX
            var cz = corner.z * PX - 0.5
            if (yawDegrees != 0.0) {
                val a = Math.toRadians(-yawDegrees)
                val c = Math.cos(a)
                val s = Math.sin(a)
                val nx = cx * c + cz * s
                val nz = -cx * s + cz * c
                cx = nx
                cz = nz
            }
            ModelBounds.Vec3(x + 0.5 + cx, y + cy, z + 0.5 + cz)
        }
        return ModelBounds.Box.ofPoints(points)
            ?: ModelBounds.Box(x, y, z, x + 1.0, y + 1.0, z + 1.0)
    }

    /**
     * 该目标是否属于**无法给出可靠几何**的箱子形态。
     *
     * 只有双箱在这里返回原因：单箱无论开合都返回闭合静态几何（见 [CLOSED_POLICY_NOTE]），
     * 所以开合**不是** Unknown 的理由。
     *
     * @param doubleChest 该格是否为双箱的一半（由调用方从 `ChestBlock.TYPE` 读取；
     *        读不到就传 `false`，按单箱处理并在回显里带上 [CLOSED_POLICY_NOTE]）
     */
    fun unsupportedReason(doubleChest: Boolean): String? =
        if (doubleChest) {
            "双箱（ChestBlock.TYPE=LEFT/RIGHT）的渲染 cuboid 与单箱不同" +
                "（宽 15、只盖半格、内侧面剔除），本模块的 Target 拿不到 TYPE，不能用单箱几何套"
        } else {
            null
        }
}
