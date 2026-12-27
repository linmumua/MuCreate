package com.linmumua.mucreate.preserve

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 保留家具几何（[PreserveGeometry]）的离线口径。
 *
 * ## 这些用例保护什么
 *
 * 1. **座椅类不产生插件碰撞盒**：A5 已把 48 件做成 CE 载体方块（透明真实状态 =
 *    原生整格 1×1×1）。再登记一层 Box 就是两层来源，谁按记录推实体都会与方块重复阻挡。
 * 2. **桌布必须是真零碰撞**：`emptyList()`，不是"碰巧为 0 的盒子"，也不是整格偷换。
 * 3. **桌布仍然可点**：零碰撞不等于不可交互，点击目标盒取自它的 `interaction` 命中框。
 * 4. **偏移逐字取自配置**：`translation` 直接进变换（单位就是格），不做二次缩放；
 *    桌布 `1.125`、工具箱 `0.0312` 这类量一旦被"居中"抹掉，只会在实机上表现为歪。
 * 5. **射线只打已登记的桌布**：未命中/被墙挡住/超出距离都不许命中，否则会隔空点到家具。
 *
 * 这些用例全是纯函数，不依赖服务端。（CE 的状态对象与 Bukkit 世界在这里都不出现。）
 *
 * @author linmumua
 */
class PreserveGeometryTest {

    private val eps = 1.0e-9

    private fun hitbox(
        type: String,
        position: PreserveCatalog.Vec3 = PreserveCatalog.Vec3.ZERO,
        width: Double? = null,
        height: Double? = null,
        scale: Double? = null,
    ) = PreserveCatalog.Hitbox(
        type = type,
        position = position,
        width = width,
        height = height,
        direction = null,
        scale = scale,
        invisible = true,
        blocksBuilding = false,
        interactive = true,
        canUseItemOn = true,
        canBeHitByProjectile = false,
        raw = emptyMap(),
    )

    private fun element(
        translation: PreserveCatalog.Vec3,
        scale: PreserveCatalog.Vec3 = PreserveCatalog.Vec3.ONE,
        position: PreserveCatalog.Vec3 = PreserveCatalog.Vec3.ZERO,
        rotation: PreserveCatalog.Vec3? = null,
    ) =
        PreserveCatalog.Element(
            type = "item_display",
            item = "create:black_seat",
            displayTransform = "none",
            billboard = "fixed",
            position = position,
            translation = translation,
            scale = scale,
            rotation = rotation,
            shadowRadius = null,
            shadowStrength = null,
            raw = emptyMap(),
        )

    @Test
    fun `命中框 position 的 Y 是底面高度而不是中心`() {
        // 独立预期来自 CE 字节码：AABB.makeBoundingBox 的 minY = pos.y、maxY = pos.y + height，
        // 家具原点在格底中心。所以 position.y 就是盒的底边，**不得**再加 0.5。
        // 若有人把此处"改成按中心"（Y + 0.5），本用例会立刻变红。
        val raised = PreserveGeometry.boxOf(
            hitbox(
                "interaction",
                position = PreserveCatalog.Vec3(0.0, 0.5, 0.0),
                width = 1.0,
                height = 0.5,
            ),
        )
        assertNotNull(raised)
        assertEquals(0.5, raised.minY, 1.0e-9, "position.y 就是底面高度")
        assertEquals(1.0, raised.maxY, 1.0e-9, "maxY = position.y + height")

        // shulker 同理：scale 是边长，Y 从 position.y 到 position.y + scale
        val shulker = PreserveGeometry.boxOf(
            hitbox("shulker", position = PreserveCatalog.Vec3(0.0, 0.25, 0.0), scale = 0.5),
        )
        assertNotNull(shulker)
        assertEquals(0.25, shulker.minY, 1.0e-9)
        assertEquals(0.75, shulker.maxY, 1.0e-9)

        // 而 X/Z 仍是水平中心：position.x=0.25、width=1.0 → 0.25..1.25（跨格，正是"相对中心"的证据）
        val offset = PreserveGeometry.boxOf(
            hitbox(
                "interaction",
                position = PreserveCatalog.Vec3(0.25, 0.0, 0.0),
                width = 1.0,
                height = 1.0,
            ),
        )
        assertNotNull(offset)
        assertEquals(0.25, offset.minX, 1.0e-9, "X 是中心：0.5 + 0.25 - 0.5")
        assertEquals(1.25, offset.maxX, 1.0e-9)
        // 同一 position.y=0 在两轴上含义不同：Y 是 0（底面），X 是 0.5（中心）
        assertEquals(0.0, offset.minY, 1.0e-9)
    }

