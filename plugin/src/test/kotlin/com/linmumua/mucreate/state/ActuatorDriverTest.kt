package com.linmumua.mucreate.state

import com.linmumua.mucreate.model.AnimationAnchor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ActuatorDriver] 的纯逻辑部分：锚点分类、档位累计、切档判定。
 *
 * ## 为什么只测这三件事
 *
 * 驱动的其余部分（周期任务、区域线程调度、真正调用 `animate`）没有服务端就跑不起来，
 * 也无法在单测里造出 `EntityTracker`。但"实机里看起来不对"的所有情形，根因都落在这三件事上：
 * - **分类错了**：滑轮被当成活塞 → 去播 `rod_k`，clip 不存在，`animate` 静默返回 false，
 *   表现为"这块方块完全不动"，与"没接线"没法区分；
 * - **累计错了**：档位推进速度不对（一秒收完 / 半天不动），或该停的时候还在走；
 * - **切档判定错了**：每周期都重发 `animate`，模型 反复重建动画表，动件原地抖。
 *
 * 把这三件事钉住之后，驱动里剩下的就只有"把算好的 clip 名交给 tracker"这一句了。
 *
 * @author linmumua
 */
class ActuatorDriverTest {

    // ---------------------------------------------------------------- 分类

    /**
     * 三个滑轮归 [ActuatorKind.ROPE]，两个活塞归 [ActuatorKind.ROD]。
     *
     * **改坏哪一行会变红**：`ActuatorKind.of` 的 `when` 分支里写错枚举
     * （例如把 `HOSE_PULLEY` 写成 `MECHANICAL_PUMP`）—— 被写错的模型 ID 会得到 null，
     * 那一种滑轮就再也不收放了。
     */
    @Test
    fun `滑轮归绳索类而活塞归活塞杆类`() {
        for (id in listOf("create_rope_pulley", "create_hose_pulley", "create_elevator_pulley")) {
            assertEquals(ActuatorKind.ROPE, ActuatorKind.of(id), "$id 应归绳索类")
        }
        for (id in listOf("create_mechanical_piston", "create_sticky_mechanical_piston")) {
            assertEquals(ActuatorKind.ROD, ActuatorKind.of(id), "$id 应归活塞类")
        }
    }

    /**
     * 带朝向后缀的模型名同样能分类。
     *
     * 旧锚点文件里存的是 `create_rope_pulley_x` 这类带 `_x`/`_z` 的模型名
     * （见 `AnimationAnchor` 的注释）。分类必须走 `GearType.byModelId`（它会剥后缀），
     * 否则老存档里的滑轮升级后全部静止。
     *
     * **改坏哪一行会变红**：`ActuatorKind.of` 改成直接比 `modelId == "create_rope_pulley"`。
     */
    @Test
    fun `带朝向后缀的旧模型名仍能分类`() {
        assertEquals(ActuatorKind.ROPE, ActuatorKind.of("create_rope_pulley_x"))
        assertEquals(ActuatorKind.ROPE, ActuatorKind.of("create_hose_pulley_z"))
        assertEquals(ActuatorKind.ROD, ActuatorKind.of("create_mechanical_piston_z"))
    }

    /**
     * 其它传动件一律返回 null（驱动直接跳过它们）。
     *
     * **改坏哪一行会变红**：`ActuatorKind.of` 的兜底从 `else -> null` 改成
     * `else -> ROPE` —— 每个齿轮都会去播 `rope_0`，clip 不存在，日志被警告刷屏。
     */
    @Test
    fun `非动件返回空`() {
        for (id in listOf("create_cogwheel", "create_shaft", "create_water_wheel", "未知模型")) {
            assertNull(ActuatorKind.of(id), "$id 不应被当成动件")
        }
    }

    // ---------------------------------------------------------------- 累计

    /**
     * 新锚点的累计量从 0 起 → 初始档位 0（**这是"未接线时外观不变"的第一道保证**）。
     *
     * **改坏哪一行会变红**：`ActuatorState` 的 `degrees` / `progress` 初值被改成非 0
     * （例如为了"看起来有点行程"写 0.5），新放下的方块第一帧就不是 0 档。
     */
    @Test
    fun `新锚点的初始档位是零`() {
        val rope = ActuatorState()
        val rod = ActuatorState()
        assertEquals(0, rope.advance(ActuatorKind.ROPE, 0.0, 1))
        assertEquals(0, rod.advance(ActuatorKind.ROD, 0.0, 1))
    }

