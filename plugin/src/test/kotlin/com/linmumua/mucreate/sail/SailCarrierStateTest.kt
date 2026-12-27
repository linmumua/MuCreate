package com.linmumua.mucreate.sail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 六个固定载体状态 ↔ `normal` 属性读取 ↔ 所有权判据的边界。
 *
 * ## 这些用例保护什么
 *
 * 载体现在是 `blocks/carriers.yml` 的 `states.appearances`：逐法线写死六个
 * `minecraft:iron_trapdoor` 固定状态，每条带 `transparent: true`（清空原版模型）。
 * 也就是说**世界里那一格就是铁活板门状态**（`blockData` 是 `TrapDoor`），
 * 而 CE 本体不画任何几何 —— 早期的 `auto_state: non_tintable_leaves`（树叶桶）写法已作废。
 *
 * 这反而让"用形状/状态串判所有权"更容易被误以为可行，所以两条边界必须被钉死：
 *
 * 1. **所有权只能来自 CE 记录**（CE 自定义方块 id + `normal` 属性）。玩家自己的铁活板门
 *    即使状态串恰好落在六个固定状态之一，也**不是**帆 —— 用状态串当所有权证明会把它锁死、
 *    甚至在拆除时删掉玩家的门；
 * 2. **16 色与帆框共用同一组六个状态**：状态串里不含颜色，所以身份只能从 CE id 读；
 * 3. **`normal` 属性读不到就是 null**，不许拿默认朝向顶上。
 *
 * 状态串本身仍要与 P0 实测值和 A5 的 yml 逐字一致（`state:` 那六条）。
 *
 * @author linmumua
 */
class SailCarrierStateTest {

    @Test
    fun `六个状态互不相同且都是铁活版门视觉`() {
        assertEquals(6, SailCarrier.STATE_STRINGS.size)
        assertEquals(6, SailCarrier.STATE_STRINGS.values.toSet().size, "六个状态不能重复")
        for (state in SailCarrier.STATE_STRINGS.values) {
            assertTrue(state.startsWith("${SailCarrier.VANILLA_BLOCK}["), "载体视觉必须是铁活版门：$state")
            assertTrue(state.contains("waterlogged=false"), "载体状态一律不含水：$state")
        }
    }

    @Test
    fun `六个状态逐字等于 P0 实测值`() {
        // 左列是 P0 取证结论的字面量，改这里必须同时改取证记录
        assertEquals(
            "minecraft:iron_trapdoor[facing=north,half=bottom,open=false,powered=true,waterlogged=false]",
            SailCarrier.stateString(SailNormal.UP),
        )
        assertEquals(
            "minecraft:iron_trapdoor[facing=north,half=top,open=false,powered=true,waterlogged=false]",
            SailCarrier.stateString(SailNormal.DOWN),
        )
        assertEquals(
            "minecraft:iron_trapdoor[facing=north,half=bottom,open=true,powered=false,waterlogged=false]",
            SailCarrier.stateString(SailNormal.NORTH),
        )
        assertEquals(
            "minecraft:iron_trapdoor[facing=south,half=bottom,open=true,powered=false,waterlogged=false]",
            SailCarrier.stateString(SailNormal.SOUTH),
        )
        assertEquals(
            "minecraft:iron_trapdoor[facing=west,half=bottom,open=true,powered=false,waterlogged=false]",
            SailCarrier.stateString(SailNormal.WEST),
        )
        assertEquals(
            "minecraft:iron_trapdoor[facing=east,half=bottom,open=true,powered=false,waterlogged=false]",
            SailCarrier.stateString(SailNormal.EAST),
        )
    }

    @Test
    fun `normal 属性解析六值往返`() {
        // CE 的 getPropertiesAsString() 输出形如 "normal=north"，可能还带别的属性
        for (normal in SailNormal.entries) {
            assertEquals(normal, SailCarrier.normalFromProperties("normal=${normal.ceValue}"))
            // 属性顺序不固定：normal 不在第一位也要读到
            assertEquals(normal, SailCarrier.normalFromProperties("waterlogged=false,normal=${normal.ceValue}"))
        }
    }

    @Test
    fun `读不到 normal 属性必须返回 null 而不是默认朝向`() {
        // 一格没有法线的 CE 方块不能被静默当成"朝上"——那会让碰撞箱位置凭空差一格
        assertNull(SailCarrier.normalFromProperties(null))
        assertNull(SailCarrier.normalFromProperties(""))
        assertNull(SailCarrier.normalFromProperties("   "))
        assertNull(SailCarrier.normalFromProperties("waterlogged=false"))
        assertNull(SailCarrier.normalFromProperties("normal="))
        assertNull(SailCarrier.normalFromProperties("normal=sideways"), "不认识的取值必须 null")
        assertNull(SailCarrier.normalFromProperties("abnormal=north"), "属性名必须精确匹配 normal")
    }

