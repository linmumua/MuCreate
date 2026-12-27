package com.linmumua.mucreate.machine.logistics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bukkit.block.BlockFace
import org.bukkit.block.data.type.Chest

/**
 * 机械臂取放点可视化的回归测试。
 *
 * 锁定的业务结果：
 * - 边框是 **16×16 像素、扁平**（厚块会挡住台面上的物品，用户明确要求「压缩一下」）；
 * - 高度**与置物台台面齐平**（高一点浮空、低一点陷进台面，都对不上原版）；
 * - **有多少个显示多少个**：不合并、不截断、输入与输出各自保持登记顺序；
 * - 色相：输入淡蓝 / 输出淡黄（取 MuCreateTheme.INPUT / OUTPUT，改错就分不出输入输出）；
 * - 右键切换该点的输入/输出角色、左键删除该点，两者都按格反查所属机械臂（不依赖「先选中」）；
 * - 可见性只对本人（别人看到就是越权）。
 *
 * @author linmumua
 */
class ArmPointMathTest {

    private val arm = BPos("world", 0, 64, 0)
    private val a = BPos("world", 2, 64, 0)
    private val b = BPos("world", 0, 64, 3)
    private val c = BPos("world", -2, 64, 0)

    @Test
    fun `边框是 16x16 像素且扁平`() {
        assertEquals(16.0, ArmPointMath.PIXEL)
        assertEquals(1.0, ArmPointMath.SIZE_BLOCKS)
        // 竖直压缩到 1/16：扁平薄片，不是方块大小的厚块
        assertEquals(1.0 / 16.0, ArmPointMath.FLAT_SCALE_Y)
        assertTrue(ArmPointMath.FLAT_SCALE_Y < 0.2, "必须明显扁平")
    }

    @Test
    fun `高度与置物台台面齐平`() {
        val pos = BPos("world", 0, 64, 0)
        // displayY 是**世界** y：格底面 64 + 台面 13/16 + 一点点防共面抬升
        assertEquals(64.0 + 13.0 / 16.0 + 0.002, ArmPointMath.displayY(pos), 1e-9)
        // 与台面高度相差不到 1/64 格：肉眼齐平
        assertTrue(ArmPointMath.displayY(pos) - 64.0 - ArmPointMath.SURFACE_Y < 1.0 / 64.0)
        // 不能低到台面以下（会陷进台里）
        assertTrue(ArmPointMath.displayY(pos) - 64.0 >= ArmPointMath.SURFACE_Y)
    }

    @Test
    fun `输入淡蓝 输出淡黄`() {
        assertEquals("/armmode/point_input.png", ArmPointMath.textureOf(true))
        assertEquals("/armmode/point_output.png", ArmPointMath.textureOf(false))
        assertTrue(ArmPointMath.textureOf(true) != ArmPointMath.textureOf(false))
    }

    @Test
    fun `有多少个显示多少个 输入在前输出在后`() {
        val targets = ArmTargets(inputs = listOf(a, b), outputs = listOf(c), mode = ArmMode.DEFAULT)
        val points = ArmPointMath.pointsOf(targets)
        assertEquals(3, points.size)
        assertEquals(listOf(true, true, false), points.map { it.input })
        assertEquals(listOf(a, b, c), points.map { it.pos })
        // 空登记 → 一个都不显示
        assertTrue(ArmPointMath.pointsOf(ArmTargets(emptyList(), emptyList())).isEmpty())
    }

    @Test
    fun `同一个格子既是输入又是输出时各显示一个`() {
        // 「有多少个显示多少个」：不去重
        val targets = ArmTargets(inputs = listOf(a), outputs = listOf(a))
        assertEquals(2, ArmPointMath.pointsOf(targets).size)
    }

    @Test
    fun `淡入淡出缩放平滑且端点正确`() {
        // 刚生成：从 POP_FROM 起
        assertEquals(ArmPointMath.POP_FROM, ArmPointMath.scaleAt(0, fadingOut = false), 1e-9)
        // 淡入结束：1.0
        assertEquals(1.0, ArmPointMath.scaleAt(ArmPointMath.FADE_TICKS, fadingOut = false), 1e-9)
        // 淡出：1.0 → 0
        assertEquals(1.0, ArmPointMath.scaleAt(0, fadingOut = true), 1e-9)
        assertEquals(0.0, ArmPointMath.scaleAt(ArmPointMath.FADE_TICKS, fadingOut = true), 1e-9)
        // 中途必须单调（不闪跳）
        var last = ArmPointMath.scaleAt(0, fadingOut = false)
        for (i in 1..ArmPointMath.FADE_TICKS) {
            val s = ArmPointMath.scaleAt(i, fadingOut = false)
            assertTrue(s >= last - 1e-9, "淡入必须单调不减：$i → $s")
            last = s
        }
    }

