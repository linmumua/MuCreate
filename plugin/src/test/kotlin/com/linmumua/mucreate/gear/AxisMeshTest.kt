package com.linmumua.mucreate.gear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.bukkit.Axis
import org.bukkit.block.BlockFace

/**
 * 轴向推导与朝向模型选择的回归测试。
 *
 * 这些测试锁定的是**为什么**：轴向同时决定三件事 —— 模型外观（`_x`/`_z` 后缀）、
 * 啮合关系、放置校验。只要「面 → 轴」的映射与 Create 的原版口径不一致，
 * 症状就是"贴着东墙放的齿轮看起来是立着的、也不和旁边的齿轮咬合"，
 * 玩家完全无法从表现反推是哪一处映射错了。
 *
 * 同一份映射存在两条入口（[GearAxis.of] 与 [GearType.orientedModelId] 的面重载），
 * 所以这里专门有一条"两条路必须给出同一个答案"的用例：它们一旦分叉，
 * 就会出现"模型是横的、传动却按立式算"的幽灵 bug。
 *
 * @author linmumua
 */
class AxisMeshTest {

    // ------------------------------------------------------- GearAxis.of(BlockFace)

    @Test
    fun `点到顶底面 轴为 Y`() {
        assertEquals(GearAxis.Y, GearAxis.of(BlockFace.UP), "点顶面 → 立式齿轮")
        assertEquals(GearAxis.Y, GearAxis.of(BlockFace.DOWN), "点底面 → 立式齿轮")
    }

    @Test
    fun `点到东西面 轴为 X`() {
        assertEquals(GearAxis.X, GearAxis.of(BlockFace.EAST), "贴东墙 → 轴沿 X")
        assertEquals(GearAxis.X, GearAxis.of(BlockFace.WEST), "贴西墙 → 轴沿 X")
    }

    @Test
    fun `点到南北面 轴为 Z`() {
        assertEquals(GearAxis.Z, GearAxis.of(BlockFace.NORTH), "贴北墙 → 轴沿 Z")
        assertEquals(GearAxis.Z, GearAxis.of(BlockFace.SOUTH), "贴南墙 → 轴沿 Z")
    }

    @Test
    fun `SELF 兜底为 Y`() {
        // SELF 在放块场景不会出现，但兜底必须与旧实现（只有 axis=y）一致，
        // 否则任何漏判都会把齿轮静默变成横放的
        assertEquals(GearAxis.Y, GearAxis.of(BlockFace.SELF))
    }

    // ------------------------------------------------------- GearAxis.of(Axis)

    @Test
    fun `Bukkit Axis 逐项映射`() {
        assertEquals(GearAxis.X, GearAxis.of(Axis.X))
        assertEquals(GearAxis.Y, GearAxis.of(Axis.Y))
        assertEquals(GearAxis.Z, GearAxis.of(Axis.Z))
    }

    @Test
    fun `Bukkit Axis 映射覆盖全部取值`() {
        // Axis 增加取值时这里会失败，提醒补映射而不是静默落到 else
        assertEquals(3, Axis.values().size, "Axis 取值数量变了，GearAxis.of 需要同步")
        for (axis in Axis.values()) {
            val mapped = GearAxis.of(axis)
            assertEquals(axis.name, mapped.name, "Axis.${axis.name} 应映射到同名 GearAxis")
        }
    }

    // ------------------------------------------------------- 水平/竖直属性

    @Test
    fun `水平轴与竖直轴互斥且完备`() {
        assertTrue(GearAxis.X.isHorizontal, "X 是水平轴")
        assertTrue(GearAxis.Z.isHorizontal, "Z 是水平轴")
        assertFalse(GearAxis.Y.isHorizontal, "Y 不是水平轴")

        assertTrue(GearAxis.Y.isVertical, "Y 是竖直轴")
        assertFalse(GearAxis.X.isVertical, "X 不是竖直轴")
        assertFalse(GearAxis.Z.isVertical, "Z 不是竖直轴")

        // 每个轴必须恰好落在「水平 / 竖直」其中一边，不能两者都假
        for (axis in GearAxis.entries) {
            assertTrue(
                axis.isHorizontal != axis.isVertical,
                "$axis 必须且只能属于水平或竖直之一",
            )
        }
    }

    @Test
    fun `立式即竖直 符合 Create 口径`() {
        // 立式齿轮（放地面/顶面）= axis Y，二者是同一个概念的两种叫法
        assertEquals(GearAxis.Y.isVertical, true)
        assertEquals(GearAxis.of(BlockFace.UP).isVertical, true)
    }

    // ------------------------------------------------------- 朝向模型选择

    @Test
    fun `Y 轴用基准模型 不带后缀`() {
        assertEquals("create_cogwheel", GearType.orientedModelId("cogwheel", GearAxis.Y))
        assertEquals("create_large_cogwheel", GearType.orientedModelId("large_cogwheel", GearAxis.Y))
        assertEquals("create_shaft", GearType.orientedModelId("shaft", GearAxis.Y))
    }

