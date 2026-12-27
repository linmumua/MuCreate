package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearKinematics
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.sail.SailColor
import com.linmumua.mucreate.sail.SailIdentity
import com.linmumua.mucreate.sail.SailNormal
import com.linmumua.mucreate.sail.SailPlacement
import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 放置助手纯函数的回归测试。
 *
 * 锁的是四个最容易"看着差不多、实际放错格"的点：
 * 1. 小齿轮对准大齿轮 / 大齿轮对准小齿轮：**斜向啮合**落点（Create `DiagonalCogHelper`）；
 * 2. 同尺寸（小贴小、大贴大）与**同轴延伸**的位置；
 * 3. 没有助手规则时，回退结果必须与改动前的"点击面外侧一格 + placementClip"**逐字段一致**；
 * 4. 被占格（不可替换）不能作为落点。
 *
 * 全部不碰服务器：这一格"是什么"通过 [FakeCells] 回调回答。
 *
 * @author linmumua
 */
class PlacementHelperTest {

    /**
     * 假的方块世界。
     *
     * 未登记的格子默认是**空且可替换**——测试只登记真正关心的那些格，
     * 断言才能一眼看出"落点是因为哪条规则被选中的"。
     */
    private class FakeCells {
        private val cells = HashMap<Triple<Int, Int, Int>, PlacementHelper.Cell>()

        /** 放一个传动件（占格：不可替换）。 */
        fun gear(x: Int, y: Int, z: Int, type: GearType, axis: GearAxis, ceId: String = type.id) {
            cells[Triple(x, y, z)] = PlacementHelper.Cell(
                ceId = ceId,
                gear = PlacementRules.Placed(type, axis),
                replaceable = false,
            )
        }

        /** 放一个不可替换的普通方块（石头）。 */
        fun stone(x: Int, y: Int, z: Int) {
            cells[Triple(x, y, z)] = PlacementHelper.Cell(replaceable = false)
        }

        /** 让某格变成不可替换（被占）。 */
        fun occupy(x: Int, y: Int, z: Int) = stone(x, y, z)

        val at: (Int, Int, Int) -> PlacementHelper.Cell = { x, y, z ->
            cells[Triple(x, y, z)] ?: PlacementHelper.Cell()
        }
    }

    /** 瞄准某格、命中点落在 [hit]（世界坐标）。 */
    private fun aim(
        x: Int, y: Int, z: Int,
        face: BlockFace,
        hit: Triple<Double, Double, Double> = Triple(x + 0.5, y + 0.5, z + 0.5),
    ) = PlacementHelper.Aim(x, y, z, face, hit.first, hit.second, hit.third)

    // ---------------------------------------------------------------- 斜向啮合

    @Test
    fun `小齿轮对准大齿轮落在斜位且沿用大齿轮的轴`() {
        val cells = FakeCells()
        cells.gear(0, 0, 0, GearType.LARGE, GearAxis.Y)

        // 命中点贴着东面（不在中轴上，所以助手会接管）
        val target = PlacementHelper.resolve(
            heldCeId = "cogwheel",
            aim = aim(0, 0, 0, BlockFace.EAST, Triple(1.0, 0.5, 0.5)),
            playerFacing = BlockFace.NORTH,
            cellAt = cells.at,
        )

        assertNotNull(target, "小齿轮对准大齿轮应当算出斜向啮合位置")
        assertEquals(PlacementHelper.Rule.DIAGONAL, target.rule)
        // 命中点东侧的两个斜位等距，按坐标字典序取第一个：(1,0,-1)
        assertEquals(Triple(1, 0, -1), Triple(target.x, target.y, target.z))
        assertEquals(GearAxis.Y, target.axis, "斜向啮合的两颗齿轮同轴")
        assertEquals("spin", target.clip)
    }

    @Test
    fun `大齿轮对准小齿轮落在同一个斜位`() {
        val cells = FakeCells()
        cells.gear(0, 0, 0, GearType.SMALL, GearAxis.Y)

        val target = PlacementHelper.resolve(
            heldCeId = "large_cogwheel",
            aim = aim(0, 0, 0, BlockFace.EAST, Triple(1.0, 0.5, 0.5)),
            playerFacing = BlockFace.NORTH,
            cellAt = cells.at,
        )

        assertNotNull(target)
        assertEquals(PlacementHelper.Rule.DIAGONAL, target.rule)
        assertEquals(Triple(1, 0, -1), Triple(target.x, target.y, target.z))
        assertEquals(GearAxis.Y, target.axis)
    }

