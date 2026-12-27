package com.linmumua.mucreate.gear

import org.bukkit.block.BlockFace

/**
 * 传动方向的**唯一**换算处：世界轴口径与朝外局部半轴口径分列，互不混同。
 *
 * ## 为什么必须有两套口径
 *
 * 同一个"半轴往哪个方向转"的问题，在两个地方用的是不同的坐标约定：
 *
 * - **网络侧（世界轴口径）**：求解器与 Create 的 `RotationPropagator` 一样，只认
 *   "绕该轴**正方向**（+X / +Y / +Z）的带符号转速"。符号为正 = 按右手定则绕 +轴转。
 * - **渲染侧（朝外局部半轴口径）**：模型里每根半轴骨骼的 local +Y（ItemDisplay 路径里是 +Z）
 *   已经被 `orient_<d>` 骨骼转到**朝外**方向 `d̂`，所以给它加的角度是"绕 `d̂` 转"。
 *
 * `d̂` 与 +轴 的关系是 `d̂ = axisSign(d̂) × Â`，于是同一份转速在两侧的符号差一个
 * [axisSign]：**绕朝外方向转 a 度 == 绕 +轴转 `a × axisSign` 度**。
 * 两套口径的互换只走 [worldToOutward] / [outwardToWorld]，任何地方都不许自己再乘一次 ±1。
 *
 * ## 权威真值来源（已核字节码，不是推演）
 *
 * 齿轮箱端口符号来自 Create 6.x 两处**同一条**公式，二者逐句一致：
 *
 * 1. 传播侧 `.tmp_decomp/gearbox/rotsrc/.../RotationPropagator.java` 的
 *    `getAxisModifier(be, direction)`（约 165~177 行）：
 *    ```java
 *    Direction source = ((DirectionalShaftHalvesBlockEntity) be).getSourceFacing();
 *    if (be instanceof GearboxBlockEntity)
 *        return direction.getAxis() == source.getAxis()
 *            ? (direction == source ? 1.0f : -1.0f)
 *            : (direction.getAxisDirection() == source.getAxisDirection() ? -1.0f : 1.0f);
 *    ```
 *    并且 `getAxisModifier` 在 `!be.hasSource() && !be.isSource()` 时**先**返回 `1.0f`。
 * 2. 渲染侧 `.tmp_decomp/gearbox/cls/.../gearbox/GearboxVisual.class` 的 `getSpeed(Direction d)`：
 *    ```java
 *    float speed = blockEntity.getSpeed();
 *    if (speed != 0 && sourceFacing != null) {
 *        if (sourceFacing.getAxis() == d.getAxis()) {
 *            speed *= (sourceFacing == d) ? 1.0f : -1.0f;
 *        } else if (sourceFacing.getAxisDirection() == d.getAxisDirection()) {
 *            speed *= -1.0f;
 *        }
 *    }
 *    ```
 *    随后 `RotatingInstance.setup(be, d.getAxis(), speed)` —— **旋转轴取的是 `d.getAxis()`
 *    这个规范正轴**，符号就是世界轴口径。这就是"网络端口符号与渲染局部轴共用同一方向工具"
 *    的字节码依据：两处本来就是同一条公式。
 *
 * `source`（[getSourceFacing]）的语义已由
 * `.tmp_decomp/gearbox/cls/.../base/DirectionalShaftHalvesBlockEntity.class` 核实：
 * `Direction.getNearest(source.subtract(pos))`，即**从本块指向上游邻居**的方向；
 * 没有上游时 `GearboxVisual.updateSourceFacing()` 把它置为 `null`（符号不翻转）。
 *
 * ## 本实现刻意不照抄的两张"表"
 *
 * - 旧 `SpinBones.GEARBOX_FACES`（E/W 同号、S/N 同号）只对应"来源面是 EAST 或 NORTH"
 *   这一种情形，来源面换成 WEST / SOUTH 时整张表要**整体取反**。见 [gearboxPortOutwardSign]。
 * - 规划报告里"相邻端恒同向"与部分 X/Z 符号表自相矛盾，不采用；以本节公式为唯一权威。
 *
 * @author linmumua
 */
object GearDirection {

    /**
     * 6 个正交面，顺序与 Create 的 `Iterate.directions` 一致（下、上、北、南、西、东）。
     *
     * 顺序有意义：Create 用 `Direction.values()` / `Iterate.directions` 遍历半轴，
     * 本插件按同一顺序枚举端口，测试与诊断输出的顺序才能和原版对照。
     */
    val ALL_FACES: List<BlockFace> = listOf(
        BlockFace.DOWN,
        BlockFace.UP,
        BlockFace.NORTH,
        BlockFace.SOUTH,
        BlockFace.WEST,
        BlockFace.EAST,
    )

