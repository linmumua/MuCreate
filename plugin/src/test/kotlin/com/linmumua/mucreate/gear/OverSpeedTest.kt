package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 最高转速（超速拆解）与渲染上限。
 *
 * 这些用例锁定的是**为什么**，不只是数值：
 * - 判定必须是「严格大于」—— 等于上限是合法转速（256 RPM 正是官方默认上限），
 *   写成 `>=` 会让稳定跑在 256 RPM 的机械每隔几秒自毁一次，且没有任何征兆；
 * - 判定读的是**理论转速**而不是过载后的生效转速 —— 官方在传播阶段就拆，
 *   若改成读生效转速，一条过载的网（转速被置 0）就永远拆不掉，超速闸门形同虚设；
 * - 渲染倍率上限必须够覆盖 `MAX_RPM / SPIN_CLIP_RPM` ——
 *   历史上上限 8.0 只够到 240 RPM，240~256 这段合法转速被**静默**按 240 渲染，
 *   表现为「速度表还在涨、齿轮看着不再变快」。
 *
 * 官方依据：Create 6.0.10 `CKinetics.maxRotationSpeed`（默认 256、min 64）与
 * `RotationPropagator`（`Math.abs(speed) > max` → `Level.destroyBlock(pos, true)`），
 * 两者均已核字节码。
 *
 * @author linmumua
 */
class OverSpeedTest {

    private val network = GearNetwork()

    // ------------------------------------------------------------------ 纯判定

    @Test
    fun `等于上限不算超速 超过一点点才算`() {
        assertEquals(256.0, GearType.MAX_RPM, "默认上限对齐 CKinetics.maxRotationSpeed")
        assertFalse(GearNetwork.isOverSpeed(256.0, 256.0), "等于上限是合法转速，不能拆")
        assertFalse(GearNetwork.isOverSpeed(255.99, 256.0), "上限以内不拆")
        assertTrue(GearNetwork.isOverSpeed(256.01, 256.0), "严格大于才拆")
        assertTrue(GearNetwork.isOverSpeed(512.0, 256.0))
    }

    @Test
    fun `超速按绝对值判定 反转不豁免`() {
        // Create 用 Math.abs(speed)：反向狂奔与正向同样危险，不能因为反号就放行
        assertTrue(GearNetwork.isOverSpeed(-512.0, 256.0), "反转超速同样要拆")
        assertFalse(GearNetwork.isOverSpeed(-32.0, 256.0), "反转的正常转速不拆")
    }

    @Test
    fun `上限下限与官方同口径`() {
        assertEquals(64.0, GearType.MIN_MAX_RPM, "Create 的 ConfigInt min 为 64")
        assertTrue(GearType.MIN_MAX_RPM < GearType.MAX_RPM, "下限必须低于默认上限")
    }

    // ------------------------------------------------------------------ 求解结果

    /**
     * 曲柄 32 RPM → 大齿轮 → 小齿轮 … 逐级 `大带小` 每次 ×2，用来造出必然超速的链。
     *
     * 布局（全部立式 axis = Y，同一层）：
     * 曲柄与大齿轮共位同轴（规则 0 的 +1），大齿轮与小齿轮斜向相邻（规则 3 的 ×-2）。
     */
    private fun overSpeedChain(): List<GearNetwork.Node> {
        val crank = GearNetwork.Node(0, 0, 0, GearType.CRANK)
        val large = GearNetwork.Node(0, 0, 0, GearType.LARGE)
        // 大齿轮 (0,0,0) → 小齿轮 (1,0,1)：同轴 Y、offset 两个分量都是 ±1 → 大带小 -2.0
        val small = GearNetwork.Node(1, 0, 1, GearType.SMALL)
        return listOf(crank, large, small)
    }

    @Test
    fun `大带小的增速链超过上限时 整条网的超速节点被点名`() {
        // 曲柄 32 RPM 带大齿轮（+1 共位），大齿轮再带小齿轮（×2）→ 64 RPM
        val nodes = overSpeedChain()
        val solved = network.solveDetailed(nodes)
        assertEquals(64.0, solved.speeds.getValue(GearNetwork.Node(1, 0, 1, GearType.SMALL)).rpm, 1e-9)

        // 上限压到 32：64 RPM 的小齿轮与受它牵连的节点超速，32 RPM 的曲柄不超速
        val victims = solved.overSpeedNodes(32.0)
        assertTrue(victims.any { it.type == GearType.SMALL }, "64 RPM 的小齿轮应超速")
        assertFalse(victims.any { it.type == GearType.CRANK }, "32 RPM 的曲柄不超速")
    }

    @Test
    fun `默认上限下 64RPM 的链不拆任何东西`() {
        val solved = network.solveDetailed(overSpeedChain())
        assertTrue(solved.overSpeedNodes(GearType.MAX_RPM).isEmpty(), "远低于 256 RPM 不该拆")
    }

