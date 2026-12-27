package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.TrackerRegistry
import com.linmumua.mucreate.placement.BlockPlacement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 轴承「旋转层 + 静态层」双实体方案里**能纯函数化**的那部分契约。
 *
 * 这些不变式一旦被改坏，实机上就是「顶板消失 / 顶板跟着轴转 / 拆方块后留下孤立顶板 /
 * 同格重复生成两个顶板」，而这类问题肉眼很难复现定位，所以全部钉成单测：
 *
 * 1. 集合关系：[SpinLayerTicker.STATIC_LAYER_CE_IDS] 必须 ⊆ 接管集合，且 ⊆ casing 需求集合。
 *    - 少了接管关系 → 轴承继续建 模型 tracker，静态层没人管 → 顶板消失；
 *    - 少了 casing 关系 → 机身外壳不再生成 → 只剩悬空的轴 + 顶板；
 * 2. key 生成：静态层的 key 必须与旋转层**逐字相同**（否则增删不同步 → 孤立 / 重复顶板）；
 * 3. 物品 id：`<ceId>_static_layer`，不能与旋转层的 `<ceId>_spin_layer` 混用；
 * 4. key 含 clip：不同朝向（wall 4 向 / 挂顶）的顶板必须落在不同 key，不能互相顶替。
 *
 * @author linmumua
 */
class SpinLayerStaticLayerTest {

    private fun anchor(
        clip: String = "spin",
        axis: GearAxis = GearAxis.Y,
        modelId: String = "create_mechanical_bearing",
        x: Int = 1,
        y: Int = 64,
        z: Int = -3,
    ): AnimationAnchor = AnimationAnchor(
        world = "world",
        x = x,
        y = y,
        z = z,
        modelId = modelId,
        clip = clip,
        rate = 1.0,
        axis = axis,
        yOffset = 0.0,
        mounted = false,
    )

    @Test
    fun `静态层集合是轴承三件加四台机器且都是接管件与 casing 需求件`() {
        assertEquals(
            setOf(
                // 轴承：`_root` 直属静态顶板 Top
                "mechanical_bearing", "clockwork_bearing", "windmill_bearing",
                // 机器：Create 独立 partial 动件（手 / 压头 / 投射臂 / 四角支架），
                // 由 extract_spin_model.py 的 PARTIAL_MERGES 并入 `<id>_static.json`
                "deployer", "mechanical_press", "weighted_ejector", "rotation_speed_controller",
                "mechanical_mixer",
            ),
            SpinLayerTicker.STATIC_LAYER_CE_IDS,
            "静态层集合应为 3 个轴承 + 5 台机器（deployer/press/ejector/rsc/mixer）",
        )
        // 静态层 ⊆ 接管集合：否则旋转层不会生成，静态层成了无主的顶板。
        assertTrue(
            TrackerRegistry.TAKEOVER_CE_IDS.containsAll(SpinLayerTicker.STATIC_LAYER_CE_IDS),
            "STATIC_LAYER_CE_IDS 必须是 TAKEOVER_CE_IDS 的子集",
        )
        // 静态层 ⊆ casing 需求集合：否则轴承机身外壳不再生成。
        assertTrue(
            BlockPlacement.SPIN_TAKEOVER_NEEDS_CASING.containsAll(SpinLayerTicker.STATIC_LAYER_CE_IDS),
            "STATIC_LAYER_CE_IDS 必须是 SPIN_TAKEOVER_NEEDS_CASING 的子集（机身外壳仍由 casing 提供）",
        )
        for (id in SpinLayerTicker.STATIC_LAYER_CE_IDS) {
            assertTrue(SpinLayerTicker.isStaticLayerCeId(id), "$id 应判定为需要静态层")
        }
        // 反例：普通接管件（cogwheel）不应被判为需要静态层，否则会给它多刷一个空顶板。
        assertFalse(SpinLayerTicker.isStaticLayerCeId("cogwheel"))
        assertFalse(SpinLayerTicker.isStaticLayerCeId("large_cogwheel"))
    }

    @Test
    fun `静态层与旋转层使用完全相同的 key`() {
        val cases = listOf(
            anchor(clip = "spin", axis = GearAxis.Y),
            anchor(clip = "spin_up", axis = GearAxis.Y),
            anchor(clip = "spin_x", axis = GearAxis.X),
            anchor(clip = "spin_neg_x", axis = GearAxis.X),
            anchor(clip = "spin_z", axis = GearAxis.Z),
            anchor(clip = "spin_neg_z", axis = GearAxis.Z),
        )
        for (a in cases) {
            assertEquals(
                SpinLayerTicker.layerKeyOf(a),
                SpinLayerTicker.staticLayerKeyOf(a),
                "静态层 key 必须与旋转层一致（clip=${a.clip}）",
            )
        }
    }

    @Test
    fun `不同 clip 的静态层 key 互不相同避免顶板互相顶替`() {
        // wall 4 向 / 挂顶的顶板姿态不同：key 若不含 clip，同格不同朝向的静态层会互相覆盖。
        val base = anchor(clip = "spin", axis = GearAxis.Y)
        val keys = listOf("spin", "spin_up", "spin_x", "spin_neg_x", "spin_z", "spin_neg_z")
            .map { SpinLayerTicker.staticLayerKeyOf(base.copy(clip = it, axis = axisOfClip(it))) }
            .toSet()
        assertEquals(6, keys.size, "6 种朝向的静态层必须落在 6 个不同的 key 上")
    }

    @Test
    fun `静态层物品 id 前缀正确且区别于旋转层`() {
        assertEquals("mechanical_bearing_static_layer", SpinLayerTicker.staticLayerItemIdOf("mechanical_bearing"))
        assertEquals("clockwork_bearing_static_layer", SpinLayerTicker.staticLayerItemIdOf("clockwork_bearing"))
        assertEquals("windmill_bearing_static_layer", SpinLayerTicker.staticLayerItemIdOf("windmill_bearing"))
        // 与旋转层物品 id 不同：混用会让静态层显示成会跟着转的那份模型。
        assertNotEquals(
            SpinLayerTicker.staticLayerItemIdOf("mechanical_bearing"),
            "mechanical_bearing_spin_layer",
        )
    }

    private fun axisOfClip(clip: String): GearAxis = when (clip) {
        "spin_x", "spin_neg_x" -> GearAxis.X
        "spin_z", "spin_neg_z" -> GearAxis.Z
        else -> GearAxis.Y
    }
}
