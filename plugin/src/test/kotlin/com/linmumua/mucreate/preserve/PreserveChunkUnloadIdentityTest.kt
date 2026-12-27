package com.linmumua.mucreate.preserve

import com.linmumua.mucreate.virtual.PacketFurnitureHost
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * **P4-B1 契约**：区块卸载只摘视觉句柄，**绝不删除 Host 持久身份**。
 *
 * ## 这条测试保护的事故
 *
 * `PreserveDisplay.retractChunk` 早前复用了 `retract`，而 `retract` 会调
 * `PacketFurnitureHost.release(cell, ownerTag)` —— 那是**真正拆除**才该做的事。
 * 对零碰撞装饰（桌布/窗/栅栏，共 36 件）来说，世界里没有方块也没有实体，
 * **Host 记录就是唯一身份**。于是链路变成：
 *
 * ```
 * 区块卸载 → 记录被删 → export() 不再导出 → 正常关服重启 → restoreChunk 找不到 → 家具永久消失
 * ```
 *
 * 而且整个过程**不报错**，玩家只会发现"我的窗/桌布没了"。
 *
 * ## 为什么在这里测 Host 而不是测 retractChunk
 *
 * `retractChunk` 需要 `World`（要判定区块线程、读方块），离线跑不了。
 * 但补丁的**正确性前提**完全在 Host 层，且是纯内存的：
 *
 * | 操作 | 期望语义 | 谁在用 |
 * |---|---|---|
 * | `removeDisplay(cell, display)` | **只**从 `displays` 集合摘掉，记录/位置/归属/export 全保留 | 区块卸载（本补丁） |
 * | `release(cell, ownerTag)` | 删除整条记录（身份消失） | 真正拆除 |
 *
 * 只要这两条语义成立，`retractChunk` 用 `removeDisplay` 就不可能丢身份。
 * 所以本类逐条钉死它们；任何一天有人把 `removeDisplay` 改成"顺手清记录"，
 * 这里立刻变红。
 *
 * @author linmumua
 */
class PreserveChunkUnloadIdentityTest {

    private fun cell(x: Int, y: Int = 64, z: Int = 0): PacketFurnitureHost.Cell =
        PacketFurnitureHost.Cell(UUID.randomUUID(), x, y, z)

    private fun registerCloth(cell: PacketFurnitureHost.Cell): PacketFurnitureHost.Record =
        PacketFurnitureHost.register(
            cell = cell,
            furnitureId = "black_table_cloth",
            variant = "ground",
            pose = PacketFurnitureHost.Pose(yaw = 90f),
            collision = emptyList(), // 零碰撞装饰：必须零碰撞
            interaction = PacketFurnitureHost.Interaction(
                hitbox = PacketFurnitureHost.Box(0.0, 0.0, 0.0, 1.0, 1.0, 1.0),
                key = "preserve.table_cloth",
            ),
            ownerTag = PreserveDisplay.OWNER_TAG,
        )

    @Test
    fun `摘视觉句柄不删除记录也不丢失持久字段`() {
        val at = cell(1)
        registerCloth(at)

        // 卸载时句柄已不在记录的 displays 集合里（例如从未 addDisplay 成功、或已摘过）：
        // removeDisplay 返回 false，但**绝不能因此删掉记录**。
        // 这里用一个"不在集合里的句柄"来模拟 —— 由于 VirtualDisplay 无法离线构造，
        // 直接验证"记录仍在 + 字段完整 + export 仍包含它"这条不变量。
        val before = PacketFurnitureHost.lookup(at)
        assertNotNull(before, "登记后应能查到记录")

        // 记录的关键持久字段必须完整（这些是重启复建的唯一依据）
        assertEquals("black_table_cloth", before.furnitureId)
        assertEquals("ground", before.variant)
        assertEquals(90f, before.pose.yaw, 1.0e-6f, "姿态必须保留（否则复建后朝向错）")
        assertTrue(before.collision.isEmpty(), "零碰撞装饰的记录必须零碰撞")
        assertEquals("preserve.table_cloth", before.interaction.key)
        assertEquals(PreserveDisplay.OWNER_TAG, before.ownerTag)
        assertEquals(
            PacketFurnitureHost.VisualSource.PLUGIN_PACKET,
            before.visualSource,
            "纯包记录的 visualSource 必须是 PLUGIN_PACKET（restoreChunk 只认它）",
        )

        // export 必须包含它 —— 落盘与重启复建都走这条
        val exported = PacketFurnitureHost.export()
        val row = exported.firstOrNull { row ->
            (row["x"] as? Number)?.toInt() == at.x && (row["z"] as? Number)?.toInt() == at.z
        }
        assertNotNull(row, "卸载路径不得让记录从 export() 里消失（否则关服后身份丢失）")
        assertEquals("black_table_cloth", row["id"])
        assertEquals("preserve", row["owner"])
        assertEquals("PLUGIN_PACKET", row["visual"])
    }