    @Test
    fun `斜向落点必须落在啮合纯函数给出的斜位集合里`() {
        // crank-decel 的 largeSmallMeshOffsets 是"哪几格会啮合"的唯一权威，助手不得自造坐标
        for (axis in GearAxis.entries) {
            val cells = FakeCells()
            cells.gear(0, 0, 0, GearType.LARGE, axis)
            // 命中点贴着某个垂直于轴的面的正向侧
            val hit = when (axis) {
                GearAxis.X -> Triple(0.5, 1.0, 0.5)
                GearAxis.Y -> Triple(1.0, 0.5, 0.5)
                GearAxis.Z -> Triple(1.0, 0.5, 0.5)
            }
            val target = PlacementHelper.resolve(
                heldCeId = "cogwheel",
                aim = aim(0, 0, 0, BlockFace.EAST, hit),
                playerFacing = BlockFace.NORTH,
                cellAt = cells.at,
            )
            assertNotNull(target, "轴 $axis 应当有斜向落点")
            assertEquals(PlacementHelper.Rule.DIAGONAL, target.rule, "轴 $axis 应命中斜向规则")
            val offset = Triple(target.x, target.y, target.z)
            assertTrue(
                offset in GearKinematics.largeSmallMeshOffsets(axis),
                "轴 $axis 的落点 $offset 不在啮合纯函数给出的斜位集合里",
            )
        }
    }

    @Test
    fun `斜位被占时应换同侧另一个斜位`() {
        val cells = FakeCells()
        cells.gear(0, 0, 0, GearType.LARGE, GearAxis.Y)
        cells.occupy(1, 0, -1) // 第一个斜位被占

        val target = PlacementHelper.resolve(
            heldCeId = "cogwheel",
            aim = aim(0, 0, 0, BlockFace.EAST, Triple(1.0, 0.5, 0.5)),
            playerFacing = BlockFace.NORTH,
            cellAt = cells.at,
        )

        assertNotNull(target)
        assertEquals(Triple(1, 0, 1), Triple(target.x, target.y, target.z), "应换到同侧的另一个斜位")
    }

    // ---------------------------------------------------------------- 同尺寸 / 同轴

    @Test
    fun `小齿轮贴小齿轮正交相邻且同轴`() {
        val cells = FakeCells()
        cells.gear(0, 0, 0, GearType.SMALL, GearAxis.Y)

        val target = PlacementHelper.resolve(
            heldCeId = "cogwheel",
            // 偏向北下角：不在中轴柱里，助手接管
            aim = aim(0, 0, 0, BlockFace.EAST, Triple(1.0, 0.2, 0.2)),
            playerFacing = BlockFace.NORTH,
            cellAt = cells.at,
        )

        assertNotNull(target)
        assertEquals(PlacementHelper.Rule.SMALL_TO_SMALL, target.rule)
        assertEquals(Triple(1, 0, 0), Triple(target.x, target.y, target.z))
        assertEquals(GearAxis.Y, target.axis)
    }

    @Test
    fun `大齿轮贴大齿轮正交外推一格且新轴取正交方向`() {
        val cells = FakeCells()
        cells.gear(0, 0, 0, GearType.LARGE, GearAxis.Y)

        val target = PlacementHelper.resolve(
            heldCeId = "large_cogwheel",
            aim = aim(0, 0, 0, BlockFace.EAST, Triple(1.0, 0.5, 0.5)),
            playerFacing = BlockFace.NORTH,
            cellAt = cells.at,
        )

        assertNotNull(target)
        assertEquals(PlacementHelper.Rule.LARGE_TO_LARGE, target.rule)
        // 正交一格 (EAST) + 沿原轴外推一格 (UP) = (1,1,0)，新轴为 X
        assertEquals(Triple(1, 1, 0), Triple(target.x, target.y, target.z))
        assertEquals(GearAxis.X, target.axis)
        assertEquals("spin_x", target.clip)
    }

    @Test
    fun `同名传动件沿自身轴延伸`() {
        val cells = FakeCells()
        cells.gear(0, 0, 0, GearType.SHAFT, GearAxis.Y)

        val target = PlacementHelper.resolve(
            heldCeId = "shaft",
            aim = aim(0, 0, 0, BlockFace.UP, Triple(0.5, 1.0, 0.5)),
            playerFacing = BlockFace.NORTH,
            cellAt = cells.at,
        )

        assertNotNull(target)
        assertEquals(PlacementHelper.Rule.EXTEND, target.rule)
        assertEquals(Triple(0, 1, 0), Triple(target.x, target.y, target.z), "优先轴向正方向")
        assertEquals(GearAxis.Y, target.axis, "延伸后仍是同一条传动链的轴")
    }