    @Test
    fun `interaction 整格命中框映射为整格盒`() {
        val box = PreserveGeometry.boxOf(hitbox("interaction", width = 1.0, height = 1.0))
        assertNotNull(box, "桌布的 interaction 命中框必须能算出盒")
        assertEquals(0.0, box.minX, eps)
        assertEquals(0.0, box.minY, eps)
        assertEquals(0.0, box.minZ, eps)
        assertEquals(1.0, box.maxX, eps)
        assertEquals(1.0, box.maxY, eps)
        assertEquals(1.0, box.maxZ, eps)
    }

    @Test
    fun `shulker 命中框按 scale 映射且记录旧值 0_98 与裁决后的 1_0`() {
        // 旧配置（0.98）必须算出 0.01..0.99 —— 这条锁住"我们确实按 scale 算，而不是当 1.0"
        val old = PreserveGeometry.boxOf(hitbox("shulker", scale = 0.98))!!
        assertEquals(0.01, old.minX, eps)
        assertEquals(0.99, old.maxX, eps)
        assertEquals(0.98, old.maxY, eps)
        // 用户裁决后（A5 兼容层已改 1.0）应正好是整格
        val now = PreserveGeometry.boxOf(hitbox("shulker", scale = 1.0))!!
        assertEquals(0.0, now.minX, eps)
        assertEquals(1.0, now.maxX, eps)
        assertEquals(1.0, now.maxY, eps)
    }

    @Test
    fun `命中框缺失必要尺寸时返回 null 而不是猜一个默认值`() {
        assertNull(PreserveGeometry.boxOf(hitbox("interaction")), "interaction 缺 width/height 不能猜")
        assertNull(PreserveGeometry.boxOf(hitbox("shulker", scale = 0.0)), "scale 0 不是有效盒")
        assertNull(PreserveGeometry.boxOf(hitbox("unknown_type", width = 1.0, height = 1.0)), "未知类型不猜")
    }

    @Test
    fun `座椅类碰撞盒为空因为 CE 载体方块独占碰撞`() {
        val variant = PreserveCatalog.Variant(
            name = "ground",
            elements = listOf(element(PreserveCatalog.Vec3(0.0, 0.5, 0.0))),
            hitboxes = listOf(hitbox("shulker", scale = 1.0)),
            lootSpawnOffset = null,
        )
        for (family in listOf(
            PreserveCatalog.Family.SEAT,
            PreserveCatalog.Family.TOOLBOX,
            PreserveCatalog.Family.POSTBOX,
        )) {
            assertTrue(
                PreserveGeometry.collisionOf(family, variant).isEmpty(),
                "$family 的碰撞由 CE 载体方块提供，插件不得再登记 Box（否则两层来源）",
            )
        }
    }

    @Test
    fun `桌布碰撞必须真的是空列表`() {
        val variant = PreserveCatalog.Variant(
            name = "ground",
            elements = listOf(element(PreserveCatalog.Vec3(0.0, 1.125, 0.0))),
            hitboxes = listOf(hitbox("interaction", width = 1.0, height = 1.0)),
            lootSpawnOffset = null,
        )
        val collision = PreserveGeometry.collisionOf(PreserveCatalog.Family.TABLE_CLOTH, variant)
        assertTrue(collision.isEmpty(), "桌布必须零碰撞（用户明确禁止用整格方块偷换）")
        // 但必须**能点**：点击盒非空
        val click = PreserveGeometry.clickBoxOf(variant)
        assertNotNull(click, "桌布零碰撞但必须保留点击范围，否则玩家点不到")
        assertEquals(1.0, click.maxY, eps)
    }

    @Test
    fun `没有载体的未知家族才按命中框推导碰撞`() {
        val variant = PreserveCatalog.Variant(
            name = "ground",
            elements = listOf(element(PreserveCatalog.Vec3.ZERO)),
            hitboxes = listOf(hitbox("shulker", scale = 1.0)),
            lootSpawnOffset = null,
        )
        val derived = PreserveGeometry.collisionOf(null, variant)
        assertEquals(1, derived.size, "无载体路径是给将来纯包家具留的，现在必须能推导")
        assertEquals(1.0, derived.single().maxY, eps)
    }

