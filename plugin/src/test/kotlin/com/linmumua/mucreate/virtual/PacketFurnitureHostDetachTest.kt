package com.linmumua.mucreate.virtual

import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `PacketFurnitureHost.detachDisplays` 的**契约**测试：只摘视觉、不丢身份。
 *
 * ## 为什么这条不变式必须钉住
 *
 * 区块卸载/重载时视觉必须能重建，而「重建用哪件物品、什么姿态、什么碰撞」全靠
 * 台账里的持久字段。若卸载走了 `release`（拆除语义，会删记录），台账一删，
 * 重启或重载后就再也无法知道这格原本是哪一件 —— 这是真实发生过的身份丢失。
 *
 * 因此本文件钉死两条对照：
 * - `detachDisplays` → 记录、所有权表、全部持久字段**逐一保持不变**；
 * - `release` → 记录**确实消失**（证明两者不是同一语义，不能被互换使用）。
 *
 * 只用 `Cell(UUID, x, y, z)` 构造格位，不依赖 `World`/`Bukkit`，属纯逻辑测试；
 * 展示实体成员本身不在此测试（`addDisplay` 需要真实登记实体），
 * 成员列表为空时的行为同样被覆盖（应当返回空且不改动记录）。
 */
class PacketFurnitureHostDetachTest {

    /** 固定的世界标识：`Cell` 只按 UUID + 坐标定位，不需要真实世界。 */
    private val worldId: UUID = UUID.fromString("00000000-0000-0000-0000-00000000abcd")

    private val owner = "preserve"

    private fun cell(x: Int = 10, y: Int = 64, z: Int = -3) = PacketFurnitureHost.Cell(worldId, x, y, z)

    @BeforeTest
    fun reset() {
        // Host 是全局单例，测试之间必须清干净，避免顺序耦合
        PacketFurnitureHost.clear()
    }

    @AfterTest
    fun cleanup() {
        PacketFurnitureHost.clear()
    }

    /** 登记一条带完整持久字段的记录，便于逐字段比对。 */
    private fun seed(cell: PacketFurnitureHost.Cell) {
        PacketFurnitureHost.register(
            cell = cell,
            furnitureId = "sail_white",
            variant = "wall",
            pose = PacketFurnitureHost.Pose(yaw = 90f, pitch = 12.5f, baseY = 64.25),
            collision = listOf(PacketFurnitureHost.Box(0.0, 0.0, 0.0, 1.0, 1.0, 0.0625)),
            interaction = PacketFurnitureHost.Interaction(
                hitbox = PacketFurnitureHost.Box(0.1, 0.1, 0.0, 0.9, 0.9, 0.0625),
                key = "preserve.open",
            ),
            visualSource = PacketFurnitureHost.VisualSource.PLUGIN_PACKET,
            ownerTag = owner,
        )
    }

    @Test
    fun `detachDisplays 保留记录与全部持久字段`() {
        val cell = cell()
        seed(cell)
        val before = assertNotNull(PacketFurnitureHost.lookup(cell))

        val detached = PacketFurnitureHost.detachDisplays(cell, owner)

        assertTrue(detached.isEmpty(), "本条记录没有成员时 detach 应返回空列表")
        val after = assertNotNull(PacketFurnitureHost.lookup(cell), "detach 不得删除记录")
        assertTrue(before === after, "必须是同一条记录对象，不能重建后替换")

        assertEquals("sail_white", after.furnitureId)
        assertEquals("wall", after.variant)
        assertEquals(90f, after.pose.yaw)
        assertEquals(12.5f, after.pose.pitch)
        assertEquals(64.25, after.pose.baseY)
        assertEquals(1, after.collision.size, "碰撞盒必须保留")
        assertEquals(0.0625, after.collision[0].maxZ)
        assertEquals("preserve.open", after.interaction.key, "交互路由键必须保留")
        assertNotNull(after.interaction.hitbox, "交互盒必须保留")
        assertEquals(PacketFurnitureHost.VisualSource.PLUGIN_PACKET, after.visualSource)
        assertEquals(owner, after.ownerTag, "归属标记必须保留（否则后续拆除会被拒）")
        assertTrue(after.displays.isEmpty(), "成员列表应被摘空")
    }