    @Test
    fun `点在小齿轮中轴上时助手让位给普通放置（同轴延伸）`() {
        val cells = FakeCells()
        cells.gear(0, 0, 0, GearType.SMALL, GearAxis.Y)

        // 命中点落在 6 像素中轴柱里 = 点在盘面正中 → Create 的 hitOnShaft
        val target = PlacementHelper.resolve(
            heldCeId = "cogwheel",
            aim = aim(0, 0, 0, BlockFace.UP, Triple(0.5, 1.0, 0.5)),
            playerFacing = BlockFace.NORTH,
            cellAt = cells.at,
        )

        assertNotNull(target)
        assertEquals(PlacementHelper.Rule.EXTEND, target.rule)
        assertEquals(Triple(0, 1, 0), Triple(target.x, target.y, target.z))
        assertEquals(GearAxis.Y, target.axis)
    }

    // ---------------------------------------------------------------- 回退

    @Test
    fun `没有助手规则时回退结果与旧的点击面外侧口径一致`() {
        val cells = FakeCells()
        cells.stone(0, 0, 0) // 被点的方块本身不可替换，但落点是它外面那一格

        for (face in listOf(BlockFace.UP, BlockFace.DOWN, BlockFace.EAST, BlockFace.WEST, BlockFace.NORTH, BlockFace.SOUTH)) {
            val target = PlacementHelper.resolve(
                heldCeId = "cogwheel",
                aim = aim(0, 0, 0, face),
                playerFacing = BlockFace.NORTH,
                cellAt = cells.at,
            )
            assertNotNull(target, "面 $face 应有回退落点")
            assertEquals(PlacementHelper.Rule.FACE, target.rule, "面 $face 不该命中任何助手规则")

            // 旧口径：落点 = 点击格 + 面；clip/轴 = FurniturePlacementPlan.orientation
            val expectedCell = Triple(0 + face.modX, 0 + face.modY, 0 + face.modZ)
            val orientation = FurniturePlacementPlan.orientation(GearType.SMALL, face, BlockFace.NORTH)
            assertEquals(expectedCell, Triple(target.x, target.y, target.z), "面 $face 落点应与旧规则一致")
            assertEquals(orientation.axis, target.axis, "面 $face 轴应与旧规则一致")
            assertEquals(orientation.clip, target.clip, "面 $face clip 应与旧规则一致")
            assertEquals(face, target.face)
        }
    }

    @Test
    fun `雪层顶面吸附到雪格自身`() {
        val cells = FakeCells()
        // 雪是可替换方块：落点就是雪格本身
        val target = PlacementHelper.resolve(
            heldCeId = "cogwheel",
            aim = aim(0, 0, 0, BlockFace.UP).copy(snapToSnow = true),
            playerFacing = BlockFace.NORTH,
            cellAt = cells.at,
        )

        assertNotNull(target)
        assertEquals(PlacementHelper.Rule.FACE, target.rule)
        assertEquals(Triple(0, 0, 0), Triple(target.x, target.y, target.z))
    }

    @Test
    fun `手持物不是已知传动件时返回 null`() {
        val cells = FakeCells()
        assertNull(
            PlacementHelper.resolve(
                heldCeId = "oak_table",
                aim = aim(0, 0, 0, BlockFace.UP),
                playerFacing = BlockFace.NORTH,
                cellAt = cells.at,
            ),
        )
    }

    // ---------------------------------------------------------------- 被占格

    @Test
    fun `助手候选全被占时不返回落点`() {
        val cells = FakeCells()
        cells.gear(0, 0, 0, GearType.SMALL, GearAxis.Y)
        // 六个正交邻居全部被占
        for (face in listOf(BlockFace.UP, BlockFace.DOWN, BlockFace.EAST, BlockFace.WEST, BlockFace.NORTH, BlockFace.SOUTH)) {
            cells.occupy(face.modX, face.modY, face.modZ)
        }

        assertNull(
            PlacementHelper.resolve(
                heldCeId = "cogwheel",
                aim = aim(0, 0, 0, BlockFace.EAST, Triple(1.0, 0.2, 0.2)),
                playerFacing = BlockFace.NORTH,
                cellAt = cells.at,
            ),
            "四周都被占时不应给出任何落点",
        )
    }

