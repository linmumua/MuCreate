package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 啮合规则（[GearKinematics.ratio]）与网络求解（[GearNetwork]）的回归测试。
 *
 * 这些用例锁定的是**为什么**，不是数值本身：
 * - 啮合关系必须与 Create 的 `RotationPropagator.getRotationSpeedModifier` 一致 ——
 *   少认一种相邻关系，玩家照 Create 的摆法搭出来的齿轮组就是不转；
 * - 方向必须逐条边翻转 —— 少翻/多翻一次，游戏里表现为"齿轮转向看起来对了但链条错位"，
 *   很难反推是网络层还是动画层的问题；
 * - 源必须与输入顺序无关 —— 旧实现取"输入里第一个节点"，同一套齿轮因加载顺序不同
 *   算出不同转向，玩家会看到齿轮组"每次重进服转的方向都不一样"；
 * - 传动杆必须只做同轴直连 —— 一旦被当成啮合边，两侧会被错误地串成一个分量；
 * - 环形矛盾必须被识别成卡死而不是安静地算出某个值 —— 沉默会让整套机械在游戏里
 *   出现"看着转、实际互锁"的假象。
 *
 * @author linmumua
 */
class GearNetworkTest {

    private val network = GearNetwork()

    /**
     * 立式齿轮写法：参数顺序是 x / z / 类型，y 默认 0，只关心同一层布局。
     *
     * @param axis 自转轴，默认 Y（立式）
     */
    private fun node(
        x: Int,
        z: Int,
        type: GearType = GearType.SMALL,
        y: Int = 0,
        axis: GearAxis = GearAxis.Y,
    ) = GearNetwork.Node(x, y, z, type, axis)

    private fun Map<GearNetwork.Node, GearNetwork.Speed>.speed(target: GearNetwork.Node): GearNetwork.Speed =
        getValue(target)

    /**
     * 给某个转动件的轴心装一个动力源（默认手摇曲柄），返回这个**新增的源节点**。
     *
     * 为什么必须有它：求解器不再给「没有动力源的分量」兜底基准转速
     * （旧口径会让一个孤零零的齿轮自己转，掩盖了"没接上动力"的真实情况）。
     * 曲柄与齿轮共位同轴，由 [GearKinematics.ratio] 规则 0 以 +1 连边 ——
     * 这正是 Create 里"曲柄装在轴的这一端"的物理关系。
     *
     * @param type 源类型；曲柄 32 RPM、创造马达 16 RPM
     */
    private fun driven(gear: GearNetwork.Node, type: GearType = GearType.CRANK): GearNetwork.Node =
        GearNetwork.Node(gear.x, gear.y, gear.z, type, gear.axis)

