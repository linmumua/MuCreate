package com.linmumua.mucreate.gear

import com.linmumua.mucreate.MuCreateSettings
import kotlin.math.abs

/**
 * 啮合传动换算：转速比与方向反转。
 *
 * 物理口径（啮合处线速度相等）：
 * ```
 * ω_从动 = ω_主动 × R_主动 / R_从动
 * 方向：每次外啮合都反转
 * ```
 * 因此「大带小」增速、「小带大」减速，两者方向都反。
 *
 * 这个对象不碰 Bukkit / 模型；除 [MAX_SPEED] 读取 `config.yml` 的
 * `max-rotation-speed` 外，其余都是纯函数，可直接单测。
 *
 * @author linmumua
 */
object GearKinematics {

    /**
     * 一次啮合的结果。
     *
     * @param rpm 从动齿轮转速（绝对值，恒为正）
     * @param reversed 相对主动轮是否反向
     */
    @Deprecated("已被 ratio() 取代；仅保留供旧测试，新代码不要用")
    data class Mesh(val rpm: Double, val reversed: Boolean) {
        /** 传给 模型的播放倍率：相对该齿轮自身基准转速。 */
        @Deprecated("已被 ratio() 取代；仅保留供旧测试，新代码不要用")
        fun speedFor(driven: GearType): Double =
            if (driven.baseRpm == 0.0) 1.0 else rpm / driven.baseRpm
    }

    /**
     * 计算 [driver] 带动 [driven] 的结果。
     *
     * **口径警告**：本方法与 [ratio] 是两套半径口径（这里用 [GearType.radius] 比值，
     * [ratio] 用硬编码的 ±2 / ±0.5），一旦分叉就会写出互相矛盾的转速。
     * 传动网络求解已全部走 [ratio]，本方法只留给旧测试。
     *
     * @param driverRpm 主动轮当前转速（RPM，正数）
     */
    @Deprecated("已被 ratio() 取代；仅保留供旧测试，新代码不要用")
    fun mesh(driver: GearType, driverRpm: Double, driven: GearType): Mesh {
        val rpm = driverRpm * driver.radius / driven.radius
        return Mesh(rpm = rpm, reversed = GearType.DIRECTION_FLIP_ON_MESH)
    }

    /** 便捷重载：主动轮按自身基准转速。 */
    @Deprecated("已被 ratio() 取代；仅保留供旧测试，新代码不要用")
    fun mesh(driver: GearType, driven: GearType): Mesh = mesh(driver, driver.baseRpm, driven)

    /**
     * 同轴传递（传动杆）：转速不变、方向不变。
     */
    @Deprecated("已被 ratio() 取代；仅保留供旧测试，新代码不要用")
    fun alongShaft(rpm: Double): Mesh = Mesh(rpm = rpm, reversed = false)