    @Test
    fun `视觉状态比较忽略属性顺序`() {
        // 放置后复核用 sameState：属性顺序不同不该刷假警告，真不同必须报出来
        assertTrue(
            SailCarrier.sameState(
                "minecraft:iron_trapdoor[half=bottom,facing=north,open=false,powered=true,waterlogged=false]",
                "minecraft:iron_trapdoor[facing=north,half=bottom,open=false,powered=true,waterlogged=false]",
            ),
            "同一组属性换个顺序应判等",
        )
        assertTrue(
            !SailCarrier.sameState(
                "minecraft:iron_trapdoor[facing=north,half=top,open=false,powered=true,waterlogged=false]",
                "minecraft:iron_trapdoor[facing=north,half=bottom,open=false,powered=true,waterlogged=false]",
            ),
            "half 不同必须判不等（否则碰撞箱位置错了也不报警）",
        )
        assertTrue(
            !SailCarrier.sameState(
                "minecraft:oak_trapdoor[facing=north,half=bottom,open=false,powered=true,waterlogged=false]",
                "minecraft:iron_trapdoor[facing=north,half=bottom,open=false,powered=true,waterlogged=false]",
            ),
            "方块 id 不同必须判不等",
        )
    }

    @Test
    fun `薄板方向与状态字符串的方向一致`() {
        // 交叉校验：横向四态的状态串 facing 恰等于 normal（活版门的巧合），
        // 而薄板在 -normal 一侧 —— 两件事都要成立，才算"视觉与碰撞同一套方向"
        for (normal in listOf(SailNormal.NORTH, SailNormal.SOUTH, SailNormal.WEST, SailNormal.EAST)) {
            val state = SailCarrier.stateString(normal)
            val facing = state.substringAfter("facing=").substringBefore(',')
            assertEquals(normal.ceValue, facing, "$normal 的状态串 facing 应等于 normal")
            val plate = SailGeometry.plateBox(normal)
            val plateCenter = when (normal) {
                SailNormal.NORTH, SailNormal.SOUTH -> plate.centerZ
                else -> plate.centerX
            }
            val towardNegative = when (normal) {
                SailNormal.NORTH, SailNormal.WEST -> plateCenter > 0.5
                else -> plateCenter < 0.5
            }
            assertTrue(towardNegative, "$normal 的薄板必须偏在 -normal 一侧")
        }
    }

    // ------------------------------------------------------------------ 放置后身份回读

    @Test
    fun `身份回读比对颜色与法线而不是视觉状态`() {
        // 16 色共用同一组六个视觉状态：只比视觉状态的话"红帆写成白帆"永远发现不了，
        // 玩家看到颜色不对、拆下来还掉错物品。
        val placed = SailState(10, 70, -3, SailIdentity.Colored(SailColor.RED), SailNormal.SOUTH)
        assertTrue(SailCarrier.identityMatches(placed, placed.copy()))

        val wrongColor = placed.copy(identity = SailIdentity.Colored(SailColor.WHITE))
        assertTrue(
            !SailCarrier.identityMatches(placed, wrongColor),
            "同一法线、不同颜色必须判不符（共用六个视觉状态时这是唯一能发现换色的地方）",
        )

        val wrongNormal = placed.copy(normal = SailNormal.NORTH)
        assertTrue(!SailCarrier.identityMatches(placed, wrongNormal), "法线不同必须判不符")
    }

    @Test
    fun `身份回读必须按格比对且拒绝非帆`() {
        val placed = SailState(10, 70, -3, SailIdentity.Frame, SailNormal.UP)
        assertTrue(
            !SailCarrier.identityMatches(placed, placed.copy(x = 11)),
            "别的格不能当成本格的回读结果",
        )
        // 回读读不到（CE 拒绝 / 被别的方块占了）= 身份不符，不是"默认通过"
        assertTrue(!SailCarrier.identityMatches(placed, null))
    }

    @Test
    fun `十六色与帆框共用同一组六个视觉状态`() {
        // 这条锁的是"颜色只能从 CE id 读"：状态表只按 normal 建（与身份无关），
        // 因此彩色帆与帆框拿到的是**同一组**六个状态串。
        val byNormal = SailNormal.entries.associateWith { SailCarrier.stateString(it) }
        assertEquals(6, byNormal.values.toSet().size, "六个法线必须对应六个互不相同的状态")

        val colored = SailColor.entries.toSet()
        assertEquals(16, colored.size, "16 色身份必须互不相同")
        assertTrue(colored.none { it.ceId == SailIdentity.Frame.ceId }, "帆框必须是独立身份")
        // 状态表是全局唯一的（不按身份分支），这是"视觉状态不含颜色"的结构保证
        assertEquals(6, SailCarrier.STATE_STRINGS.size)
    }
}