    @Test
    fun `没有动力源的单个齿轮不转`() {
        // 旧口径给无源分量留了"字典序最小者按基准转速"的兜底，导致放下一个没接动力的
        // 齿轮它也会自己转 —— 玩家以为插件坏了。现在没有有效动力源就是 0 RPM。
        val a = node(0, 0)
        val result = network.solve(listOf(a))

        assertEquals(0.0, result.speed(a).rpm, 1e-9, "没有动力源就必须停着")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `曲柄驱动单个齿轮 按曲柄转速转`() {
        val a = node(0, 0)
        val result = network.solve(listOf(a, driven(a)))

        assertEquals(32.0, result.speed(a).rpm, 1e-9)
        assertFalse(result.speed(a).reversed, "曲柄共位 +1，不该翻转方向")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `两个小齿轮正交相邻 转速相同且后者反向`() {
        val a = node(0, 0)
        val b = node(1, 0)
        val result = network.solve(listOf(a, b, driven(a)))

        assertEquals(32.0, result.speed(a).rpm, 1e-9)
        assertFalse(result.speed(a).reversed)
        assertEquals(32.0, result.speed(b).rpm, 1e-9)
        assertTrue(result.speed(b).reversed, "外啮合每走一条边必须翻转一次方向")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `小齿轮与大齿轮斜向相邻 大齿轮转速减半且反向`() {
        // Create 里大小齿轮只能斜向咬合（正交并排会互相穿插，PlacementRules 已拦住）。
        // 小齿轮 radius 1、大齿轮 radius 2 → 32 RPM × (1/2) = 16 RPM。
        val small = node(0, 0)
        val large = node(1, 1, GearType.LARGE)
        val result = network.solve(listOf(small, large, driven(small)))

        assertEquals(16.0, result.speed(large).rpm, 1e-9)
        assertTrue(result.speed(large).reversed)
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `大小齿轮正交相邻 不建立啮合边`() {
        // 这种摆法在 Create 里放不下来，求解器也不能替它编出一条传动边：
        // 大齿轮与动力源之间没有边，所以它是 0 RPM。
        // （旧口径会给它一个"自身基准转速"，反而把"边没连上"这个真问题盖住了。）
        val small = node(0, 0)
        val large = node(1, 0, GearType.LARGE)
        val result = network.solve(listOf(small, large, driven(small)))

        assertEquals(32.0, result.speed(small).rpm, 1e-9)
        assertEquals(0.0, result.speed(large).rpm, 1e-9, "没有啮合边就必须带不动")
        assertFalse(result.speed(large).reversed, "没有边，谈不上翻转")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `三连小齿轮 方向逐级交替`() {
        val a = node(0, 0)
        val b = node(1, 0)
        val c = node(2, 0)
        val result = network.solve(listOf(a, b, c, driven(a)))

        assertFalse(result.speed(a).reversed)
        assertTrue(result.speed(b).reversed)
        assertFalse(result.speed(c).reversed, "走两条边翻两次，等于不翻")
        listOf(a, b, c).forEach { assertEquals(32.0, result.speed(it).rpm, 1e-9) }
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `小齿轮沿自转轴堆叠 视为同轴直连 转速不变不反向`() {
        // Create 的 CogWheelBlock 沿自己的 axis 恒有轴（hasShaftTowards），
        // 所以轴向相邻 = 轴对轴对接，不是啮合：不翻转、不调速。
        val lower = node(0, 0)
        val upper = node(0, 0, y = 1)
        val result = network.solve(listOf(lower, upper, driven(lower)))

        assertEquals(32.0, result.speed(upper).rpm, 1e-9)
        assertFalse(result.speed(upper).reversed, "同轴直连不翻转方向")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `齿轮箱把动力传到垂直面上的传动杆`() {
        // 齿轮箱 axis=Y：四根半轴在 E/W/S/N 四个**垂直于自转轴**的面（Create GearboxBlock
        // `hasShaftTowards = face.axis != AXIS`）。East 面放一根 axis=X 的传动杆 → 轴对轴 +1。
        val gearbox = node(0, 0, GearType.GEARBOX)
        val shaftEast = node(1, 0, GearType.SHAFT, axis = GearAxis.X)
        val result = network.solve(listOf(gearbox, shaftEast, driven(gearbox)))

        assertEquals(32.0, result.speed(shaftEast).rpm, 1e-9)
        assertFalse(result.speed(shaftEast).reversed, "轴对轴对接同向，不翻转")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `齿轮箱沿自转轴方向没有半轴 不连同轴传动杆`() {
        // 齿轮箱 axis=Y 的顶/底（±Y）没有半轴；正上方一根 axis=Y 的同轴传动杆不能连上，
        // 否则就是"在没有传动杆的那一面带动其它传动杆"。
        //
        // 动力从 East 面的传动杆进（轴对轴 +1）。注意不能把曲柄放在齿轮箱同格驱动：
        // 曲柄本身沿 Y 轴，会直接经规则 1 连到顶上的同轴传动杆，掩盖真正要测的边。
        val gearbox = node(0, 0, GearType.GEARBOX)
        val shaftEast = node(1, 0, GearType.SHAFT, axis = GearAxis.X)
        val source = node(2, 0, GearType.SHAFT, axis = GearAxis.X)
        val crank = GearNetwork.Node(2, 0, 0, GearType.CRANK, GearAxis.X)
        val shaftAbove = node(0, 0, GearType.SHAFT, y = 1, axis = GearAxis.Y)
        val result = network.solve(listOf(gearbox, shaftEast, source, crank, shaftAbove))

        assertEquals(32.0, result.speed(source).rpm, 1e-9, "曲柄同轴带动 East 传动杆")
        assertEquals(32.0, result.speed(shaftEast).rpm, 1e-9, "East 传动杆轴对轴带动齿轮箱侧")
        assertEquals(0.0, result.speed(shaftAbove).rpm, 1e-9, "齿轮箱顶/底面没有半轴，不连向上的传动杆")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `齿轮箱不与共面小齿轮啮合`() {
        // Create 的 GearboxBlock 不是 ICogWheel（靠锥齿轮换向，不参与齿面滚动约束）：
        // 共面（axis=Y）小齿轮放在正 East 不与齿轮箱咬合。
        val gearbox = node(0, 0, GearType.GEARBOX)
        val small = node(1, 0, GearType.SMALL, axis = GearAxis.Y)
        val result = network.solve(listOf(gearbox, small, driven(gearbox)))

        assertEquals(0.0, result.speed(small).rpm, 1e-9, "齿轮箱不与共面小齿轮啮合")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `传动杆不参与啮合传播`() {
        val a = node(0, 0)
        val b = node(1, 0)
        val shaft = node(2, 0, GearType.SHAFT)
        val far = node(3, 0)
        val result = network.solve(listOf(a, b, shaft, far, driven(a)))

        assertTrue(result.speed(b).reversed)
        // 传动杆与齿轮正交相邻：没有啮合边，也不与曲柄同轴 → 带不动，停着。
        // 旧口径会按"自身基准转速"给它一个值，看上去像接上了，实际是假的。
        assertEquals(0.0, result.speed(shaft).rpm, 1e-9)
        // 传动杆另一侧的齿轮同理：不建立啮合边，方向更谈不上被翻
        assertEquals(0.0, result.speed(far).rpm, 1e-9)
        assertFalse(result.speed(far).reversed, "传动杆不建立啮合边，方向不能被它翻过去")
        assertTrue(network.conflicts().isEmpty())

        // 三角形把缺角换成传动杆就不再是传动环，必须没有冲突；
        // 若传动杆被当成啮合边，这里会立刻出现方向矛盾。
        val p = node(0, 10)
        val q = node(1, 10, GearType.SHAFT)
        val t = node(1, 11)
        network.solve(listOf(p, q, t))
        assertTrue(network.conflicts().isEmpty(), "传动杆不参与啮合，不能构成传动环")
    }

    @Test
    fun `传动杆只做同轴直连 转速与方向原样传下去`() {
        // 小齿轮(0,0,0) --斜向啮合--> 大齿轮(1,0,1) --同轴--> 传动杆(1,1,1) --同轴--> 小齿轮(1,2,1)
        val small = node(0, 0)
        val large = node(1, 1, GearType.LARGE)
        val shaft = node(1, 1, GearType.SHAFT, y = 1)
        val above = node(1, 1, y = 2)
        val result = network.solve(listOf(small, large, shaft, above, driven(small)))

        // 大齿轮：32 × (1/2) = 16，方向翻转一次
        assertEquals(16.0, result.speed(large).rpm, 1e-9)
        assertTrue(result.speed(large).reversed)
        // 传动杆与大齿轮同轴：转速与方向都不变
        assertEquals(16.0, result.speed(shaft).rpm, 1e-9)
        assertTrue(result.speed(shaft).reversed, "同轴直连不翻转，方向应继承大齿轮")
        // 传动杆上面那颗小齿轮同样只是同轴直连
        assertEquals(16.0, result.speed(above).rpm, 1e-9)
        assertTrue(result.speed(above).reversed)
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `不连通的分量各自独立求解`() {
        val a = node(0, 0)
        val b = node(1, 0)
        // 第二段：两个大齿轮斜向咬合，且自转轴互相垂直（Create 的大-大耦合方式）
        val c = node(10, 0, GearType.LARGE)
        val d = node(11, 0, GearType.LARGE, y = 1, axis = GearAxis.X)
        // 既不同轴也不啮合的一颗：独自成分量 —— 没有动力源，所以是 0
        val lonely = node(5, 5, GearType.GEARBOX)
        val result = network.solve(listOf(a, b, c, d, lonely, driven(a), driven(c)))

        assertFalse(result.speed(a).reversed)
        assertTrue(result.speed(b).reversed)
        assertEquals(32.0, result.speed(c).rpm, 1e-9, "曲柄 32 RPM，同轴 +1 传给大齿轮")
        assertFalse(result.speed(c).reversed)
        assertEquals(32.0, result.speed(d).rpm, 1e-9)
        assertFalse(result.speed(d).reversed, "两个偏移分量同号 → 大-大速度比 +1，不翻转")
        assertEquals(0.0, result.speed(lonely).rpm, 1e-9, "孤立的节点没有动力源，必须停着")
        assertFalse(result.speed(lonely).reversed, "孤立节点的结果不能被别处的分量影响")
        assertTrue(network.conflicts().isEmpty())
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `三个垂直轴大齿轮构成的环 记为冲突`() {
        // 注意：**同一平面（axis 全为 Y）的大小齿轮环不可能矛盾**。
        // 小→大是 -0.5、大→小是 -2（[GearKinematics.ratio] 是有向的），
        // 绕一圈半径比必然抵消回原值，方向也只翻转偶数次 —— 这样的环是自洽的，
        // 求解器报"无冲突"才是正确行为。
        //
        // 真正会矛盾的是 Create 的"垂直大齿轮"耦合（perpendicular large cogwheels）：
        //   p(0,0,0) axis Y；q(1,1,0) axis X；r(0,1,1) axis Z
        // 三对耦合的符号是 +1 / +1 / -1，绕一圈累计翻转**奇数**次，因此自相矛盾。
        val p = node(0, 0, GearType.LARGE)
        val q = node(1, 0, GearType.LARGE, y = 1, axis = GearAxis.X)
        val r = node(0, 1, GearType.LARGE, y = 1, axis = GearAxis.Z)

        // 先钉住那条符号相反的耦合：两条 +1 会把它盖住，只看 p 的结果发现不了
        assertEquals(
            -1.0,
            GearKinematics.ratio(
                q.type, q.axis, r.type, r.axis,
                Triple(r.x - q.x, r.y - q.y, r.z - q.z),
            ),
            "q→r 必须翻转方向，否则整圈就不再矛盾，这条用例也就失去意义",
        )

        val crank = driven(p)
        val result = network.solve(listOf(p, q, r, crank))

        // 保留先到达的结果：p 是字典序最小的源，两条 +1 耦合把它的转速原样传下去
        assertEquals(32.0, result.speed(p).rpm, 1e-9)
        assertFalse(result.speed(p).reversed)
        assertEquals(32.0, result.speed(q).rpm, 1e-9)
        assertFalse(result.speed(q).reversed, "p→q 是 +1 耦合，方向不该翻")
        assertEquals(32.0, result.speed(r).rpm, 1e-9)
        assertFalse(result.speed(r).reversed, "p→r 是 +1 耦合，方向不该翻")

        // 三条边里有一条把方向翻回来，整圈自相矛盾 → 整个连通分量一起记为冲突。
        // 注意是**整段**（含源 p），不是只有被撞上的 q、r：
        // 环互锁在机械上卡死的是整条链，只暂停两颗会让玩家看到"其余齿轮还在转"的矛盾画面。
        // 动力源曲柄与 p 共位同轴，属于同一个连通分量，所以也在冲突集合里（整段停，源也停）
        assertEquals(
            setOf(p, q, r, crank),
            network.conflicts(),
            "翻奇数次的环必须整段报冲突，沉默会让玩家以为卡死是别的原因",
        )
    }

    @Test
    fun `冲突时整个连通分量一起暂停`() {
        // 一个 4 节点环，绕一圈的速度比是 +1 × +1 × -1 × +1 = -1 → 自相矛盾。
        //   a(0,0,0) axis X  -同轴直连->  b(1,0,0) axis X  -同轴直连->  c(2,0,0) axis X
        //   c --垂直大齿轮耦合(-1)--> d(1,0,1) axis Z --垂直大齿轮耦合(+1)--> a
        // 冲突时必须把**整条链**都记为冲突：机械上环互锁卡死的是整段，只暂停被撞上的
        // 那一两颗、其余继续转，玩家看到的仍然是"有的转有的不转"的矛盾画面。
        val a = node(0, 0, GearType.LARGE, axis = GearAxis.X)
        val b = node(1, 0, GearType.LARGE, axis = GearAxis.X)
        val c = node(2, 0, GearType.LARGE, axis = GearAxis.X)
        val d = node(1, 1, GearType.LARGE, axis = GearAxis.Z)
        val crank = driven(a)
        val result = network.solveDetailed(listOf(a, b, c, d, crank))

        // 先钉住那条符号相反的耦合，否则整圈不再矛盾，这条用例就失去意义
        assertEquals(
            -1.0,
            GearKinematics.ratio(c.type, c.axis, d.type, d.axis, Triple(d.x - c.x, d.y - c.y, d.z - c.z)),
        )
        assertEquals(
            1.0,
            GearKinematics.ratio(d.type, d.axis, a.type, a.axis, Triple(a.x - d.x, a.y - d.y, a.z - d.z)),
        )

        // 曲柄与 a 共位同轴，是同一分量的源：整段暂停时源也在里面
        assertEquals(
            setOf(a, b, c, d, crank),
            result.conflicts,
            "环互锁必须整段暂停，不能只停被撞上的那几颗",
        )
        listOf(a, b, c, d).forEach { assertEquals(32.0, result.speeds.getValue(it).rpm, 1e-9) }
    }

    @Test
    fun `跨分桶边界的两颗齿轮仍然建立啮合边`() {
        // buildAdjacency 用 (x/3, y/3, z/3) 分桶筛候选对，这里刻意让两颗啮合件落在**不同的桶**里：
        //   小齿轮 (2,0,0) → 桶 (0,0,0)；小齿轮 (3,0,0) → 桶 (1,0,0)
        //   大齿轮 (2,0,0) axis Y 与 大齿轮 (3,1,0) axis X → 桶 (0,0,0) 与 (1,0,0)
        // 分桶写错（例如只比同桶）会让这些边静默消失，表现为"齿轮挨着却不转"。
        val near = node(2, 0)
        val far = node(3, 0)
        val straight = network.solve(listOf(near, far, driven(near)))
        assertTrue(straight.speed(far).reversed, "跨桶的正交相邻小齿轮必须仍然啮合")

        val left = node(2, 0, GearType.LARGE)
        val right = node(3, 0, GearType.LARGE, y = 1, axis = GearAxis.X)
        val diagonal = network.solve(listOf(left, right, driven(left)))
        assertFalse(
            diagonal.speed(right).reversed,
            "跨桶的两个大齿轮斜向耦合必须仍然成立（两个偏移分量同号 → +1）",
        )
    }

    @Test
    fun `四个小齿轮围成方阵 方向自洽 不误报冲突`() {
        val a = node(0, 0)
        val b = node(1, 0)
        val c = node(1, 1)
        val d = node(0, 1)
        val result = network.solve(listOf(a, b, c, d, driven(a)))

        assertFalse(result.speed(a).reversed)
        assertTrue(result.speed(b).reversed)
        assertTrue(result.speed(d).reversed)
        assertFalse(result.speed(c).reversed, "绕四圈翻四次，回到原方向")
        assertTrue(network.conflicts().isEmpty(), "偶数环必须自洽，误报会让玩家以为齿轮卡死")
    }

    @Test
    fun `输入顺序不同 求解结果完全一致`() {
        // 同一套齿轮（含一个自相矛盾的三角环），按不同顺序喂进去，逐节点比对 rpm 与方向
        val p = node(0, 0, GearType.LARGE)
        val q = node(1, 0, GearType.LARGE, y = 1, axis = GearAxis.X)
        val r = node(0, 1, GearType.LARGE, y = 1, axis = GearAxis.Z)
        val crank = driven(p)
        val nodes = listOf(p, q, r, crank)

        val first = GearNetwork().solveDetailed(nodes)
        // 每个排列都必须是**同一组节点**（含曲柄）：漏掉曲柄就成了"无源网络"，比的是两道不同的题
        for (permutation in listOf(nodes.reversed(), listOf(q, crank, p, r), listOf(r, q, p, crank))) {
            val other = GearNetwork().solveDetailed(permutation)
            assertEquals(first.speeds, other.speeds, "顺序=$permutation 的求解结果与原始顺序不一致")
            assertEquals(first.conflicts, other.conflicts, "顺序=$permutation 的冲突集合与原始顺序不一致")
        }

        // 顺带钉一个具体值，避免"两边都算错但错得一样"让上面的断言空转
        assertEquals(32.0, first.speeds.getValue(p).rpm, 1e-9)
        // 冲突集合是整条连通链（含 p 与曲柄源），见 `三个垂直轴大齿轮构成的环 记为冲突`
        assertEquals(setOf(p, q, r, crank), first.conflicts)
    }

    @Test
    fun `空输入返回空 map 并清空上一次的冲突`() {
        val p = node(0, 0, GearType.LARGE)
        val q = node(1, 0, GearType.LARGE, y = 1, axis = GearAxis.X)
        val r = node(0, 1, GearType.LARGE, y = 1, axis = GearAxis.Z)
        network.solve(listOf(p, q, r, driven(p)))
        assertTrue(network.conflicts().isNotEmpty())

        val result = network.solve(emptyList())
        assertTrue(result.isEmpty())
        assertTrue(network.conflicts().isEmpty(), "conflicts 只反映上一次 solve 的结果")
    }

    // ------------------------------------------------------------ 齿轮箱端口符号（来源面相关）

    /**
     * 从 WEST 面进动力：对面那根半轴必须反向。
     *
     * 旧实现把四根半轴都按 +1 处理，于是动力从 WEST 进时四根半轴的绝对转向全部错；
     * 权威口径见 [GearDirection]（Create `getAxisModifier` / `GearboxVisual.getSpeed`）。
     */
    @Test
    fun `齿轮箱 动力从 WEST 进 时对面半轴反向`() {
        // 齿轮箱 axis = Y 放在原点；传动杆沿 X 铺在它两侧，源在 WEST 侧远端。
        val gearbox = node(0, 0, GearType.GEARBOX)
        val shaftWest = node(-1, 0, GearType.SHAFT, axis = GearAxis.X)
        val source = node(-2, 0, GearType.SHAFT, axis = GearAxis.X)
        val crank = GearNetwork.Node(-2, 0, 0, GearType.CRANK, GearAxis.X)
        val shaftEast = node(1, 0, GearType.SHAFT, axis = GearAxis.X)

        val result = network.solve(listOf(gearbox, shaftWest, source, crank, shaftEast))

        assertEquals(32.0, result.speed(source).rpm, 1e-9, "曲柄同轴带动 WEST 侧传动杆")
        assertEquals(32.0, result.speed(shaftWest).rpm, 1e-9, "WEST 传动杆轴对轴带动齿轮箱")
        // 来源面 = WEST ⇒ 取反类 ⇒ EAST 端口 −1、WEST 端口 +1
        assertFalse(result.speed(shaftWest).reversed, "WEST 端口与来源面同向，不翻转")
        assertTrue(result.speed(shaftEast).reversed, "EAST 端口与 WEST 来源面反向，必须翻转")
        assertEquals(32.0, result.speed(shaftEast).rpm, 1e-9, "齿轮箱只换向、不改速")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `齿轮箱 动力从 EAST 进 时对面半轴反向`() {
        val gearbox = node(0, 0, GearType.GEARBOX)
        val shaftEast = node(1, 0, GearType.SHAFT, axis = GearAxis.X)
        val source = node(2, 0, GearType.SHAFT, axis = GearAxis.X)
        val crank = GearNetwork.Node(2, 0, 0, GearType.CRANK, GearAxis.X)
        val shaftWest = node(-1, 0, GearType.SHAFT, axis = GearAxis.X)

        val result = network.solve(listOf(gearbox, shaftEast, source, crank, shaftWest))

        assertFalse(result.speed(shaftEast).reversed, "EAST 端口与 EAST 来源面同向")
        assertTrue(result.speed(shaftWest).reversed, "WEST 端口必须反向")
        assertTrue(network.conflicts().isEmpty())
    }

    /**
     * 竖十字形态（AXIS = X）：四根半轴里有两根在 UP / DOWN。
     *
     * 这一条是"竖型半轴支持"在**传动网**里的证据 —— 不是只换了模型。
     */
    @Test
    fun `竖十字齿轮箱 半轴覆盖 UP 与 DOWN`() {
        // AXIS = X ⇒ 端口是 UP / DOWN / SOUTH / NORTH
        val gearbox = node(0, 0, GearType.GEARBOX, axis = GearAxis.X)
        val shaftSouth = node(0, 1, GearType.SHAFT, axis = GearAxis.Z)
        val source = node(0, 2, GearType.SHAFT, axis = GearAxis.Z)
        val crank = GearNetwork.Node(0, 0, 2, GearType.CRANK, GearAxis.Z)
        val shaftUp = node(0, 0, GearType.SHAFT, y = 1, axis = GearAxis.Y)
        val shaftDown = node(0, 0, GearType.SHAFT, y = -1, axis = GearAxis.Y)

        val result = network.solve(listOf(gearbox, shaftSouth, source, crank, shaftUp, shaftDown))

        assertEquals(32.0, result.speed(source).rpm, 1e-9, "曲柄同轴带动 SOUTH 传动杆")
        assertEquals(32.0, result.speed(shaftUp).rpm, 1e-9, "UP 是 AXIS=X 齿轮箱的半轴端口")
        assertEquals(32.0, result.speed(shaftDown).rpm, 1e-9, "DOWN 是 AXIS=X 齿轮箱的半轴端口")
        // 来源面 = SOUTH ⇒ 取反类 ⇒ UP 端口取 −1、DOWN 端口取 +1
        assertTrue(result.speed(shaftUp).reversed, "UP 端口相对 SOUTH 来源面反向")
        assertFalse(result.speed(shaftDown).reversed, "DOWN 端口相对 SOUTH 来源面同向")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `竖十字齿轮箱 沿自转轴 X 方向没有半轴`() {
        // AXIS = X 时 ±X 两面没有半轴（Create `hasShaftTowards = face.getAxis() != AXIS`），
        // 竖十字齿轮箱不能"沿自己躺着的轴"带动同轴传动杆。
        val gearbox = node(0, 0, GearType.GEARBOX, axis = GearAxis.X)
        val shaftSouth = node(0, 1, GearType.SHAFT, axis = GearAxis.Z)
        val source = node(0, 2, GearType.SHAFT, axis = GearAxis.Z)
        val crank = GearNetwork.Node(0, 0, 2, GearType.CRANK, GearAxis.Z)
        val shaftAlongAxis = node(1, 0, GearType.SHAFT, axis = GearAxis.X)

        val result = network.solve(listOf(gearbox, shaftSouth, source, crank, shaftAlongAxis))

        assertEquals(0.0, result.speed(shaftAlongAxis).rpm, 1e-9, "AXIS=X 的齿轮箱在 ±X 没有半轴")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `齿轮箱来源面被交出来 供渲染层按面取符号`() {
        // 渲染侧（半轴角度）与网络侧必须用同一份来源面，否则两处符号会各算一套。
        val gearbox = node(0, 0, GearType.GEARBOX)
        val shaftWest = node(-1, 0, GearType.SHAFT, axis = GearAxis.X)
        val source = node(-2, 0, GearType.SHAFT, axis = GearAxis.X)
        val crank = GearNetwork.Node(-2, 0, 0, GearType.CRANK, GearAxis.X)

        val result = network.solveDetailed(listOf(gearbox, shaftWest, source, crank))

        assertEquals(
            Triple(-1, 0, 0), result.gearboxSourceFaces[gearbox],
            "来源面应是**从齿轮箱指向上游邻居**的方向（WEST 侧邻居 ⇒ −X）",
        )
    }

    @Test
    fun `无源齿轮箱不交出虚假的来源面`() {
        // 整段没有动力源时转速为 0，谈不上"动力从哪面进"，不能凭空给一个来源面。
        val gearbox = node(0, 0, GearType.GEARBOX)
        val shaftEast = node(1, 0, GearType.SHAFT, axis = GearAxis.X)

        val result = network.solveDetailed(listOf(gearbox, shaftEast))

        assertEquals(0.0, result.speeds.speed(gearbox).rpm, 1e-9)
        assertTrue(result.gearboxSourceFaces.isEmpty(), "无源分量不应记录来源面")
    }
}

/**
 * 啮合关系判定的单元测试：逐条对标 Create 的
 * `RotationPropagator.getRotationSpeedModifier`。
 *
 * 锁定的**为什么**：哪些相对位置能传动、传动比多少、要不要翻方向，
 * 这三件事只有这一个权威。规则错一条，玩家照 Create 搭的机械就不转或反向；
 * 规则松一条（把不该连的连上），会出现"看着没咬合却在传动"的诡异现象。
 *
 * @author linmumua
 */
class GearKinematicsRatioTest {

    private fun ratio(
        a: GearType,
        aAxis: GearAxis,
        b: GearType,
        bAxis: GearAxis,
        offset: Triple<Int, Int, Int>,
    ) = GearKinematics.ratio(a, aAxis, b, bAxis, offset)

    @Test
    fun `同轴直线对接 速度比为正一`() {
        // 沿自己轴向相邻 = 轴对轴对接，不是啮合：不翻转、不调速
        assertEquals(1.0, ratio(GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(0, 1, 0)))
        assertEquals(1.0, ratio(GearType.LARGE, GearAxis.X, GearType.LARGE, GearAxis.X, Triple(-1, 0, 0)))
        // 轴向不同就是不同轴，这条规则不适用
        assertEquals(0.0, ratio(GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.X, Triple(0, 1, 0)))
        // 隔了两格不算相邻
        assertEquals(0.0, ratio(GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(0, 2, 0)))
    }

    @Test
    fun `大齿轮与大齿轮 两轴不同且斜向 速度比为正负一`() {
        // Create 的大-大耦合：轴互相垂直，offset 落在两轴张成的平面内且斜向
        assertEquals(
            1.0,
            ratio(GearType.LARGE, GearAxis.Y, GearType.LARGE, GearAxis.X, Triple(1, 1, 0)),
            "两个偏移分量同号 → 正一",
        )
        assertEquals(
            -1.0,
            ratio(GearType.LARGE, GearAxis.Y, GearType.LARGE, GearAxis.X, Triple(1, -1, 0)),
            "符号相反 → 负一（这正是 Create 用 xor 判定的那一处）",
        )
        assertEquals(
            0.0,
            ratio(GearType.LARGE, GearAxis.Y, GearType.LARGE, GearAxis.X, Triple(1, 1, 1)),
            "第三轴分量不为 0，不在这两个轴张成的平面里",
        )
        assertEquals(
            0.0,
            ratio(GearType.LARGE, GearAxis.Y, GearType.LARGE, GearAxis.Y, Triple(1, 0, 1)),
            "同轴的两个大齿轮正交并排会穿插，不能啮合",
        )
    }

    @Test
    fun `隔两格的大齿轮不建立啮合边`() {
        // [ratio] 的调用方传的是**任意坐标差**，不是单位向量。规则 2 原先只检查
        // "两个轴分量非 0、第三轴为 0"，于是 (2,1,0) 这种隔两格的偏移也被当成 ±1 咬合：
        // 两颗根本咬不到的大齿轮凭空连进同一条传动链，玩家看到"没咬合却在传动"。
        // 任何啮合关系最远只有斜向 2 格，更远的偏移必须直接判定为不啮合。
        assertEquals(
            0.0,
            ratio(GearType.LARGE, GearAxis.Y, GearType.LARGE, GearAxis.X, Triple(2, 1, 0)),
            "Manhattan 3 的偏移不可能是啮合关系",
        )
        assertEquals(
            0.0,
            ratio(GearType.LARGE, GearAxis.Y, GearType.LARGE, GearAxis.X, Triple(2, 2, 0)),
            "斜向隔两格同样不是咬合",
        )
        // 对照：恰好斜向一格才应该连边，避免上面的收紧把正常摆法也一起挡掉
        assertEquals(
            1.0,
            ratio(GearType.LARGE, GearAxis.Y, GearType.LARGE, GearAxis.X, Triple(1, 1, 0)),
            "斜向一格仍必须啮合",
        )
    }

    @Test
    fun `大带小斜向 负二 小带大斜向 负零点五`() {
        // 同轴、offset 落在垂直于该轴的平面内且两个分量都是 ±1
        assertEquals(
            -2.0,
            ratio(GearType.LARGE, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(1, 0, 1)),
            "大带小：半径 2 → 1，从动轮快一倍",
        )
        assertEquals(
            -0.5,
            ratio(GearType.SMALL, GearAxis.Y, GearType.LARGE, GearAxis.Y, Triple(1, 0, 1)),
            "小带大：半径 1 → 2，从动轮慢一半",
        )
        assertEquals(
            0.0,
            ratio(GearType.SMALL, GearAxis.Y, GearType.LARGE, GearAxis.Y, Triple(1, 0, 0)),
            "正交并排的大小齿轮会互相穿插，Create 里放不下来，不能建立传动",
        )
        assertEquals(
            0.0,
            ratio(GearType.SMALL, GearAxis.Y, GearType.LARGE, GearAxis.X, Triple(1, 0, 1)),
            "轴不同谈不上同一对啮合点",
        )
    }

    @Test
    fun `小齿轮之间 只认同轴正交相邻 且必然反转`() {
        assertEquals(
            -1.0,
            ratio(GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(1, 0, 0)),
            "同轴正交相邻 = 外啮合，翻一次方向",
        )
        assertEquals(
            0.0,
            ratio(GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(1, 0, 1)),
            "小齿轮斜向相邻（Manhattan 2）不啮合",
        )
        assertEquals(
            0.0,
            ratio(GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.X, Triple(1, 0, 0)),
            "轴不同的小齿轮不啮合",
        )
        // 沿轴相邻的那一步由"同轴直线对接"接住（+1）；规则 4 的 0 只对间隔 >1 生效
        assertEquals(
            1.0,
            ratio(GearType.SMALL, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(0, 1, 0)),
            "沿自转轴相邻是同轴直连，不是啮合",
        )
    }

    @Test
    fun `传动杆只参与同轴直连 不参与啮合`() {
        assertEquals(
            1.0,
            ratio(GearType.SHAFT, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(0, 1, 0)),
            "传动杆沿自己的轴对接要能传动，且不翻转",
        )
        assertEquals(
            0.0,
            ratio(GearType.SMALL, GearAxis.Y, GearType.SHAFT, GearAxis.Y, Triple(1, 0, 0)),
            "传动杆没有盘面，不能与齿轮啮合",
        )
        assertEquals(
            0.0,
            ratio(GearType.SHAFT, GearAxis.Y, GearType.SHAFT, GearAxis.Y, Triple(1, 0, 0)),
            "两根平行的传动杆不咬合",
        )
    }

    @Test
    fun `齿轮箱按 4 面垂直对接处理`() {
        // 齿轮箱 axis=Y：半轴在 E/W/N/S（垂直于 Y 的 ±X/±Z 面），沿 ±Y 没有轴。
        // East 面（+X）对一根 axis=X 的传动杆 → +1。
        assertEquals(
            1.0,
            ratio(GearType.GEARBOX, GearAxis.Y, GearType.SHAFT, GearAxis.X, Triple(1, 0, 0)),
            "齿轮箱 East 面与沿 X 的传动杆轴对轴 +1",
        )
        // 沿自转轴（+Y 顶面）没有半轴 → 不连。
        assertEquals(
            0.0,
            ratio(GearType.GEARBOX, GearAxis.Y, GearType.SHAFT, GearAxis.Y, Triple(0, 1, 0)),
            "齿轮箱沿自转轴方向没有轴，不连同轴件",
        )
        // 共面小齿轮（axis=Y）在正 East 不与齿轮箱啮合（GearboxBlock 不是 ICogWheel）→ 0。
        assertEquals(
            0.0,
            ratio(GearType.GEARBOX, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(1, 0, 0)),
            "齿轮箱不与共面小齿轮啮合",
        )
        // 斜向（Manhattan 2）不连边。
        assertEquals(
            0.0,
            ratio(GearType.LARGE, GearAxis.Y, GearType.GEARBOX, GearAxis.Y, Triple(1, 0, 1)),
            "齿轮箱不参与大-小斜向啮合",
        )
        // 两个同轴齿轮箱在垂直面上相邻 → +1。
        assertEquals(
            1.0,
            ratio(GearType.GEARBOX, GearAxis.Y, GearType.GEARBOX, GearAxis.Y, Triple(1, 0, 0)),
            "相邻齿轮箱在垂直面上轴对轴 +1",
        )
    }
}
