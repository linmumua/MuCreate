package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.rotation.display.CasingPose
import org.bukkit.block.BlockFace
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 传动件方块 ↔ 锚点的映射与旧数据迁移决策。
 *
 * 这些规则错了的后果都是实机才看得到的：认错 id 会让非传动件方块进传动网；
 * 锚点带 yOffset 会让模型比方块高半格（locationOf 已经 +0.5）；
 * 迁移决策错会把别人的方块覆盖掉或把吸附曲柄变成独立方块。
 */
class BlockPlacementTest {

    private fun target(x: Int, y: Int, z: Int, axis: GearAxis, clip: String, face: BlockFace = BlockFace.UP) =
        PlacementHelper.PlacementTarget(x, y, z, axis, clip, face, PlacementHelper.Rule.FACE)

    @Test
    fun `只认 create 命名空间里的传动件`() {
        assertEquals("cogwheel", BlockPlacement.partId("create:cogwheel"))
        assertEquals("andesite_encased_shaft", BlockPlacement.partId("create:andesite_encased_shaft"))
        assertNull(BlockPlacement.partId("minecraft:stone"), "原版方块不是传动件")
        assertNull(BlockPlacement.partId("other:cogwheel"), "别的命名空间不归本插件")
        assertNull(BlockPlacement.partId("create:honey"), "create 里的非传动件不进传动网")
    }

    @Test
    fun `落点格必须与 CE 将放的格完全相同`() {
        val t = target(1, 2, 3, GearAxis.Y, "spin")
        assertEquals(true, BlockPlacement.sameCell(t, 1, 2, 3))
        assertEquals(false, BlockPlacement.sameCell(t, 1, 2, 4), "齿轮助手斜位与 CE 落点不同，必须改由插件放")
    }

    @Test
    fun `锚点取 resolve 的格、轴、clip，yOffset 恒为 0`() {
        val a = BlockPlacement.anchorFor("w", "cogwheel", target(4, 5, 6, GearAxis.X, "spin_x"))!!
        assertEquals(Triple(4, 5, 6), Triple(a.x, a.y, a.z))
        assertEquals(GearAxis.X, a.axis)
        assertEquals("spin_x", a.clip)
        assertEquals("create_cogwheel", a.modelId)
        // locationOf 已经 +0.5；这里再给偏移模型就会悬空
        assertEquals(0.0, a.yOffset)
    }

    @Test
    fun `轴固定的件锚点轴恒为 Y`() {
        val a = BlockPlacement.anchorFor("w", "millstone", target(0, 0, 0, GearAxis.X, "spin"))!!
        assertEquals(GearAxis.Y, a.axis)
    }

    @Test
    fun `非传动件不建锚点`() {
        assertNull(BlockPlacement.anchorFor("w", "honey", target(0, 0, 0, GearAxis.Y, "spin")))
    }

    @Test
    fun `锚点模型 id 能反推回 ceId（迁移与外壳重建用）`() {
        val a = AnimationAnchor("w", 0, 0, 0, "create_brass_encased_cogwheel", "spin")
        assertEquals("brass_encased_cogwheel", BlockPlacement.ceIdOf(a))
        assertNull(BlockPlacement.ceIdOf(AnimationAnchor("w", 0, 0, 0, "probe_rod", "spin")))
    }

    @Test
    fun `clearCasings 同时清空 casingMeta 与 casingWarned`() {
        val metaField = BlockPlacement::class.java.getDeclaredField("casingMeta").apply { isAccessible = true }
        val warnedField = BlockPlacement::class.java.getDeclaredField("casingWarned").apply { isAccessible = true }
        val metaClass = Class.forName("com.linmumua.mucreate.placement.BlockPlacement\$CasingMeta")
        val ctor = metaClass
            .getDeclaredConstructor(String::class.java, String::class.java, java.lang.Float.TYPE)
            .apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val meta = metaField.get(BlockPlacement) as MutableMap<String, Any>
        meta["world|1|64|2"] = ctor.newInstance("cogwheel", "ground", 0f)
        @Suppress("UNCHECKED_CAST")
        val warned = warnedField.get(BlockPlacement) as MutableSet<String>
        warned += "cogwheel|ground"

        BlockPlacement.clearCasings()

        assertTrue(meta.isEmpty(), "casingMeta 必须随外壳一起清掉，否则 reload 会继承旧变体 / 旧 yaw")
        assertTrue(warned.isEmpty(), "casingWarned 必须清空，否则新生命周期里同一缺陷不再告警")
    }

