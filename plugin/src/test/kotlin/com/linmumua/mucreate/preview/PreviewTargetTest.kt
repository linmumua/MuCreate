package com.linmumua.mucreate.preview

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.placement.PlacementHelper
import com.linmumua.mucreate.sail.SailColor
import com.linmumua.mucreate.sail.SailIdentity
import com.linmumua.mucreate.sail.SailNormal
import org.bukkit.block.BlockFace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 预览快照的**搬运**与新鲜度规则测试。
 *
 * 锁的是"预览位置 == 放置位置"这条需求的两个前提：
 * 1. **搬运**：快照里的渲染状态必须由落点（[PlacementHelper.PlacementTarget]）经 [toPreviewState]
 *    搬出来，坐标逐字段一致 —— 一旦搬错（把 z 抄成 x、或按"格子中心取整"重算一遍），
 *    放置端拿到的格与玩家眼睛看到的格就不再是同一格；
 * 2. **新鲜度**：放置端只允许复用还新鲜的快照（[PreviewTarget.isFresh]）。判据写反就会拿一份
 *    玩家早已转开视线的落点去写世界，那比重做一次射线更糟，因为它"看起来"有权威。
 *
 * 纯函数，不需要起服务器。
 *
 * @author linmumua
 */
class PreviewTargetTest {

    private companion object {
        /** 测试固定世界名。 */
        const val WORLD = "world"

        /** 手持传动件的 CE id：`cogwheel` 是小齿轮（有齿圈），啮合相位才会随落点格变化。 */
        const val CE_ID = "cogwheel"
    }

    /**
     * 真实落点：与 `PlacementHelper.resolve` 的输出同构（落点格 + 轴 + clip + 等效点击面 + 规则）。
     *
     * 坐标刻意取 `x = -7, y = 71, z = 13`：
     * - **负数**：任何"格子中心取整"的二次换算都会得出不同的值
     *   （`(x + 0.5).toInt()` 截断成 -6，`floor` 才是 -7），于是"有没有偷偷重算坐标"可被断言；
     * - **三轴互不相等**：搬运时把 y 抄成 z、z 抄成 x 这类错位一定会露馅；
     * - `x + z = 6` 为偶数：轴 Y 的小齿轮啮合相位必须是 22.5（对标 Create，见
     *   [com.linmumua.mucreate.model.RotationDrive.meshPhase]）。
     */
    private fun placementTarget(
        x: Int = -7,
        y: Int = 71,
        z: Int = 13,
        axis: GearAxis = GearAxis.Y,
    ): PlacementHelper.PlacementTarget = PlacementHelper.PlacementTarget(
        x, y, z,
        axis = axis,
        clip = "spin",
        face = BlockFace.UP,
        rule = PlacementHelper.Rule.FACE,
    )

    /**
     * 一份快照，**渲染状态由落点搬运而来**（[toPreviewState]），不手写。
     *
     * 为什么不手写 [PreviewState]：那等于把"落点格"和"渲染坐标"各抄一遍，再断言两者相等 ——
     * 搬运逻辑写错（漏掉一个字段、按格子中心重算坐标、相位恒 0）也照样通过，
     * 测试永远是绿的却什么都没验证。现在期望值只来自 [PlacementHelper.PlacementTarget]，
     * 渲染状态必须由真实搬运函数产生，任何搬运错误都会让下面的断言变红。
     */
    private fun snapshot(
        timestamp: Long,
        target: PlacementHelper.PlacementTarget = placementTarget(),
    ): PreviewTarget = PreviewTarget(
        state = target.toPreviewState(WORLD, CE_ID),
        placement = target,
        timestamp = timestamp,
    )

    // ---------------------------------------------------------------- 新鲜度

    @Test
    fun `存活期内的快照可用`() {
        val s = snapshot(1_000L)
        assertTrue(s.isFresh(1_000L, 250L), "刚写入的快照必须可用")
        assertTrue(s.isFresh(1_200L, 250L), "200ms 后仍在 250ms 存活期内")
    }

    @Test
    fun `超过存活期的快照必须作废`() {
        val s = snapshot(1_000L)
        // 边界：正好 250ms 仍算新鲜（预览每 tick 刷新，卡到边界说明 tick 还在跑）
        assertTrue(s.isFresh(1_250L, 250L), "恰好等于存活期时应按新鲜处理")
        assertFalse(s.isFresh(1_251L, 250L), "超过存活期 1ms 即作废，不能拿去放置")
        assertFalse(s.isFresh(10_000L, 250L), "明显过期的快照绝不能复用")
    }

    @Test
    fun `时钟回拨时不因时间源异常而作废`() {
        // 快照时间戳来自上一次 tick，若时间源回拨，now - timestamp 会是负数；
        // 这时宁可放过一次，也不要让玩家右键永远放不下去。
        val s = snapshot(1_000L)
        assertTrue(s.isFresh(900L, 250L), "时间戳在未来应按新鲜处理")
    }

    // ---------------------------------------------------------------- 搬运