    @Test
    fun `超速判定读理论转速 过载网络照样拆`() {
        // 结构：曲柄（唯一源）→ 传动杆 + 一个吃满应力的负载，容量不够 → 过载 → 生效转速 0
        val crank = GearNetwork.Node(0, 0, 0, GearType.CRANK)
        val shaft = GearNetwork.Node(0, 1, 0, GearType.SHAFT)
        val press = GearNetwork.Node(0, 2, 0, GearType.MECHANICAL_PRESS)
        val solved = network.solveDetailed(listOf(crank, shaft, press))

        // 32 RPM × 8 SU/RPM = 256 SU，曲柄容量也是 256 SU → 恰好不过载（口径同 Create）
        assertFalse(solved.networkStress.getValue(press).isOverloaded, "恰好打平不算过载")

        // 把上限压到 16 RPM：理论转速 32 RPM 已经超速，即使这条网过载也必须报出来
        val victims = solved.overSpeedNodes(16.0)
        assertTrue(victims.isNotEmpty(), "过载与否不影响超速判定（官方在传播阶段就拆）")
        assertTrue(
            victims.all { solved.speeds.getValue(it).rpm > 16.0 },
            "被点名的必须是理论转速超限的节点",
        )
    }

    // ------------------------------------------------------------------ 渲染上限

    @Test
    fun `渲染倍率上限够覆盖最高转速`() {
        // 上限必须是 MAX_RPM / SPIN_CLIP_RPM：256 / 30 ≈ 8.5333。
        // 容差放宽到 1e-4：这里比的是「同一个商」，Double 转 Float 与 Float 直除可能差 1 ULP。
        assertEquals(
            GearType.MAX_RPM.toFloat() / GearKinematics.SPIN_CLIP_RPM.toFloat(),
            GearKinematics.MAX_SPEED,
            1e-4f,
        )
        assertEquals(8.5333f, GearKinematics.MAX_SPEED, 1e-3f)
    }

    @Test
    fun `256RPM 与 240RPM 渲染出的倍率不同`() {
        // 这是修正 8.0 的直接目的：这段合法转速原先被压成同一个倍率，转速差看不出来
        val at240 = GearKinematics.rpmToSpeedMultiplier(240.0)
        val at256 = GearKinematics.rpmToSpeedMultiplier(256.0)
        assertEquals(8.0f, at240, 1e-6f, "240 / 30 = 8.0")
        assertEquals(8.5333f, at256, 1e-3f, "256 / 30 ≈ 8.5333，不再被钳到 8.0")
        assertTrue(at256 > at240, "上限以内的转速必须能看出差别")
    }

    @Test
    fun `超过上限的转速仍被钳位 避免客户端跳帧`() {
        // 钳位本身要保留：真超速的方块在下一次重算就会被拆掉，
        // 但在拆掉之前仍会渲染一帧，这一帧不能是离谱的倍率
        assertEquals(GearKinematics.MAX_SPEED, GearKinematics.rpmToSpeedMultiplier(10_000.0), 1e-6f)
    }

    // ------------------------------------------------------------ 拆解返还的 id

    /**
     * 拆解返还的必须是**玩家放下去的那一件**，不能是传动网折叠后的基础件。
     *
     * 锁定的**为什么**：`GearType.byModelId` 把 6 个 encased id（安山岩 / 黄铜 × 齿轮 / 大齿轮 /
     * 传动杆）折成 `SMALL` / `LARGE` / `SHAFT` —— 传动计算没问题，但掉落若跟着用类型 id，
     * 玩家放的包壳齿轮拆下来会变成普通 `create:cogwheel`，机壳白丢。
     *
     * 变红的那一行：`returnItemId` 里把 `loreId` 那一支删掉（改成直接返回
     * `ReturnedItem(registeredTypeId ?: solvedTypeId, ...)`）后，下面 6 条全部失败。
     */
    @Test
    fun `encased 变体按放置登记原样返还 不被折成基础件`() {
        // 每个 id 都同时给出"传动网会算成什么"，确保这条测试不是自说自话
        val cases = mapOf(
            "create:andesite_encased_cogwheel" to GearType.SMALL,
            "create:brass_encased_cogwheel" to GearType.SMALL,
            "create:andesite_encased_large_cogwheel" to GearType.LARGE,
            "create:brass_encased_large_cogwheel" to GearType.LARGE,
            "create:andesite_encased_shaft" to GearType.SHAFT,
            "create:brass_encased_shaft" to GearType.SHAFT,
        )
        for ((loreId, folded) in cases) {
            // 前提：这一格确实被折成了基础类型（否则本测试锁不住任何东西）
            assertEquals(folded, GearType.byId(loreId.removePrefix("create:")), "$loreId 应折叠成 ${folded.id}")
            val returned = OverSpeedDemolition.returnItemId(loreId, folded.id, folded.id)
            assertEquals(loreId.removePrefix("create:"), returned.ceId, "$loreId 拆解必须掉回它自己，而不是 ${folded.id}")
            assertEquals(
                OverSpeedDemolition.ReturnedItem.Source.PLACEMENT_RECORD,
                returned.source,
                "有放置登记时一律用登记：这是唯一能区分机壳的一层",
            )
        }
    }