    /** 4 个水平面（Create 的 `Iterate.horizontalDirections`）。 */
    val HORIZONTAL_FACES: List<BlockFace> = listOf(
        BlockFace.SOUTH,
        BlockFace.WEST,
        BlockFace.NORTH,
        BlockFace.EAST,
    )

    /** [face] 的单位向量（世界坐标，北 = −Z、南 = +Z、东 = +X、上 = +Y）。 */
    fun vectorOf(face: BlockFace): Triple<Int, Int, Int> = Triple(face.modX, face.modY, face.modZ)

    /**
     * 单位向量 → 面；不是 6 个正交单位向量之一时返回 null。
     *
     * 与 `GearType.faceOf` 的区别：那个是给"已知必是单位向量"的调用方用的、带兜底；
     * 这里返回 null 是因为齿轮箱的端口与来源面**允许缺失**（共位安装、未求解），
     * 缺失必须能被调用方分辨，不能悄悄变成 DOWN。
     */
    fun faceOf(vector: Triple<Int, Int, Int>): BlockFace? =
        ALL_FACES.firstOrNull { vectorOf(it) == vector }

    /** [face] 所在的轴。 */
    fun axisOf(face: BlockFace): GearAxis = GearAxis.of(face)

    /**
     * [face] 相对**规范正轴**的符号：`+1` 表示 `face` 就是这个轴的正方向（EAST / UP / SOUTH）。
     *
     * 等价于 `Direction.getAxisDirection() == POSITIVE`。它是世界轴口径与朝外局部口径之间
     * 唯一的换算因子，也是 `getAxisModifier` 里那个 `getAxisDirection()` 比较的落地形式。
     */
    fun axisSign(face: BlockFace): Int = if (face.modX + face.modY + face.modZ > 0) 1 else -1

    /**
     * 齿轮箱 [rotationAxis] 形态下的 4 个端口面。
     *
     * 依据 `GearboxBlock.hasShaftTowards(face) = face.getAxis() != AXIS`（已核字节码）：
     * 半轴只出现在**垂直于自转轴**的四个面上。
     * - AXIS = Y → E / W / S / N（水平十字，普通齿轮箱）
     * - AXIS = X → U / D / S / N
     * - AXIS = Z → U / D / E / W
     */
    fun gearboxPorts(rotationAxis: GearAxis): List<BlockFace> =
        ALL_FACES.filter { axisOf(it) != rotationAxis }

    /** [face] 是否是 [rotationAxis] 形态齿轮箱的半轴端口。 */
    fun isGearboxPort(rotationAxis: GearAxis, face: BlockFace): Boolean = axisOf(face) != rotationAxis

    /**
     * 齿轮箱某个半轴端口的**世界轴口径**符号（`+1` / `-1`），沿自转轴的面返回 `0`（没有半轴）。
     *
     * 逐句对齐 `RotationPropagator.getAxisModifier`：
     * 1. 端口不在半轴上 → 没有这条边 → `0`；
     * 2. **没有上游来源面**（`source == null`）→ `+1`，对应原版
     *    `!be.hasSource() && !be.isSource()` 的提前返回。这是"还没接通"的正常情形，
     *    不是兜底猜测：原版此时也确实不做任何翻转；
     * 3. 来源面本身不在半轴上（例如曲柄共位装在齿轮箱轴心，`getSourceFacing` 退化成
     *    `Direction.getNearest(0,0,0)`）→ 原版对该情形没有定义，这里按第 2 条处理，返回 `+1`；
     * 4. 端口与来源面**同轴**：同向 `+1`、反向 `-1`（对面那根半轴与来源轴反向转动）；
     * 5. 端口与来源面**异轴**：两者 `axisDirection` 相同 `-1`、相反 `+1`。
     *
     * 第 4、5 条合起来有一个可直接验证的推论：整张表只有两种取值形态，且互为取反 ——
     * 来源面属于 `{+A, -B}` 时是基准表，属于 `{-A, +B}` 时整体取反
     * （`A`/`B` 为垂直于自转轴的两个轴，见 [gearboxPortOutwardSign]）。
     *
     * @param rotationAxis 该齿轮箱的自转轴（方块 AXIS 属性）
     * @param source 从该齿轮箱**指向上游邻居**的单位向量；`null` 表示尚未确定来源
     * @param port 从该齿轮箱指向**目标邻居**的单位向量
     */
    fun gearboxPortWorldSign(
        rotationAxis: GearAxis,
        source: Triple<Int, Int, Int>?,
        port: Triple<Int, Int, Int>,
    ): Int {
        val portFace = faceOf(port) ?: return 0
        if (!isGearboxPort(rotationAxis, portFace)) return 0
        val sourceFace = source?.let(::faceOf) ?: return 1
        if (!isGearboxPort(rotationAxis, sourceFace)) return 1
        return if (axisOf(sourceFace) == axisOf(portFace)) {
            if (sourceFace == portFace) 1 else -1
        } else {
            if (axisSign(sourceFace) == axisSign(portFace)) -1 else 1
        }
    }

