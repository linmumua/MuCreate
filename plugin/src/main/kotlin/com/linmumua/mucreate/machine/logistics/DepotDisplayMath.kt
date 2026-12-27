package com.linmumua.mucreate.machine.logistics

import java.util.Random

/**
 * 置物台（depot）的**摆放几何**、**一堆显示一堆**与**右键摆放判据**，纯函数，便于单测。
 *
 * 用户三轮实测反馈各自对应这里的一组常量：
 * 1. 「置物台右键摆上去的样子和在传送带上是一样的」→ 姿态口径**逐项对齐**传送带
 *    （[BeltItems] 的 `ItemDisplayTransform.FIXED` + [ITEM_SCALE] + 非方块平躺），
 *    连台面高度都相同：置物台模型台面顶是 **13/16**（底座 0~11、台板 11~13），
 *    与 `BeltMath.SURFACE_Y` 一致 —— 旧的 12/16 是台板**下沿**，物品因此陷进台板里。
 * 2. 「一堆物品也要显示一堆」→ [pileCopies] 按原版 `DepotRenderer.renderItem` 的
 *    `Mth.log2(count) / 2` 决定画几件，[pileOffsets] 复刻它的随机散开量。
 * 3. 「右键台子上方直接摆上去而不是放置方块」→ [shouldPlaceOnDepot] 判定这次右键该不该
 *    改成「摆到台面上」。
 *
 * 为什么抽成纯函数：这些数值与判据都**不会抛异常**，错了只表现为「看着别扭」或
 * 「物品落到旁边」，实机很难复现定位。抽出来后可以逐项断言。
 *
 * @author linmumua
 */
object DepotDisplayMath {

    /**
     * 置物台台面高度（模型台板顶面 13/16）。
     *
     * 与传送带带面 [`BeltMath.SURFACE_Y`] 同高不是巧合：两者模型都是 13/16 高的台面，
     * 用户要求「和传送带上一样」，所以物品落点公式也完全共用。
     */
    const val SURFACE_Y = 13.0 / 16.0

    /** 展示缩放：与传送带 `BeltItems.ITEM_SCALE` 一致（原版 Depot 的 `scale(0.5f)`）。 */
    const val ITEM_SCALE = 0.5f

    /**
     * 方块类物品的抬升（格）：物品中心抬到 `SURFACE_Y + ITEM_SCALE / 4`。
     *
     * 与传送带 `BeltItems.displayLocation` 的 `ITEM_SCALE / 4` 同口径 —— 0.5 缩放后方块高 0.5 格，
     * 中心抬 0.125 正好让方块**底边压在台面上下 1/16**，正是原版 Depot 的观感。
     */
    val BLOCK_LIFT: Double get() = ITEM_SCALE / 4.0

    /** 平面（非方块）物品的抬升（格）：与传送带的 `1.0 / 32.0` 一致。 */
    const val FLAT_LIFT = 1.0 / 32.0

    /** 吸附掉落物的水平半径（格）。 */
    const val PICKUP_RADIUS = 1.0

    /** 吸附掉落物的高度窗口（格，相对置物台格底）。 */
    const val PICKUP_HEIGHT = 1.5

    /** 展示实体相对置物台**格底**的 Y 偏移（展示实体原点 = 物品中心）。 */
    fun displayY(isBlock: Boolean): Double = SURFACE_Y + if (isBlock) BLOCK_LIFT else FLAT_LIFT

    // ---------------------------------------------------------------- 一堆显示一堆

    /**
     * 这一堆要画几件 —— 复刻原版 `DepotRenderer.renderItem`：
     *
     * ```
     * int count = Mth.log2(stack.getCount()) / 2;   // 整数除法
     * for (int i = 0; i <= count; i++) { ... }      // 所以画 count + 1 件
     * ```
     *
     * 因此 1~3 件画 1 件、4~15 画 2 件、16~63 画 3 件、64 画 4 件。
     * `Mth.log2` 在边界值上退化成 double 除法，这里用位运算取**精确**的 `floor(log2(n))`，
     * 免得 32 / 64 这种整幂在浮点里差一位。返回值再夹在 `1..min(amount, 4)`：
     * 画不出比实际数量更多的件数，也不会出现 0 件（有物品就必须看见）。
     */
    fun pileCopies(amount: Int): Int {
        if (amount <= 0) return 0
        val log2 = 31 - Integer.numberOfLeadingZeros(amount)
        return (1 + log2 / 2).coerceIn(1, minOf(amount, 4))
    }