    @Test
    fun `淡出结束才移除实体`() {
        assertFalse(ArmPointMath.fadeOutDone(ArmPointMath.FADE_TICKS - 1))
        assertTrue(ArmPointMath.fadeOutDone(ArmPointMath.FADE_TICKS))
    }

    @Test
    fun `右键切换输入与输出`() {
        val input = ArmPointMath.PointRef(true, a)
        val output = ArmPointMath.toggled(input)
        assertEquals(ArmPointMath.PointRef(false, a), output, "右键要把输入点切成输出点（淡蓝 → 淡黄）")
        assertEquals(input, ArmPointMath.toggled(output), "再切一次要回到输入点")
        // 切完仍然是同一格：只是角色变了，不能把点挪走
        assertEquals(a, output.pos)
    }

    @Test
    fun `按格反查所属机械臂`() {
        val arm = BPos("world", 0, 64, 0)
        val arms = mapOf(arm to ArmTargets(listOf(a), listOf(c)))
        assertEquals(arm, ArmPointMath.armOwning(arms, a))
        assertEquals(arm, ArmPointMath.armOwning(arms, c))
        // 没登记的格 / 别的世界都不算
        assertNull(ArmPointMath.armOwning(arms, BPos("world", 40, 64, 40)))
        assertNull(ArmPointMath.armOwning(arms, BPos("other", 2, 64, 0)))
    }

    @Test
    fun `作用范围按欧氏距离 5 格`() {
        assertTrue(ArmPointMath.inRange(arm, BPos("world", 3, 64, 3)))
        assertTrue(ArmPointMath.inRange(arm, BPos("world", 5, 64, 0)))
        // 5 格刚好在范围内（distSq = 25 ≤ 25）
        assertTrue(ArmPointMath.inRange(arm, BPos("world", 5, 64, 0), range = 5))
        assertFalse(ArmPointMath.inRange(arm, BPos("world", 6, 64, 0)))
        // 4-4-3 斜向：distSq = 16+16+9 = 41 > 25
        assertFalse(ArmPointMath.inRange(arm, BPos("world", 4, 68, 3)))
    }

    @Test
    fun `只对当前玩家可见`() {
        val me = java.util.UUID.randomUUID()
        val other = java.util.UUID.randomUUID()
        assertTrue(ArmPointMath.visibleTo(me, me))
        assertFalse(ArmPointMath.visibleTo(other, me), "别的玩家绝对不能看到我的取放点")
    }

    @Test
    fun `同格判定比较世界与三轴`() {
        assertTrue(ArmPointMath.sameCell(a, BPos("world", 2, 64, 0)))
        assertFalse(ArmPointMath.sameCell(a, BPos("other", 2, 64, 0)))
        assertFalse(ArmPointMath.sameCell(a, BPos("world", 2, 65, 0)))
    }

    // ---------------------------------------------------------------- 第十九轮：真实模型盒

    @Test
    fun `边框按真实模型范围缩放 不再钉死13比16`() {
        val pos = BPos("world", 10, 64, 10)
        // 置物台真实模型：底 0、顶 13/16（bounds 组已用真实 JSON 核对）
        val box = ArmPointMath.Box(10.0, 64.0, 10.0, 11.0, 64.0 + 13.0 / 16.0, 11.0)
        val fit = ArmPointMath.fit(box, pos)!!
        val pad = ArmPointMath.OUTLINE_PAD
        assertEquals(1.0 + pad * 2, fit.scaleX, 1e-9, "X 方向 = 真实宽度 + 两侧外扩 1px")
        assertEquals(13.0 / 16.0 + pad * 2, fit.scaleY, 1e-9, "Y 方向跟随真实模型高度")
        assertEquals(1.0 + pad * 2, fit.scaleZ, 1e-9)
        // 盒中心 = 实体原点 + translation（缩放锚在实体原点，靠 translation 移到盒中心）
        assertEquals(10.5, ArmPointMath.originX(pos) + fit.translationX, 1e-9)
        assertEquals(64.0 + 13.0 / 32.0, ArmPointMath.originY(pos) + fit.translationY, 1e-9)
        assertTrue(fit.scaleY < 1.0, "不能用整格高度冒充模型高度")
    }