    @Test
    fun `快照坐标就是落点格且由 toPreviewState 搬运而来`() {
        // 期望值是字面量（不是再从夹具抄一遍），所以搬运写错时这里会红。
        val s = snapshot(1_000L)

        // 1) 放置端读的便捷访问器 = 落点格
        assertEquals(-7, s.x)
        assertEquals(71, s.y)
        assertEquals(13, s.z)
        assertEquals(WORLD, s.world)
        assertEquals(CE_ID, s.ceId)

        // 2) 渲染状态与落点必须指向同一格：toPreviewState 是搬运而非重算。
        //    把 x = -7 按"格子中心取整"重算会得到 -6，抄错轴会得到 71/13 互换 —— 都在这里露馅。
        assertEquals(s.placement.x, s.state.x, "渲染 X 必须等于落点 X")
        assertEquals(s.placement.y, s.state.y, "渲染 Y 必须等于落点 Y")
        assertEquals(s.placement.z, s.state.z, "渲染 Z 必须等于落点 Z")
        assertEquals(s.placement.axis, s.state.axis, "渲染轴向必须来自解算结果")
        assertEquals(WORLD, s.state.world)
        assertEquals(CE_ID, s.state.ceId)
    }

    @Test
    fun `啮合相位按落点格算出而不是常量`() {
        // 轴 Y 时相位看平面内坐标和 x+z 的奇偶（对标 Create 的 rotationOffset.shouldOffset）：
        // 偶数 → 22.5，奇数 → 0（小齿轮）。两个落点只差一格，相位必须跟着变 ——
        // 于是"toPreviewState 真的用落点坐标算了相位"可被断言，而不是恒 0 或恒一个常量。
        val even = snapshot(1_000L, placementTarget(x = -7, y = 71, z = 13)) // -7 + 13 = 6，偶
        val odd = snapshot(1_000L, placementTarget(x = -7, y = 71, z = 14)) // -7 + 14 = 7，奇

        assertEquals(22.5f, even.state.phase, "偶数格应取半齿 22.5°")
        assertEquals(0f, odd.state.phase, "奇数格的小齿轮不偏移")

        // 相位只影响渲染，不能反过来改落点格
        assertEquals(-7, odd.x)
        assertEquals(14, odd.z)
        assertEquals(odd.placement.z, odd.state.z)
    }

    // ---------------------------------------------------------------- 帆快照

    private fun sailTarget(
        x: Int = -3,
        y: Int = 70,
        z: Int = 5,
        normal: SailNormal = SailNormal.UP,
        timestamp: Long = 1_000L,
        ceId: String = "white_sail",
    ): SailPreviewTarget = SailPreviewTarget(
        world = WORLD,
        x = x, y = y, z = z,
        ceId = ceId,
        normal = normal,
        timestamp = timestamp,
    )

    @Test
    fun `帆快照的新鲜度判据与传动件完全一致`() {
        // 同一个 SNAPSHOT_TTL_MILLIS 供两条链路共用：分开写两份阈值必然漂移，
        // 表现就是"帆的预览早就没了，右键却还能按它放下"。
        val s = sailTarget()
        assertTrue(s.isFresh(1_000L, 250L))
        assertTrue(s.isFresh(1_250L, 250L), "恰好等于存活期按新鲜处理")
        assertFalse(s.isFresh(1_251L, 250L))
        assertFalse(s.isFresh(60_000L, 250L))
    }

    @Test
    fun `帆快照原样保存身份与法线`() {
        // 放置端要拿这两个值去写 CE 方块的 id 与 normal 属性；
        // 任何一个被"按点击面重算"都会让放置结果与预览相反。
        val s = sailTarget(x = -3, y = 70, z = 5, normal = SailNormal.WEST, ceId = "red_sail")
        assertEquals(-3, s.x)
        assertEquals(70, s.y)
        assertEquals(5, s.z)
        assertEquals("red_sail", s.ceId)
        assertEquals(SailNormal.WEST, s.normal)
        assertEquals(WORLD, s.world)
    }

    @Test
    fun `帆的渲染状态由落点搬运而来且带几何姿态`() {
        // 与传动件那条"搬运而非重算"同一意图：渲染坐标必须等于落点格，
        // 姿态必须由 SailPose 给出（非 null）—— 帆没有它就会画在格子中心、与碰撞差半格。
        val target = PlacementHelper.SailTarget(
            x = -3, y = 70, z = 5,
            identity = SailIdentity.Colored(SailColor.CYAN),
            normal = SailNormal.NORTH,
            rule = PlacementHelper.SailRule.EXTEND,
        )
        val state = target.toPreviewState(WORLD)

        assertEquals(target.x, state.x)
        assertEquals(target.y, state.y)
        assertEquals(target.z, state.z)
        assertEquals("cyan_sail", state.ceId, "模型 id 取的是身份，不是手持物品的别名")
        assertEquals(SailNormal.NORTH.axis, state.axis)
        assertEquals(0f, state.phase, "帆不参与齿轮的啮合半齿错位")
        assertNotNull(state.sail, "帆必须有几何姿态（帆布不在模型原点）")

        // 姿态不可退化：四元数长度为 1
        // JOML 的 Quaternionf 只提供 lengthSquared()，范数要自己开方
        assertEquals(1.0, kotlin.math.sqrt(state.sail!!.rotation.lengthSquared().toDouble()), 1.0e-6)
    }

    @Test
    fun `帆框身份搬运成自己的模型 id`() {
        val target = PlacementHelper.SailTarget(
            x = 0, y = 0, z = 0,
            identity = SailIdentity.Frame,
            normal = SailNormal.DOWN,
            rule = PlacementHelper.SailRule.FACE,
        )
        assertEquals("sail_frame", target.toPreviewState(WORLD).ceId)
    }
}