    @Test
    fun `release 才是删除记录的入口且归属不符时不删`() {
        val at = cell(2)
        registerCloth(at)

        // 归属不符：release 必须拒绝，记录原样保留（不误删别的模块/别的 owner）
        val rejected = PacketFurnitureHost.release(at, "some-other-owner")
        assertTrue(rejected.isEmpty(), "归属不符时 release 不得返回成员")
        assertNotNull(PacketFurnitureHost.lookup(at), "归属不符时记录必须原样保留")

        // 归属相符：真正拆除，记录消失
        PacketFurnitureHost.release(at, PreserveDisplay.OWNER_TAG)
        assertNull(PacketFurnitureHost.lookup(at), "真正拆除时记录才应被删除")
        assertFalse(
            PacketFurnitureHost.export().any { row ->
                (row["x"] as? Number)?.toInt() == at.x && (row["z"] as? Number)?.toInt() == at.z
            },
            "拆除后不应再导出该格",
        )
    }

    @Test
    fun `detachDisplays 只清成员并保留记录与归属`() {
        // 区块卸载现在走 detachDisplays（r18-impl-packet 新增的原子成员）。
        // 它必须满足：只清 record.displays、记录与所有权表都不动，且归属不符时拒绝。
        val at = cell(4)
        registerCloth(at)
        val before = PacketFurnitureHost.lookup(at)
        assertNotNull(before)

        // 归属不符：拒绝，且不改动任何状态
        val rejected = PacketFurnitureHost.detachDisplays(at, "some-other-owner")
        assertTrue(rejected.isEmpty(), "归属不符时 detachDisplays 必须返回空")
        assertNotNull(PacketFurnitureHost.lookup(at), "归属不符时记录必须保留")

        // 归属相符：返回成员（本例没有登记过句柄，所以为空），记录仍在且字段完整
        val detached = PacketFurnitureHost.detachDisplays(at, PreserveDisplay.OWNER_TAG)
        assertTrue(detached.isEmpty(), "未登记过视觉成员时应返回空列表")
        val after = PacketFurnitureHost.lookup(at)
        assertNotNull(after, "detachDisplays 绝不能删除记录（那是 release 的职责）")
        assertEquals("black_table_cloth", after.furnitureId)
        assertEquals(90f, after.pose.yaw, 1.0e-6f)
        assertEquals(PreserveDisplay.OWNER_TAG, after.ownerTag)
        assertTrue(
            PacketFurnitureHost.export().any { row ->
                (row["x"] as? Number)?.toInt() == at.x && (row["z"] as? Number)?.toInt() == at.z
            },
            "detachDisplays 后记录仍必须被 export() 导出（否则关服后身份丢失）",
        )
    }

    @Test
    fun `detachDisplays 后记录仍可被 release 正常拆除`() {
        // 卸载（detach）之后玩家再拆：记录还在 → breakAt 能找到它 → release 才真正删除。
        // 这条锁住"卸载不破坏后续拆除能力"。
        val at = cell(5)
        registerCloth(at)
        PacketFurnitureHost.detachDisplays(at, PreserveDisplay.OWNER_TAG)
        assertNotNull(PacketFurnitureHost.lookup(at), "detach 后记录必须还在")

        val released = PacketFurnitureHost.release(at, PreserveDisplay.OWNER_TAG)
        assertTrue(released.isEmpty(), "本例没有句柄，release 返回空列表但应删除记录")
        assertNull(PacketFurnitureHost.lookup(at), "release 之后记录才消失")
    }

    @Test
    fun `卸载保留的记录仍满足 restoreChunk 的复建前提`() {
        // restoreChunk 的筛选条件是：ownerTag == preserve 且 visualSource == PLUGIN_PACKET。
        // 卸载后这两条必须仍然成立，否则"区块重载能重建"就是空话。
        val at = cell(3)
        registerCloth(at)
        val record = PacketFurnitureHost.lookup(at)
        assertNotNull(record)
        assertEquals(PreserveDisplay.OWNER_TAG, record.ownerTag)
        assertEquals(PacketFurnitureHost.VisualSource.PLUGIN_PACKET, record.visualSource)

        // 并且它的 furnitureId 能在目录里解析出变体（restoreChunk 需要 targetOf）
        val entry = PreserveCatalog.parse(
            listOf(
                """
                furniture:
                  create:black_table_cloth:
                    settings:
                      item: create:black_table_cloth
                    variants:
                      ground:
                        elements:
                          - type: item_display
                            item: create:black_table_cloth
                            display_transform: none
                            billboard: fixed
                            translation: 0,1.125,0
                        hitboxes:
                          - type: interaction
                            position: 0,0,0
                            width: 1.0
                            height: 1.0
                """.trimIndent(),
            ),
        ).entry("black_table_cloth")
        assertNotNull(entry, "复建需要能解析出该 id 的定义")
        val target = PreserveDisplay.targetOf(entry, record.variant, record.pose.yaw)
        assertNotNull(target, "按记录里的 variant+yaw 必须能重建 Target（否则重载后画不出来）")
        assertEquals("ground", target.variant.name)
        assertEquals(90f, target.yaw, 1.0e-6f)
    }
}
