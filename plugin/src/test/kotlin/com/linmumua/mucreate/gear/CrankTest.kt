package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 手摇曲柄（[GearType.CRANK]）作为第一个动力源的回归测试。
 *
 * 锁定的**为什么**：
 * - 曲柄是**输入**：它自己产生转速，所以求解时必须由它当连通分量的源。
 *   若仍按字典序选源，把曲柄接在链条中间时，手摇输入的 32 RPM 会被算成
 *   "链条另一端那颗齿轮带过来的"，玩家摇曲柄看到的转速来源完全错位；
 * - 曲柄**没有盘面**（[GearType.meshes] = false）：它只有一条沿自转轴伸出的轴，
 *   所以只能做同轴 `+1` 传递，不能与任何齿轮/齿轮箱咬合。一旦让它参与啮合，
 *   相邻齿轮会按半径比反过来改写手摇输入的转速 —— 那是虚构的物理；
 * - 曲柄**占满一格**：它自己不必当"齿轮"看待（不触发大齿轮并排限制），
 *   但旁边的齿轮仍要按大齿轮规则正常校验，否则大齿轮盘面会和它互相穿插。
 *
 * @author linmumua
 */
class CrankTest {

    private val network = GearNetwork()

    // ------------------------------------------------------------- 类型口径

    @Test
    fun `曲柄的类型参数与小齿轮同尺寸`() {
        // radius / baseRpm 取小齿轮口径：曲柄摇一圈带动的转速就是小齿轮基准转速，
        // 同尺寸也让「曲柄 + 小齿轮」能在同一层高度并排
        assertEquals("hand_crank", GearType.CRANK.id, "CE 家具 id 是 create:hand_crank")
        assertEquals("create_hand_crank", GearType.CRANK.modelId)
        assertEquals(GearType.SMALL.radius, GearType.CRANK.radius, 1e-9)
        assertEquals(GearType.SMALL.baseRpm, GearType.CRANK.baseRpm, 1e-9)
        assertEquals(32.0, GearType.CRANK.baseRpm, 1e-9)
    }

    @Test
    fun `曲柄不参与啮合 但被识别为动力源`() {
        // 不啮合：没有盘面（与传动杆同口径）
        assertFalse(GearType.CRANK.meshes, "曲柄没有齿圈，不能参与啮合")
        // 是源：求解时要优先当分量源
        assertTrue(GearType.CRANK.isSource, "曲柄是动力源，必须优先成为分量源")
        // 其它件都不能被误判成源，否则源选择的优先级会变成随机的
        assertFalse(GearType.SMALL.isSource)
        assertFalse(GearType.LARGE.isSource)
        assertFalse(GearType.SHAFT.isSource)
        assertFalse(GearType.GEARBOX.isSource)
    }

    @Test
    fun `曲柄能被 CE 物品 id 与模型 id 反查`() {
        // 放置链路是「CE 物品/家具 id → GearType」，反查漏了曲柄就永远放不下来
        assertEquals(GearType.CRANK, GearType.byId("hand_crank"))
        assertEquals(GearType.CRANK, GearType.byModelId("create_hand_crank"))
    }

    // ------------------------------------------------------------- 源选择