    /**
     * 判定 a → b 的啮合关系与速度比。
     *
     * 逐条对标 Create 的 `RotationPropagator.getRotationSpeedModifier`：
     *
     * 0. **共位安装**：offset 为 0 且双方自转轴相同、其中一方是手摇曲柄 → `+1.0`。
     *    这是「曲柄吸附在转动件轴心上」的表达：曲柄不占独立方块位，两者是同一根轴，
     *    刚性同轴、转速与方向完全一致。除此之外任何同坐标组合都返回 `0.0`
     *    （防止旧存档里的重复锚点凭空连成一条边）。
     * 1. **同轴直线对接**：offset 沿单一轴，且双方自转轴都是该轴 → `+1.0`。
     *    齿轮的自转轴贯穿自身（Create 的 `CogWheelBlock.hasShaftTowards` 沿 axis 恒为 true），
     *    所以沿轴向相邻的传动件相当于「轴对轴」对接，转速与方向都不变。
     *    传动杆（[GearType.meshes] = false）只靠这一条参与传动。
     * 2. **大-大、两轴不同**：垂直咬合（offset 在两个轴上的分量都是 `±1`、第三轴分量为 0），
     *    速度比恒为 `±1`，符号由两个偏移分量是否同号决定（Create 把这种耦合叫
     *    "perpendicular large cogwheels"）。**两轴相同的大-大一律不咬合**：Create 的
     *    `isLargeToLargeGear` 第一句就是 `if (axisFrom == axisTo) return false`，
     *    几何上两颗同轴大齿轮的盘面也会直接重叠（半径 15/16 格，斜向盘心距只有 √2 格）。
     * 3. **大带小 / 小带大、同轴**：offset 完全落在垂直于该轴的平面内、两个分量都是 `±1`，
     *    大带小 `-2.0`、小带大 `-0.5`（大齿轮半径 2×，啮合处线速度相等）。
     *    **齿轮箱不参与第 2~4 条**：它是换向节点，改由下面的「规则 0.5」按 4 面垂直对接处理
     *    （Create 的 `GearboxBlock` 不是 `ICogWheel`，不做齿面啮合）。
     * 4. **小-小**：必须同轴、正交相邻（Manhattan 距离 1）且不是沿轴的那一步 → `-1.0`；
     *    小齿轮斜向相邻（Manhattan 2）与不同轴相邻都不啮合。
     *
     * 注意第 4 条里「offset 沿轴 → 0」只对间隔大于 1 生效：相邻的同轴小齿轮会先被第 1 条
     * 以 `+1.0` 接住（那就是同轴直连，不是啮合）。
     *
     * **手摇曲柄（[GearType.CRANK]）的口径**：曲柄是动力源，没有盘面
     * （[GearType.meshes] = false），所以它只有两种结局：
     * - 沿自己自转轴对接 → 第 1 条给出 `+1.0`（曲柄带动同轴上的传动杆/齿轮，转速与方向原样传下去）；
     * - 其余任何相对位置 → 在「是否有盘面」那道闸门处直接返回 `0.0`，不与任何齿轮啮合。
     *
     * 曲柄**不参与半径换算**：它的转速是玩家手摇的输入（网络求解时恒取 [GearType.baseRpm]），
     * 不是"被上游按 R_主动 / R_从动 带出来的结果"。所以这里刻意不给曲柄写第 2~4 条那样的
     * 半径比分支 —— 一旦给了，相邻齿轮就会反向改写手摇输入的转速。
     * 这也与 Create 的 `HandCrankBlock` 一致：它只朝背面有轴，没有齿圈。
     *
     * @param a 主动件类型
     * @param aAxis 主动件自转轴
     * @param b 从动件类型
     * @param bAxis 从动件自转轴
     * @param offset b 相对 a 的方块偏移，允许 0~2 格（最远的啮合是斜向 2 格）；
     *   函数内部自行判定是否相邻，**上游不需要预先过滤**，传原始坐标差即可
     * @return 速度比：>0 同向，<0 反向，0 表示不啮合
     */
    fun ratio(
        a: GearType,
        aAxis: GearAxis,
        b: GearType,
        bAxis: GearAxis,
        offset: Triple<Int, Int, Int>,
    ): Double {
        // 规则 0：共位安装（手摇曲柄吸附在转动件轴心上）。
        //
        // 曲柄与宿主共用同一个方块坐标，但**不是同一个节点**（类型不同：一个是曲柄、
        // 一个可能是齿轮/传动杆/齿轮箱）。它们的物理关系是"同一根轴"，所以 +1：
        // 转速不换、方向不翻。必须是"曲柄 + 非曲柄"且同轴 —— 其余同坐标组合一律 0.0，
        // 避免旧存档里的重复锚点凭空连出一条边。
        if (offset == Triple(0, 0, 0)) {
            val crankInvolved = (a == GearType.CRANK) != (b == GearType.CRANK)
            return if (crankInvolved && aAxis == bAxis) 1.0 else 0.0
        }

        // 统一前置：任何啮合关系最远只到斜向 2 格（Manhattan 2）。
        // 调用方传的是任意坐标差、不是单位向量，这里必须自己挡住"隔两格"的假啮合：
        // 规则 2 只看"两个轴分量非 0"，否则 offset=(2,1,0) 会被当成 ±1 的咬合，
        // 两颗隔两格的大齿轮凭空连出一条传动链（正是"看着没咬合却在传动"）。
        if (manhattan(offset) > 2) return 0.0

        // 规则 0.5：齿轮箱 —— 4 面「垂直对接」的换向节点。
        //
        // **口径对齐 Create 的 `GearboxBlock`**（已核 6.0.10 字节码）：
        // - `getRotationAxis(state) = AXIS`（自转轴由方块 AXIS 属性给出）；
        // - `hasShaftTowards(face) = face.getAxis() != AXIS`
        //   ⇒ 半轴只出现在**垂直于自转轴**的四个面上（axis = Y 时就是 E/W/S/N 四个侧面），
        //     沿自转轴方向的顶/底两面**根本没有轴**。
        //
        // 这正是模型（`create_gearbox.bbmodel`：4 根 `_spin_<dir>` 半轴分别由 `_orient_<dir>`
        // 转到 ±X/±Z）呈现的几何。旧实现把齿轮箱当成「半径 1.0 的小齿轮」（LEGACY）：
        //   * 规则 1 让它在**自转轴方向**（顶/底，没有半轴的面）与同轴传动杆直连 —— 这就是
        //     "在没有传动杆的那一面带动其它传动杆"；
        //   * 规则 4 让它与同轴的共面小齿轮做齿面啮合 —— 但 Create 的 `GearboxBlock` 不是
        //     `ICogWheel`，靠锥齿轮换向，不参与齿面滚动约束。
        //
        // 现在改成：只在**四个垂直面**上按「轴对轴」对接 —— 相邻件的自转轴必须正好指向这一面，
        // 速度比恒 `+1`（齿轮箱只换向、不改速；同轴的一对对侧半轴、以及相邻齿轮箱都走这一条）。
        // 沿自转轴方向、以及斜向（Manhattan 2）一律不连边。
        //
        // ⚠ 这里的 `+1` 只是**"这条边存在、且幅值为 1"**，不是最终方向：
        // 齿轮箱每个端口的**符号取决于动力从哪个面进入**（对面那根半轴反向转动），
        // 而"哪个面"要到传播时才知道。建图期还没有来源面，所以这里返回的 +1 正好等于
        // 原版 `getAxisModifier` 在 `!be.hasSource() && !be.isSource()` 时的取值（`1.0f`），
        // 是忠实的中性值，不是猜的。
        // 真实符号由 [GearNetwork.solveDetailed] 在传播时按 [GearDirection.gearboxPortWorldSign]
        // 逐边施加；渲染侧用同一个工具的 [GearDirection.gearboxPortOutwardSign]。
        // 不要在这里补一套"按面写死"的符号表 —— 那正是本工作包修掉的缺陷。
        if (a == GearType.GEARBOX || b == GearType.GEARBOX) {
            if (manhattan(offset) != 1) return 0.0
            val faceAxis = straightAxis(offset) ?: return 0.0
            return if (shaftTowardGearboxFace(a, aAxis, faceAxis) && shaftTowardGearboxFace(b, bAxis, faceAxis)) {
                1.0
            } else {
                0.0
            }
        }

        // 规则 1：同轴直线对接（Create: 两块的 rotationAxis 相同，且 offset 沿该轴）
        val straight = straightAxis(offset)
        if (straight != null && aAxis == straight && bAxis == straight) return 1.0

        // 规则 1.5「只有轴、没有盘面的部件到此为止」：传动杆与手摇曲柄。
        // 后面三条规则都描述"盘面互相咬合"，而这两类部件没有盘面：
        // 传动杆只是一根轴；曲柄是玩家手摇的**输入**，转速由手摇决定，
        // 不能让相邻齿轮按半径比把它改写掉（否则会出现"摇 32 转却被算成 16 转"）。
        // 它们能走到的传动形态只有上面规则 1 的同轴 +1，其余相对位置一律不连边。
        if (!a.meshes || !b.meshes) return 0.0

        val aLarge = a == GearType.LARGE
        val bLarge = b == GearType.LARGE

        // 规则 2：大-大、两轴不同 → 垂直（L 形）咬合，速度比 ±1。
        //
        // 对标 Create 6.0.10 `RotationPropagator.isLargeToLargeGear(stateFrom, stateTo, diff)`，
        // 该方法在字节码里就是三段判断，逐一对应如下：
        //   1) `if (axisFrom == axisTo) return false;` —— **两轴必须不同**（第一句就是它）；
        //   2) 对 axisFrom / axisTo 这两个轴：`diff` 在该轴上的分量必须**非 0**；
        //   3) 对第三个轴：`diff` 在该轴上的分量必须**为 0**。
        // 第 2、3 条合起来就是 [isDiagonalAcross]；叠加前面 `manhattan <= 2` 的门槛后，
        // 两个分量只能各是 ±1，即「两颗大齿轮的盘面互成 90°，齿缘在方块角上相切」。
        //
        // **为什么同轴大-大被排除**（这不是漏写，是 Create 原文）：
        // 大齿轮模型 `models/create_large_cogwheel.bbmodel` 的几何包络是 ±15 单位，
        // 即直径 30/16 = 1.875 格、半径 15/16 格。两颗**同轴**大齿轮若斜向摆开
        // （offset 为其平面内的 (±1, ±1)，盘心距 √2 ≈ 1.414 格），1.414 < 2 × 0.9375 = 1.875，
        // 两块盘面直接重叠 —— 没有"齿缘相切"可言，物理上不可能传动。
        // 所以同轴的大-大只有两种结局：沿轴对接（规则 1 的 +1），或者不连边（0）。
        // 曾经把这条排除当成缺陷删掉过：结果是两颗重叠的大齿轮被连成一条边并反向转。
        //
        // **符号推导**（`getRotationSpeedModifier` 尾段，字节码 383~457）：
        // ```
        // diffFrom = diff 沿 axisFrom 的分量      // 本函数的 axisComponent(aAxis, offset)
        // diffTo   = diff 沿 axisTo   的分量      // 本函数的 axisComponent(bAxis, offset)
        // return (diffFrom > 0) XOR (diffTo > 0) ? -1.0f : 1.0f
        // ```
        // 即：**两个平面分量同号 → +1，异号 → −1**，符号随挑哪条对角线变化。
        // 用接触点线速度可以独立验证（v = ω × r，正转速绕该轴的正方向）：
        //   - a 轴 +Y、b 轴 +X、offset = (+1, +1, 0)：a 在 +X 侧轮缘给出 v = Y × X = −Z；
        //     b 在朝向 a 的 −Y 侧轮缘给出 v = X × (−Y) = −Z，同向 → 必须同号（+1）；
        //   - b 改到 (+1, −1, 0)：接触点换成 b 的 +Y 侧，v = X × Y = +Z，与 a 的 −Z 相反 → −1。
        // 注意**不能拿"交换主动/从动"来验证符号会翻转**：|ratio| = 1 的边必须满足
        // ratio(a→b) == ratio(b→a)，否则同一个环走两圈会算出两个答案。翻转来自镜像对角线。
        if (aLarge && bLarge && aAxis != bAxis && isDiagonalAcross(offset, aAxis, bAxis)) {
            val sign = (axisComponent(aAxis, offset) > 0) xor (axisComponent(bAxis, offset) > 0)
            return if (sign) -1.0 else 1.0
        }

        // 规则 3：大带小 / 小带大，必须同轴且斜向（offset 落在垂直于该轴的平面内）
        if (aLarge && !bLarge && isLargeToSmallCog(aAxis, bAxis, offset)) return -2.0
        if (bLarge && !aLarge && isLargeToSmallCog(bAxis, aAxis, negate(offset))) return -0.5

        // 规则 4：小-小（齿轮箱已在规则 0.5 处理，不走这里）。只认同轴的正交相邻
        if (!aLarge && !bLarge) {
            if (manhattan(offset) != 1) return 0.0
            if (aAxis != bAxis) return 0.0
            // 沿轴相邻已由规则 1 接走；这里挡住"同轴但隔了两格"的错误连边
            if (axisComponent(aAxis, offset) != 0) return 0.0
            return -1.0
        }

        return 0.0
    }