    /** 一堆里某一件的**本地**水平散开量（格，未旋转）。 */
    data class PileOffset(val dx: Double, val dz: Double)

    /**
     * 除第一件外每一件的散开量，复刻原版 `new Random(0)` 的取数顺序：
     *
     * ```
     * if (isGui3d && random != null)
     *     ms.translate(random.nextFloat() * 0.0625f * i, 0, random.nextFloat() * 0.0625f * i);
     * ```
     *
     * 循环从 `i = 0` 开始，所以**每一件都消耗两个 nextFloat**（第 0 件乘 0 = 不偏移），
     * 第 `i` 件的偏移倍数正是 `i`。脚本用固定种子 0，因此结果完全确定、可断言。
     *
     * 与原版唯一的偏差：原版只在 `isGui3d`（方块类）时才散开，平面物品会**精确重叠**成一件。
     * 那样「一堆」永远看不出是一堆，所以这里对所有物品都散开。
     *
     * @return 长度 = [copies] - 1 的偏移表（第 0 件不偏移）
     */
    fun pileOffsets(copies: Int): List<PileOffset> {
        if (copies <= 1) return emptyList()
        val rnd = Random(0L)
        val out = ArrayList<PileOffset>(copies - 1)
        for (i in 0 until copies) {
            val x = rnd.nextFloat() * 0.0625f * i
            val z = rnd.nextFloat() * 0.0625f * i
            if (i > 0) out += PileOffset(x.toDouble(), z.toDouble())
        }
        return out
    }

    /**
     * 把本地散开量按展示实体的 yaw 转到世界 XZ。
     *
     * 原版是在 `rotateYDegrees(angle)` **之后**再 translate 散开量的，所以散开方向跟着
     * 旋转走。我们的 yaw 存在展示实体的 transformation 里，位置偏移就得自己转回来。
     */
    fun rotateOffset(dx: Double, dz: Double, yawRadians: Double): PileOffset {
        val c = kotlin.math.cos(yawRadians)
        val s = kotlin.math.sin(yawRadians)
        return PileOffset(dx * c + dz * s, -dx * s + dz * c)
    }

    // ---------------------------------------------------------------- 吸附判据

    /**
     * 台面附近的掉落物是否该被吸上台。
     *
     * @param dx/dz 掉落物相对置物台**格中心**的水平偏移
     * @param dy    掉落物相对置物台**格底**的高度
     * @param sameKind  台上已有物品时，掉落物是否与之同种
     * @param roomLeft  台上还能再放多少个（空台 = 上限）
     */
    fun shouldAbsorb(dx: Double, dz: Double, dy: Double, sameKind: Boolean, roomLeft: Int): Boolean {
        if (roomLeft <= 0) return false
        if (!sameKind) return false
        if (dx * dx + dz * dz > PICKUP_RADIUS * PICKUP_RADIUS) return false
        return dy >= 0.0 && dy <= PICKUP_HEIGHT
    }

    // ---------------------------------------------------------------- 右键摆放判据

    /**
     * 这次右键该不该从「放置方块」改成「把物品摆到台面上」。
     *
     * 命中判据用**两个格**：`clickedIsDepot`（点到的就是置物台格）与 `targetIsDepot`
     * （点击面外侧那格是置物台格）。两条都要，因为置物台是家具、它自己的格子通常是空气：
     * 玩家从上方/侧面瞄台面时，客户端射线更常落到**下面那块实心方块**上，于是
     * 「点击面外侧」正好是置物台格 —— 原版就会把方块放进这个空气格里，看起来就是
     * 「方块摆到了台子上」。反过来若置物台格真的有实心方块，命中的就是它本身。
     *
     * 以下情况**不接管**，保持原样：
     * - 空手：取回物品，走家具交互；
     * - 手持 create:* 物品：家具 / CE 方块仍按 CE 口径放置（也避免和机械臂选点抢右键）；
     * - 潜行：原版 Create 口径里的「强制放置方块」。
     */
    fun shouldPlaceOnDepot(
        clickedIsDepot: Boolean,
        targetIsDepot: Boolean,
        holdingItem: Boolean,
        heldIsCreateItem: Boolean,
        sneaking: Boolean,
    ): Boolean {
        if (!holdingItem) return false
        if (heldIsCreateItem) return false
        if (sneaking) return false
        return clickedIsDepot || targetIsDepot
    }
}
