package com.linmumua.mucreate.machine.basin

import com.linmumua.mucreate.machine.heat.HeatCondition
import com.linmumua.mucreate.machine.heat.HeatLevel
import kotlin.io.path.Path
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 工作盆配方匹配的单测。
 *
 * 业务原因：盆配方是「投料 → 出货」的唯一判据。半份原料就开工会白吃材料；
 * 加热不够还开工等于不需要燃烧室；收录表与 jar 对不上则说明有配方被静默丢掉。
 *
 * @author linmumua
 */
class BasinRecipesTest {

    @Test
    fun `九个雪块压成冰，只扣九个`() {
        val m = assertNotNull(BasinRecipes.find(BasinRecipes.Kind.COMPACTING, mapOf("minecraft:snow_block" to 12), HeatLevel.NONE))
        assertEquals("create:compacting/ice", m.recipe.id)
        assertEquals(mapOf("minecraft:snow_block" to 9), m.consume)
    }

    @Test
    fun `原料不齐不开工`() {
        // 业务原因：8 个雪块就开工会把玩家的料吃掉却产不出冰
        assertNull(BasinRecipes.find(BasinRecipes.Kind.COMPACTING, mapOf("minecraft:snow_block" to 8), HeatLevel.NONE))
    }

    @Test
    fun `安山岩加铁粒搅拌成安山合金`() {
        // 机器合成树的根：mixing/andesite_alloy = andesite + iron_nugget → create:andesite_alloy
        val avail = mapOf("minecraft:andesite" to 1, "minecraft:iron_nugget" to 1)
        val m = assertNotNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, avail, HeatLevel.NONE))
        assertEquals("create:mixing/andesite_alloy", m.recipe.id)
        assertEquals("create:andesite_alloy", m.recipe.outputs.single().id)
        // 半份原料不开工
        assertNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, mapOf("minecraft:andesite" to 1), HeatLevel.NONE))
    }

    @Test
    fun `压缩配方不能被搅拌机执行`() {
        assertNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, mapOf("minecraft:snow_block" to 9), HeatLevel.NONE))
    }

    @Test
    fun `烈焰蛋糕胚接受任意一种蛋`() {
        val avail = mapOf("minecraft:brown_egg" to 1, "minecraft:sugar" to 1, "create:cinder_flour" to 1)
        val m = assertNotNull(BasinRecipes.find(BasinRecipes.Kind.COMPACTING, avail, HeatLevel.NONE))
        assertEquals("create:blaze_cake_base", m.recipe.outputs.single().id)
        assertEquals(1, m.consume["minecraft:brown_egg"])
    }

    private val heatedRecipe = BasinRecipes.Recipe(
        "test:heated", BasinRecipes.Kind.MIXING,
        listOf(BasinRecipes.Ingredient(listOf("minecraft:iron_ingot"))),
        listOf(BasinRecipes.Output("minecraft:gold_ingot")),
        heat = HeatCondition.HEATED, durationTicks = 100,
    )
    private val superRecipe = heatedRecipe.copy(id = "test:super", heat = HeatCondition.SUPERHEATED)
    private val iron = mapOf("minecraft:iron_ingot" to 1)

    @Test
    fun `无热时 heated 配方不执行`() {
        // 业务原因：没有燃烧室 / 燃烧室熄火时 Create 不会开始加热配方
        assertNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, iron, HeatLevel.NONE, listOf(heatedRecipe)))
        assertNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, iron, HeatLevel.SMOULDERING, listOf(heatedRecipe)))
        assertNotNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, iron, HeatLevel.KINDLED, listOf(heatedRecipe)))
        // FADING 仍算加热（Create HeatCondition.HEATED 只排除 NONE / SMOULDERING）
        assertNotNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, iron, HeatLevel.FADING, listOf(heatedRecipe)))
    }

    @Test
    fun `superheated 只认烈焰蛋糕的超热`() {
        assertNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, iron, HeatLevel.KINDLED, listOf(superRecipe)))
        assertNotNull(BasinRecipes.find(BasinRecipes.Kind.MIXING, iron, HeatLevel.SEETHING, listOf(superRecipe)))
    }

    @Test
    fun `收录加跳过正好等于 jar 里的全部盆配方`() {
        // 业务原因：jar 升级多出新配方时这里会失败，提醒有人去决定收不收，而不是静默缺失
        val jar = Path("").toAbsolutePath().parent.resolve("create-1.21.1-6.0.10.jar")
        if (!jar.exists()) return
        val inJar = ZipFile(jar.toFile()).use { z ->
            z.entries().asSequence().map { it.name }
                .mapNotNull { Regex("^data/create/recipe/(mixing|compacting)/([a-z0-9_]+)\\.json$").find(it) }
                .map { "create:${it.groupValues[1]}/${it.groupValues[2]}" }.toSet()
        }
        val covered = BasinRecipes.RECIPES.map { it.id }.toSet() + BasinRecipes.SKIPPED.keys
        assertEquals(inJar, covered)
        assertTrue(BasinRecipes.RECIPES.none { it.id in BasinRecipes.SKIPPED })
    }
}