    /**
     * 绳索：32 RPM 下 1 tick 走 9.6°，所以 5 tick 才够 45°（1 档）；推进到顶后沿原路回程。
     *
     * 这条同时钉住"累计量跨周期保留"：每次 [ActuatorState.advance] 只加这一段的增量，
     * 而不是每周期都从 0 重算 —— 后者会让档位永远在 0/1 之间跳（每周期都重新开始攒角度）。
     *
     * **改坏哪一行会变红**：`ActuatorState.ROPE` 分支写成
     * `RopeDial.levelOf(RopeDial.advance(0.0, rpm, ticks))`（漏掉 `degrees =`），
     * 或者把 `degrees` 改成局部变量。
     */
    @Test
    fun `绳索按累计转角逐档推进并在到顶后回程`() {
        val state = ActuatorState()
        // 5 tick × 9.6°/tick = 48° → 第 1 档
        assertEquals(1, state.advance(ActuatorKind.ROPE, 32.0, 5))
        // 再 61 tick（共 66 tick = 633.6°）→ 第 14 档（顶点）
        assertEquals(14, state.advance(ActuatorKind.ROPE, 32.0, 61))
        // 再 2 tick（652.8°）→ 已过顶点，回程到第 13 档
        assertEquals(13, state.advance(ActuatorKind.ROPE, 32.0, 2))
    }

    /**
     * 绳索停转（转速 0，含过载停转）→ 档位原地不动。
     *
     * **改坏哪一行会变红**：`ActuatorState` 的绳索分支把 [RopeDial.advance] 换成了
     * `degrees + rpm * 常数` 之类绕过 `rpm == 0` 判定的写法 —— 断电的滑轮会一直收放到头。
     */
    @Test
    fun `绳索停转时档位不动`() {
        val state = ActuatorState()
        state.advance(ActuatorKind.ROPE, 32.0, 20)
        val frozen = state.advance(ActuatorKind.ROPE, 0.0, 100)
        assertEquals(frozen, state.advance(ActuatorKind.ROPE, 0.0, 200))
        assertTrue(RopeDial.isMoving(32.0))
        assertFalse(RopeDial.isMoving(0.0))
    }

    /**
     * 活塞：有转速往伸出方向推，没转速往回收；反向转动同样伸出（Create 的语义）。
     *
     * **改坏哪一行会变红**：`ActuatorState.ROD` 分支漏掉 `progress =`（每次都从 0 算），
     * 或把 `RodDial.advance` 换成 `abs` 之外的符号处理 —— 反转的动力活塞不会再伸出。
     */
    @Test
    fun `活塞有转速伸出且无转速收回`() {
        val forward = ActuatorState()
        // 32 tick × 0.064/tick = 2.048 → 钳到 1.0 → 第 8 档
        assertEquals(8, forward.advance(ActuatorKind.ROD, 32.0, 32))
        // 一路收回（0.05/tick → 20 tick 归零）
        assertEquals(0, forward.advance(ActuatorKind.ROD, 0.0, 20))

        val backward = ActuatorState()
        // 反转同样是"有转速"，也伸出
        assertEquals(8, backward.advance(ActuatorKind.ROD, -32.0, 32))
    }

    // ---------------------------------------------------------------- 切档判定

    /**
     * 档位没变 → 不产生任何指令（null）。
     *
     * **改坏哪一行会变红**：`planLevelSwitch` 的 `if (applied == next) null` 被删掉 ——
     * 驱动每 2 tick 就 `stopAnimation` + `animate` 同一档，模型 反复重建动画表，
     * 动件会在原地"抖"，而且日志/性能都被拖垮。
     */
    @Test
    fun `档位没变时不发指令`() {
        assertNull(planLevelSwitch(ActuatorKind.ROPE, 0, 0))
        assertNull(planLevelSwitch(ActuatorKind.ROPE, 7, 7))
        assertNull(planLevelSwitch(ActuatorKind.ROD, 4, 4))
    }

    /**
     * 档位变化 → 先停旧档、再播新档，且两边用的都是**各自**的档位名。
     *
     * **改坏哪一行会变红**：
     * - `stopClip = kind.clipOf(next)`（两个都用新档）→ 旧档永远停不下来，两条 clip 并存；
     * - 或者 `playClip = kind.clipOf(applied)` → 换档后回到旧档，动件原地踏步。
     */
    @Test
    fun `档位变化时先停旧档再播新档`() {
        val up = assertNotNull(planLevelSwitch(ActuatorKind.ROPE, 2, 3))
        assertEquals("rope_2", up.stopClip)
        assertEquals("rope_3", up.playClip)

        val down = assertNotNull(planLevelSwitch(ActuatorKind.ROD, 8, 5))
        assertEquals("rod_8", down.stopClip)
        assertEquals("rod_5", down.playClip)
    }

    /**
     * 新 tracker（`applied = -1`，上面还没播过任何档）→ 只播不停。
     *
     * 为什么需要：区块重载后 `EntityTracker` 是全新的，一条动件动画都没有。
     * 此时若仍去 `stopAnimation("rope_2")`，轻则一次无用的调用，重则把别的插件
     * 刚恢复的动画停掉；语义上也说不通 —— 没有旧档可停。
     *
     * **改坏哪一行会变红**：`stopClip = if (applied >= 0) ... else null` 的判据改成
     * `applied != next`（忘了 `>= 0` 这一层）。
     */
    @Test
    fun `新 tracker 首次下发只播不停`() {
        val first = assertNotNull(planLevelSwitch(ActuatorKind.ROPE, -1, 0))
        assertNull(first.stopClip, "没有旧档可停")
        assertEquals("rope_0", first.playClip)
    }