    @Test
    fun `三个轴向共用同一个模型文件`() {
        // 骨骼驱动口径：轴向不再靠模型名后缀表达，而是靠 clip（父骨骼旋转）。
        // 这样 10 种齿轮只需 10 个模型文件，而不是 30 个。
        val names = GearAxis.entries.map { GearType.orientedModelId("cogwheel", it) }
        assertEquals(1, names.toSet().size, "三轴必须复用同一个模型：$names")
        assertEquals("create_cogwheel", names.first())
    }

    @Test
    fun `三个轴向的 clip 名互不相同`() {
        // 真正的朝向载体是 clip：若两个轴给出同一个 clip，横放的齿轮会看起来是立着的
        val clips = GearAxis.entries.map { GearType.clipFor(it) }
        assertEquals(clips.size, clips.toSet().size, "轴向必须有各自的 clip：$clips")
        assertEquals("spin", GearType.clipFor(GearAxis.Y))
        assertEquals("spin_x", GearType.clipFor(GearAxis.X))
        assertEquals("spin_z", GearType.clipFor(GearAxis.Z))
    }

    // ------------------------------------------------------- 两条入口一致性

    @Test
    fun `面重载与轴重载结果一致`() {
        // orientedModelId(ceId, face) 的实现就是先 GearAxis.of(face) 再转轴重载。
        // 这条用例把「两条入口不许分叉」写死：将来若有人给面重载加特例（比如
        // 斜向面单独处理），这里立刻失败，而不是等到游戏里模型和传动对不上
        for (face in BlockFace.values()) {
            for (ceId in CE_IDS) {
                assertEquals(
                    GearType.orientedModelId(ceId, GearAxis.of(face)),
                    GearType.orientedModelId(ceId, face),
                    "$ceId 在面 $face 上，两条入口必须给出同一个模型",
                )
            }
        }
    }

    @Test
    fun `六个正交面的模型名与 Create blockstate 口径一致`() {
        // 逐面写死期望值。骨骼驱动后模型名与面无关（都指向同一个模型），
        // 朝向差异全部落在 clip 上，所以这里同时校验 clip。
        val expected = mapOf(
            BlockFace.UP to ("create_cogwheel" to "spin"),
            BlockFace.DOWN to ("create_cogwheel" to "spin"),
            BlockFace.EAST to ("create_cogwheel" to "spin_x"),
            BlockFace.WEST to ("create_cogwheel" to "spin_x"),
            BlockFace.NORTH to ("create_cogwheel" to "spin_z"),
            BlockFace.SOUTH to ("create_cogwheel" to "spin_z"),
        )
        for ((face, pair) in expected) {
            val (model, clip) = pair
            assertEquals(model, GearType.orientedModelId("cogwheel", face), "面 $face 的模型")
            assertEquals(clip, GearType.clipFor(GearAxis.of(face)), "面 $face 的 clip")
        }
    }

    // ------------------------------------------------------- encased 变体

    @Test
    fun `encased 变体按自身 id 选模型`() {
        // encased 齿轮的传动参数与小齿轮一致，但**外形不同**：
        // 模型必须用它自己的 `create_<ceId>`，退回基础件的 create_cogwheel 会让
        // 装进机壳的齿轮变成裸齿轮的外观。
        // 骨骼驱动后模型名与轴向无关，三轴共用同一模型，朝向靠 clip。
        for (axis in GearAxis.entries) {
            assertEquals(
                "create_andesite_encased_cogwheel",
                GearType.orientedModelId("andesite_encased_cogwheel", axis),
                "轴向 $axis 也必须用 encased 自己的模型",
            )
        }
    }

    @Test
    fun `encased 变体的基准模型名就是 create 加自身 id`() {
        // 锁定 baseModelIdOf 的实际口径：不做别名字典展开，只加命名空间前缀
        assertEquals(
            "create_brass_encased_shaft",
            GearType.baseModelIdOf("brass_encased_shaft"),
        )
        assertEquals(
            "create_cogwheel",
            GearType.baseModelIdOf("cogwheel"),
        )
    }

    @Test
    fun `encased 变体的轴向模型不与基础件混用`() {
        val encased = GearType.orientedModelId("andesite_encased_large_cogwheel", GearAxis.X)
        val plain = GearType.orientedModelId("large_cogwheel", GearAxis.X)
        assertTrue(encased != plain, "encased 与裸齿轮必须各有模型：$encased vs $plain")
        assertEquals("create_andesite_encased_large_cogwheel", encased)
    }

    private companion object {
        /** 一致性用例里覆盖的 ceId：含一个 encased 变体，确保别名路径也被测到。 */
        val CE_IDS = listOf("cogwheel", "andesite_encased_cogwheel", "shaft")
    }
}
