package com.linmumua.mucreate.valuebox

import kotlin.math.abs

/**
 * 数值框（Create `ScrollValueBehaviour`）的纯计算：槽位几何 + 步进钳位。不依赖 Bukkit，可直接单测。
 *
 * 数据全部来自 create-1.21.1-6.0.10.jar 反编译：
 * - 创造马达 `CreativeMotorBlockEntity$MotorValueBox`：southLocation = voxel(8, 8, 12.5)，
 *   `getLocalOffset` 再沿 FACING 法向平移 -1/16；`isSideActive`：侧面轴 ≠ FACING 轴，且 FACING 水平时排除 DOWN。
 * - 转速控制器 `SpeedControllerBlockEntity$ControllerValueBoxTransform`：southLocation = voxel(8, 11, 15.5)，
 *   `isSideActive`：只有水平面，且侧面轴 ≠ HORIZONTAL_AXIS（输入轴）。
 * - 两者 `getScale()` = 0.5；`ValueBoxTransform.testHit` 判据为「命中点到槽中心距离 < scale / 2」。
 * - 两者范围 ±256（马达常量 MAX_SPEED=256；控制器取 `CKinetics.maxRotationSpeed` 默认 256），默认 16。
 * - Create 面板 `setValueSettings` 取 max(1, v) 并按行决定正负 → 合法值为 |v| ∈ [1, 256]，没有 0。
 * - 本项目调值改为拖动（见 [dragValue]），不再使用滚轮步进。
 *
 * 坐标约定：方块本地坐标 [0,1]³，方向用单位向量 Triple(x, y, z)。
 *
 * @author linmumua
 */
object ValueBoxMath {

    enum class Machine(val ceId: String) {
        CREATIVE_MOTOR("creative_motor"),
        SPEED_CONTROLLER("rotation_speed_controller"),
    }

    const val MAX_VALUE = 256
    const val DEFAULT_VALUE = 16
    /** 拖动灵敏度：指针在画布上横向移动多少逻辑像素算一档。 */
    const val DRAG_PX_PER_STEP = 1.0
    /** 槽半宽（格）= scale(0.5) / 2。只用于「准星是否压在框本体上」（见 [SlotHit.BOX]）。 */
    const val SLOT_HALF = 0.25

    /** 面内坐标的浮点容差：射线命中外表面时 hitPosition 可能落在 [0,1] 外一点点。 */
    private const val SURFACE_EPS = 1e-6

    // ------------------------------------------------------------ 机械臂角标（只有四角，没有数值）

    /**
     * 机械臂「分配方法」框中心离方块底面的高度（纹理像素）。
     *
     * 反编译依据（create-1.21.1-6.0.10.jar，`ArmBlockEntity$SelectionModeValueBox`）：
     * 构造器 `super((state, direction) -> !direction.getAxis().isVertical())` —— **只有水平四面**
     * 有这个框；`getLocalOffset = voxel(8, CEILING ? 13 : 3, 15.5)` 再绕 Y 转到当前面。
     *
     * 本项目机械臂只有地面一种形态（`carriers.yml` 的 `create:mechanical_arm` 不带 properties，
     * 朝向由 `LogisticsStore.machineYaw` 保管），所以恒取地面值 3px —— 正好是底座铜板
     * （`models/block/mechanical_arm/block.json` 唯一元素 Base，0..6px）的高度中点。
     */
    const val ARM_BOX_Y_PX = 3.0

    /**
     * 机械臂在该面上的四角中心（方块本地坐标）；上下两面没有框，返回 null。
     *
     * 口径与 [slotCenter] 一致：法线方向直接落在方块外表面上（本项目碰撞是整格，贴进面里会被方块挡住），
     * 面内位置取原版 voxel(8, 3, 15.5) 绕 Y 转到该面后的结果 —— 贴该面、另一条水平轴居中、高度 3px。
     * 四向因此完全对称：换一面只有法线轴变，高度与居中不变。
     */
    fun armCornerCenter(side: Triple<Int, Int, Int>): DoubleArray? {
        if (side.second != 0) return null
        if (side.first == 0 && side.third == 0) return null
        return doubleArrayOf(0.5 + side.first * 0.5, ARM_BOX_Y_PX * PX, 0.5 + side.third * 0.5)
    }