    @Test
    fun `模型盒允许超过一格 不夹到 16 像素`() {
        val pos = BPos("world", 0, 64, 0)
        // 斜漏斗的真实模型就有越过一格的元素（z 到 18.1px、y 到 -5px）
        val box = ArmPointMath.Box(-0.1, 63.5, 0.0, 1.2, 65.4, 1.35)
        val fit = ArmPointMath.fit(box, pos)!!
        val pad = ArmPointMath.OUTLINE_PAD
        assertTrue(fit.scaleX > 1.0 + pad, "越界必须如实反映，不能被夹回一格")
        assertTrue(fit.scaleZ > 1.0 + pad)
        assertTrue(fit.scaleY > 1.5 + pad, "超过一格的模型要能画出来")
    }

    @Test
    fun `平面模型某轴为0时也有可见厚度 而不是伪装满格`() {
        val pos = BPos("world", 0, 64, 0)
        val flat = ArmPointMath.Box(0.0, 64.0 + 13.0 / 16.0, 0.0, 1.0, 64.0 + 13.0 / 16.0, 1.0)
        val fit = ArmPointMath.fit(flat, pos)!!
        assertEquals(ArmPointMath.OUTLINE_PAD * 2, fit.scaleY, 1e-9, "零厚度轴两侧各外扩 1px 后才可见")
        assertTrue(fit.scaleY < 0.5, "但绝不能被拉成整格")
        // 不外扩时零厚度会让实体不可见：必须落到最小可见厚度
        val zeroPad = ArmPointMath.fit(flat, pos, pad = 0.0)!!
        assertEquals(ArmPointMath.MIN_AXIS_SIZE, zeroPad.scaleY, 1e-9)
    }

    @Test
    fun `空盒不画框`() {
        val pos = BPos("world", 0, 64, 0)
        assertNull(ArmPointMath.fit(ArmPointMath.Box(0.0, 0.0, 0.0, -1.0, -1.0, -1.0), pos))
    }

    @Test
    fun `实体原点固定为格中心 几何变化不产生传送`() {
        val pos = BPos("world", 3, 70, -5)
        assertEquals(3.5, ArmPointMath.originX(pos), 1e-9)
        assertEquals(70.5, ArmPointMath.originY(pos), 1e-9)
        assertEquals(-4.5, ArmPointMath.originZ(pos), 1e-9)
        // 同一个原点、不同盒 → 只改 scale/translation，位置不动
        val small = ArmPointMath.fit(ArmPointMath.Box(3.0, 70.0, -5.0, 4.0, 71.0, -4.0), pos)!!
        val big = ArmPointMath.fit(ArmPointMath.Box(3.0, 70.0, -5.0, 4.0, 71.5, -4.0), pos)!!
        assertTrue(big.scaleY > small.scaleY)
        assertEquals(ArmPointMath.originY(pos) + small.translationY, 70.5, 1e-9)
    }

    @Test
    fun `淡入淡出只缩尺寸 中心不动`() {
        val fit = ArmPointMath.BoxFit(2.0, 1.0, 2.0, 0.25, -0.5, 0.0)
        val half = fit.scaled(0.5)
        assertEquals(1.0, half.scaleX, 1e-9)
        assertEquals(0.5, half.scaleY, 1e-9)
        assertEquals(fit.translationX, half.translationX, 1e-9, "缩放不能移动中心")
        assertEquals(fit.translationY, half.translationY, 1e-9)
    }

    @Test
    fun `角色决定边框物品 TAKE淡蓝 DEPOSIT淡黄`() {
        assertEquals("armmode_point_input", ArmPointMath.itemOf(ArmPointSelection.Role.TAKE))
        assertEquals("armmode_point_output", ArmPointMath.itemOf(ArmPointSelection.Role.DEPOSIT))
        // 与 input 布尔口径一致（旧调用方仍按 input 传）
        assertEquals(ArmPointMath.itemOf(true), ArmPointMath.itemOf(ArmPointSelection.Role.TAKE))
        assertEquals(ArmPointMath.itemOf(false), ArmPointMath.itemOf(ArmPointSelection.Role.DEPOSIT))
        assertTrue(ArmPointMath.itemOf(true) != ArmPointMath.itemOf(false), "换色必须换物品")
    }

