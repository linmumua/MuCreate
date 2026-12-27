package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrustedMachineMigrationTest {

    @Test
    fun `严格迁移白名单仅包含八件目标`() {
        assertEquals(
            setOf(
                "crushing_wheel", "flywheel", "gantry_shaft", "turntable",
                "water_wheel", "millstone", "mechanical_press", "mechanical_mixer",
            ),
            TrustedMachineMigration.IDS,
        )
        assertTrue(TrustedMachineMigration.isTarget("crushing_wheel"))
        assertFalse(TrustedMachineMigration.isTarget("shaft"))
        assertFalse(TrustedMachineMigration.isTarget("large_water_wheel"))
    }

    @Test
    fun `原生块必须是完全同 id 且不接受其他 CE id`() {
        assertTrue(TrustedMachineMigration.sameNativeId("flywheel", "create:flywheel"))
        assertFalse(TrustedMachineMigration.sameNativeId("flywheel", "create:water_wheel"))
        assertFalse(TrustedMachineMigration.sameNativeId("flywheel", "other:flywheel"))
        assertFalse(TrustedMachineMigration.sameNativeId("flywheel", null))
    }

    @Test
    fun `Host 需有同格同件 owner 和根 UUID 全套凭据`() {
        val uuid = UUID.fromString("12345678-1234-1234-1234-123456789abc")
        fun proof(
            id: String = "flywheel",
            recordId: String? = "flywheel",
            owner: String? = "preserve:flywheel",
            root: UUID? = uuid,
            cell: Boolean = true,
            mappedCell: Boolean = true,
            mappedOwner: Boolean = true,
            rootKind: PacketFurnitureHost.RootKind = PacketFurnitureHost.RootKind.REAL_ENTITY,
        ) = TrustedMachineMigration.hostProof(
            id, recordId, owner, root, rootKind,
            PacketFurnitureHost.VisualSource.CRAFTENGINE, cell, mappedCell, mappedOwner,
        )

        assertTrue(proof())
        assertFalse(proof(root = null), "缺 UUID 不构成迁移授权")
        assertFalse(proof(root = UUID.randomUUID(), mappedCell = false), "UUID 映射到别格时拒迁")
        assertFalse(proof(recordId = "water_wheel"), "记录家具 id 不同必须拒迁")
        assertFalse(proof(owner = "preserve:water_wheel"), "owner 不匹配必须拒迁")
        assertFalse(proof(mappedOwner = false), "根 UUID owner 映射不匹配必须拒迁")
        assertFalse(proof(cell = false), "Host cell 不匹配必须拒迁")
        assertFalse(proof(rootKind = PacketFurnitureHost.RootKind.UNKNOWN), "未知根状态不得授权销毁")
    }

    @Test
    fun `旧根只能按 Host UUID 同 id 和同格回读`() {
        val uuid = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
        assertTrue(TrustedMachineMigration.legacyProof("flywheel", uuid, "flywheel", uuid, true))
        assertFalse(TrustedMachineMigration.legacyProof("flywheel", uuid, "flywheel", null, true))
        assertFalse(TrustedMachineMigration.legacyProof("flywheel", uuid, "water_wheel", uuid, true))
        assertFalse(TrustedMachineMigration.legacyProof("flywheel", uuid, "flywheel", UUID.randomUUID(), true))
        assertFalse(TrustedMachineMigration.legacyProof("flywheel", uuid, "flywheel", uuid, false))
    }

    @Test
    fun `无根重跑必须同时命中同 id 原生块 lore 和已知变体`() {
        assertTrue(TrustedMachineMigration.canResume("flywheel", "ground", "create:flywheel", "create:flywheel", true))
        assertFalse(TrustedMachineMigration.canResume("flywheel", "ground", "create:flywheel", "create:flywheel", false))
        assertFalse(TrustedMachineMigration.canResume("flywheel", "ground", "create:water_wheel", "create:flywheel", true))
        assertFalse(TrustedMachineMigration.canResume("flywheel", "ground", "create:flywheel", null, true))
        assertFalse(TrustedMachineMigration.canResume("flywheel", "unknown", "create:flywheel", "create:flywheel", true))
        assertFalse(TrustedMachineMigration.canResume("turntable", "wall", "create:turntable", "create:turntable", true))
    }

    @Test
    fun `可保真的地面姿态按真实 yaw 保存外壳朝向`() {
        val ground = AnimationAnchor("world", 0, 64, 0, "create_flywheel", "spin", axis = GearAxis.Y)
        val saved = TrustedMachineMigration.nativeAnchorFor(
            "flywheel", ground, "ground", 0.5, 64.0, 0.5, 90f, 0f,
        )
        assertNotNull(saved, "地面家具必须能迁移")
        assertEquals(90f, saved.casingYaw, "外壳朝向取家具真实 yaw，不得默认 0")
        assertEquals(GearAxis.Y, saved.axis)
        assertEquals("spin", saved.clip)
    }

    @Test
    fun `贴墙家具的原点落在格面上也必须认作同一格`() {
        // 贴东墙：原点 x=0.0 在格边界上，blockX 取整会落到邻格，必须按变体反推业务格
        assertTrue(
            TrustedMachineMigration.legacyCellMatches(
                AnimationAnchor("world", 0, 64, 0, "create_flywheel", "spin_x", axis = GearAxis.X),
                "wall", 0.0, 64.5, 0.5, 270f,
            ),
        )
        assertTrue(
            TrustedMachineMigration.legacyCellMatches(
                AnimationAnchor("world", 3, 70, -2, "create_water_wheel", "spin_x", axis = GearAxis.X),
                "wall", 3.0, 70.5, -1.5, 270f,
            ),
        )
        assertFalse(
            TrustedMachineMigration.legacyCellMatches(
                AnimationAnchor("world", 0, 64, 1, "create_flywheel", "spin_x", axis = GearAxis.X),
                "wall", 0.0, 64.5, 0.5, 270f,
            ),
            "反推出的业务格与锚点不同时必须拒迁（防错格认领）",
        )
        assertTrue(
            TrustedMachineMigration.legacyCellMatches(
                AnimationAnchor("world", 0, 64, 0, "create_flywheel", "spin", axis = GearAxis.Y),
                "ground", 0.5, 64.0, 0.5, 0f,
            ),
        )
        assertFalse(
            TrustedMachineMigration.legacyCellMatches(
                AnimationAnchor("world", 0, 65, 0, "create_flywheel", "spin", axis = GearAxis.Y),
                "ground", 0.5, 64.0, 0.5, 0f,
            ),
            "地面家具原点属于下一层时不是同一格",
        )
        // 挂顶件原点在格顶（y=65.0）：几何上必须认成 y=64 那一格，
        // 它最终被拒的理由只能是「原生块无法保真表示 ceiling」，不是错格。
        assertTrue(
            TrustedMachineMigration.legacyCellMatches(
                AnimationAnchor("world", 0, 64, 0, "create_flywheel", "spin", axis = GearAxis.Y),
                "ceiling", 0.5, 65.0, 0.5, 0f,
            ),
            "挂顶件的格位反推不能因原点在格顶就判成错格",
        )
    }

    @Test
    fun `贴墙与轴固定件都能保真迁移`() {
        val wall = AnimationAnchor("world", 0, 64, 0, "create_flywheel", "spin_x", axis = GearAxis.X)
        val wallAnchor = TrustedMachineMigration.nativeAnchorFor(
            "flywheel", wall, "wall", 0.0, 64.5, 0.5, 270f, 0f,
        )
        assertNotNull(wallAnchor, "贴墙贯通件必须能迁移")
        assertEquals(GearAxis.X, wallAnchor.axis)
        assertEquals("spin_x", wallAnchor.clip)

        val turntable = AnimationAnchor("world", 0, 64, 0, "create_turntable", "spin", axis = GearAxis.Y)
        assertNotNull(
            TrustedMachineMigration.nativeAnchorFor("turntable", turntable, "ground", 0.5, 64.0, 0.5, 90f, 0f),
            "轴固定为 -Y 的转盘地面姿态可保真",
        )
        val press = AnimationAnchor("world", 0, 64, 0, "create_mechanical_press", "spin_z", axis = GearAxis.Z)
        assertNotNull(
            TrustedMachineMigration.nativeAnchorFor(
                "mechanical_press", press, "ground", 0.5, 64.0, 0.5, 0f, 0f,
            ),
            "按玩家朝向取轴的压机地面姿态可保真",
        )
    }

    @Test
    fun `八件各自至少一条可迁移正例`() {
        // 贯通件：地面（轴 Y）与贴东墙（轴 X）都能保真
        val groundIds = listOf("crushing_wheel", "flywheel", "gantry_shaft", "water_wheel")
        for (id in groundIds) {
            val a = AnimationAnchor("world", 0, 64, 0, "create_$id", "spin", axis = GearAxis.Y)
            assertNotNull(
                TrustedMachineMigration.nativeAnchorFor(id, a, "ground", 0.5, 64.0, 0.5, 0f, 0f),
                "$id 地面姿态必须可迁移",
            )
        }
        val wallWater = AnimationAnchor("world", 0, 64, 0, "create_water_wheel", "spin_x", axis = GearAxis.X)
        assertNotNull(
            TrustedMachineMigration.nativeAnchorFor("water_wheel", wallWater, "wall", 0.0, 64.5, 0.5, 270f, 0f),
            "水车贴东墙可迁移",
        )
        // 轴固定件：turnable/millstone/mixer 的 clip 由 fixedShaftDir 决定，与点击面无关
        val millstone = AnimationAnchor("world", 0, 64, 0, "create_millstone", "spin", axis = GearAxis.Y)
        assertNotNull(
            TrustedMachineMigration.nativeAnchorFor("millstone", millstone, "ground", 0.5, 64.0, 0.5, 90f, 0f),
            "石磨（-Y 接轴、clip=spin）地面姿态可迁移",
        )
        val mixer = AnimationAnchor("world", 0, 64, 0, "create_mechanical_mixer", "spin_up", axis = GearAxis.Y)
        assertNotNull(
            TrustedMachineMigration.nativeAnchorFor("mechanical_mixer", mixer, "ground", 0.5, 64.0, 0.5, 90f, 0f),
            "搅拌器（+Y 接轴、clip=spin_up）地面姿态可迁移",
        )
        // 搅拌器的 clip 只能是 spin_up：写 spin 说明锚点与贴图不一致，必须拒
        val mixerWrongClip = AnimationAnchor("world", 0, 64, 0, "create_mechanical_mixer", "spin", axis = GearAxis.Y)
        assertNull(
            TrustedMachineMigration.nativeAnchorFor(
                "mechanical_mixer", mixerWrongClip, "ground", 0.5, 64.0, 0.5, 90f, 0f,
            ),
            "搅拌器 clip 不是 spin_up 时拒迁",
        )
        val turntable = AnimationAnchor("world", 0, 64, 0, "create_turntable", "spin", axis = GearAxis.Y)
        assertNotNull(
            TrustedMachineMigration.nativeAnchorFor("turntable", turntable, "ground", 0.5, 64.0, 0.5, 90f, 0f),
            "转盘地面姿态可迁移",
        )
        val press = AnimationAnchor("world", 0, 64, 0, "create_mechanical_press", "spin_z", axis = GearAxis.Z)
        assertNotNull(
            TrustedMachineMigration.nativeAnchorFor("mechanical_press", press, "ground", 0.5, 64.0, 0.5, 0f, 0f),
            "压机地面姿态可迁移",
        )
        val flywheelWall = AnimationAnchor("world", 0, 64, 0, "create_flywheel", "spin_x", axis = GearAxis.X)
        assertNotNull(
            TrustedMachineMigration.nativeAnchorFor("flywheel", flywheelWall, "wall", 0.0, 64.5, 0.5, 270f, 0f),
            "飞轮贴东墙可迁移",
        )
    }

    @Test
    fun `挂顶、倾斜、错轴与错变体一律拒迁`() {
        val vertical = AnimationAnchor("world", 0, 64, 0, "create_flywheel", "spin", axis = GearAxis.Y)
        // 原生方块无变体状态，casingOrientation 推不出 ceiling：挂顶件会被静默改成地面，必须拒
        assertNull(
            TrustedMachineMigration.nativeAnchorFor("flywheel", vertical, "ceiling", 0.5, 65.0, 0.5, 0f, 0f),
        )
        // 朝西贴墙（yaw=90）：格位反推能认回同一格，但 casingOrientation 对贯通件 X 轴恒取
        // WALL + wallYaw(EAST)=270，外壳只能画出朝东那一侧 → 与家具真实 yaw 不符，属于不可保真，必须拒。
        val wallWest = AnimationAnchor("world", 0, 64, 0, "create_flywheel", "spin_x", axis = GearAxis.X)
        assertTrue(
            TrustedMachineMigration.legacyCellMatches(wallWest, "wall", 1.0, 64.5, 0.5, 90f),
            "朝西贴墙的原点在 x+1，格位反推必须认成同一格（不是错格）",
        )
        assertNull(
            TrustedMachineMigration.nativeAnchorFor("flywheel", wallWest, "wall", 1.0, 64.5, 0.5, 90f, 0f),
            "原生块只能画出朝东的贴墙外壳，朝西件不可保真",
        )
        // 真正的错格：朝东贴墙(yaw=270)原点应在 x=0.0，给 1.0 就落到别的格
        assertFalse(
            TrustedMachineMigration.legacyCellMatches(
                wallWest, "wall", 1.0, 64.5, 0.5, 270f,
            ),
            "朝东贴墙件的原点在 x+1 时属于别的格",
        )
        assertNull(
            TrustedMachineMigration.nativeAnchorFor("flywheel", vertical, "ground", 0.5, 64.0, 0.5, 0f, 12f),
            "带俯仰的家具无法由整格方块表示",
        )
        assertNull(
            TrustedMachineMigration.nativeAnchorFor("flywheel", vertical, "ground", 0.5, 64.0, 0.5, 13f, 0f),
            "非 90° 整数倍 yaw 无法保真",
        )
        val waterWheel = AnimationAnchor("world", 0, 64, 0, "create_water_wheel", "spin_x", axis = GearAxis.X)
        assertNull(
            TrustedMachineMigration.nativeAnchorFor("water_wheel", waterWheel, "ground", 0.5, 64.0, 0.5, 0f, 0f),
            "锚点轴与变体反推出的轴不一致必须拒迁",
        )
        assertNull(
            TrustedMachineMigration.nativeAnchorFor("turntable", vertical, "ground", 0.5, 64.0, 0.5, 0f, 0f),
            "锚点 id 与目标 id 不一致必须拒迁",
        )
    }
}