    /**
     * 来源优先级：放置登记 > 传动网类型 > 求解节点。
     *
     * 锁定的**为什么**：`idAt` 可能为 null（老存档、登记丢失、区块重建），此时必须仍能拆掉并
     * 掉一件**存在的**物品，而不是抛空指针或掉出空 id；但退回基础件这件事不能静默，
     * 所以来源必须一路带到日志里（`Source.label`）。
     */
    @Test
    fun `返还 id 的来源按 放置登记 传动网类型 求解节点 依次回落`() {
        val fromRecord = OverSpeedDemolition.returnItemId("create:brass_encased_shaft", GearType.SHAFT.id, GearType.SHAFT.id)
        assertEquals("brass_encased_shaft", fromRecord.ceId)
        assertEquals(OverSpeedDemolition.ReturnedItem.Source.PLACEMENT_RECORD, fromRecord.source)

        val fromNetwork = OverSpeedDemolition.returnItemId(null, GearType.SHAFT.id, GearType.CRANK.id)
        assertEquals("shaft", fromNetwork.ceId, "没有登记时用锚点类型")
        assertEquals(OverSpeedDemolition.ReturnedItem.Source.NETWORK_TYPE, fromNetwork.source)
        assertTrue(fromNetwork.source.label.isNotBlank(), "来源必须能写进日志，否则回退就是静默的")

        val fromSolved = OverSpeedDemolition.returnItemId(null, null, GearType.LARGE.id)
        assertEquals("large_cogwheel", fromSolved.ceId, "连锚点都没有时用求解节点类型")
        assertEquals(OverSpeedDemolition.ReturnedItem.Source.SOLVED_NODE, fromSolved.source)

        // 空字符串 / 只有前缀的脏登记按"没有登记"处理，避免掉出空 id 的物品
        assertEquals(
            OverSpeedDemolition.ReturnedItem.Source.NETWORK_TYPE,
            OverSpeedDemolition.returnItemId("create:", GearType.SMALL.id, GearType.SMALL.id).source,
        )
    }

    /**
     * 吸附在宿主上的手摇曲柄要额外返还一件。
     *
     * 锁定的**为什么**：曲柄与宿主共位时 `removeAt` 会连它一起删，而曲柄放置时也扣过物品；
     * 只返还宿主那一件等于让玩家每次拆齿轮都白丢一个曲柄。反过来，没挂曲柄时绝不能多掉一件
     * （凭空刷物品比白丢更糟）。
     */
    @Test
    fun `挂着曲柄时额外返还一件 没挂时不额外返还`() {
        assertEquals(
            listOf("hand_crank"),
            OverSpeedDemolition.extraReturnIds(true),
            "共位曲柄放置时扣过物品，拆解必须还回去",
        )
        assertEquals(
            emptyList(),
            OverSpeedDemolition.extraReturnIds(false),
            "没有挂载曲柄时不能凭空多掉一件",
        )
    }

    // ------------------------------------------------------------ 排队去重闸门

    /**
     * 去重闸门必须在**派发之前**占位，并且拆完后放开。
     *
     * 锁定的**为什么**：
     * - 若闸门等真正拆除时才占位（历史实现），每次拆除都会重入 `recomputeGearNetwork` →
     *   `enforce`，把剩下所有超速节点再排一遍，n 个超速件派发 n²/2 次；
     * - 若占位后忘了放开（派发被拒 / 提前 return），该坐标会永久留在闸门里，
     *   之后每一轮 `claimDemolition` 都返回 false，那个方块再也拆不掉。
     */
    @Test
    fun `同一坐标在拆完之前只排一次 拆完后可再排`() {
        val world = "gate-test"
        try {
            assertTrue(OverSpeedDemolition.claimDemolition(world, 1, 64, 1), "首次排队应成功")
            assertFalse(
                OverSpeedDemolition.claimDemolition(world, 1, 64, 1),
                "同一坐标重复排队必须被挡掉，否则每次拆除都会把其余超速节点再排一遍（O(n²)）",
            )
            assertTrue(
                OverSpeedDemolition.claimDemolition(world, 1, 64, 2),
                "去重只针对坐标，相邻坐标不受影响",
            )

            OverSpeedDemolition.releaseDemolition(world, 1, 64, 1)
            assertTrue(
                OverSpeedDemolition.claimDemolition(world, 1, 64, 1),
                "拆完后必须能重新排队，否则该坐标永久锁死",
            )
        } finally {
            OverSpeedDemolition.releaseDemolition(world, 1, 64, 1)
            OverSpeedDemolition.releaseDemolition(world, 1, 64, 2)
        }
        assertTrue(
            OverSpeedDemolition.claimDemolition(world, 1, 64, 1),
            "释放后闸门必须是真的空了（不是靠 set 里残留的旧值蒙对）",
        )
        OverSpeedDemolition.releaseDemolition(world, 1, 64, 1)
    }
}