    @Test
    fun `角色与PointRef互转不丢信息`() {
        val ref = ArmPointMath.refOf(ArmPointSelection.Role.DEPOSIT, a)
        assertFalse(ref.input)
        assertEquals(a, ref.pos)
        assertEquals(ArmPointSelection.Role.DEPOSIT, ArmPointMath.roleOf(ref))
    }

    @Test
    fun `目标规格按登记身份解析`() {
        // 物流四件：CE 家具显示，朝向拿不到时如实标记 yawKnown = false
        val depot = ArmPointMath.specFor("depot", brass = false, yaw = 90f)!!
        assertEquals("create:depot", depot.ceId)
        assertEquals(90f, depot.yawDegrees)
        assertTrue(depot.yawKnown)
        assertFalse(depot.blockModel)

        val belt = ArmPointMath.specFor("belt", brass = false, yaw = null)!!
        assertEquals("create:belt", belt.ceId)
        assertFalse(belt.yawKnown, "传送带拿不到持久朝向，不能替玩家猜")

        val chute = ArmPointMath.specFor("chute", brass = false, yaw = 0f)!!
        assertEquals("create:chute", chute.ceId)

        val brass = ArmPointMath.specFor("funnel", brass = true, yaw = 180f)!!
        assertEquals("create:brass_funnel", brass.ceId)
        val andesite = ArmPointMath.specFor("funnel", brass = false, yaw = 180f)!!
        assertEquals("create:andesite_funnel", andesite.ceId)

        // 非物流件 → null：原版方块必须走 specForVanilla（箱子朝向只在方块数据里），
        // 这条故意钉死，防止有人再把原版方块塞回 specFor 而画出 0° 单箱
        assertNull(ArmPointMath.specFor(null, brass = false, yaw = null))
        assertNull(ArmPointMath.specFor("", brass = false, yaw = 0f))

        // 原版容器的正确入口：走真方块模型
        val chest = ArmPointMath.specForVanilla("minecraft:chest", BlockFace.SOUTH, Chest.Type.SINGLE)!!
        assertEquals("minecraft:chest", chest.ceId)
        assertTrue(chest.blockModel)
    }

    @Test
    fun `模型盒外扩只影响尺寸 不影响中心`() {
        val box = ArmPointMath.Box(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)
        assertEquals(0.5, box.centerX, 1e-9)
        val e = box.expanded(0.25)
        assertEquals(0.5, e.centerX, 1e-9)
        assertEquals(1.5, e.sizeX, 1e-9)
        assertFalse(box.isEmpty)
    }

    // ---------------------------------------------------------------- 原版箱子：朝向 / 双箱接线

    @Test
    fun `箱子朝向映射为南0西90北180东270`() {
        assertEquals(0f, ArmPointMath.yawOf(BlockFace.SOUTH))
        assertEquals(90f, ArmPointMath.yawOf(BlockFace.WEST))
        assertEquals(180f, ArmPointMath.yawOf(BlockFace.NORTH))
        assertEquals(270f, ArmPointMath.yawOf(BlockFace.EAST))
        // 上/下/斜向没有可映射 yaw：不能退回 0° 猜
        assertNull(ArmPointMath.yawOf(BlockFace.UP))
        assertNull(ArmPointMath.yawOf(BlockFace.DOWN))
        assertNull(ArmPointMath.yawOf(BlockFace.NORTH_EAST))
    }

    @Test
    fun `箱子类型决定是否双箱`() {
        assertFalse(ArmPointMath.isDoubleChest(Chest.Type.SINGLE))
        assertTrue(ArmPointMath.isDoubleChest(Chest.Type.LEFT), "左半也是双箱的一半")
        assertTrue(ArmPointMath.isDoubleChest(Chest.Type.RIGHT))
    }

    @Test
    fun `单箱规格带真实朝向且不是双箱`() {
        val spec = ArmPointMath.specForVanilla("minecraft:chest", BlockFace.WEST, Chest.Type.SINGLE)!!
        assertEquals("minecraft:chest", spec.ceId)
        assertEquals(90f, spec.yawDegrees, "WEST 必须映射成 90°（不是 0°）")
        assertTrue(spec.yawKnown)
        assertTrue(spec.blockModel)
        assertFalse(spec.chestDouble)
    }

