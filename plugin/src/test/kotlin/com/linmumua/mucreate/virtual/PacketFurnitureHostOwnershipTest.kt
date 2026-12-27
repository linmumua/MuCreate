package com.linmumua.mucreate.virtual

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 家具托管的所有权与根映射（[PacketFurnitureHost]）。
 *
 * 这组测试锁的是"**不要把别人的东西当成自己的**"，它直接对应两类真实事故：
 * - **过期根映射**：覆盖登记/换根/声明零根之后，旧 UUID 仍留在 `byRootUuid`/`rootOwner` 里，
 *   于是 `owns(旧UUID)` 永远返回 true —— 迁移代码据此认定"这个实体是我的"并去做破坏性操作；
 * - **盲覆他人所有权**：拆除/替换时不校验归属，把另一模块刚登记的那一件从表里抹掉。
 *
 * 每条用例都用独立的随机世界 UUID + 独立格位，彼此不共享状态。
 *
 * @author linmumua
 */
class PacketFurnitureHostOwnershipTest {

    private fun cell(x: Int, y: Int = 70, z: Int = 10): PacketFurnitureHost.Cell =
        PacketFurnitureHost.Cell(UUID.randomUUID(), x, y, z)

    private fun host() = PacketFurnitureHost

    @Test
    fun `覆盖登记后旧根映射必须失效`() {
        val h = host()
        val at = cell(1)
        h.register(at, "shaft", null, PacketFurnitureHost.Pose(0f), ownerTag = "A")
        val oldRoot = UUID.randomUUID()
        assertTrue(h.observeRealRoot(at, oldRoot, "A"))
        assertTrue(h.owns(oldRoot))

        // 同格位换件：新记录从 UNKNOWN 起步，不继承任何根证据
        val replaced = h.register(at, "cogwheel", null, PacketFurnitureHost.Pose(90f), ownerTag = "A")
        assertEquals("cogwheel", replaced.furnitureId)
        assertEquals(PacketFurnitureHost.RootKind.UNKNOWN, replaced.rootKind)
        assertFalse(h.owns(oldRoot), "覆盖登记后旧 UUID 不能再被认成本插件的根")
        assertNull(h.cellOfRoot(oldRoot))
    }

    @Test
    fun `登记时归属不匹配则不改动任何记录`() {
        val h = host()
        val at = cell(2)
        h.register(at, "shaft", null, PacketFurnitureHost.Pose(0f), ownerTag = "A")

        // 另一个模块想直接覆盖：必须被挡下，且原记录原样保留
        val result = h.register(
            at, "cogwheel", null, PacketFurnitureHost.Pose(0f),
            ownerTag = "B", expectedOwnerTag = "B",
        )
        assertEquals("shaft", result.furnitureId, "归属不匹配时返回的必须是原记录")
        assertEquals("A", h.lookup(at)?.ownerTag)
        assertNotNull(h.lastFailure, "拒绝要有明确原因")
    }

    @Test
    fun `拆除校验归属不匹配时不注销`() {
        val h = host()
        val at = cell(3)
        h.register(at, "shaft", null, PacketFurnitureHost.Pose(0f), ownerTag = "A")

        assertTrue(h.release(at, "B").isEmpty(), "不属于 B 的记录不能被 B 拆掉")
        assertNotNull(h.lookup(at), "记录必须仍在")
        assertNotNull(h.lastFailure)

        // 归属正确才真的注销
        h.release(at, "A")
        assertNull(h.lookup(at))
    }

    @Test
    fun `不校验归属的旧签名保持原有行为`() {
        val h = host()
        val at = cell(4)
        h.register(at, "shaft", null, PacketFurnitureHost.Pose(0f), ownerTag = "A")
        h.release(at)
        assertNull(h.lookup(at), "release(cell) 必须保持旧的直接注销语义")
        // 不存在的格位用旧签名也不报错
        assertTrue(h.release(at).isEmpty())
    }

    @Test
    fun `声明零真实根会作废根映射`() {
        val h = host()
        val at = cell(5)
        h.register(at, "shaft", null, PacketFurnitureHost.Pose(0f), ownerTag = "A")
        val root = UUID.randomUUID()
        h.observeRealRoot(at, root, "A")
        assertTrue(h.owns(root))

        assertTrue(h.declarePacketOnly(at))
        assertEquals(PacketFurnitureHost.RootKind.PACKET_ONLY, h.lookup(at)?.rootKind)
        assertFalse(h.owns(root), "声明零真实根后旧 UUID 不能再被认成根")
    }

    @Test
    fun `换根会清掉旧的根映射`() {
        val h = host()
        val at = cell(6)
        h.register(at, "shaft", null, PacketFurnitureHost.Pose(0f), ownerTag = "A")
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        h.observeRealRoot(at, first, "A")
        h.observeRealRoot(at, second, "A")

        assertFalse(h.owns(first), "换根后旧 UUID 必须失效")
        assertTrue(h.owns(second))
        assertEquals(at, h.cellOfRoot(second))
    }

    @Test
    fun `已被别处重新指认的根映射不会被误清`() {
        val h = host()
        val a = cell(7)
        val b = cell(8)
        val shared = UUID.randomUUID()
        // 同一 ownerTag 在两格上先后认领同一 UUID：后一次会把 byRootUuid 指到 b
        h.register(a, "shaft", null, PacketFurnitureHost.Pose(0f), ownerTag = "A")
        h.register(b, "shaft", null, PacketFurnitureHost.Pose(0f), ownerTag = "A")
        h.observeRealRoot(a, shared, "A")
        h.observeRealRoot(b, shared, "A")
        assertEquals(b, h.cellOfRoot(shared))

        // 覆盖 a 时只允许清"仍指向 a"的行；此时它已指向 b，必须保留
        h.register(a, "cogwheel", null, PacketFurnitureHost.Pose(0f), ownerTag = "A")
        assertTrue(h.owns(shared), "已被 b 指认的根映射不能被 a 的覆盖误清")
        assertEquals(b, h.cellOfRoot(shared))
    }

    @Test
    fun `他人名下的根映射不会被覆盖登记抢走`() {
        val h = host()
        val at = cell(9)
        val root = UUID.randomUUID()
        h.register(at, "shaft", null, PacketFurnitureHost.Pose(0f), ownerTag = "A")
        h.observeRealRoot(at, root, "A")

        // B 直接覆盖这一格（旧签名不校验归属）：A 的根映射应随记录一起失效，
        // 但绝不能变成"B 拥有 root"—— 新记录必须是 UNKNOWN 且不持有任何根
        val replaced = h.register(at, "cogwheel", null, PacketFurnitureHost.Pose(0f), ownerTag = "B")
        assertNull(replaced.rootUuid)
        assertEquals(PacketFurnitureHost.RootKind.UNKNOWN, replaced.rootKind)
        assertFalse(h.owns(root))
        assertNull(h.ownerOfRoot(root))
    }
}