    // ================================================================ 第 1 批动力部件

    /**
     * 参与连边判定的一个部件：类型 + 自转轴 + 背面朝向 + 红石充能。
     *
     * @param shaftDir 单向件（[GearType.ShaftEnds.BACK]）的接轴端朝向；null 时按类型的固定朝向，
     *   再缺省就沿自转轴取负方向（Y 轴即"朝下"，等同地面放置）
     * @param powered 红石充能（只对离合器 / 换挡器 / 可调链盒有意义）
     */
    data class Part(
        val type: GearType,
        val axis: GearAxis,
        val shaftDir: Triple<Int, Int, Int>? = null,
        val powered: Boolean = false,
    ) {
        /** 实际生效的背面朝向（只对单向件有意义）。 */
        val backDir: Triple<Int, Int, Int>
            get() = shaftDir ?: type.fixedShaftDir ?: unit(axis, -1)
    }

    /**
     * 带第 1 批部件规则的速度比（a → b）。
     *
     * 双方都是旧部件（[GearType.ShaftEnds.LEGACY]）时**原样**委托给旧的 [ratio]，旧网络结果一字不变。
     * 只要有一方是新部件，规则如下：
     *
     * 5. **同轴对接**：offset 为单位步 d，且 a 朝 d **输出**动力、b 朝 -d **接受**动力 → `+1`。
     *    - 旧齿轮 / 传动杆 / 曲柄：沿自转轴两侧有轴（与规则 1 同口径）；
     *    - 贯通件：沿自转轴两侧有轴；
     *    - **充能的离合器是"只进不出"的单向阀**：两端都能接受（谁带它谁就是输入侧），
     *      但两端都不输出。所以 `上游 → 离合器` 有一条 `+1` 边、`离合器 → 下游` 没有边。
     *      这正是 Create `ClutchBlockEntity.getRotationSpeedModifier` 的口径：
     *      `hasSource() && face != getSourceFacing() && POWERED → 0`，其余面 `1`
     *      —— 离合器本体吃输入转速照转，只有非输入面被切断。
     *      因为"哪一侧是输入"要到传播时才知道，所以这里用"接受/输出"两个方向分开表达，
     *      由 [GearNetwork] 的 BFS（从源出发）自然得出正确结果；
     *    - 单向件：只有 [Part.backDir] 那一侧有轴，正面放传动杆不连边。
     *    换挡器充能时的反向**不在这里**：它取决于动力从哪一端进来，由 [GearNetwork] 在遍历时处理。
     * 6. **链传动**：双方都是链盒、同轴、offset 是垂直于该轴的单位步 → `+1`；
     *    可调链盒充能时向外传出为 `×2`、向内传入为 `×0.5`（保证往返一致，不产生假冲突）。
     *    Create 原版按信号强度在 1~2 之间线性调节（`ChainGearshiftBlockEntity.getModifier`），
     *    本批简化为开 = 2 / 关 = 1。待核对：原版调节的具体曲线。
     * 新部件不与任何齿轮啮合（没有齿圈），其余相对位置一律 `0`。
     */
    fun ratio(a: Part, b: Part, offset: Triple<Int, Int, Int>): Double {
        if (!a.type.isBatchPart && !b.type.isBatchPart) {
            return ratio(a.type, a.axis, b.type, b.axis, offset)
        }
        // 共位安装（曲柄吸附在新部件轴心上）沿用规则 0
        if (offset == Triple(0, 0, 0)) return ratio(a.type, a.axis, b.type, b.axis, offset)

        // 规则 6：链传动（垂直平面内正交相邻、同轴向的链盒）
        if (a.type.isChainBox && b.type.isChainBox && a.axis == b.axis &&
            manhattan(offset) == 1 && axisComponent(a.axis, offset) == 0
        ) {
            return chainModifier(a) / chainModifier(b)
        }

        // 规则 5：同轴对接（轴端接入）
        //
        // 只有 offset 是"沿单一轴的一步"、a 朝该方向**输出**、且 b 朝来向**接受**时连一条 +1 边。
        // ⚠ 这里**不能**在"不是直线偏移"时直接 return 0 —— 齿面啮合（规则 7）里有两种
        // 非轴向相对位置要接：小-小是正交相邻（直线但垂直于轴向），大-小是斜向相邻。
        // 所以不满足轴端对接时继续往下走 cogMesh，而不是提前判 0。
        val d = straightAxis(offset)
        if (d != null && manhattan(offset) == 1) {
            val back = Triple(-offset.first, -offset.second, -offset.third)
            if (emitsShaft(a, d, offset) && acceptsShaft(b, d, back)) return 1.0
        }

        // 规则 7：齿面啮合。覆盖"内部带小齿轮"的工作方块（[GearType.CogClass.SMALL]：
        // 动力搅拌器 / 石磨 / 动力合成器 / 动力泵）与相邻小齿轮 / 大齿轮的啮合，
        // 以及任意两个带齿圈部件的啮合。齿轮箱 / 传动杆 / 只带轴机器 cog = NONE ⇒ 恒 0。
        // 逐条对标 Create `RotationPropagator.getRotationSpeedModifier`，见 [cogMesh]。
        return cogMesh(a.type.cog, a.axis, b.type.cog, b.axis, offset)
    }

