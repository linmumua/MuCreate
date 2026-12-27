package com.linmumua.mucreate.machine.processing

import org.bukkit.Material
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 粉碎轮"能用哪些配方"的单测。
 *
 * 业务原因：Create 6.0.10 `CrushingWheelControllerBlockEntity.findRecipe()` 是
 * `CRUSHING.find(...)` 失败后**回落 `MILLING.find(...)`**（两轮本身也能磨粉）。
 * 我们的驱动层曾经只查粉碎表，于是"只有研磨配方"的物品掉进缝隙会被判成无配方，
 * 而原版的无配方分支（`applyRecipe` 的 else 分支 `inventory.clear()`）是**直接销毁物品**：
 * 玩家丢进粉碎轮的小麦、圆石会凭空消失，且没有任何提示。
 *
 * 这里同时钉住两件事：
 * 1. 只有研磨配方的物品**必须**被粉碎轮接受（不回落就是销毁物品）；
 * 2. 回落不能变成"万能机器"：两边都没有配方的物品仍返回 null（走原版销毁分支）。
 *
 * @author linmumua
 */
class CrushingWheelRecipeTest {

    @Test
    fun `只有研磨配方的物品必须被粉碎轮接受`() {
        // 前提：这两个物品确实不在粉碎表里（否则本用例失去意义）
        assertNull(ProcessingRecipes.CRUSHING[Material.WHEAT], "小麦不该有粉碎配方")
        assertNull(ProcessingRecipes.CRUSHING[Material.COBBLESTONE], "圆石不该有粉碎配方")
        assertNotNull(ProcessingRecipes.MILLING[Material.WHEAT])
        assertNotNull(ProcessingRecipes.MILLING[Material.COBBLESTONE])

        // 业务断言：粉碎轮必须能处理它们，且用的是研磨那条配方
        val wheat = ProcessingDriver.crushingWheelRecipe(Material.WHEAT)
        assertNotNull(wheat, "小麦丢进粉碎轮必须能磨粉，不能按无配方销毁")
        assertEquals(ProcessingRecipes.MILLING[Material.WHEAT], wheat)
        assertEquals(150, wheat.durationTicks, "用的是研磨配方的 processing_time")

        val cobble = ProcessingDriver.crushingWheelRecipe(Material.COBBLESTONE)
        assertNotNull(cobble)
        assertEquals(ProcessingRecipes.MILLING[Material.COBBLESTONE], cobble)
    }

    @Test
    fun `两边都有配方时粉碎优先`() {
        // 业务原因：沙砾同时有粉碎（→ 沙 + 燧石 + 黏土球）与研磨（→ 燧石）两条配方。
        // 上游先查 CRUSHING，所以粉碎轮必须产出"沙"，不能被研磨那条顶掉。
        val crushing = ProcessingRecipes.CRUSHING[Material.GRAVEL]
        val milling = ProcessingRecipes.MILLING[Material.GRAVEL]
        assertNotNull(crushing)
        assertNotNull(milling)
        assertTrue(
            crushing.outputs.any { it.material == Material.SAND },
            "粉碎配方应以沙为保底产物",
        )

        val used = ProcessingDriver.crushingWheelRecipe(Material.GRAVEL)
        assertEquals(crushing, used, "粉碎轮必须优先用粉碎配方")
    }

    @Test
    fun `两边都没有配方的物品仍然返回 null`() {
        // 业务原因：回落不能变成"什么都能粉碎"。上游找不到配方时
        // `applyRecipe` 走 else 分支销毁物品 —— 这是原版行为，不能被回落逻辑悄悄改掉。
        assertNull(ProcessingRecipes.CRUSHING[Material.DIRT])
        assertNull(ProcessingRecipes.MILLING[Material.DIRT])
        assertNull(ProcessingDriver.crushingWheelRecipe(Material.DIRT))
    }

    @Test
    fun `粉碎表里的物品不受回落影响`() {
        // 业务原因：回落是"粉碎查不到才走"，不能改变已有粉碎配方的产物（回归边界）。
        val iron = ProcessingDriver.crushingWheelRecipe(Material.IRON_ORE)
        assertNotNull(iron)
        assertEquals(ProcessingRecipes.CRUSHING[Material.IRON_ORE], iron)
        assertEquals(250, iron.durationTicks)
    }
}