    @Test
    fun `变换逐字取自配置不做二次换算`() {
        val pose = PreserveGeometry.transformationOf(element(PreserveCatalog.Vec3(0.0312, 0.5, 0.0)))
        assertEquals(0.0312, pose.translation.x.toDouble(), 1.0e-6, "translation 单位就是格，直接进变换")
        assertEquals(0.5, pose.translation.y.toDouble(), 1.0e-6)
        assertEquals(0.0, pose.translation.z.toDouble(), 1.0e-6)
        // 没有配置 scale 时是 1，不是 0 也不是 1/16
        assertEquals(1.0f, pose.scale.x, 1.0e-6f)
        assertEquals(1.0f, pose.scale.y, 1.0e-6f)
        assertEquals(1.0f, pose.scale.z, 1.0e-6f)
        // 没有配置 rotation 时是单位四元数
        assertEquals(0.0f, pose.leftRotation.x, 1.0e-6f)
        assertEquals(0.0f, pose.leftRotation.y, 1.0e-6f)
        assertEquals(0.0f, pose.leftRotation.z, 1.0e-6f)
        assertEquals(1.0f, pose.leftRotation.w, 1.0e-6f)
    }

    @Test
    fun `配置了 scale 时按逐轴保留`() {
        val pose = PreserveGeometry.transformationOf(
            element(PreserveCatalog.Vec3.ZERO, PreserveCatalog.Vec3(0.5, 0.75, 2.0)),
        )
        assertEquals(0.5f, pose.scale.x, 1.0e-6f)
        assertEquals(0.75f, pose.scale.y, 1.0e-6f)
        assertEquals(2.0f, pose.scale.z, 1.0e-6f)
    }

    @Test
    fun `元素 position 进实体坐标而不进变换`() {
        // 实测：墙面变体写 position: 0,0,0.5（把实体推到贴墙那面），translation 多为 0,0,0。
        // 若把 position 误加进 Transformation.translation，模型会离墙浮空/穿墙。
        val wall = element(PreserveCatalog.Vec3.ZERO, position = PreserveCatalog.Vec3(0.0, 0.0, 0.5))
        val offset = PreserveGeometry.entityOffsetOf(wall, 0f)
        assertEquals(0.0f, offset.x, 1.0e-6f)
        assertEquals(0.0f, offset.y, 1.0e-6f)
        assertEquals(0.5f, offset.z, 1.0e-6f)
        // 变换里的 translation 仍然是配置的 translation（这里是 0），没有混进 position
        val pose = PreserveGeometry.transformationOf(wall)
        assertEquals(0.0f, pose.translation.z, 1.0e-6f, "position 不得混进 Transformation.translation")
        // 天花板变体：position 0,-0.5,0 压到下半格
        val ceiling = element(PreserveCatalog.Vec3.ZERO, position = PreserveCatalog.Vec3(0.0, -0.5, 0.0))
        assertEquals(-0.5f, PreserveGeometry.entityOffsetOf(ceiling, 0f).y, 1.0e-6f)
    }

    @Test
    fun `position 随 yaw 一起旋转`() {
        // 把家具转到 90° 后，贴墙偏移必须跟着转，否则模型离墙浮空。
        // Ry(-90) 把 +Z 转到 -X：所以 x 变 -0.5、z 归零。
        val wall = element(PreserveCatalog.Vec3.ZERO, position = PreserveCatalog.Vec3(0.0, 0.0, 0.5))
        val rotated = PreserveGeometry.entityOffsetOf(wall, 90f)
        assertEquals(-0.5f, rotated.x, 1.0e-6f, "Ry(-90) 应把 +Z 偏移转到 -X")
        assertEquals(0.0f, rotated.z, 1.0e-6f, "转到 90° 后 z 分量应归零")
        assertEquals(
            0.0f,
            PreserveGeometry.entityOffsetOf(element(PreserveCatalog.Vec3.ZERO), 90f).z,
            1.0e-6f,
            "position 为 0 时旋转不产生偏移（本批 67 件正是这种）",
        )
    }

    @Test
    fun `yaw 进入左旋转且取负号`() {
        val base = element(PreserveCatalog.Vec3.ZERO)
        val yaw90 = PreserveGeometry.leftRotationOf(base, 90f)
        // Ry(-90°) 的 y 分量应为 -sin(45°)
        assertEquals(-0.70710678f, yaw90.y, 1.0e-5f)
        assertEquals(0.70710678f, yaw90.w, 1.0e-5f)
        // 0° 是单位四元数
        val zero = PreserveGeometry.leftRotationOf(base, 0f)
        assertEquals(1.0f, zero.w, 1.0e-6f)
        assertEquals(0.0f, zero.y, 1.0e-6f)
    }