    /**
     * 齿面啮合的速度比（a → b），只看双方的**啮合角色**（[GearType.CogClass]）与自转轴。
     *
     * 这是 [GearType.cog] 这唯一角色的单点实现，逐条对标 Create 6.0.10
     * `RotationPropagator.getRotationSpeedModifier` 的齿面分支（已用 CFR 反编译核实）：
     *
     * 1. **大-大、两轴不同 → L 形垂直咬合，`±1`**：`isLargeToLargeGear` 要求两轴不同、
     *    offset 在两轴上的分量都非 0、第三轴为 0；符号 `(diffFrom>0) xor (diffTo>0) ? -1 : +1`。
     * 2. **大带小 `-2` / 小带大 `-0.5`**：`isLargeToSmallCog` 要求同轴向、offset 落在
     *    垂直于该轴的平面内且两分量都是 ±1（斜位相邻）。
     * 3. **小-小 `-1`**：两轴相同、正交相邻（Manhattan 1）且 offset **垂直**于自转轴。
     *
     * 任一方不是齿轮（[GearType.CogClass.NONE]）→ `0`：只带轴的机器、传动杆、曲柄、
     * 齿轮箱都不参与齿面啮合，它们只走轴端对接（[ratio] 的规则 5）。
     *
     * @param aCog 主动件啮合角色
     * @param aAxis 主动件自转轴
     * @param bCog 从动件啮合角色
     * @param bAxis 从动件自转轴
     * @param offset b 相对 a 的方块偏移（函数内部自行判定相邻，传原始坐标差即可）
     * @return 速度比：>0 同向、<0 反向、0 不啮合
     */
    fun cogMesh(
        aCog: GearType.CogClass,
        aAxis: GearAxis,
        bCog: GearType.CogClass,
        bAxis: GearAxis,
        offset: Triple<Int, Int, Int>,
    ): Double {
        if (aCog == GearType.CogClass.NONE || bCog == GearType.CogClass.NONE) return 0.0
        val aLarge = aCog == GearType.CogClass.LARGE
        val bLarge = bCog == GearType.CogClass.LARGE

        // 规则 2：大-大、两轴不同 → L 形垂直咬合，±1（同轴大-大不啮合，见 [ratio] 注释）。
        if (aLarge && bLarge && aAxis != bAxis && isDiagonalAcross(offset, aAxis, bAxis)) {
            val sign = (axisComponent(aAxis, offset) > 0) xor (axisComponent(bAxis, offset) > 0)
            return if (sign) -1.0 else 1.0
        }

        // 规则 3：大带小 / 小带大，同轴且斜向相邻。
        if (aLarge && !bLarge && isLargeToSmallCog(aAxis, bAxis, offset)) return -2.0
        if (bLarge && !aLarge && isLargeToSmallCog(bAxis, aAxis, negate(offset))) return -0.5

        // 规则 4：小-小，同轴、正交相邻、且 offset 垂直于自转轴（沿轴相邻是轴对轴，不在这里）。
        if (!aLarge && !bLarge) {
            if (manhattan(offset) != 1) return 0.0
            if (aAxis != bAxis) return 0.0
            if (axisComponent(aAxis, offset) != 0) return 0.0
            return -1.0
        }

        return 0.0
    }

