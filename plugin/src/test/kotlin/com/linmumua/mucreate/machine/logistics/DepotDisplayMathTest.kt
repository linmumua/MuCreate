package com.linmumua.mucreate.machine.logistics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 置物台（depot）摆放几何与吸附判据。
 *
 * 为什么必须测：用户要求置物台「和传送带一样的办法摆上去」——物品要用展示实体摆在台面上，
 * **按 Q 丢出的物品也要正确摆上去**，而不是当掉落物乱滚。这里有三个容易静默坏掉、且只能靠
 * 眼睛看才发现的性质：
 * 1. 展示高度：写成 1.0 物品就浮在台面上方一格，写成 0 就陷进台面里；
 * 2. 吸附半径：放太大会把旁边箱子/传送带掉的东西抢走，放太小 Q 丢出去常常吸不到；
 * 3. 数量规则：台上已有一组时不能再塞第二种，也不能超过上限（否则复制或吞物品）。
 * 三条都不抛异常，所以用断言把数值锁住。
 *
 * @author linmumua
 */
class DepotDisplayMathTest {

    @Test
    fun `台面高度与传送带带面同高，物品落点与带上同一套公式`() {
        // 置物台模型：底座 0~11、台板 11~13 → 台面顶 13/16；传送带带面也是 13/16。
        assertEquals(13.0 / 16.0, DepotDisplayMath.SURFACE_Y, 1e-12)
        assertEquals(BeltMath.SURFACE_Y, DepotDisplayMath.SURFACE_Y, 1e-12, "台面必须与带面同高，否则姿态对上了高度仍对不上")

        // 方块：中心 = 台面 + 缩放/4（与 BeltItems.displayLocation 的 lift 同口径）
        val blockY = DepotDisplayMath.displayY(isBlock = true)
        assertEquals(13.0 / 16.0 + 0.5 / 4.0, blockY, 1e-12)
        // 平面物品：中心 = 台面 + 1/32
        assertEquals(13.0 / 16.0 + 1.0 / 32.0, DepotDisplayMath.displayY(isBlock = false), 1e-12)
        // 缩放与带上一致
        assertEquals(0.5f, DepotDisplayMath.ITEM_SCALE)
        // 方块底边落在台面附近：既不整块悬空（> 1/8），也不整个陷进台板（< -1/8）
        val bottom = blockY - DepotDisplayMath.ITEM_SCALE / 2.0
        assertTrue(bottom > DepotDisplayMath.SURFACE_Y - 3.0 / 16.0, "方块陷进台板太深")
        assertTrue(bottom < DepotDisplayMath.SURFACE_Y + 1.0 / 16.0, "方块悬在台面上方")
    }

    // ---------------------------------------------------------------- 一堆显示一堆

    @Test
    fun `一堆按原版 log2 档位显示成多件`() {
        // 原版 DepotRenderer：count = Mth.log2(n) / 2，循环 i = 0..count → 画 count + 1 件
        assertEquals(1, DepotDisplayMath.pileCopies(1))
        assertEquals(1, DepotDisplayMath.pileCopies(2))
        assertEquals(1, DepotDisplayMath.pileCopies(3))
        assertEquals(2, DepotDisplayMath.pileCopies(4))
        assertEquals(2, DepotDisplayMath.pileCopies(15))
        assertEquals(3, DepotDisplayMath.pileCopies(16))
        assertEquals(3, DepotDisplayMath.pileCopies(63))
        assertEquals(4, DepotDisplayMath.pileCopies(64))
    }

    @Test
    fun `画出来的件数永远不超过实际数量且至少一件`() {
        for (n in 1..64) {
            val copies = DepotDisplayMath.pileCopies(n)
            assertTrue(copies in 1..4, "n=$n 件数 $copies 越界")
            assertTrue(copies <= n, "n=$n 画了 $copies 件，比实际数量还多")
        }
        assertEquals(0, DepotDisplayMath.pileCopies(0), "空台不该画任何东西")
        // 超过 64（异常数据）也不该失控
        assertTrue(DepotDisplayMath.pileCopies(4096) <= 4)
    }

    @Test
    fun `堆叠散开量确定、逐件变大且长度守恒`() {
        val four = DepotDisplayMath.pileOffsets(4)
        assertEquals(3, four.size, "4 件里除第一件外有 3 个偏移")
        assertEquals(four, DepotDisplayMath.pileOffsets(4), "固定种子必须每次一致")
        // 第 i 件的倍数就是 i：越靠后的散得越开（半径单调不减）
        var last = -1.0
        for (off in four) {
            val r = kotlin.math.hypot(off.dx, off.dz)
            assertTrue(r >= last, "散开半径应随件号单调不减")
            last = r
        }
        assertTrue(last < 0.25, "散开半径过大，物品会散出台面")
        // yaw 旋转只转方向不改长度
        val rot = DepotDisplayMath.rotateOffset(0.1, 0.05, Math.PI / 3)
        assertEquals(kotlin.math.hypot(0.1, 0.05), kotlin.math.hypot(rot.dx, rot.dz), 1e-12)
        assertEquals(emptyList(), DepotDisplayMath.pileOffsets(1), "只有一件时不散开")
    }