    /**
     * 射线是否**从外面**朝 [side] 这个面来（`dot(rayDir, side) < 0`）。
     *
     * 挡掉「眼睛在方块内部、命中的其实是出射面」这种反法线命中。数值框与机械臂角标共用同一条判据。
     */
    fun facesViewer(side: Triple<Int, Int, Int>, rayDir: DoubleArray): Boolean =
        rayDir[0] * side.first + rayDir[1] * side.second + rayDir[2] * side.third < -SURFACE_EPS

    /** 瞄准档位：决定「右键这一面算不算调值」。 */
    enum class SlotHit {
        /** 准星压在数值框本体上 —— Create 原版 `ValueBoxTransform.testHit` 的判据（面内距槽中心 ≤ [SLOT_HALF]）。 */
        BOX,

        /** 准星在这一面内、但没压在框上。 */
        FACE,
    }

    private const val PX = 1.0 / 16.0

    /**
     * 该面是否有数值槽。
     * @param facing 马达：FACING（出轴方向）单位向量；控制器：输入轴方向（X 轴传 (1,0,0)，Z 轴传 (0,0,1)）
     */
    fun sideActive(
        machine: Machine,
        facing: Triple<Int, Int, Int>,
        side: Triple<Int, Int, Int>,
        foot: Triple<Int, Int, Int>? = null,
    ): Boolean {
        if (axisOf(side) == axisOf(facing)) return false
        if (foot != null && side == foot) return false
        return when (machine) {
            Machine.CREATIVE_MOTOR -> !(facing.second == 0 && side == Triple(0, -1, 0))
            Machine.SPEED_CONTROLLER -> side.second == 0
        }
    }

    /**
     * 马达外壳「底座」（`creative_motor/block.json` 里 from [1,0,3] to [15,3,10] 的 flap_display 黑色横纹脚座，
     * 模型局部 -Y）在世界里朝哪一面。
     *
     * 为什么需要：原版竖放（FACING=UP/DOWN）用的是 `block_vertical.json`，四个侧面几何相同、没有脚座，
     * 所以 isSideActive 让四个侧面都有槽。本项目的外壳家具三个变体都用横放模型 `creative_motor/block`
     * （CE `create:creative_motor_casing` → `create:block/creative_motor/block`），地面变体 `rotation: -90,0,0`
     * 把模型 +Z（出轴）转到 +Y，同时把脚座（-Y）转到模型 +Z，再由实体 yaw 转到水平某一面。
     * 横放时原版的 `isSideActive` 恰好排除 DOWN —— 即脚座那一面；竖放外壳也带着脚座，就把同一条规则
     * 落到脚座实际所在的水平面上。
     *
     * 世界旋转 = rotationY(-yaw) × 变体 rotation（见 CasingClipOrientationTest）：
     * - 地面（FACING=UP，clip=spin，rotation -90,0,0）：脚座 -Y → +Z → yaw 0 南 / 90 西 / 180 北 / 270 东；
     * - 挂顶（FACING=DOWN，clip=spin_up，rotation 90,0,0）：脚座 -Y → -Z → 上述方向的反面；
     * - 贴墙（FACING 水平，无 rotation）：脚座就是世界 DOWN，已由原版规则排除 → 返回 null。
     *
     * @param casingYaw 锚点持久化的外壳 yaw；null（旧数据）按 casingOrientation 的兜底取 0。
     */
    fun casingFootOf(facing: Triple<Int, Int, Int>, casingYaw: Float?): Triple<Int, Int, Int>? {
        if (facing.second == 0) return null
        val snapped = ((Math.round((casingYaw ?: 0f) / 90f) * 90) % 360 + 360) % 360
        val ground = when (snapped) {
            0 -> Triple(0, 0, 1)
            90 -> Triple(-1, 0, 0)
            180 -> Triple(0, 0, -1)
            else -> Triple(1, 0, 0)
        }
        return if (facing.second > 0) ground else Triple(-ground.first, 0, -ground.third)
    }