    /**
     * 不看红石的几何连边：充能离合器也当成接通。
     *
     * 用途：判断一段网络"是否挂在新部件上"（[GearNetwork] 据此决定无源分量转 0 还是沿用旧口径）。
     * 离合器断开后，下游那段传动杆仍然算"新部件网络"，因此必须停转而不是按自身基准转速空转。
     */
    fun linkedIgnoringPower(a: Part, b: Part, offset: Triple<Int, Int, Int>): Boolean =
        ratio(a.copy(powered = false), b.copy(powered = false), offset) != 0.0

    /** 可调链盒充能时的向外倍率。 */
    const val CHAIN_GEARSHIFT_POWERED_RATIO = 2.0

    private fun chainModifier(p: Part): Double =
        if (p.type == GearType.ADJUSTABLE_CHAIN_GEARSHIFT && p.powered) CHAIN_GEARSHIFT_POWERED_RATIO else 1.0

    /**
     * 部件 [type]（自转轴 [axis]）在步进轴 [faceAxis] 对应的那一面**是否有轴伸出**。
     *
     * - 齿轮箱：半轴在**垂直于自转轴**的四面上 → `axis != faceAxis`（Create `GearboxBlock.hasShaftTowards`）；
     * - 其余旧部件（齿轮 / 传动杆 / 曲柄）：轴沿自转轴方向 → `axis == faceAxis`。
     *
     * 仅用于 [ratio] 的齿轮箱分支（此时双方都是 [GearType.ShaftEnds.LEGACY] 旧部件），
     * 不会碰到 [GearType.ShaftEnds.BACK] 那类单向件，因此无需方向正负号。
     */
    private fun shaftTowardGearboxFace(type: GearType, axis: GearAxis, faceAxis: GearAxis): Boolean =
        if (type == GearType.GEARBOX) axis != faceAxis else axis == faceAxis

    /**
     * [p] 沿方向 [dir]（单位向量，所在轴为 [dirAxis]）**是否有轴伸出**（纯几何口径）。
     *
     * 对齐 Create 的 `IRotate.hasShaftTowards`。注意这里只回答"这根轴上有没有轴"，
     * 不回答"动力能不能过去"——充能离合器几何上两端都有轴，但只在**接受**侧通动力，
     * 那层语义在 [emitsShaft] / [acceptsShaft] 里，不在本函数。
     */
    private fun hasShaftTowards(p: Part, dirAxis: GearAxis, dir: Triple<Int, Int, Int>): Boolean {
        // 齿轮箱：半轴在垂直于自转轴的四个面上（Create `hasShaftTowards = face.axis != AXIS`）。
        // 它已不再是纯轴向直连件，故第一个判它，避免落到 LEGACY 的 `axis == dirAxis`。
        if (p.type == GearType.GEARBOX) return p.axis != dirAxis
        return when (p.type.shaftEnds) {
            GearType.ShaftEnds.LEGACY -> p.axis == dirAxis
            GearType.ShaftEnds.THROUGH -> p.axis == dirAxis
            GearType.ShaftEnds.BACK -> if (p.type == GearType.CREATIVE_MOTOR) {
                // 创造马达的旋转轴贯穿整块（`create:block/creative_motor_spin` 模型 0..16，沿轴铺满），
                // 两端都是轴 —— 按用户实测要求「两端都能输出」，两端都可接同轴传动件。
                // **偏离 Create 原版**（`CreativeMotorBlock.hasShaftTowards(face) = face == FACING`，
                // 只有出轴端一侧有轴）；此改动仅放宽“向另一端同轴对接”，不改马达作为动力源/单向件的其它口径。
                p.backDir == dir || p.backDir == negate(dir)
            } else {
                p.backDir == dir
            }
        }
    }

    /**
     * [p] 沿方向 [dir] 是否**输出**动力（把动力交给相邻件）。
     *
     * 只有充能的离合器不是：它把非输入面切断。Create 里这个"哪一面"是
     * `getSourceFacing()`，要到传播期才知道；这里用"两端都不输出"表达，
     * 于是从源出发的 BFS 只会把动力送进离合器、不会送出，结果与原版一致
     * （离合器本体随输入侧转，下游自成无源分量）。
     */
    private fun emitsShaft(p: Part, dirAxis: GearAxis, dir: Triple<Int, Int, Int>): Boolean =
        hasShaftTowards(p, dirAxis, dir) && !(p.type == GearType.CLUTCH && p.powered)

    /**
     * [p] 沿方向 [dir] 是否**接受**动力（愿意被相邻件带动）。
     *
     * 充能的离合器两端都接受（哪一侧带它哪一侧就是输入侧），但仍要求该面在自转轴上
     * ——它的轴只沿 [Part.axis] 一个方向。
     */
    private fun acceptsShaft(p: Part, dirAxis: GearAxis, dir: Triple<Int, Int, Int>): Boolean =
        if (p.type == GearType.CLUTCH && p.powered) p.axis == dirAxis else hasShaftTowards(p, dirAxis, dir)

