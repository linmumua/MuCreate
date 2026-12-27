package com.linmumua.mucreate.sail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 旧 CE 家具帆 → 新 CE 方块帆的**转换表**（纯函数部分）。
 *
 * ## 这些用例保护什么
 *
 * 迁移一旦把变体映射错，玩家世界里已经摆好的帆会在升级后**静默翻面或偏移**，
 * 而且迁移是一次性的 —— 转错了很难回退。所以：
 *
 * - 映射按"保持玩家现在看到的样子"来钉（ground→UP、ceiling→DOWN、wall→yaw）；
 * - **未知变体必须明确失败**，不许默认成 ground（把一个挂顶帆猜成地面帆会当场翻面）。
 *
 * 所有权（UUID 凭据）与"预检→快照→放方块→成功后才删旧根"的顺序在
 * [SailMigration.apply] 里，需要真实世界与 CE 实体，属实机验收范围，
 * 本文件只钉纯映射与快照形状。
 *
 * @author linmumua
 */
class SailMigrationTest {

    @Test
    fun `地面变体转成 UP`() {
        val conversion = SailMigration.convert("create:white_sail", "ground", 0f)!!
        assertEquals(SailIdentity.Colored(SailColor.WHITE), conversion.identity)
        assertEquals(SailNormal.UP, conversion.normal)
        assertEquals("create:white_sail", conversion.legacyCeId)
        assertEquals("ground", conversion.variant)
    }

    @Test
    fun `天花板变体转成 DOWN 且与 yaw 无关`() {
        for (yaw in listOf(0f, 90f, 180f, 270f)) {
            assertEquals(SailNormal.DOWN, SailMigration.convert("create:red_sail", "ceiling", yaw)!!.normal)
        }
    }

    @Test
    fun `贴墙变体按 yaw 取水平法线`() {
        // 与 FurniturePlacementPlan.wallYaw 的逆同一口径：南 0 / 西 90 / 北 180 / 东 270
        assertEquals(SailNormal.SOUTH, SailMigration.convert("create:blue_sail", "wall", 0f)!!.normal)
        assertEquals(SailNormal.WEST, SailMigration.convert("create:blue_sail", "wall", 90f)!!.normal)
        assertEquals(SailNormal.NORTH, SailMigration.convert("create:blue_sail", "wall", 180f)!!.normal)
        assertEquals(SailNormal.EAST, SailMigration.convert("create:blue_sail", "wall", 270f)!!.normal)
    }

    @Test
    fun `未知变体明确失败而不是默认地面`() {
        // 这是本轮修正：旧实现 `else -> ground` 会把挂顶/贴墙帆猜成地面帆，当场翻面
        assertNull(SailMigration.convert("create:lime_sail", "weird", 0f))
        assertNull(SailMigration.convert("create:lime_sail", "", 0f))
        assertNull(SailMigration.convert("create:lime_sail", "GROUND2", 0f))
        // 大小写不敏感是允许的（CE 变体名本来就是小写）
        assertEquals(SailNormal.UP, SailMigration.convert("create:lime_sail", "GROUND", 0f)!!.normal)
    }

    @Test
    fun `帆框保持独立身份且与 16 色共用六态`() {
        // 帆框不是产品歧义：计划要求帆/帆框共用六态、零真实 Display
        val conversion = SailMigration.convert("create:sail_frame", "wall", 90f)!!
        assertEquals(SailIdentity.Frame, conversion.identity)
        assertEquals(SailNormal.WEST, conversion.normal)
        assertEquals("create:sail_frame", conversion.legacyCeId)
        // 六向对帆框同样成立（A5 补 create:sail_frame 方块后即可落地）
        for (normal in SailNormal.entries) {
            val variant = when (normal) {
                SailNormal.UP -> "ground"
                SailNormal.DOWN -> "ceiling"
                else -> "wall"
            }
            val yaw = when (normal) {
                SailNormal.SOUTH -> 0f
                SailNormal.WEST -> 90f
                SailNormal.NORTH -> 180f
                SailNormal.EAST -> 270f
                else -> 0f
            }
            assertEquals(normal, SailMigration.convert("create:sail_frame", variant, yaw)!!.normal)
        }
    }

    @Test
    fun `非帆 id 不转换`() {
        assertNull(SailMigration.convert("create:shaft", "ground", 0f))
        assertNull(SailMigration.convert("create:sail", "ground", 0f))
        assertNull(SailMigration.convert("create:orange_sail_frame", "ground", 0f))
    }

    @Test
    fun `归属只能来自持久记录不能凭实体自证`() {
        // CE 的 id/uuid 只证明"这是一件 CE 家具"，不证明"它是本插件的帆"。
        // apply 自己从 ClaimStore 取归属，调用方拿不到可伪造的 Ownership 类型。
        val uuid = java.util.UUID.randomUUID()
        val claim = SailMigration.Claim(furnitureId = "white_sail", rootUuid = uuid)
        assertEquals("white_sail", claim.furnitureId)
        assertEquals(uuid, claim.rootUuid)

        // store 是唯一授权来源：没有记录就必须拿到 null（apply 据此拒绝迁移）
        val empty = SailMigration.ClaimStore { _, _, _, _ -> null }
        assertNull(empty.claimAt("world", 0, 0, 0))

        val one = SailMigration.ClaimStore { w, x, y, z ->
            if (w == "world" && x == 10 && y == 70 && z == -4) claim else null
        }
        assertEquals(claim, one.claimAt("world", 10, 70, -4))
        assertNull(one.claimAt("world", 10, 70, -5), "别的格不能借用这条归属")
        assertNull(one.claimAt("world_nether", 10, 70, -4), "别的世界不能借用这条归属")

        // 归属里的 id 与 convert 的身份对得上
        val conversion = SailMigration.convert("create:${claim.furnitureId}", "ground", 0f)!!
        assertEquals(SailIdentity.Colored(SailColor.WHITE), conversion.identity)
    }

    @Test
    fun `快照字段完整`() {
        val uuid = java.util.UUID.randomUUID()
        val snapshot = SailMigration.Snapshot(
            world = "world",
            x = 1, y = 2, z = 3,
            legacyRootUuid = uuid,
            identity = SailIdentity.Colored(SailColor.CYAN),
            normal = SailNormal.NORTH,
            variant = "wall",
            committed = true,
        )
        // 回滚/诊断需要全部字段：UUID 是所有权凭据，variant 是回滚依据
        assertEquals(uuid, snapshot.legacyRootUuid)
        assertTrue(snapshot.committed)
        assertEquals(SailNormal.NORTH, snapshot.normal)
        assertEquals("wall", snapshot.variant)
    }
}