    /** 槽中心（方块本地坐标）；该面无槽返回 null。 */
    fun slotCenter(machine: Machine, facing: Triple<Int, Int, Int>, side: Triple<Int, Int, Int>): DoubleArray? {
        if (!sideActive(machine, facing, side)) return null
        val c = doubleArrayOf(0.5 + side.first * 0.5, 0.5 + side.second * 0.5, 0.5 + side.third * 0.5)
        val inset: Double
        when (machine) {
            Machine.CREATIVE_MOTOR -> {
                inset = (16 - 12.5) * PX
                // getLocalOffset: + facing.normal * -1/16（与侧面正交，是面内平移）
                c[0] -= facing.first * PX; c[1] -= facing.second * PX; c[2] -= facing.third * PX
            }
            Machine.SPEED_CONTROLLER -> {
                inset = (16 - 15.5) * PX
                // southLocation y = 11px，水平面上绕 Y 旋转不改变高度 → 面中心上移 3px
                c[1] += (11 - 8) * PX
            }
        }
        c[0] -= side.first * inset; c[1] -= side.second * inset; c[2] -= side.third * inset
        return c
    }

    /**
     * 瞄准判定：射线停在 [side] 这一面上的 [hit]（方块本地坐标）算不算对准该面的槽，落在哪一档。
     *
     * 判据分两档，**只要不是 null 就算对准**：
     * - [SlotHit.BOX]：面内两轴距槽中心都 ≤ [SLOT_HALF]，即准星压在框本体上（Create `testHit` 的 scale/2 判据，
     *   投影到命中面上比较）；
     * - [SlotHit.FACE]：命中点落在这一面内，但没压在框上。
     *
     * 为什么不能只认 [SlotHit.BOX]（本次修复的核心）：框只有 6/16×0.9 ≈ 0.34 格宽，而 BOX 档是半宽
     * [SLOT_HALF] 的正方形 —— 只占一面面积的 25%，且中心还被显示偏移推离面中心。而框**只在准星已经压上去时
     * 才画**（[ValueBoxRenderer] 的 hover 显示），玩家第一次点只能盲点，于是站在机器前右键马达约有 3/4 的
     * 概率什么都不发生：服务端日志连续 4 次 `aimedSlot=null`、过一会儿换个角度又能打开，正是这个命中率的表现。
     *
     * 放宽到整面不会产生歧义：本项目方块碰撞是整格，一台机器的一面最多只有一个槽，而不同面的槽由
     * [slotCenter] 按面区分（面的轴不同、槽中心不同），所以「点哪一面就是哪一面的槽」，不会「点哪都同一个槽」。
     * 真正没有槽的面（马达出轴面 / 竖放外壳脚座面 / 横放马达的 DOWN / 调速器的上下两面）仍然返回 null。
     *
     * @param rayDir 可选，玩家视线单位向量。传了会额外要求射线是从**外面**朝这个面来的
     *   （`dot(rayDir, side) < 0`），挡掉「眼睛在方块内部、命中的其实是出射面」这种反法线命中。
     * @param foot 竖放马达外壳脚座所在的面（见 [casingFootOf]），该面没有槽。
     */
    fun slotHit(
        machine: Machine,
        facing: Triple<Int, Int, Int>,
        side: Triple<Int, Int, Int>,
        hit: DoubleArray,
        rayDir: DoubleArray? = null,
        foot: Triple<Int, Int, Int>? = null,
    ): SlotHit? {
        // 没有槽的面直接出局（出轴面 / 脚座面 / 调速器上下两面）
        val c = slotCenter(machine, facing, side) ?: return null
        if (foot != null && !sideActive(machine, facing, side, foot)) return null
        val axis = axisOf(side)
        if (rayDir != null && !facesViewer(side, rayDir)) return null
        // 命中点必须落在这个面内；法线方向的分量不参与（本项目碰撞是整格，命中点总在外表面上）
        for (i in 0..2) {
            if (i == axis) continue
            if (hit[i] < -SURFACE_EPS || hit[i] > 1.0 + SURFACE_EPS) return null
        }
        // 马达的框按 displayOffset 平移显示，判定中心跟着走（法线分量上面已被跳过）
        if (machine == Machine.CREATIVE_MOTOR) {
            val off = ValueBoxDisplayMath.displayOffset(facing, side)
            for (i in 0..2) c[i] += off[i]
        }
        for (i in 0..2) {
            if (i == axis) continue
            if (abs(hit[i] - c[i]) > SLOT_HALF) return SlotHit.FACE
        }
        return SlotHit.BOX
    }