    /** [axis] 上的单位向量，[sign] = ±1。 */
    private fun unit(axis: GearAxis, sign: Int): Triple<Int, Int, Int> = when (axis) {
        GearAxis.X -> Triple(sign, 0, 0)
        GearAxis.Y -> Triple(0, sign, 0)
        GearAxis.Z -> Triple(0, 0, sign)
    }

    /** 取 [offset] 在 [axis] 上的分量（X/Y/Z 分别对应 first/second/third）。 */
    private fun axisComponent(axis: GearAxis, offset: Triple<Int, Int, Int>): Int = when (axis) {
        GearAxis.X -> offset.first
        GearAxis.Y -> offset.second
        GearAxis.Z -> offset.third
    }

    /**
     * offset 若是"沿单一轴的一步"，返回该轴；否则返回 null。
     *
     * 要求另外两个分量为 0、该分量为 ±1 —— 间隔两格以上不算相邻，不能建立边。
     */
    private fun straightAxis(offset: Triple<Int, Int, Int>): GearAxis? {
        val (dx, dy, dz) = offset
        val nonZero = listOf(dx, dy, dz).count { it != 0 }
        if (nonZero != 1) return null
        return when {
            abs(dx) == 1 -> GearAxis.X
            abs(dy) == 1 -> GearAxis.Y
            abs(dz) == 1 -> GearAxis.Z
            else -> null
        }
    }

    /**
     * offset 是否斜向落在 [a]、[b] 两个轴张成的平面内：
     * 两个轴上的分量都是 `±1`（恰好错开一格），第三个轴上的分量为 0。
     *
     * 分量必须恰好是 `±1`：口径与 [isDiagonalAcrossPlane] 一致，不能让隔两格的偏移混进来。
     */
    private fun isDiagonalAcross(offset: Triple<Int, Int, Int>, a: GearAxis, b: GearAxis): Boolean {
        val third = GearAxis.entries.first { it != a && it != b }
        return abs(axisComponent(a, offset)) == 1 &&
            abs(axisComponent(b, offset)) == 1 &&
            axisComponent(third, offset) == 0
    }

    /**
     * offset 是否斜向落在**垂直于 [axis] 的平面**内：
     * 沿轴的分量为 0，另外两个分量都是 ±1（恰好错开一格）。
     */
    private fun isDiagonalAcrossPlane(offset: Triple<Int, Int, Int>, axis: GearAxis): Boolean {
        if (axisComponent(axis, offset) != 0) return false
        return GearAxis.entries
            .filter { it != axis }
            .all { abs(axisComponent(it, offset)) == 1 }
    }

    /**
     * 大齿轮与小齿轮是否处在啮合位（Create 6.0 `RotationPropagator.isLargeToSmallCog`）：
     * 两者自转轴相同；[offset]（小齿轮 − 大齿轮）沿轴分量为 0、另外两个分量都是 ±1，
     * 即"同一平面内斜向相邻"。正交相邻不啮合（那是穿插位，放置时会被拒）。
     *
     * 只看几何，不看类型；调用方保证一方是大齿轮、一方是小齿轮（含齿轮箱）。
     *
     * @param largeAxis 大齿轮自转轴
     * @param smallAxis 小齿轮自转轴
     * @param offset 小齿轮相对大齿轮的方块偏移
     */
    fun isLargeToSmallCog(largeAxis: GearAxis, smallAxis: GearAxis, offset: Triple<Int, Int, Int>): Boolean =
        largeAxis == smallAxis && isDiagonalAcrossPlane(offset, largeAxis)

    /**
     * 与一颗轴向为 [axis] 的齿轮构成大-小啮合的 4 个相对位置（另一颗必须同轴）。
     * 大小对称：大齿轮看小齿轮、小齿轮看大齿轮都是这 4 格。放置助手用它找啮合落点。
     */
    fun largeSmallMeshOffsets(axis: GearAxis): List<Triple<Int, Int, Int>> = buildList {
        for (a in intArrayOf(-1, 1)) for (b in intArrayOf(-1, 1)) {
            add(
                when (axis) {
                    GearAxis.X -> Triple(0, a, b)
                    GearAxis.Y -> Triple(a, 0, b)
                    GearAxis.Z -> Triple(a, b, 0)
                },
            )
        }
    }

    private fun negate(o: Triple<Int, Int, Int>) = Triple(-o.first, -o.second, -o.third)

    /** offset 的 Manhattan 距离（方块数）。 */
    private fun manhattan(offset: Triple<Int, Int, Int>): Int =
        abs(offset.first) + abs(offset.second) + abs(offset.third)

    /**
     * 把转速换算成 模型的 `AnimationModifier.speed` 倍率，**结果恒为正**。
     *
     * 基准：模型自带的 `spin` clip 时长 2 秒一整圈，即基准 30 RPM。
     * 倍率 = |targetRpm| / SPIN_CLIP_RPM。
     *
     * ## 为什么取绝对值（这条是硬约束，不是容错）
     *
     * 旧版模型 3.6.0 的 `AnimationStateHandler$TreeIterator.next()` 把每个关键帧的停留时间算成
     * `time = 关键帧时间 / speed`，`AnimationStateHandler.setAfterKeyframe()` 再取
     * `delay = round(40 × (time + 0.001))`，`tick()` 里 `delay--`、`delay <= 0` 才推进。
     * speed 为负 ⇒ `time` 为负 ⇒ `delay` 恒 ≤ 0 ⇒ **每个 模型 tick（25 ms）都强推一帧**，
     * 动画被正向快进（40 倍速），而不是反转。
     *
     * 所以方向**不能**用负倍率表达，必须由 clip 变体（[GearType.REV_SUFFIX]）表达；
     * 本函数对负入参只取幅值，正是为了让"写错方向的调用"退化成"正转"而不是"快进"。
     * 真正拦住这种写法的是 `TrackerRegistry` 里对 `speed` 的非负断言（会让控制台报警）。
     */
    fun rpmToSpeedMultiplier(rpm: Double): Float =
        (kotlin.math.abs(rpm) / SPIN_CLIP_RPM).toFloat().coerceIn(MIN_SPEED, MAX_SPEED)