    @Test
    fun `元素 rotation 被真正消费而不是只留在 raw 里`() {
        // 这条锁的是"raw 保留 != 已消费"：配置带 rotation 时左旋转必须变化
        val plain = element(PreserveCatalog.Vec3.ZERO)
        val rotated = element(PreserveCatalog.Vec3.ZERO, rotation = PreserveCatalog.Vec3(0.0, 90.0, 0.0))
        assertEquals(1.0f, PreserveGeometry.leftRotationOf(plain, 0f).w, 1.0e-6f)
        // rotation = 0,90,0 → Ry(+90°)：四元数 y 分量为 +sin(45°)（元素 rotation 不取负，只有 yaw 取负）
        assertEquals(
            0.70710678f,
            PreserveGeometry.leftRotationOf(rotated, 0f).y,
            1.0e-5f,
            "rotation 0,90,0 必须真的改变左旋转，否则只是把字段存进 raw",
        )
    }

    @Test
    fun `朝向按四分之一圈量化`() {
        assertEquals(0f, PreserveGeometry.quantizeYaw(0f), 1.0e-6f)
        assertEquals(0f, PreserveGeometry.quantizeYaw(44f), 1.0e-6f)
        assertEquals(90f, PreserveGeometry.quantizeYaw(46f), 1.0e-6f)
        assertEquals(180f, PreserveGeometry.quantizeYaw(-180f), 1.0e-6f)
        assertEquals(270f, PreserveGeometry.quantizeYaw(-90f), 1.0e-6f)
        assertEquals(0f, PreserveGeometry.quantizeYaw(360f), 1.0e-6f)
        // 359° 离 360°(≡0°) 更近 → 吸到 0，而不是 270
        assertEquals(0f, PreserveGeometry.quantizeYaw(359f), 1.0e-6f)
        // 300° 的最近四分之一是 270°
        assertEquals(270f, PreserveGeometry.quantizeYaw(300f), 1.0e-6f)
    }

    @Test
    fun `射线正对格子时命中且距离正确`() {
        val box = hitbox("interaction", width = 1.0, height = 1.0).let { PreserveGeometry.boxOf(it)!! }
        // 从 (0.5,0.5,-1) 朝 +Z 打，打到 z=0 面 → t≈1.0
        val t = PreserveGeometry.rayHitsCell(
            originX = 0.5, originY = 0.5, originZ = -1.0,
            dirX = 0.0, dirY = 0.0, dirZ = 1.0,
            cellX = 0, cellY = 0, cellZ = 0,
            box = box, maxDistance = 4.5,
        )
        assertNotNull(t, "正对格子必须命中")
        assertEquals(1.0, t, 1.0e-6)
    }

    @Test
    fun `射线背向 超出距离 平行三种情况都不命中`() {
        val box = PreserveGeometry.boxOf(hitbox("interaction", width = 1.0, height = 1.0))!!
        // 背向：朝 -Z 打，格子在前方
        assertNull(
            PreserveGeometry.rayHitsCell(
                0.5, 0.5, -1.0, 0.0, 0.0, -1.0, 0, 0, 0, box, 4.5,
            ),
            "背向不得命中",
        )
        // 超出最大距离：起点在 10 格外
        assertNull(
            PreserveGeometry.rayHitsCell(
                0.5, 0.5, -10.0, 0.0, 0.0, 1.0, 0, 0, 0, box, 4.5,
            ),
            "超出交互距离不得命中（否则会隔空点到家具）",
        )
        // 平行且起点在盒外（y=5 高度平着打）
        assertNull(
            PreserveGeometry.rayHitsCell(
                0.5, 5.0, -1.0, 0.0, 0.0, 1.0, 0, 0, 0, box, 4.5,
            ),
            "平行且不在板内不得命中",
        )
    }

    @Test
    fun `射线擦过格子边界外侧不命中`() {
        val box = PreserveGeometry.boxOf(hitbox("interaction", width = 1.0, height = 1.0))!!
        // x=1.01 已经越过格子右边界
        assertNull(
            PreserveGeometry.rayHitsCell(
                1.01, 0.5, -1.0, 0.0, 0.0, 1.0, 0, 0, 0, box, 4.5,
            ),
        )
    }
}