    /**
     * 这把准星是否算「对准 [side] 这一面的槽」：压在框上、或只是落在这一面内，都算；没有槽的面不算。
     *
     * 右键调值走的就是这一条（容错档位见 [slotHit]）。要「准星必须压在框本体上」的严格判据用 [hitsBox]。
     */
    fun hitsSlot(
        machine: Machine,
        facing: Triple<Int, Int, Int>,
        side: Triple<Int, Int, Int>,
        hit: DoubleArray,
    ): Boolean = slotHit(machine, facing, side, hit) != null

    /** 准星是否**压在框本体**上（Create `testHit` 原版判据，不含整面容错）。 */
    fun hitsBox(
        machine: Machine,
        facing: Triple<Int, Int, Int>,
        side: Triple<Int, Int, Int>,
        hit: DoubleArray,
    ): Boolean = slotHit(machine, facing, side, hit) == SlotHit.BOX

    /**
     * 拖动映射：从抓取时的值 [start] 出发，指针横向位移 [dx]（画布逻辑像素，向右为正）后的新值。
     *
     * 公式：把合法值排成一条不含 0 的数轴 `-256 … -1, +1 … +256`，
     * 下标 `i(v) = v > 0 ? v - 1 : v`（+1 → 0，-1 → -1），
     * `i' = clamp(i(start) + round(dx / [DRAG_PX_PER_STEP]), -256, 255)`，
     * 再还原 `v' = i' >= 0 ? i' + 1 : i'`。
     * 于是向右拖增大、向左拖减小，拖过 +1 直接到 -1（反转方向），两端钳在 ±256。
     */
    fun dragValue(start: Int, dx: Double, pxPerStep: Double = DRAG_PX_PER_STEP): Int {
        val s = clamp(start)
        val i0 = if (s > 0) s - 1 else s
        val steps = Math.round(dx / pxPerStep).toInt()
        val i = (i0.toLong() + steps).coerceIn(-MAX_VALUE.toLong(), (MAX_VALUE - 1).toLong()).toInt()
        return if (i >= 0) i + 1 else i
    }

    /** 钳到合法区间：|v| ∈ [1, 256]，0 视为 +1。 */
    fun clamp(v: Int): Int {
        val sign = if (v < 0) -1 else 1
        return sign * abs(v).coerceIn(1, MAX_VALUE)
    }

    /** 显示文本：Create 的 KineticScrollValueBehaviour formatter 只显示绝对值。 */
    fun format(v: Int): String = abs(v).toString()

    /** 面内两个正交单位轴（四角对称摆放，取哪对不影响结果）。 */
    fun planeAxes(side: Triple<Int, Int, Int>): Pair<DoubleArray, DoubleArray> = when (axisOf(side)) {
        0 -> doubleArrayOf(0.0, 0.0, 1.0) to doubleArrayOf(0.0, 1.0, 0.0)
        1 -> doubleArrayOf(1.0, 0.0, 0.0) to doubleArrayOf(0.0, 0.0, 1.0)
        else -> doubleArrayOf(1.0, 0.0, 0.0) to doubleArrayOf(0.0, 1.0, 0.0)
    }

    /** 水平面法线 → 让 FIXED TextDisplay 正面朝外的 yaw（Bukkit：南 0、西 90、北 180、东 -90）。 */
    fun yawFacing(n: Triple<Int, Int, Int>): Float = when {
        n.first > 0 -> -90f
        n.first < 0 -> 90f
        n.third < 0 -> 180f
        else -> 0f
    }

    fun axisOf(d: Triple<Int, Int, Int>): Int = when {
        d.first != 0 -> 0
        d.second != 0 -> 1
        else -> 2
    }
}