    /**
     * 把转速与方向折算成**带符号的世界倍率**（正 = 正转，负 = 反转）。
     *
     * 绝对值与 [rpmToSpeedMultiplier] 同一口径；符号只用于两件事：
     * 1. 选 clip 变体（负 → [GearType.REV_SUFFIX]，见 [GearType.clipVariant]）；
     * 2. 作为"这一格现在实际怎么转"的权威记录（`TrackerRegistry.appliedMultiplierOf`，
     *    动件驱动据此判断绳索收放方向）。
     *
     * **它绝不能直接当 `AnimationModifier.speed` 用** —— 负 speed 在 模型 里是快进不是反转，
     * 理由见 [rpmToSpeedMultiplier]。
     */
    fun rpmToSignedMultiplier(rpm: Double, reversed: Boolean): Float {
        val base = rpmToSpeedMultiplier(rpm)
        return if (reversed) -base else base
    }

    /**
     * clip 的世界转向修正：把自转骨骼的 local +360° 折算到 [GearAxis] 的**正方向**
     * （+X / +Y / +Z）。
     *
     * 不能只看 clip 名里的 `neg` 字样 —— 每个基础 clip 的 `_root` 骨骼都带固定旋转，
     * 它决定 local +Y 落到哪个世界方向（Blockbench Euler XYZ，`R = Rz·Ry·Rx`）：
     *
     * | clip | root 固定旋转 | local +Y 的世界方向 | 修正 |
     * | --- | --- | --- | --- |
     * | `spin` | (0, 0, 0) | +Y | +1 |
     * | `spin_x` | (0, 0, 90) | −X | −1 |
     * | `spin_z` | (90, 0, 0) | +Z | +1 |
     * | `spin_up` | (180, 0, 0) | −Y | −1 |
     * | `spin_neg_x` | (0, 0, −90) | +X | +1 |
     * | `spin_neg_z` | (−90, 0, 0) | −Z | −1 |
     *
     * 这样「正 RPM」（求解器 `reversed = false`）在所有朝向上都是绕 +X / +Y / +Z 的正向，
     * 与旧 modifier 的 `q.rotationY(+deg)`（正 RPM ⇒ 骨骼 local Y +deg）在同一根轴上的
     * 视觉方向一致；`spin_neg_x` 这种实际为正 X 的 clip 不能再被多乘一次 −1。
     *
     * 纯 clip 模式下它的作用是折算"该播正转变体还是 `_rev` 变体"：
     * 修正后为 −1 的 clip 想要世界正转，就必须播它的 `_rev` 变体。
     *
     * **齿轮箱是唯一例外**：它的一个 clip 同时驱动四根半轴（E/W 同号、S/N 反号，见
     * [com.linmumua.mucreate.model.SpinBones]），没有单一自转轴，不能套用上面的全局镜像；
     * 传入 [type] = [GearType.GEARBOX] 时恒返回 +1。
     *
     * @param clip 基础 clip 名（不含 `_p225` / `_rev` 后缀）
     * @param type 该锚点的部件类型；null 表示按单骨骼件处理（最常用）
     */
    fun clipDirectionSign(clip: String, type: GearType? = null): Int {
        if (type == GearType.GEARBOX) return 1
        return when (clip) {
            "spin_up", "spin_x", "spin_neg_z" -> -1
            else -> 1
        }
    }

    /** `spin` clip 在倍率 1.0 时对应的转速：2 秒一圈 = 30 RPM。 */
    const val SPIN_CLIP_RPM = 30.0

    // ---------------------------------------------------------------- drive clip 档位

    /**
     * drive clip 可用的 模型 `delay` 档位（1 模型 tick = 25ms）。
     *
     * 与 `tools/add_drive_clips.py` 的 `DELAY_TIERS` 必须逐项一致：
     * `{1, 2, 4, 8, 16}` 对应关键帧帧距 `{0.025, 0.049, 0.099, 0.199, 0.399}` 秒。
     * 运行时按整条连通网络的**最大绝对倍率**选一档，同网所有成员必须使用同一个档位。
     */
    val DRIVE_DELAY_TIERS: List<Int> = listOf(1, 2, 4, 8, 16)

    /**
     * drive clip 的播放速度：恒为 **0.5**。
     *
     * 生成脚本的 delay 档位是 `speed=1` 时的 模型 delay（25ms 颗粒）；以 0.5 播放时
     * `TreeIterator.time = 关键帧时间 / speed`，关键帧间隔与 `interpolationDuration` 同时 ×2，
     * 于是「档位 N」的实际可感知间隔 = **N × 50ms（N 个客户端 tick）**。
     * 这正是 [driveIntervalTicks] 的 500/RPM 公式所用单位；delay16 在 32 RPM 下 = 800ms = 1.25 次/秒。
     */
    const val DRIVE_PLAYBACK_SPEED: Float = 0.5f

    /** 最慢档的 delay：低于转速下限时用它（更新最省包）。 */
    const val MAX_DRIVE_DELAY: Int = 16

    /**
     * 一个 drive 档位的标称参数（与生成脚本同一口径）。
     *
     * @property delay 模型 `delay` 值（模型 tick 数，1 tick = 25ms）
     * @property frameStart 自转骨骼首个关键帧的绝对时间（秒）
     * @property length clip 总长（秒），= [frameStart] + 0.0005 × 20
     */
    data class DriveDelayTier(
        val delay: Int,
        val frameStart: Double,
        val length: Double,
    )

    /** 全部档位的标称参数；契约测试直接拿它和 models 目录的 bbmodel 对账。 */
    val DRIVE_DELAY_TIER_SPECS: List<DriveDelayTier> = listOf(
        DriveDelayTier(1, 0.025, 0.035),
        DriveDelayTier(2, 0.049, 0.059),
        DriveDelayTier(4, 0.099, 0.109),
        DriveDelayTier(8, 0.199, 0.209),
        DriveDelayTier(16, 0.399, 0.409),
    )

