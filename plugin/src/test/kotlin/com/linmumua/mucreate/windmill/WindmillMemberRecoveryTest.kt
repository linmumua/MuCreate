package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.rotation.display.AnimationSampleBudget
import com.linmumua.mucreate.windmill.WindmillMemberRecovery.Action
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 风车帆**成员生命周期**的纯判定：部分丢失、跨区块、相位继承、旧家具零世界修改。
 *
 * ## 这些用例保护什么（都是"不报错但玩家看得见"的故障）
 *
 * 1. **只丢一片也算故障**：旧实现只在"一个活成员都没有"时判死，部分丢失会继续用剩下的
 *    成员提交帧、推进角度、清零失败计数 —— 日志一切正常，玩家看到的是一台缺了几片帆
 *    还在匀速转的风车，而且**永远不会自愈**；
 * 2. **挂起 ≠ 丢失**：帆所在区块卸载时，随区块存在的展示实体被 Hub 回收。那是预期缺席，
 *    既不能补（不能往未加载区块 spawn），也不能判死（否则每次走远回来整台重建、闪一下）；
 * 3. **跨区块影响**：轴承在 A 区块、帆在 B 区块时，B 区块回载必须被认领 ——
 *    否则那几个成员永久缺失；
 * 4. **相位继承**：重建必须从**实时**角度续，不能用快照里"上次装配时"的旧角；
 * 5. **旧家具零世界修改**：旧 CE 家具帆只藏视觉，永不进入"可移除载体"清单；
 * 6. **稳定结构不抖动**：成员全在时判定必须是"什么都不做"。
 *
 * 全部是纯函数用例（不碰 Bukkit），因此可以在 CI 里逐条复现。
 *
 * @author linmumua
 */
class WindmillMemberRecoveryTest {

    private fun scan(total: Int, alive: Int, suspended: Int) =
        WindmillMemberScan(total = total, alive = alive, suspended = suspended)

    // ------------------------------------------------------------------ 部分丢失

    @Test
    fun `健康结构什么都不做`() {
        // 周期复核每 5 秒就会走到这里一次：若判成 REPAIR/REBUILD，帆会周期性闪烁
        assertEquals(
            Action.NONE,
            WindmillMemberRecovery.decide(scan(21, 21, 0), failures = 0, ticksSinceRepair = Double.MAX_VALUE),
        )
    }

    @Test
    fun `只丢一片也必须就地补建而不是当作正常`() {
        // 旧实现的判定是 alive == 0 才处理；21 片里有 1 片被区块回收时它会继续照常转动
        val s = scan(21, 20, 0)
        assertEquals(1, s.missing, "20 活 + 0 挂起 ⇒ 缺 1 片")
        assertEquals(
            Action.REPAIR,
            WindmillMemberRecovery.decide(s, failures = 0, ticksSinceRepair = Double.MAX_VALUE),
        )
    }

    @Test
    fun `全部丢失也走就地补建 不整台重建`() {
        // **本轮 P1 修正**：小风车的帆常常全在同一个区块里，回载那一刻全体成员同时失效
        // （alive=0 / suspended=0 / missing=total）。若判 REBUILD 就是"整台 destroy + 重建"，
        // 每次走远回来都闪一下 —— 那正是 P4 禁止的。rig 对象、相位、摆位其实都好着。
        assertEquals(
            Action.REPAIR,
            WindmillMemberRecovery.decide(scan(8, 0, 0), failures = 0, ticksSinceRepair = Double.MAX_VALUE),
        )
        assertEquals(
            Action.REPAIR,
            WindmillMemberRecovery.decide(scan(21, 0, 0), failures = 2, ticksSinceRepair = Double.MAX_VALUE),
        )
    }