    /**
     * 世界轴口径符号 → 朝外局部半轴口径（渲染骨骼角度用的符号）。
     *
     * 换算就是乘 [axisSign]：骨骼被 `orient_<d>` 转到朝外方向 `d̂` 后，
     * "绕 +轴转 s"等价于"绕 `d̂` 转 `s × axisSign(d̂)`"。
     */
    fun worldToOutward(worldSign: Int, face: BlockFace): Int = worldSign * axisSign(face)

    /** [worldToOutward] 的逆运算（对 ±1 而言是自逆，保留成对的方法是为了调用处语义清楚）。 */
    fun outwardToWorld(outwardSign: Int, face: BlockFace): Int = outwardSign * axisSign(face)

    /**
     * 齿轮箱某个半轴端口的**朝外局部半轴口径**符号（渲染用），沿自转轴的面返回 `0`。
     *
     * 与 [gearboxPortWorldSign] 是同一张表的两种写法，不是两套规则。
     *
     * 来源面属于 `{+A, -B}`（`A`/`B` = 垂直于自转轴的两个轴）时，朝外表为
     * `{+A: +1, -A: +1, +B: -1, -B: -1}`；属于 `{-A, +B}` 时整体取反。
     * 以 AXIS = Y、来源面 EAST 为例：`E +1 / W +1 / S -1 / N -1` —— 这正是旧
     * `SpinBones.GEARBOX_FACES` 写死的那张表；来源面换成 WEST 或 SOUTH 时它会整体取反，
     * 旧实现漏掉的正是这一半。
     */
    fun gearboxPortOutwardSign(
        rotationAxis: GearAxis,
        sourceFace: BlockFace?,
        portFace: BlockFace,
    ): Int {
        val world = gearboxPortWorldSign(rotationAxis, sourceFace?.let(::vectorOf), vectorOf(portFace))
        return if (world == 0) 0 else worldToOutward(world, portFace)
    }

    /**
     * 齿轮箱 [rotationAxis] 形态下 4 个端口的完整世界轴口径符号表（诊断与测试用）。
     *
     * 顺序与 [gearboxPorts] 一致。
     */
    fun gearboxPortWorldTable(rotationAxis: GearAxis, sourceFace: BlockFace?): Map<BlockFace, Int> =
        gearboxPorts(rotationAxis).associateWith {
            gearboxPortWorldSign(rotationAxis, sourceFace?.let(::vectorOf), vectorOf(it))
        }

    /** 齿轮箱 [rotationAxis] 形态下 4 个端口的完整朝外局部口径符号表（渲染与测试用）。 */
    fun gearboxPortOutwardTable(rotationAxis: GearAxis, sourceFace: BlockFace?): Map<BlockFace, Int> =
        gearboxPorts(rotationAxis).associateWith { gearboxPortOutwardSign(rotationAxis, sourceFace, it) }

    /**
     * **旋转层的自转手性**：同一份世界轴口径角度，方案 B 展示实体实际画出来的方向与 +轴同向为 `+1`、反向为 `-1`。
     *
     * 这是它存在的唯一理由：[gearboxPortOutwardSign] 只回答"网络端口相对来源面翻不翻"，
     * 而"该轴的自转在屏幕上朝哪边转"由旋转层的基座四元数决定 ——
     * 两者相乘才是渲染角度。缺这一项时四根半轴之间的**相对**关系仍然对，
     * 但与同轴相邻贯通件的接缝会错开（见 [gearboxPortRenderSign] 的 KDoc）。
     *
     * 依据 `SpinLayerDisplay.baseRotationFor` 的基座（代码 + `SpinLayerMathTest` 已钉）：
     * - Y → 单位阵：模型局部 +Y 仍是世界 +Y ⇒ 同向；
     * - X → `rotationZ(+90°)`：`R_z(90°)·(0,1,0) = (−1,0,0)`，局部 +Y 被送到 **−X** ⇒ 反向；
     * - Z → `rotationX(+90°)`：`R_x(90°)·(0,1,0) = (0,0,1)`，局部 +Y 被送到 +Z ⇒ 同向。
     *
     * 旋转层的自转恒是"绕模型局部 +Y"，所以只有 X 轴会把世界轴口径的符号翻过来。
     */
    fun spinVisualHandedness(axis: GearAxis): Int = when (axis) {
        GearAxis.X -> -1
        GearAxis.Y, GearAxis.Z -> 1
    }