    /**
     * 按转速算**期望更新间隔**（单位：客户端 tick，1 tick = 50ms）。
     *
     * ## 为什么是 500 / RPM
     *
     * 四元数插值走最短路径：两次更新之间的目标角差一旦达到 180°，客户端就无法判断该往
     * 哪个方向转（正转与反转得到同一个四元数），画面会抽一下。所以单次增量必须 < 180°；
     * 这里留安全余量，按 **150°** 反推：
     * - 30 RPM（[SPIN_CLIP_RPM]）时，1 客户端 tick 转 9°（见 [RotationDrive.DEGREES_PER_TICK_AT_1X]）；
     * - 任意 RPM `r` 时，1 tick 转 `9 × r / 30 = 0.3r` 度；
     * - `150 / (0.3r) = 500 / r` tick。
     *
     * 因此 `interval = round(500 / rpm)`，并钳到 `[1, 16]`：
     * 32 RPM → 16、64 → 8、128 → 4、256 → 2。转速越低更新越稀疏、发包越少。
     *
     * @param rpm 该连通网络的**最大绝对转速**（RPM）；0 / 非法值按最慢档 16 处理
     */
    fun driveIntervalTicks(rpm: Double): Int {
        if (!rpm.isFinite() || rpm <= 0.0) return MAX_DRIVE_DELAY
        return Math.round(500.0 / rpm).toInt().coerceIn(1, MAX_DRIVE_DELAY)
    }

    /**
     * 从 [DRIVE_DELAY_TIERS] 里挑一个与期望间隔**最接近且不小于**目标的 delay 档。
     *
     * 为什么宁可选大不选小：delay 越大更新越稀；若选了比目标小的档，单次角度增量就会
     * 超过 150° 的安全线，逼近 180° 的四元数歧义区。所以 `firstOrNull { it >= target }`，
     * 目标超出最大档时取 [MAX_DRIVE_DELAY]。
     *
     * @param rpm 该连通网络的最大绝对转速（RPM）
     */
    fun driveDelayFor(rpm: Double): Int {
        val target = driveIntervalTicks(rpm)
        return DRIVE_DELAY_TIERS.firstOrNull { it >= target } ?: MAX_DRIVE_DELAY
    }

    /**
     * [driveDelayFor] 的倍率重载：重算路径手里只有播放倍率（RPM / [SPIN_CLIP_RPM]）。
     *
     * @param maxAbs 该网络内最大绝对播放倍率（恒为正）
     */
    fun driveDelayForMultiplier(maxAbs: Double): Int = driveDelayFor(maxAbs * SPIN_CLIP_RPM)

    /**
     * drive 档位对应的修饰器前视量（客户端 tick）。
     *
     * 因为 [DRIVE_PLAYBACK_SPEED] = 0.5，档位 N 的两次回调间隔正好是 N 个客户端 tick，
     * 所以目标角必须算到 `now + N`。若固定用 1 tick：delay=16 的慢档会在前 1 tick 走完目标角，
     * 然后停 15 tick —— 视觉是"走一下停一下"，且单次只走 `rate × 1` 度，与设计相反。
     *
     * @param delay [DRIVE_DELAY_TIERS] 之一
     */
    fun driveLookAheadTicks(delay: Int): Double = delay.toDouble()

    /**
     * drive clip 名。命名规则与 `tools/add_drive_clips.py` 的 `drive_name` 必须逐字一致：
     * - `delay=2` 保持旧名 `drive` / `drive_x` / `drive_neg_z` …（向后兼容）；
     * - 其余档位加 `_i<N>` 后缀，N 是 delay 值，例如 `drive_i4`、`drive_x_i16`。
     *
     * @param baseClip 基础 spin clip 名（如 `spin_x`）
     * @param delay 目标档位（[DRIVE_DELAY_TIERS] 之一）
     */
    fun driveClipName(baseClip: String, delay: Int): String {
        val base = "drive" + baseClip.removePrefix("spin")
        return if (delay == 2) base else "${base}_i$delay"
    }

    /** 倍率下限，避免齿轮肉眼停转。 */
    const val MIN_SPEED = 0.05f

    /**
     * 当前配置下的倍率上限，避免客户端跳帧。
     *
     * **数值来源必须是“本插件允许的最高转速 / [SPIN_CLIP_RPM]”，不能是随手的整数**：
     * 倍率 = RPM / SPIN_CLIP_RPM（见 [rpmToSpeedMultiplier]），默认
     * `[GearType.MAX_RPM] / SPIN_CLIP_RPM = 256 / 30 ≈ 8.5333`。
     *
     * 它**跟随 `config.yml` 的 `max-rotation-speed`**（每次读取都取当前配置），不再固定按 256 算：
     * 服主把上限调到 512 时，这里会算出 17.07，不会出现“超速判定允许 512 RPM、渲染却被静默
     * 钳到 256”的矛盾。注意已下发的播放速度要等下一轮重算才会按新上限重新换算。
     * 要算任意给定上限下的值，用纯函数 [maxSpeedFor]。
     *
     * 历史值 `8.0` 只到 240 RPM：240~256 RPM 这段（完全是合法转速，超速阈值在 256）
     * 会被**静默按 240 渲染**，表现为“图表已经跑到上限附近、齿轮的转速却不再变化”，
     * 与速度表读数矛盾且无从排查。现在上限由配置驱动，配置以下的每一档转速都能被如实渲染。
     */
    val MAX_SPEED: Float get() = maxSpeedFor(MuCreateSettings.maxRotationSpeed)

    /**
     * 按给定的最高转速算倍率上限（纯函数，单测直接调）。
     *
     * @param maxRpm 该服务器 `max-rotation-speed` 的生效值（RPM）
     */
    fun maxSpeedFor(maxRpm: Double): Float = (maxRpm / SPIN_CLIP_RPM).toFloat()
}