    @Test
    fun `曲柄作为连通分量的源 即使坐标不是字典序最小`() {
        // 布局（全部立式 axis = Y，坐标写作 x/y/z）：
        //   曲柄 (5,5,5) --同轴 +1--> 小齿轮 (5,6,5) --外啮合 -1--> 小齿轮 (4,6,5)
        // 字典序最小的节点是 (4,6,5) 那颗小齿轮。若仍按字典序选源，
        // 方向会整体反过来（源自己恒为"正转"），曲柄就成了被带动的从动件。
        val crank = node(5, 5, GearType.CRANK, y = 5)
        val above = node(5, 5, y = 6)
        val left = node(4, 5, y = 6)

        val result = network.solve(listOf(crank, above, left))

        assertEquals(32.0, result.speed(crank).rpm, 1e-9)
        assertFalse(
            result.speed(crank).reversed,
            "曲柄是手摇输入，必须正转；这里若为 true 说明源仍是字典序最小的那颗齿轮",
        )
        // 曲柄 --同轴 +1--> 上方小齿轮：转速与方向都不变
        assertEquals(32.0, result.speed(above).rpm, 1e-9)
        assertFalse(result.speed(above).reversed, "同轴直连不翻转方向")
        // 上方小齿轮 --外啮合 -1--> 左侧小齿轮：翻转一次
        assertEquals(32.0, result.speed(left).rpm, 1e-9)
        assertTrue(result.speed(left).reversed, "从曲柄算起只走了一条啮合边，必须翻转")
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `分量里没有曲柄时 无动力不转`() {
        // 反向保护：曲柄优先的逻辑不能顺手把"没有动力源"也变成"按字典序挑一个源"。
        // 旧实现会挑字典序最小的节点当源并给它基准转速，那两个齿轮会自己转 ——
        // 玩家放下两个齿轮、没接任何动力，却看到它们在转，会以为插件坏了。
        val a = node(0, 0)
        val b = node(1, 0)
        val result = network.solve(listOf(b, a))

        assertEquals(0.0, result.speed(a).rpm, 1e-9)
        assertEquals(0.0, result.speed(b).rpm, 1e-9)
    }

    @Test
    fun `多个曲柄同分量时 取字典序最小的那个当源`() {
        // 两个曲柄沿轴串在一起：谁是源都不改变任何节点的数值（输入转速相同），
        // 但结果必须确定 —— 换个输入顺序也要算出同一份答案
        val first = node(0, 0, GearType.CRANK)
        val second = node(0, 0, GearType.CRANK, y = 1)
        val gear = node(0, 0, y = 2)

        val one = GearNetwork().solveDetailed(listOf(first, second, gear))
        val other = GearNetwork().solveDetailed(listOf(gear, second, first))

        assertEquals(one.speeds, other.speeds, "多曲柄分量的求解结果必须与输入顺序无关")
        assertFalse(one.speeds.getValue(first).reversed)
        assertFalse(one.speeds.getValue(second).reversed, "同轴直连不翻转")
        assertFalse(one.speeds.getValue(gear).reversed)
        listOf(first, second, gear).forEach {
            assertEquals(32.0, one.speeds.getValue(it).rpm, 1e-9)
        }
    }

    // ------------------------------------------------------------- 传动比

    @Test
    fun `曲柄与同轴传动件 传动比为正一`() {
        // 曲柄只有一条沿自转轴伸出的轴（Create 的 HandCrankBlock.hasShaftTowards
        // 只对背面为真），所以它唯一能传的形态就是"轴对轴"：+1、不翻转、不换速
        assertEquals(
            1.0,
            ratio(GearType.CRANK, GearAxis.Y, GearType.SHAFT, GearAxis.Y, Triple(0, 1, 0)),
            "曲柄带动同轴传动杆",
        )
        assertEquals(
            1.0,
            ratio(GearType.SHAFT, GearAxis.Y, GearType.CRANK, GearAxis.Y, Triple(0, -1, 0)),
            "同轴传动杆带到曲柄也是 +1（反方向同样成立）",
        )
        assertEquals(
            1.0,
            ratio(GearType.CRANK, GearAxis.X, GearType.SMALL, GearAxis.X, Triple(1, 0, 0)),
            "卧式曲柄带动同轴小齿轮",
        )
        assertEquals(
            1.0,
            ratio(GearType.CRANK, GearAxis.Y, GearType.CRANK, GearAxis.Y, Triple(0, 1, 0)),
            "两个曲柄串在一条轴上：相当于一根轴，仍是 +1",
        )
    }

    @Test
    fun `曲柄不与齿轮啮合`() {
        // 曲柄没有盘面，除"沿轴对接"以外的相对位置一律不建立传动边
        assertEquals(
            0.0,
            ratio(GearType.CRANK, GearAxis.Y, GearType.SMALL, GearAxis.Y, Triple(1, 0, 0)),
            "曲柄旁边的小齿轮不能被曲柄咬合（否则手摇输入会被半径比改写）",
        )
        assertEquals(
            0.0,
            ratio(GearType.SMALL, GearAxis.Y, GearType.CRANK, GearAxis.Y, Triple(1, 0, 0)),
            "反向同样不啮合",
        )
        assertEquals(
            0.0,
            ratio(GearType.CRANK, GearAxis.Y, GearType.LARGE, GearAxis.Y, Triple(1, 0, 1)),
            "斜向相邻的大齿轮也不与曲柄咬合",
        )
        assertEquals(
            0.0,
            ratio(GearType.CRANK, GearAxis.Y, GearType.GEARBOX, GearAxis.Y, Triple(1, 0, 0)),
            "齿轮箱是齿轮，曲柄不咬它",
        )
    }

    @Test
    fun `曲柄旁边的齿轮自成一分量 不带动力就不转`() {
        // 曲柄 (0,0,0) 与 小齿轮 (1,0,0) 正交相邻：曲柄不啮合 → 没有边 → 两个分量。
        // 齿轮那个分量没有动力源，所以是 0 RPM（旧口径会给它基准转速，
        // 那样"曲柄没接上齿轮"这个真问题会被假转速掩盖）。
        val crank = node(0, 0, GearType.CRANK)
        val small = node(1, 0)

        val result = network.solve(listOf(crank, small))

        assertEquals(32.0, result.speed(crank).rpm, 1e-9)
        assertFalse(result.speed(crank).reversed)
        assertEquals(0.0, result.speed(small).rpm, 1e-9, "没有边就没有动力")
        assertFalse(
            result.speed(small).reversed,
            "若这里为 true，说明曲柄被当成了会啮合的齿轮",
        )
        assertTrue(network.conflicts().isEmpty())
    }

    @Test
    fun `没被摇的曲柄不是动力源 整段不转`() {
        // active=false 表示曲柄不在"刚被摇过"的有效期内（见 gearNodes 里 CRANK 的 active 语义）。
        // 此时它既不出力，也不该让同轴链按某种兜底转速空转。
        val crank = GearNetwork.Node(0, 0, 0, GearType.CRANK, GearAxis.X, active = false)
        val shaft = node(1, 0, GearType.SHAFT, axis = GearAxis.X)

        val result = network.solve(listOf(crank, shaft))

        assertEquals(0.0, result.speed(crank).rpm, 1e-9)
        assertEquals(0.0, result.speed(shaft).rpm, 1e-9)
    }

    @Test
    fun `曲柄带动整条同轴链 转速逐级原样传递`() {
        // 卧式：曲柄 (0,0,0) → 传动杆 (1,0,0) → 小齿轮 (2,0,0)，轴全部沿 X。
        // 这条链上全是同轴 +1，任何一级被漏掉都会表现为"摇了曲柄但后面的齿轮不转"
        val crank = node(0, 0, GearType.CRANK, axis = GearAxis.X)
        val shaft = node(1, 0, GearType.SHAFT, axis = GearAxis.X)
        val gear = node(2, 0, axis = GearAxis.X)

        val result = network.solve(listOf(crank, shaft, gear))

        listOf(crank, shaft, gear).forEach {
            assertEquals(32.0, result.speed(it).rpm, 1e-9, "$it 的转速应保持 32")
            assertFalse(result.speed(it).reversed, "$it 的方向应保持正转")
        }
        assertTrue(network.conflicts().isEmpty())
    }

    // ------------------------------------------------------------- 手摇加速

    @Test
    fun `源转速可被覆盖 摇动时整条链一起加速`() {
        // 手摇曲柄的转速是运行时状态（玩家摇多快），不能写死在求解器里。
        // 这里验证 solveDetailed 的 sourceRpm 钩子：覆盖源转速后，
        // **整条链**都按同一倍率提升，而不是只有曲柄自己变快。
        val crank = node(0, 0, GearType.CRANK, axis = GearAxis.X)
        val shaft = node(1, 0, GearType.SHAFT, axis = GearAxis.X)
        val gear = node(2, 0, axis = GearAxis.X)

        val boosted = network.solveDetailed(listOf(crank, shaft, gear)) { n ->
            if (n.type.isSource) 64.0 else null
        }.speeds

        listOf(crank, shaft, gear).forEach {
            assertEquals(64.0, boosted.getValue(it).rpm, 1e-9, "$it 应跟随源转速提升到 64")
        }
    }

    @Test
    fun `不覆盖源转速时用基准值`() {
        // 钩子返回 null 必须回落到 type.baseRpm，否则曲柄停手后会卡在加速状态
        val crank = node(0, 0, GearType.CRANK, axis = GearAxis.X)
        val shaft = node(1, 0, GearType.SHAFT, axis = GearAxis.X)

        val plain = network.solveDetailed(listOf(crank, shaft)) { null }.speeds

        assertEquals(32.0, plain.getValue(crank).rpm, 1e-9)
        assertEquals(32.0, plain.getValue(shaft).rpm, 1e-9)
    }

    @Test
    fun `覆盖只对源生效 无源分量保持零`() {
        // 两个互不相连的分量：曲柄链被加速，另一条齿轮链没有动力源 → 0。
        // 若钩子被误用到所有节点，第二条链会被错误地"供电"。
        val crank = node(0, 0, GearType.CRANK, axis = GearAxis.X)
        val crankShaft = node(1, 0, GearType.SHAFT, axis = GearAxis.X)
        val lonely = node(10, 0, GearType.SMALL)

        val speeds = network.solveDetailed(listOf(crank, crankShaft, lonely)) { n ->
            if (n.type.isSource) 64.0 else null
        }.speeds

        assertEquals(64.0, speeds.getValue(crank).rpm, 1e-9)
        assertEquals(64.0, speeds.getValue(crankShaft).rpm, 1e-9)
        assertEquals(0.0, speeds.getValue(lonely).rpm, 1e-9, "无源分量不该有任何转速")
    }

    // ------------------------------------------------------------- 放置规则

    @Test
    fun `曲柄旁边放小齿轮 校验通过`() {
        // 曲柄与小齿轮同尺寸、都只占一个盘位，正交并排不会穿插
        val beside = validate(GearType.CRANK, at(1, 0, 0) to placed(GearType.SMALL))
        assertTrue(beside.allowed, "小齿轮正对曲柄必须允许：${beside.reason}")

        val reversed = validate(GearType.SMALL, at(1, 0, 0) to placed(GearType.CRANK))
        assertTrue(reversed.allowed, "从齿轮侧看曲柄同样允许：${reversed.reason}")
    }

    @Test
    fun `曲柄沿轴向对接 校验通过`() {
        // 沿自转轴方向不校验（规则 1）：曲柄正上方可以接齿轮/传动杆
        val v = validate(GearType.CRANK, at(0, 1, 0) to placed(GearType.SMALL))
        assertTrue(v.allowed, "沿轴向对接必须放行：${v.reason}")
    }

    @Test
    fun `曲柄旁边放大齿轮 按大齿轮规则拒绝`() {
        // 大齿轮盘面占两格，曲柄那块地照样被压住 —— 这条与"曲柄是不是齿轮"无关，
        // 看的是**邻居**的尺寸，所以曲柄不能例外
        val v = validate(GearType.CRANK, at(1, 0, 0) to placed(GearType.LARGE))
        assertFalse(v.allowed, "曲柄正对着贴大齿轮会互相穿插，必须拒绝")
        val reason = v.reason.orEmpty()
        assertTrue(reason.contains("大齿轮"), "提示要说明旁边是大齿轮：$reason")
        assertTrue(reason.contains("斜向"), "提示要给出可行做法：$reason")

        // 对照：邻居是小齿轮时同一位置必须放行，避免上面的用例因为别的原因通过
        assertTrue(validate(GearType.CRANK, at(1, 0, 0) to placed(GearType.SMALL)).allowed)
    }

    @Test
    fun `曲柄不是齿轮 不触发大齿轮的并排限制`() {
        // 规则 4 的前提是 neighbor.type.meshes，曲柄为 false（与传动杆同口径），
        // 所以「大齿轮旁边放曲柄」不会被当成大齿轮贴小齿轮而拒绝。
        // 这条口径来自 GearType.meshes 这一处单一来源，不需要在 validate 里加特例。
        val v = validate(GearType.LARGE, at(1, 0, 0) to placed(GearType.CRANK))
        assertTrue(v.allowed, "曲柄没有盘面，不构成齿轮并排：${v.reason}")
    }

    // ------------------------------------------------------------- 辅助

    /** 立式写法：参数顺序是 x / z / 类型，y 默认 0，与 GearNetworkTest 保持一致。 */
    private fun node(
        x: Int,
        z: Int,
        type: GearType = GearType.SMALL,
        y: Int = 0,
        axis: GearAxis = GearAxis.Y,
    ) = GearNetwork.Node(x, y, z, type, axis)

    private fun Map<GearNetwork.Node, GearNetwork.Speed>.speed(target: GearNetwork.Node): GearNetwork.Speed =
        getValue(target)

    private fun ratio(
        a: GearType,
        aAxis: GearAxis,
        b: GearType,
        bAxis: GearAxis,
        offset: Triple<Int, Int, Int>,
    ) = GearKinematics.ratio(a, aAxis, b, bAxis, offset)

    /** 相对偏移，避免用例里到处写 Triple。 */
    private fun at(dx: Int, dy: Int, dz: Int) = Triple(dx, dy, dz)

    /** 已放置的传动件（默认立式 axis = Y）。 */
    private fun placed(type: GearType, axis: GearAxis = GearAxis.Y) = PlacementRules.Placed(type, axis)

    /** 用「偏移 -> 已放置传动件」的映射模拟世界，跑一次 [PlacementRules.validate]。 */
    private fun validate(
        placing: GearType,
        vararg neighbours: Pair<Triple<Int, Int, Int>, PlacementRules.Placed>,
        placingAxis: GearAxis = GearAxis.Y,
    ): PlacementRules.Verdict {
        val world = neighbours.toMap()
        return PlacementRules.validate(placing, placingAxis) { dx, dy, dz ->
            world[at(dx, dy, dz)]
        }
    }
}