    @Test
    fun `只有补建预算耗尽才整台重建`() {
        assertEquals(
            Action.REBUILD,
            WindmillMemberRecovery.decide(
                scan(8, 0, 0),
                failures = WindmillMemberRecovery.MAX_REPAIR_ATTEMPTS,
                ticksSinceRepair = Double.MAX_VALUE,
            ),
            "全丢也要先补；只有连续补不回来才交给装配层",
        )
        assertEquals(
            Action.REBUILD,
            WindmillMemberRecovery.decide(
                scan(8, 7, 0),
                failures = WindmillMemberRecovery.MAX_REPAIR_ATTEMPTS,
                ticksSinceRepair = Double.MAX_VALUE,
            ),
        )
    }

    @Test
    fun `补建失败会退避且到上限才判死`() {
        val s = scan(8, 7, 0)
        // 第一次失败后，1 tick 内不再重试（避免每 tick 建一次、每次失败）
        assertEquals(Action.NONE, WindmillMemberRecovery.decide(s, failures = 1, ticksSinceRepair = 1.0))
        // 退避期满可以再试
        assertEquals(
            Action.REPAIR,
            WindmillMemberRecovery.decide(
                s,
                failures = 1,
                ticksSinceRepair = WindmillMemberRecovery.REPAIR_BACKOFF_TICKS,
            ),
        )
        // 到上限判死：整台重建是有代价的，只能由连续失败触发
        assertEquals(
            Action.REBUILD,
            WindmillMemberRecovery.decide(
                s,
                failures = WindmillMemberRecovery.MAX_REPAIR_ATTEMPTS,
                ticksSinceRepair = Double.MAX_VALUE,
            ),
        )
    }

    // ------------------------------------------------------------------ 挂起（区块未加载）

    @Test
    fun `成员所在区块未加载时既不补也不判死`() {
        // 走远 → 帆区块卸载 → 那几个成员被 Hub 回收。这是预期缺席。
        val s = scan(8, 5, 3)
        assertEquals(0, s.missing, "3 片是挂起，不是缺失")
        assertEquals(
            Action.NONE,
            WindmillMemberRecovery.decide(s, failures = 0, ticksSinceRepair = Double.MAX_VALUE),
        )
    }

    @Test
    fun `全部挂起时也不能判死重建`() {
        // 极端情形：所有帆都在未加载区块里，轴承区块还加载着。
        // 判死会拆掉整套 rig（相位、隐藏状态全丢），而它们本来只是看不见。
        assertEquals(
            Action.NONE,
            WindmillMemberRecovery.decide(scan(8, 0, 8), failures = 2, ticksSinceRepair = Double.MAX_VALUE),
        )
    }

    @Test
    fun `挂起与缺失同时存在时只补缺失的那些`() {
        val s = scan(8, 5, 2)
        assertEquals(1, s.missing)
        assertEquals(
            Action.REPAIR,
            WindmillMemberRecovery.decide(s, failures = 0, ticksSinceRepair = Double.MAX_VALUE),
        )
    }

    // ------------------------------------------------------------------ 跨区块影响索引

    @Test
    fun `轴承所在区块算受影响`() {
        assertTrue(
            WindmillChunkScope.touches(
                chunkX = 0, chunkZ = 0,
                bearingX = 3, bearingZ = 5,
                knownCells = emptyList(),
                renderedCells = null,
            ),
        )
    }

    @Test
    fun `帆所在区块回载必须认领到轴承`() {
        // 轴承在 (3,5) 属于区块 (0,0)；帆在 x=20 属于区块 (1,0)。
        // 旧实现只比轴承格，于是"帆那块区块回载"没有任何人处理 → 成员永久缺失。
        val sails = listOf(WindmillStructure.Pos(20, 70, 5), WindmillStructure.Pos(21, 70, 5))
        assertTrue(
            WindmillChunkScope.touches(
                chunkX = 1, chunkZ = 0,
                bearingX = 3, bearingZ = 5,
                knownCells = sails,
                renderedCells = null,
            ),
            "帆在别的区块时，那个区块的加载事件必须认领这台轴承",
        )
    }