    @Test
    fun `detachDisplays 不改动真实根所有权`() {
        val cell = cell(1, 2, 3)
        seed(cell)
        val rootUuid = UUID.fromString("11111111-2222-3333-4444-555555555555")
        assertTrue(
            PacketFurnitureHost.observeRealRoot(cell, rootUuid, owner),
            "登记真实根应成功",
        )

        PacketFurnitureHost.detachDisplays(cell, owner)

        assertTrue(PacketFurnitureHost.owns(rootUuid), "detach 不得解除 UUID 认领")
        assertEquals(cell, PacketFurnitureHost.cellOfRoot(rootUuid), "UUID → 格位映射必须保留")
        assertEquals(owner, PacketFurnitureHost.ownerOfRoot(rootUuid), "认领者标记必须保留")
        val record = assertNotNull(PacketFurnitureHost.lookup(cell))
        assertEquals(PacketFurnitureHost.RootKind.REAL_ENTITY, record.rootKind)
        assertEquals(rootUuid, record.rootUuid)
    }

    @Test
    fun `detachDisplays 在归属不匹配时零改动`() {
        val cell = cell(4, 5, 6)
        seed(cell)

        val detached = PacketFurnitureHost.detachDisplays(cell, "someone-else")

        assertTrue(detached.isEmpty(), "归属不匹配必须返回空")
        val record = assertNotNull(PacketFurnitureHost.lookup(cell), "归属不匹配不得删除记录")
        assertEquals(owner, record.ownerTag, "归属不得被改写")
        assertTrue(
            PacketFurnitureHost.lastFailure?.contains("拒绝") == true,
            "必须留下拒绝原因：${PacketFurnitureHost.lastFailure}",
        )
    }

    @Test
    fun `detachDisplays 对未登记格位返回空并记录原因`() {
        val cell = cell(7, 8, 9)
        val detached = PacketFurnitureHost.detachDisplays(cell, owner)

        assertTrue(detached.isEmpty())
        assertNull(PacketFurnitureHost.lookup(cell), "未登记格位不应被创建出新记录")
        assertTrue(
            PacketFurnitureHost.lastFailure?.contains("没有登记记录") == true,
            "必须留下原因：${PacketFurnitureHost.lastFailure}",
        )
    }

    @Test
    fun `detachDisplays 可重复调用且幂等`() {
        val cell = cell(11, 12, 13)
        seed(cell)

        PacketFurnitureHost.detachDisplays(cell, owner)
        val second = PacketFurnitureHost.detachDisplays(cell, owner)

        assertTrue(second.isEmpty(), "第二次 detach 应返回空（成员已摘空）")
        assertNotNull(PacketFurnitureHost.lookup(cell), "幂等调用不得删除记录")
    }

    @Test
    fun `对照 release 会删除记录 detach 不会`() {
        val detachCell = cell(20, 30, 40)
        val releaseCell = cell(21, 30, 40)
        seed(detachCell)
        seed(releaseCell)

        PacketFurnitureHost.detachDisplays(detachCell, owner)
        PacketFurnitureHost.release(releaseCell, owner)

        assertNotNull(PacketFurnitureHost.lookup(detachCell), "detach：记录必须留下")
        assertNull(PacketFurnitureHost.lookup(releaseCell), "release：记录必须消失")
    }

    @Test
    fun `release 归属不匹配时同样零改动`() {
        val cell = cell(50, 60, 70)
        seed(cell)
        val rootUuid = UUID.fromString("99999999-8888-7777-6666-555555555555")
        PacketFurnitureHost.observeRealRoot(cell, rootUuid, owner)

        val released = PacketFurnitureHost.release(cell, "someone-else")

        assertTrue(released.isEmpty(), "归属不匹配的拆除必须返回空")
        assertNotNull(PacketFurnitureHost.lookup(cell), "归属不匹配不得删除记录")
        assertTrue(PacketFurnitureHost.owns(rootUuid), "归属不匹配不得解除 UUID 认领")
    }
}