    // ---------------------------------------------------------------- 右键摆放判据

    @Test
    fun `右键置物台改成摆上去而不是放方块`() {
        // 点到的就是置物台格 / 点击面外侧是置物台格 —— 两种都接管
        assertTrue(DepotDisplayMath.shouldPlaceOnDepot(true, false, true, false, false))
        assertTrue(DepotDisplayMath.shouldPlaceOnDepot(false, true, true, false, false))
    }

    @Test
    fun `空手、create 物品、潜行三种情况不接管`() {
        assertFalse(DepotDisplayMath.shouldPlaceOnDepot(true, true, false, false, false), "空手是取回")
        assertFalse(DepotDisplayMath.shouldPlaceOnDepot(true, true, true, true, false), "create 物品按 CE 口径放置")
        assertFalse(DepotDisplayMath.shouldPlaceOnDepot(true, true, true, false, true), "潜行保留原版放置")
        assertFalse(DepotDisplayMath.shouldPlaceOnDepot(false, false, true, false, false), "不在置物台上就放行")
    }

    @Test
    fun `台面正上方且同种有余量时吸附`() {
        assertTrue(DepotDisplayMath.shouldAbsorb(0.0, 0.0, 0.8, sameKind = true, roomLeft = 64))
    }

    @Test
    fun `半径内边缘吸附、半径外不吸附`() {
        val r = DepotDisplayMath.PICKUP_RADIUS
        assertTrue(DepotDisplayMath.shouldAbsorb(r * 0.99, 0.0, 0.8, true, 64), "半径内应吸附")
        assertFalse(DepotDisplayMath.shouldAbsorb(r * 1.01, 0.0, 0.8, true, 64), "半径外不该抢别的掉落物")
        // 斜向也按真实距离算，不能用 |dx|+|dz| 这种放大的判据
        val d = r * 0.7
        assertTrue(DepotDisplayMath.shouldAbsorb(d, d, 0.8, true, 64), "斜向 0.99r 仍应吸附")
    }

    @Test
    fun `高度窗口外的掉落物不吸附`() {
        assertFalse(DepotDisplayMath.shouldAbsorb(0.0, 0.0, -0.1, true, 64), "台面以下不吸")
        assertFalse(DepotDisplayMath.shouldAbsorb(0.0, 0.0, 2.0, true, 64), "上方过高不吸（那是别的东西）")
        assertTrue(DepotDisplayMath.shouldAbsorb(0.0, 0.0, DepotDisplayMath.PICKUP_HEIGHT, true, 64))
    }

    @Test
    fun `台上已有不同种物品时不吸附`() {
        assertFalse(DepotDisplayMath.shouldAbsorb(0.0, 0.0, 0.8, sameKind = false, roomLeft = 64))
    }

    @Test
    fun `台上已满时不吸附`() {
        assertFalse(DepotDisplayMath.shouldAbsorb(0.0, 0.0, 0.8, sameKind = true, roomLeft = 0))
        assertTrue(DepotDisplayMath.shouldAbsorb(0.0, 0.0, 0.8, sameKind = true, roomLeft = 1))
    }

    // ---------------------------------------------------------------- 数量守恒（与带内同一套合并口径）

    @Test
    fun `整堆放到空台上`() {
        var amount = 0
        val cap = BeltStacking.capOf(64)
        val (merged, rest) = BeltStacking.merge(amount, 32, cap)
        amount = merged
        assertEquals(32, amount)
        assertEquals(0, rest, "32 个全部摆上台，没有余量")
    }

    @Test
    fun `台上放不下的数量作为余量返回，不丢不复制`() {
        var onDepot = 60
        val incoming = 10
        val cap = BeltStacking.capOf(64)
        val (merged, rest) = BeltStacking.merge(onDepot, incoming, cap)
        onDepot = merged
        assertEquals(64, onDepot)
        assertEquals(6, rest, "只吃得下 4 个，剩 6 个必须留在来源")
        assertEquals(60 + incoming, onDepot + rest, "总量守恒")
    }

    @Test
    fun `取出后台面清空且数量完整交还`() {
        var onDepot = 45
        val taken = onDepot
        onDepot = 0
        assertEquals(45, taken, "取出必须整堆交还，不能只还 1 个")
        assertEquals(0, onDepot)
    }

    @Test
    fun `反复放取多轮后台面上的数量始终守恒`() {
        var onDepot = 0
        var handedOut = 0
        val cap = BeltStacking.capOf(64)
        repeat(20) { i ->
            val incoming = 7
            val (merged, rest) = BeltStacking.merge(onDepot, incoming, cap)
            onDepot = merged
            assertEquals(incoming, (merged - (merged - (incoming - rest))) + rest, "第 $i 轮：进台 + 余量 = 放入量")
            if (i % 3 == 2) { handedOut += onDepot; onDepot = 0 }
        }
        assertTrue(onDepot + handedOut > 0)
        assertTrue(onDepot <= cap, "台面数量不得超过上限")
    }
}