    @Test
    fun `只按正在渲染的格也能认领`() {
        // 收集结果可能还没刷新（cells 为空），但渲染记录里有那几格。
        // 这条覆盖的是"跨区块"的关键分支：轴承在别的区块，只有 renderedCells 落在该区块。
        val rendered = WindmillStructure.Pos(33, 64, -20)
        // 先自检夹具：z=-20 属于区块 **-2**（覆盖 -32..-17），不是 -1。
        // `shr` 在负数是向下取整，与 MC 的 `blockZ >> 4` 同口径；写错这里会让断言在测夹具而不是测生产。
        assertEquals(2, rendered.chunkX(), "夹具自检：x=33 属于区块 2")
        assertEquals(-2, rendered.chunkZ(), "夹具自检：z=-20 属于区块 -2（不是 -1）")
        assertTrue(
            WindmillChunkScope.touches(
                chunkX = 2, chunkZ = -2,
                bearingX = 3, bearingZ = 5,
                knownCells = emptyList(),
                renderedCells = listOf(rendered),
            ),
            "只有渲染记录落在该区块时也必须认领到这台轴承",
        )
        // 反向对照：同一条渲染记录，区块 -1 与它无关（夹具算错的正是这里）
        assertTrue(
            !WindmillChunkScope.touches(
                chunkX = 2, chunkZ = -1,
                bearingX = 3, bearingZ = 5,
                knownCells = emptyList(),
                renderedCells = listOf(rendered),
            ),
            "区块 -1 不含 z=-20，不该被认领",
        )
    }

    @Test
    fun `无关区块不受影响`() {
        // 这条防的是"任何区块加载都重扫所有轴承"的退化：那是 O(轴承数) 的无效工作
        assertTrue(
            !WindmillChunkScope.touches(
                chunkX = 40, chunkZ = 40,
                bearingX = 3, bearingZ = 5,
                knownCells = listOf(WindmillStructure.Pos(20, 70, 5)),
                renderedCells = listOf(WindmillStructure.Pos(21, 70, 5)),
            ),
        )
    }

    // ------------------------------------------------------------------ 相位继承

    @Test
    fun `实时相位优先于传入的快照相位`() {
        // 快照相位只在装配事务里写，运行期不刷新 → 拿它续相位会让转了很久的风车跳回去
        assertEquals(4321.5, preferredPhase(passed = 12.0, live = 4321.5), 1e-9)
    }

    @Test
    fun `没有在渲染时才退回传入相位`() {
        assertEquals(12.0, preferredPhase(passed = 12.0, live = Double.NaN), 1e-9)
        assertEquals(0.0, preferredPhase(passed = 0.0, live = Double.NEGATIVE_INFINITY), 1e-9)
    }

    @Test
    fun `相位跨重建与保存往返都不丢失`() {
        // 快照是"装配态结构的唯一权威"，相位必须能原样存取（否则重启后跳回 0°）
        val identity = WindmillSailIdentity(
            pos = WindmillStructure.Pos(20, 70, 5),
            origin = WindmillSailOrigin.CARRIER,
            modelId = "red_sail",
            normal = com.linmumua.mucreate.sail.SailNormal.SOUTH,
        )
        val snapshot = WindmillSnapshot(
            world = "world",
            x = 3, y = 70, z = 5,
            axis = com.linmumua.mucreate.gear.GearAxis.X,
            generation = 4,
            sails = 1,
            phase = 1234.5,
            assembled = true,
            cells = listOf(identity),
        )
        val decoded = WindmillSnapshot.decode("world", 3, 70, 5, snapshot.encode())
        // 先断言非空：用 `?.phase ?: NaN` 会把"解码返回 null"掩盖成一条相位断言失败，
        // 真正的故障（快照解不出来）反而看不出来
        val roundTripped = kotlin.test.assertNotNull(decoded, "快照编码必须能解回（否则重启后结构/相位全丢）")
        assertEquals(1234.5, roundTripped.phase, 1e-9)
        assertEquals(4, roundTripped.generation)
        // 颜色 / 法线 / 来源 / 归属 UUID 也必须在往返里保住
        val cell = roundTripped.cells.single()
        assertEquals("red_sail", cell.modelId)
        assertEquals(com.linmumua.mucreate.sail.SailNormal.SOUTH, cell.normal)
        assertEquals(WindmillSailOrigin.CARRIER, cell.origin)
    }