    @Test
    fun `回退落点被占时不返回落点`() {
        val cells = FakeCells()
        cells.stone(0, 0, 0)
        cells.occupy(0, 1, 0) // 点击面上方那一格被占

        assertNull(
            PlacementHelper.resolve(
                heldCeId = "cogwheel",
                aim = aim(0, 0, 0, BlockFace.UP),
                playerFacing = BlockFace.NORTH,
                cellAt = cells.at,
            ),
        )
    }

    @Test
    fun `斜位旁边已有大齿轮时该候选被拒并换另一个斜位`() {
        val cells = FakeCells()
        cells.gear(0, 0, 0, GearType.LARGE, GearAxis.Y)
        // 第一个斜位 (1,0,-1) 的西邻 (0,0,-1) 摆着一颗大齿轮：会与大齿轮穿插
        cells.gear(0, 0, -1, GearType.LARGE, GearAxis.Y)

        val target = PlacementHelper.resolve(
            heldCeId = "cogwheel",
            aim = aim(0, 0, 0, BlockFace.EAST, Triple(1.0, 0.5, 0.5)),
            playerFacing = BlockFace.NORTH,
            cellAt = cells.at,
        )

        assertNotNull(target)
        assertEquals(PlacementHelper.Rule.DIAGONAL, target.rule)
        assertEquals(Triple(1, 0, 1), Triple(target.x, target.y, target.z), "应换到同侧另一个斜位")
    }

    @Test
    fun `斜位都不可用时回退到普通放置`() {
        val cells = FakeCells()
        cells.gear(0, 0, 0, GearType.LARGE, GearAxis.Y)
        // (0,0,-1) 的大齿轮废掉斜位 (1,0,-1)，(1,0,1) 直接占掉
        cells.gear(0, 0, -1, GearType.LARGE, GearAxis.Y)
        cells.occupy(1, 0, 1)

        val target = PlacementHelper.resolve(
            heldCeId = "cogwheel",
            aim = aim(0, 0, 0, BlockFace.EAST, Triple(1.0, 0.5, 0.5)),
            playerFacing = BlockFace.NORTH,
            cellAt = cells.at,
        )

        assertNotNull(target, "斜位都被占时应退回普通放置，而不是完全没有预览")
        assertEquals(PlacementHelper.Rule.FACE, target.rule)
        assertEquals(Triple(1, 0, 0), Triple(target.x, target.y, target.z))
    }

    // ---------------------------------------------------------------- 帆

    /**
     * 假的帆世界：与 [FakeCells] 分开，因为帆的判据是 [SailPlacement.CellView]
     * （"空的 / 是帆且法线是什么 / 被占"），比传动件多一个"法线"维度。
     */
    private class FakeSails {
        private val cells = HashMap<Triple<Int, Int, Int>, SailPlacement.CellView>()

        /** 在某格放一片帆，法线为 [normal]。 */
        fun sail(x: Int, y: Int, z: Int, normal: SailNormal) {
            cells[Triple(x, y, z)] = SailPlacement.CellView.Sail(normal)
        }

        /** 让某格被普通方块占住。 */
        fun block(x: Int, y: Int, z: Int) {
            cells[Triple(x, y, z)] = SailPlacement.CellView.Blocked
        }

        val view: (Int, Int, Int) -> SailPlacement.CellView = { x, y, z ->
            cells[Triple(x, y, z)] ?: SailPlacement.CellView.Free
        }
    }

    private fun sailClick(
        x: Int, y: Int, z: Int,
        face: BlockFace,
        hit: Triple<Double, Double, Double> = Triple(x + 0.5, y + 0.5, z + 0.5),
    ) = PlacementHelper.sailClick(PlacementHelper.Aim(x, y, z, face, hit.first, hit.second, hit.third))

    private fun placed(resolution: PlacementHelper.SailResolution): PlacementHelper.SailTarget =
        (resolution as? PlacementHelper.SailResolution.Placed)?.target
            ?: fail("期望解出落点，实际是 $resolution")

