package com.linmumua.mucreate.machine.recipe

import com.linmumua.mucreate.machine.basin.BasinRecipes
import com.linmumua.mucreate.machine.heat.HeatCondition
import com.linmumua.mucreate.machine.heat.HeatLevel
import org.bukkit.Material
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * YAML 配方覆盖层的解析。
 *
 * 业务原因：服主改 recipes/processing.yml 时，一条写错不能让整张表失效
 * （否则所有机器同时"不工作"且无从排查）；写对的条目必须真的进入匹配。
 *
 * @author linmumua
 */
class RecipeConfigTest {

    private val original = RecipeConfig.isItem

    // 单测环境没有 Paper 注册表，Material.isItem 会初始化失败；改用不依赖注册表的判定
    @kotlin.test.BeforeTest
    fun useLegacyFreeItemCheck() {
        RecipeConfig.isItem = { !it.isLegacy && !it.name.endsWith("_WALL_SIGN") }
    }

    @kotlin.test.AfterTest
    fun restore() {
        RecipeConfig.isItem = original
    }

    private fun bundled(): String =
        requireNotNull(javaClass.classLoader.getResource(RecipeConfig.RESOURCE)) { "缺少内置 ${RecipeConfig.RESOURCE}" }
            .readText(Charsets.UTF_8)

    @Test
    fun `内置默认文件解析无错误`() {
        // 随 jar 释放的默认文件本身写错，等于每次开服都刷警告且配方缺失
        val t = RecipeConfig.parse(bundled())
        assertEquals(emptyList(), t.errors)
        assertNotNull(t.crushing[Material.COBBLESTONE])
        assertNotNull(t.milling[Material.WHEAT])
        assertNotNull(t.pressing[Material.SUGAR_CANE])
        assertTrue(t.mixing.isNotEmpty())
        assertTrue(t.basin.isNotEmpty())
    }

    @Test
    fun `产物个数与概率按字段读取`() {
        val t = RecipeConfig.parse(
            """
            milling:
              wheat:
                duration: 150
                outputs:
                  - { item: create:wheat_flour, amount: 2, chance: 0.25 }
                  - { item: wheat_seeds }
            """.trimIndent(),
        )
        val r = assertNotNull(t.milling[Material.WHEAT])
        assertEquals(150, r.durationTicks)
        assertEquals("wheat_flour", r.outputs[0].ceId)
        assertEquals(2, r.outputs[0].amount)
        assertEquals(0.25, r.outputs[0].chance)
        assertEquals(Material.WHEAT_SEEDS, r.outputs[1].material)
        assertEquals(1.0, r.outputs[1].chance)
    }

    @Test
    fun `写错的条目只跳过该条`() {
        val t = RecipeConfig.parse(
            """
            pressing:
              not_a_real_item:
                outputs: [ { item: paper } ]
              iron_ingot:
                outputs: [ { item: no_such_output } ]
              sugar_cane:
                outputs: [ { item: paper } ]
            """.trimIndent(),
        )
        assertEquals(2, t.errors.size)
        assertNotNull(t.pressing[Material.SUGAR_CANE])
        assertNull(t.pressing[Material.IRON_INGOT])
    }

    @Test
    fun `非法概率被拒绝而不是静默产出`() {
        val t = RecipeConfig.parse(
            """
            crushing:
              gravel:
                outputs: [ { item: flint, chance: 1.5 } ]
            """.trimIndent(),
        )
        assertNull(t.crushing[Material.GRAVEL])
        assertEquals(1, t.errors.size)
    }

    @Test
    fun `语法错误返回空表并记录错误`() {
        val t = RecipeConfig.parse("crushing: [unclosed")
        assertTrue(t.errors.isNotEmpty())
        assertTrue(t.crushing.isEmpty())
    }

    @Test
    fun `盆配方按个数展开原料并能被匹配`() {
        val t = RecipeConfig.parse(
            """
            basin:
              - kind: compacting
                ingredients: { iron_nugget: 9 }
                outputs: [ { item: iron_ingot } ]
            """.trimIndent(),
        )
        assertEquals(emptyList(), t.errors)
        val recipe = t.basin.single()
        assertEquals(9, recipe.ingredients.size)
        // 9 个才开工，8 个不开工（半份原料不消耗）
        assertNotNull(BasinRecipes.find(BasinRecipes.Kind.COMPACTING, mapOf("minecraft:iron_nugget" to 9), HeatLevel.NONE, t.basin))
        assertNull(BasinRecipes.find(BasinRecipes.Kind.COMPACTING, mapOf("minecraft:iron_nugget" to 8), HeatLevel.NONE, t.basin))
        // 压缩配方不能被搅拌器触发
        assertNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, mapOf("minecraft:iron_nugget" to 9), HeatLevel.NONE, t.basin))
    }

    @Test
    fun `盆配方的加热需求生效`() {
        val t = RecipeConfig.parse(
            """
            basin:
              - kind: mixing
                heat: heated
                ingredients: { "sand|red_sand": 1 }
                outputs: [ { item: glass } ]
            """.trimIndent(),
        )
        val recipe = t.basin.single()
        assertEquals(HeatCondition.HEATED, recipe.heat)
        assertEquals(listOf("minecraft:sand", "minecraft:red_sand"), recipe.ingredients.single().options)
        val avail = mapOf("minecraft:red_sand" to 1)
        assertNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, avail, HeatLevel.NONE, t.basin))
        assertNotNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, avail, HeatLevel.KINDLED, t.basin))
    }

    @Test
    fun `未知盆配方类型被拒绝`() {
        val t = RecipeConfig.parse(
            """
            basin:
              - kind: smelting
                ingredients: { sand: 1 }
                outputs: [ { item: glass } ]
            """.trimIndent(),
        )
        assertTrue(t.basin.isEmpty())
        assertEquals(1, t.errors.size)
    }
}