    @Test
    fun `旧家具的 UUID 与来源在快照往返中保留`() {
        val uuid = java.util.UUID.randomUUID()
        val identity = WindmillSailIdentity(
            pos = WindmillStructure.Pos(20, 70, 5),
            origin = WindmillSailOrigin.LEGACY_FURNITURE,
            modelId = "white_sail",
            normal = null,
            furnitureId = uuid,
        )
        val decoded = WindmillSailIdentity.decode(identity.encode())
        // 先断言非空再读字段：`?.` 会让"解码返回 null"这种真故障变成静默通过
        val roundTripped = kotlin.test.assertNotNull(decoded, "快照编码必须能解回身份（含 UUID）")
        assertEquals(uuid, roundTripped.furnitureId, "归属凭据丢了就再也不能可信迁移")
        assertEquals(WindmillSailOrigin.LEGACY_FURNITURE, roundTripped.origin)
        assertTrue(roundTripped.normal == null, "旧家具没有六态法线，不能凭空补一个")
    }

    // ------------------------------------------------------------------ 旧家具零世界修改

    @Test
    fun `旧家具永不进入可动清单`() {
        val legacy = WindmillSailIdentity(
            pos = WindmillStructure.Pos(20, 70, 5),
            origin = WindmillSailOrigin.LEGACY_FURNITURE,
            modelId = "white_sail",
            furnitureId = java.util.UUID.randomUUID(),
        )
        val carrier = WindmillSailIdentity(
            pos = WindmillStructure.Pos(21, 70, 5),
            origin = WindmillSailOrigin.CARRIER,
            modelId = "red_sail",
            normal = com.linmumua.mucreate.sail.SailNormal.UP,
        )
        val vanilla = WindmillSailIdentity(
            pos = WindmillStructure.Pos(22, 70, 5),
            origin = WindmillSailOrigin.VANILLA_BLOCK,
            modelId = "minecraft:white_wool",
        )

        val movable = worldMutableCells(listOf(legacy, carrier, vanilla))
        assertEquals(listOf(carrier, vanilla), movable, "旧家具必须在外面：装配时对它是只藏不拆")
        assertTrue(movable.none { it.origin == WindmillSailOrigin.LEGACY_FURNITURE })
        // 只有旧家具时"零世界修改"：清单为空 ⇒ 连一个方块都不会被碰
        assertTrue(worldMutableCells(listOf(legacy)).isEmpty())
    }

    // ------------------------------------------------------------------ 静态帆句柄自愈

    @Test
    fun `视觉句柄失效必须重新解析`() {
        // 旧家具的视觉基实体是真实实体：区块卸载会回收它、CE refresh() 会换一个新的。
        // 缓存里那一个 isValid == false，而 sweep 对失效实体直接跳过 ——
        // 不重新解析的话静态帆会永久重现、和新 packet 帆叠成两片（且每 tick hide 也治不好）。
        assertTrue(WindmillSailsHider.needsResolve(hasHandle = false, handleValid = false), "从没解析到过")
        assertTrue(WindmillSailsHider.needsResolve(hasHandle = true, handleValid = false), "句柄已失效")
        // 有效句柄不重解析：每轮 getNearbyEntities 是纯浪费，还可能误认别人的家具
        assertTrue(!WindmillSailsHider.needsResolve(hasHandle = true, handleValid = true))
    }