    /**
     * 每类动件的档位名都落在模型真实存在的 clip 上，且两类不会串味。
     *
     * **改坏哪一行会变红**：`ActuatorKind.clipOf` 里把 `ROPE -> RopeDial.clipOf` 写反成
     * `RodDial.clipOf` —— 滑轮会去播 `rod_k`，模型里没有，`animate` 静默失败。
     */
    @Test
    fun `每类动件的档位名互不串味`() {
        assertEquals("rope_0", ActuatorKind.ROPE.clipOf(0))
        assertEquals("rope_${RopeDial.LEVELS - 1}", ActuatorKind.ROPE.clipOf(RopeDial.LEVELS - 1))
        assertEquals("rod_0", ActuatorKind.ROD.clipOf(0))
        assertEquals("rod_${RodDial.LEVELS - 1}", ActuatorKind.ROD.clipOf(RodDial.LEVELS - 1))
    }

    // ---------------------------------------------------------------- 分类缓存 / 动件筛选

    /**
     * 同一个模型名只分类一次 —— 这是"每个周期对全表跑 `GearType.byModelId`"的替代品。
     *
     * `GearType.byModelId` 每次都要剥 `_x`/`_z` 后缀、线性扫描全部枚举项并查 encased 别名表；
     * 全服锚点绝大多数是自转件、模型名只有几十种，所以稳态下这条调用次数必须是 0。
     *
     * **改坏哪一行会变红**：`ActuatorKindCache.of` 里那句
     * `if (kinds.containsKey(modelId)) return kinds[modelId]` 删掉（或不看返回值）——
     * `computed` 会等于调用次数（这里上千），缓存等于没做。
     */
    @Test
    fun `同一模型名只分类一次`() {
        val cache = ActuatorKindCache()
        repeat(500) {
            assertEquals(ActuatorKind.ROPE, cache.of("create_rope_pulley"))
            assertNull(cache.of("create_cogwheel"))
        }
        assertEquals(2, cache.computed, "两个模型名各算一次，之后全部命中缓存")
        assertEquals(2, cache.size)
    }

    /**
     * "不是动件"这个结论同样必须被记住。
     *
     * 这是最容易被写错的一处：`HashMap` 里存 `null` 之后，`get` 也返回 `null`，
     * 于是"没算过"和"算过、结论是自转件"分不开 —— 每个自转件每周期都会被重新分类一遍。
     *
     * **改坏哪一行会变红**：把 `containsKey` 换成 `if (kinds[modelId] != null) return ...`，
     * 下面第二次 `of` 会让 `computed` 从 1 变成 2。
     */
    @Test
    fun `自转件的空结果也会被记住`() {
        val cache = ActuatorKindCache()
        assertNull(cache.of("create_shaft"))
        val afterFirst = cache.computed
        repeat(100) { assertNull(cache.of("create_shaft")) }
        assertEquals(afterFirst, cache.computed, "第二次起必须直接命中缓存")
        assertEquals(1, afterFirst)
    }

    /**
     * 只有动件锚点会被留下，自转件一律剔除。
     *
     * 这条决定了缓存名单的大小：全服 99% 是自转件，它们不该进每周期要遍历的列表。
     *
     * **改坏哪一行会变红**：`actuatorAnchors` 的 `classify(...) != null` 写成 `== null`
     * （会留下自转件、把动件全丢掉 —— 滑轮/活塞从此不动）。
     */
    @Test
    fun `只有动件锚点会被留下`() {
        val all = listOf(
            anchor("create_rope_pulley"),
            anchor("create_cogwheel"),
            anchor("create_shaft"),
            anchor("create_mechanical_piston_x"),
            anchor("未知模型"),
        )
        val kept = actuatorAnchors(all) { ActuatorKind.of(it) }
        assertEquals(
            listOf("create_rope_pulley", "create_mechanical_piston_x"),
            kept.map { it.modelId },
        )
    }

    /** 分类结果必须与直接调 [ActuatorKind.of] 逐项一致（缓存不能改变语义）。 */
    @Test
    fun `缓存不改变分类结果`() {
        val cache = ActuatorKindCache()
        val ids = listOf(
            "create_rope_pulley", "create_hose_pulley_z", "create_elevator_pulley",
            "create_mechanical_piston", "create_sticky_mechanical_piston_z",
            "create_cogwheel", "create_shaft", "create_gearbox", "未知模型",
        )
        for (id in ids) {
            assertEquals(ActuatorKind.of(id), cache.of(id), id)
            // 重复调用同一个 id 也不该改变结果
            assertEquals(ActuatorKind.of(id), cache.of(id), id)
        }
    }

    /** 动件锚点同一个坐标只用一个构造；测试里只需要坐标 + 模型名。 */
    private fun anchor(modelId: String): AnimationAnchor =
        AnimationAnchor(world = "world", x = 0, y = 64, z = 0, modelId = modelId, clip = "spin")
}