    @Test
    fun `帆瞄准普通方块时落在点击面外侧并取该面为法线`() {
        val sails = FakeSails()
        sails.block(0, 64, 0)

        val target = placed(
            PlacementHelper.resolveSail("white_sail", sailClick(0, 64, 0, BlockFace.UP), sails.view),
        )

        assertEquals(Triple(0, 65, 0), Triple(target.x, target.y, target.z))
        assertEquals(SailNormal.UP, target.normal, "法线必须是点击面：帆布朝外、背对支撑方块")
        assertEquals(PlacementHelper.SailRule.FACE, target.rule)
        assertEquals(SailIdentity.Colored(SailColor.WHITE), target.identity)
    }

    @Test
    fun `六向都按点击面落在相邻格并取该面为法线`() {
        // 地面(UP) / 吊顶(DOWN) / 四墙(NORTH/SOUTH/WEST/EAST) 各来一遍。
        // 帆的六个固定载体状态与六向 normal 一一对应，这里少测一个方向，
        // 那个方向"放下去朝反了"就只能等玩家发现。
        for (normal in SailNormal.entries) {
            val sails = FakeSails()
            sails.block(0, 64, 0)
            val face = normal.blockFace
            val target = placed(
                PlacementHelper.resolveSail("white_sail", sailClick(0, 64, 0, face), sails.view),
            )
            assertEquals(
                Triple(0 + face.modX, 64 + face.modY, 0 + face.modZ),
                Triple(target.x, target.y, target.z),
                "$normal 的落点必须是点击面外侧一格",
            )
            assertEquals(normal, target.normal, "$normal 的法线必须等于点击面")
        }
    }

    @Test
    fun `薄边命中仍然是续放而不是按侧面翻面`() {
        // 瞄准一片已有帆的**薄边**（法线垂直于薄板，命中面会是某个侧面）：
        // 这仍属于"点在帆上"，必须按帆的平面续放并继承 UP，而不是把点击面当法线。
        // 这条正是"薄边一瞄就翻面"那个 bug 的回归位。
        val sails = FakeSails()
        sails.sail(0, 64, 0, SailNormal.UP)

        val target = placed(
            PlacementHelper.resolveSail("white_sail", sailClick(0, 64, 0, BlockFace.WEST), sails.view),
        )

        assertEquals(SailNormal.UP, target.normal, "点的是帆：法线必须继承，不能变成点击面 WEST")
        assertEquals(PlacementHelper.SailRule.EXTEND, target.rule)
        assertEquals(64, target.y, "平面是 y=64（法线轴 Y），不得上下挪格")
    }

    @Test
    fun `帆续放只在本平面四邻里找并继承被点帆的法线`() {
        val sails = FakeSails()
        // 被点的是朝南的帆（法线轴 Z），所以只允许在 X/Y 平面里续放，不能沿 Z 摞一叠。
        sails.sail(0, 64, 0, SailNormal.SOUTH)

        val target = placed(
            PlacementHelper.resolveSail("white_sail", sailClick(0, 64, 0, BlockFace.NORTH), sails.view),
        )

        assertEquals(SailNormal.SOUTH, target.normal, "必须继承被点帆的法线，而不是点击面")
        assertEquals(PlacementHelper.SailRule.EXTEND, target.rule)
        assertEquals(0, target.z, "不得沿法线轴挪格（那会把帆摞成一叠）")
        assertEquals(0, target.x, "命中格心、距离相同时按固定顺序取第一个面内邻格")
        assertEquals(65, target.y)
    }

    @Test
    fun `帆续放按命中点排序选最近的空位`() {
        val sails = FakeSails()
        sails.sail(0, 64, 0, SailNormal.SOUTH)
        // 命中点贴着自己这一格的西北角 → 应先选西侧 (-1,64,0) 而不是北侧/东侧
        // 注意：sailClick 的 hit 参数是**世界绝对坐标**（缺省值即 x+0.5/y+0.5/z+0.5），
        // 所以格内偏移必须加上格子原点，写成 (0.02, 64.52, 0.02)；
        // 只写 (0.02, 0.52, 0.02) 会被当成世界坐标落在 y=0.52，排序退化成"选下方那一格"。
        val target = placed(
            PlacementHelper.resolveSail(
                "white_sail",
                sailClick(0, 64, 0, BlockFace.NORTH, Triple(0.02, 64.52, 0.02)),
                sails.view,
            ),
        )
        assertEquals(Triple(-1, 64, 0), Triple(target.x, target.y, target.z))
    }