    @Test
    fun `隐藏复查间隔不允许退化成每 tick`() {
        // 每 tick hide 只是掩盖"两套帆同时存在"，会持续产生隐藏包，且旧家具根依然存在
        assertTrue(
            WindmillSailsHider.SWEEP_INTERVAL_TICKS >= 20L,
            "复查间隔被压到每 tick 就说明在用发包掩盖真问题",
        )
        assertTrue(
            WindmillSailsHider.STATIC_RESOLVE_INTERVAL_TICKS >= WindmillSailsHider.SWEEP_INTERVAL_TICKS,
            "重解析比复查更贵，不该比复查更频繁",
        )
    }

    // ------------------------------------------------------------------ 同签名：结构没变就不拆

    @Test
    fun `同签名且成员齐全什么都不做`() {
        assertEquals(SameSignatureAction.KEEP, sameSignatureAction(true, scan(21, 21, 0)))
    }

    @Test
    fun `同签名但全体成员回载失效 保留同一套 rig`() {
        // 这条是 P1 的核心：小风车的帆全在一个区块里，回载瞬间全体失效。
        // 必须 KEEP_AND_REPAIR（保留 rig / 相位 / 摆位，tick 就地补），
        // 不能 REBUILD（那会整台 destroy + 重建 = 所有帆同时消失再出现）。
        assertEquals(
            SameSignatureAction.KEEP_AND_REPAIR,
            sameSignatureAction(true, scan(21, 0, 0)),
            "全体失效但结构没变：不能拆整台",
        )
    }

    @Test
    fun `同签名但部分成员失效 同样只补不拆`() {
        assertEquals(SameSignatureAction.KEEP_AND_REPAIR, sameSignatureAction(true, scan(21, 20, 0)))
        assertEquals(SameSignatureAction.KEEP_AND_REPAIR, sameSignatureAction(true, scan(21, 18, 3)))
    }

    @Test
    fun `只有签名真的变了才拆旧建新`() {
        // 换轴 / 换色 / 换法线 / 换代：格集可能一样，但摆位与展示物品都不同
        assertEquals(SameSignatureAction.REBUILD, sameSignatureAction(false, scan(21, 21, 0)))
        assertEquals(SameSignatureAction.REBUILD, sameSignatureAction(false, scan(21, 0, 0)))
    }

    // ------------------------------------------------------------------ 补建调度失败 / 闸门卡死

    @Test
    fun `调度失败必须计入失败次数并封顶`() {
        // runAt 在任务排进去之前就抛（插件停用 / 区域无效）。若不计数：
        // failures 永远 0 → decide 每 tick 都返回 REPAIR → 每 tick 抛一次、刷屏且永不升级。
        assertEquals(1, WindmillMemberRecovery.afterScheduleFailure(0))
        assertEquals(2, WindmillMemberRecovery.afterScheduleFailure(1))
        // 封顶：不能越过 MAX_REPAIR_ATTEMPTS（否则 decide 的 REBUILD 判定虽然成立，
        // 但日志里的 x/3 会变成 7/3 这种自相矛盾的数）
        assertEquals(
            WindmillMemberRecovery.MAX_REPAIR_ATTEMPTS,
            WindmillMemberRecovery.afterScheduleFailure(WindmillMemberRecovery.MAX_REPAIR_ATTEMPTS - 1),
        )
        assertEquals(
            WindmillMemberRecovery.MAX_REPAIR_ATTEMPTS,
            WindmillMemberRecovery.afterScheduleFailure(WindmillMemberRecovery.MAX_REPAIR_ATTEMPTS),
        )
        // 计数到上限之后，decide 必须真的升级（这两条要一起成立才叫"能自愈"）
        assertEquals(
            Action.REBUILD,
            WindmillMemberRecovery.decide(
                scan(8, 0, 0),
                failures = WindmillMemberRecovery.afterScheduleFailure(WindmillMemberRecovery.MAX_REPAIR_ATTEMPTS),
                ticksSinceRepair = Double.MAX_VALUE,
            ),
        )
    }
}
