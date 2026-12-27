package com.linmumua.mucreate.machine.processing

import org.bukkit.Material
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [ProcessingRecipes] **静态初始化/首次访问** 的回归测试。
 *
 * 背景（线上事故）：粉碎轮在部分机器上抛
 * `NoClassDefFoundError: com/linmumua/mucreate/machine/processing/ProcessingRecipes`。
 * 该消息极易被误读成"配方表静态初始化失败（首次 ExceptionInInitializerError 后转 NCDFE）"。
 * 但真正的堆栈是 `Caused by: java.lang.ClassNotFoundException`（来自 PluginClassLoader），
 * 属于运行期类加载失败（jar 被热替换），与本类的初始化无关。
 *
 * 这里钉死"本类自身的初始化与配方表访问是干净的、不会抛异常"这一事实，防止：
 *  - 有人往配方表里塞了重复输入（buildTable 的 require 会在 <clinit> 里抛）；
 *  - 有人用了不存在的 Material 常量或 null；
 *  - 有人把静态初始化块改成依赖外部就绪状态（CE/配置）而在首次访问时抛错。
 *
 * 纯逻辑：不碰世界、不碰调度、不碰 CraftEngine，仅验证配方层本身。
 */
class ProcessingRecipesInitTest {

    @Test
    fun `首次访问 ProcessingRecipes 能完成静态初始化而不抛异常`() {
        // Class.forName(initialize=true) 会真正执行 object 的 <clinit>；
        // 若初始化块抛错，这里会直接抛 ExceptionInInitializerError —— 即事故里被误判的那种。
        val clazz = Class.forName(
            "com.linmumua.mucreate.machine.processing.ProcessingRecipes",
            true,
            this::class.java.classLoader,
        )
        assertNotNull(clazz)
        // 单例 INSTANCE 已建立（object 初始化完成的标志）。
        assertNotNull(clazz.getField("INSTANCE").get(null))
    }

    @Test
    fun `四张配方表访问都不抛异常且已完成初始化`() {
        // 业务原因：驱动层每个周期都会访问这些表；若访问本身抛异常，
        // 表现为"机器在转但物品处理整条链路崩"，与本次事故现象一致。
        assertTrue(ProcessingRecipes.CRUSHING.isNotEmpty())
        assertTrue(ProcessingRecipes.MILLING.isNotEmpty())
        assertTrue(ProcessingRecipes.PRESSING.isNotEmpty())
        assertTrue(ProcessingRecipes.MIXING.isNotEmpty())

        // 暴露给驱动层的查询入口逐一访问，确保不抛。
        assertNotNull(ProcessingRecipes.crushing(Material.IRON_ORE))
        assertNotNull(ProcessingRecipes.milling(Material.WHEAT))
        assertNotNull(ProcessingRecipes.pressing(Material.IRON_INGOT))
        assertNotNull(ProcessingRecipes.mixing(mapOf(Material.ANDESITE to 1, Material.IRON_NUGGET to 1)))
    }

    @Test
    fun `表内所有 Material 字段与产物都非空`() {
        // 业务原因：静态表里若混入 null Material，首次访问就会 NPE 并被当成本类初始化失败。
        listOf(
            ProcessingRecipes.CRUSHING,
            ProcessingRecipes.MILLING,
            ProcessingRecipes.PRESSING,
        ).forEach { table ->
            table.forEach { (input, recipe) ->
                assertNotNull(input)
                assertNotNull(recipe.input)
                recipe.outputs.forEach { out ->
                    assertNotNull(out.material, "产物底材不能为 null：$input")
                    assertTrue(out.amount >= 1, "产物个数必须 ≥ 1：$input")
                    assertTrue(out.chance > 0.0 && out.chance <= 1.0, "产物概率必须落在 (0,1]：$input")
                }
            }
        }
        ProcessingRecipes.MIXING.forEach { recipe ->
            recipe.inputs.keys.forEach { assertNotNull(it) }
            recipe.outputs.forEach { assertNotNull(it.material) }
        }
    }
}