    @Test
    fun `帆续放优先跳过已占格而不是放弃`() {
        val sails = FakeSails()
        sails.sail(0, 64, 0, SailNormal.UP)
        // 命中点偏向南侧，但南邻被占：应继续找其它面内邻格，而不是直接失败
        sails.block(0, 64, 1)

        val target = placed(
            PlacementHelper.resolveSail(
                "red_sail",
                sailClick(0, 64, 0, BlockFace.NORTH, Triple(0.5, 0.52, 0.98)),
                sails.view,
            ),
        )
        assertTrue(target.x != 0 || target.z != 1, "已占格不能作为落点")
        assertEquals(SailNormal.UP, target.normal)
    }

    @Test
    fun `帆平面四邻全占时不放且不回退成按面放`() {
        val sails = FakeSails()
        sails.sail(0, 64, 0, SailNormal.UP) // 法线轴 Y → 面内四邻是北/南/西/东
        sails.block(0, 64, -1)
        sails.block(0, 64, 1)
        sails.block(-1, 64, 0)
        sails.block(1, 64, 0)

        val resolution = PlacementHelper.resolveSail(
            "white_sail",
            sailClick(0, 64, 0, BlockFace.NORTH),
            sails.view,
        )

        // 关键：这里必须是 NoRoom，而不是"按点击面放到 (0,64,-1) 或 (0,65,0)"。
        // 回退成按面放会让新帆的法线从 UP 变成 NORTH —— 也就是玩家说的"帆翻面了"。
        assertEquals(PlacementHelper.SailResolution.NoRoom, resolution)
    }

    @Test
    fun `帆落在被占格时不覆盖原方块`() {
        val sails = FakeSails()
        sails.block(0, 64, 0)
        sails.block(0, 65, 0)

        val resolution = PlacementHelper.resolveSail(
            "white_sail",
            sailClick(0, 64, 0, BlockFace.UP),
            sails.view,
        )

        assertEquals(PlacementHelper.SailResolution.Occupied, resolution)
    }

    @Test
    fun `手持物不是帆时明确报 NotSail`() {
        val sails = FakeSails()
        for (id in listOf("cogwheel", "shaft", "andesite_casing", "sail")) {
            assertEquals(
                PlacementHelper.SailResolution.NotSail,
                PlacementHelper.resolveSail(id, sailClick(0, 64, 0, BlockFace.UP), sails.view),
                id,
            )
        }
        assertEquals(
            PlacementHelper.SailResolution.NotSail,
            PlacementHelper.resolveSail(null, sailClick(0, 64, 0, BlockFace.UP), sails.view),
        )
    }

    @Test
    fun `点击面非六向时明确报 NotFacing`() {
        // 正常游戏不可达（射线永远给六向之一），但修 bug 时要能一眼看出"面读不出来"
        // 而不是被归到 Occupied 让人去查"哪一格被占了"。
        val sails = FakeSails()
        assertEquals(
            PlacementHelper.SailResolution.NotFacing,
            PlacementHelper.resolveSail("white_sail", sailClick(0, 64, 0, BlockFace.SELF), sails.view),
        )
    }

    @Test
    fun `帆框与 16 色走同一条解算但各自保留身份`() {
        val sails = FakeSails()
        sails.block(0, 64, 0)

        val frame = placed(
            PlacementHelper.resolveSail("sail_frame", sailClick(0, 64, 0, BlockFace.UP), sails.view),
        )
        assertEquals(SailIdentity.Frame, frame.identity, "帆框是独立身份，不能被当成某一色的帆")

        val blue = placed(
            PlacementHelper.resolveSail(
                "create:light_blue_sail",
                sailClick(0, 64, 0, BlockFace.UP),
                sails.view,
            ),
        )
        assertEquals(SailIdentity.Colored(SailColor.LIGHT_BLUE), blue.identity)
    }

    @Test
    fun `同一次解算里同一格只读一次`() {
        // 世界在读与读之间会变：判定用一个状态、排序用另一个状态会让落点与可见性矛盾。
        val sails = FakeSails()
        sails.sail(0, 64, 0, SailNormal.UP)
        val reads = HashMap<Triple<Int, Int, Int>, Int>()
        val counting: (Int, Int, Int) -> SailPlacement.CellView = { x, y, z ->
            val key = Triple(x, y, z)
            reads[key] = (reads[key] ?: 0) + 1
            sails.view(x, y, z)
        }

        PlacementHelper.resolveSail("white_sail", sailClick(0, 64, 0, BlockFace.NORTH), counting)

        for ((cell, n) in reads) {
            assertEquals(1, n, "$cell 被读了 $n 次")
        }
    }
}