    @Test
    fun `双箱规格必须标记chestDouble`() {
        val left = ArmPointMath.specForVanilla("minecraft:chest", BlockFace.NORTH, Chest.Type.LEFT)!!
        assertTrue(left.chestDouble, "LEFT 必须传到 Target.chestDouble，否则会套单箱几何")
        assertEquals(180f, left.yawDegrees)
        val right = ArmPointMath.specForVanilla("minecraft:trapped_chest", BlockFace.EAST, Chest.Type.RIGHT)!!
        assertTrue(right.chestDouble)
        assertEquals(270f, right.yawDegrees)
    }

    @Test
    fun `箱子拿不到朝向时不得猜单箱`() {
        // facing 拿不到 → null（调用方转 Unknown），绝不默认 0°/单箱
        assertNull(ArmPointMath.specForVanilla("minecraft:chest", null, Chest.Type.SINGLE))
        assertNull(ArmPointMath.specForVanilla("minecraft:chest", BlockFace.UP, Chest.Type.SINGLE))
        // 非箱子方块：朝向可缺，但要如实标记 yawKnown
        val barrel = ArmPointMath.specForVanilla("minecraft:barrel", BlockFace.UP, null)!!
        assertFalse(barrel.yawKnown, "映射不出 yaw 时不许假装已知")
        assertFalse(barrel.chestDouble)
    }

    @Test
    fun `单箱经真实bounds得到闭合静态几何并可画框`() {
        val src = ArmTargetBounds.memorySource(emptyMap())
        val target = ArmTargetBounds.Target(
            ceId = "minecraft:chest", x = 10, y = 64, z = 10,
            yawDegrees = 0f, render = ArmTargetBounds.Render.BLOCK_MODEL, chestDouble = false,
        )
        val result = ArmTargetBounds.of(target, src)
        assertTrue(result is ArmTargetBounds.Result.Known, "单箱已有字节码核实过的 cuboid，应给 Known")
        val known = result as ArmTargetBounds.Result.Known
        assertTrue(
            known.modelPath.contains(ChestGeometry.CLOSED_POLICY_NOTE),
            "modelPath 必须带『闭合静态』口径，不能承诺开盖动画",
        )
        // 闭合单箱像素 AABB：x 1..15 / y 0..14 / z 1..16
        assertEquals(1.0, known.pixels.minX, 1e-9)
        assertEquals(15.0, known.pixels.maxX, 1e-9)
        assertEquals(16.0, known.pixels.maxZ, 1e-9, "lock 凸出 1px 是真实几何")
        val fit = ArmPointMath.fit(
            ArmPointMath.Box(
                known.world.minX, known.world.minY, known.world.minZ,
                known.world.maxX, known.world.maxY, known.world.maxZ,
            ),
            BPos("world", 10, 64, 10),
        )
        assertTrue(fit != null, "单箱必须能算出可画框的变换")
    }

    @Test
    fun `双箱经真实bounds必须是Unknown而不是套单箱几何`() {
        val src = ArmTargetBounds.memorySource(emptyMap())
        val target = ArmTargetBounds.Target(
            ceId = "minecraft:chest", x = 0, y = 64, z = 0,
            yawDegrees = 0f, render = ArmTargetBounds.Render.BLOCK_MODEL, chestDouble = true,
        )
        val result = ArmTargetBounds.of(target, src)
        assertTrue(result is ArmTargetBounds.Result.Unknown, "双箱 cuboid 与单箱不同，不能冒充")
        assertEquals(ArmTargetBounds.Reason.DOUBLE_CHEST, (result as ArmTargetBounds.Result.Unknown).reason)
    }

    @Test
    fun `箱子朝向确实影响世界AABB`() {
        val src = ArmTargetBounds.memorySource(emptyMap())
        fun boxFor(yaw: Float): ArmTargetBounds.Result.Known {
            val t = ArmTargetBounds.Target(
                ceId = "minecraft:chest", x = 0, y = 64, z = 0,
                yawDegrees = yaw, render = ArmTargetBounds.Render.BLOCK_MODEL,
            )
            return ArmTargetBounds.of(t, src) as ArmTargetBounds.Result.Known
        }
        // 箱子 z 方向不对称（lock 凸出到 z=16），旋转 90° 后应体现在 x 跨度上
        val south = boxFor(0f).world
        val west = boxFor(90f).world
        val southX = south.maxX - south.minX
        val southZ = south.maxZ - south.minZ
        val westX = west.maxX - west.minX
        val westZ = west.maxZ - west.minZ
        assertTrue(
            ArmPointMath.approx(southZ, westX) && ArmPointMath.approx(southX, westZ),
            "yaw 必须真的参与几何换算（否则四向放置会画出歪框）",
        )
    }
}