    @Test
    fun `外壳变体与 yaw 由点击面与朝向推导（原 casingVariant、casingYaw 已并入 placement 纯函数）`() {
        assertEquals(CasingPose.GROUND, FurniturePlacementPlan.variantFor(BlockFace.UP))
        assertEquals(CasingPose.CEILING, FurniturePlacementPlan.variantFor(BlockFace.DOWN))
        assertEquals(CasingPose.WALL, FurniturePlacementPlan.variantFor(BlockFace.EAST))
        // 贴墙：yaw 取朝外方向（东 = 270）
        assertEquals(270f, FurniturePlacementPlan.wallYaw(BlockFace.EAST))
        // 地面：家具正面朝玩家 → 玩家朝北（yaw 180）时外壳 yaw 0
        assertEquals(0f, FurniturePlacementPlan.snapYaw(FurniturePlacementPlan.yawOfFacing(BlockFace.NORTH) + 180f))
    }

    @Test
    fun `外壳读取根取 plugins 而不是服务器根`() {
        // FurnitureVisuals 内部会自己拼 CraftEngine/resources/create/configuration/furniture，
        // 所以这里必须给 plugins/。多剥一层（服务器根）会让读取路径少一层、listFiles 返回 null，
        // 结果是一个家具配置都读不到、所有带 _casing 的物品静默不生成外壳。
        assertEquals(
            File("server/plugins"),
            BlockPlacement.casingDataRoot(File("server/plugins/MuCreate")),
            "外壳的 CE 资源根必须是 plugins/，不是服务器根目录",
        )
    }

    @Test
    fun `迁移决策：吸附曲柄和非传动件不动，已是方块只校正，可替换才放，被占用报出来`() {
        val host = AnimationAnchor("w", 0, 0, 0, "create_cogwheel", "spin", yOffset = 0.5)
        val mounted = host.copy(modelId = "create_hand_crank", mounted = true)
        assertEquals(LegacyMigration.Action.SKIP, LegacyMigration.plan(mounted, "hand_crank", false, true))
        assertEquals(LegacyMigration.Action.SKIP, LegacyMigration.plan(host, null, false, true))
        assertEquals(LegacyMigration.Action.FIX_ANCHOR, LegacyMigration.plan(host, "cogwheel", true, false))
        assertEquals(LegacyMigration.Action.PLACE_BLOCK, LegacyMigration.plan(host, "cogwheel", false, true))
        assertEquals(LegacyMigration.Action.BLOCKED, LegacyMigration.plan(host, "cogwheel", false, false))
    }

    @Test
    fun `旋转层接管件的 casing 需求清单`() {
        // 这些件 bbmodel 只有转动部分：必须保留 casing 渲染静态机身，否则旋转层会只剩悬空的轴。
        val needCasing = setOf(
            "andesite_encased_cogwheel", "brass_encased_cogwheel",
            "andesite_encased_large_cogwheel", "brass_encased_large_cogwheel",
            "andesite_encased_shaft", "brass_encased_shaft",
            "encased_chain_drive", "adjustable_chain_gearshift", "clutch", "gearshift",
            "mechanical_press", "creative_motor", "encased_fan", "mechanical_drill",
            "mechanical_saw", "mechanical_mixer", "millstone", "sequenced_gearshift",
            "rotation_speed_controller", "metal_girder_encased_shaft", "mechanical_pump",
            "deployer", "mechanical_crafter", "weighted_ejector", "mechanical_roller",
            // 轴承三件：机身 / 机壳静态几何仍由 casing 提供（旋转层只含 Axis，静态层只含 Top）
            "mechanical_bearing", "clockwork_bearing", "windmill_bearing",
        )
        assertEquals(needCasing, BlockPlacement.SPIN_TAKEOVER_NEEDS_CASING)
        assertTrue(
            BlockPlacement.SPIN_TAKEOVER_NEEDS_CASING.all { it in com.linmumua.mucreate.model.TrackerRegistry.TAKEOVER_CE_IDS },
            "casing 清单必须是接管集合的子集",
        )
        // 这 6 件的 bbmodel 就是完整模型（也没有 casing 物品），不能再生成静态外壳。
        for (ceId in listOf("cogwheel", "large_cogwheel", "shaft", "hand_crank", "gantry_shaft", "turntable")) {
            assertTrue(ceId !in BlockPlacement.SPIN_TAKEOVER_NEEDS_CASING, "$ceId 不应该需要 casing")
        }
    }

    @Test
    fun `casing 物品 id：机械锯与钢梁包轴复用本体模型`() {
        assertEquals("mechanical_saw", BlockPlacement.casingItemIdFor("mechanical_saw"))
        assertEquals("metal_girder_encased_shaft", BlockPlacement.casingItemIdFor("metal_girder_encased_shaft"))
        assertEquals("creative_motor_casing", BlockPlacement.casingItemIdFor("creative_motor"))
        assertEquals("cogwheel_casing", BlockPlacement.casingItemIdFor("cogwheel"))
    }
}