    /**
     * 齿轮箱某个半轴端口的**模型角符号**（`-1` / `+1`，沿自转轴的面返回 `0`）：
     * 朝外口径 [gearboxPortOutwardSign] 再乘该端口的自转手性 [spinVisualHandedness]。
     *
     * ## 为什么必须再乘一手性（与 [gearboxPortOutwardSign] 的差别在哪里）
     *
     * 半轴模型沿 +Z 伸出，运动层用 `baseRotation(face) · R_z(θ)` 把它摆到朝外方向，
     * 于是 θ 是"绕**朝外方向** d̂ 转"；换成世界口径就是"绕 +轴 转 `θ × axisSign(d̂)`"。
     * 而同一根轴上的相邻贯通件由旋转层画：它恒绕模型局部 +Y 转 angle，
     * 基座把局部 +Y 送到 `handedness(轴) × 轴`，即世界口径"绕 +轴 转 `angle × handedness`"。
     *
     * 接缝要求这两者**逐个矩阵相等**（同一根轴的两段必须看起来是连续转动的），
     * 因此模型角必须满足 `θ × axisSign(d̂) = angle × handedness(轴)`：
     * `θ = 世界角 × axisSign(d̂) × handedness(轴)`。
     * 前两项就是 [gearboxPortOutwardSign]，缺的第三项正是本函数补上的 —— 只有轴 = X 时它是 `-1`，
     * 表现为"东/西两根半轴与同轴贯通件反向"。
     *
     * 明确不动的东西：端口表（哪根与哪根同向）仍是 [gearboxPortOutwardSign]，
     * 网络 ratio、来源面、运动层的 `gearboxBaseRotation` 都不参与这次换算。
     */
    fun gearboxPortRenderSign(
        rotationAxis: GearAxis,
        sourceFace: BlockFace?,
        portFace: BlockFace,
    ): Int {
        val outward = gearboxPortOutwardSign(rotationAxis, sourceFace, portFace)
        return if (outward == 0) 0 else outward * spinVisualHandedness(axisOf(portFace))
    }

    /** 齿轮箱 [rotationAxis] 形态下 4 个端口的完整模型角符号表（渲染与测试用）。 */
    fun gearboxPortRenderTable(rotationAxis: GearAxis, sourceFace: BlockFace?): Map<BlockFace, Int> =
        gearboxPorts(rotationAxis).associateWith { gearboxPortRenderSign(rotationAxis, sourceFace, it) }

    /**
     * **基准来源面**：`null`（来源未知）时渲染侧采用的代表面。
     *
     * 为什么需要它，而不是让渲染侧也用 [gearboxPortWorldSign] 的"无源 ⇒ 全部 +1"：
     * 那一条是**传播期**的口径（原版 `getAxisModifier` 在 `!hasSource()` 时提前返回 `1.0f`），
     * 语义是"这个齿轮箱还没接到动力，别翻转任何东西"。而渲染侧遇到 `null` 通常意味着
     * "已经接通、只是来源面还没传到渲染层"，此时把四根半轴全按不翻转画出来，
     * 会让同轴的一对（E/W）画成**同向**，与锥齿轮的机械事实相反。
     *
     * 所以渲染侧在未知时取"垂直于自转轴的两个轴中第一个轴的正方向面"作为代表面，
     * 它属于基准类 `{+A, -B}`，得到的表就是历史上写死的那张：
     * AXIS = Y → EAST → `E+1 / W+1 / S-1 / N-1`（= 旧 `SpinBones.GEARBOX_FACES`）；
     * AXIS = X → UP → `U+1 / D+1 / S-1 / N-1`；AXIS = Z → EAST → `E+1 / W+1 / U-1 / D-1`。
     *
     * 三者的形态一致：轴 A 上的两面同号、轴 B 上的两面同号、两轴之间反号。
     * 接上真实来源面后这张表可能整体取反（见 [gearboxPortOutwardSign]），
     * 相对关系不变，所以未知时的选择不会画错"哪两根同向"。
     */
    fun baseSourceFace(rotationAxis: GearAxis): BlockFace {
        // A = 轴序 (X, Y, Z) 中第一个不等于自转轴的轴
        val a = GearAxis.entries.first { it != rotationAxis }
        return ALL_FACES.first { axisOf(it) == a && axisSign(it) > 0 }
    }
}
