package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.windmill.WindmillAssembly.Step
import com.linmumua.mucreate.windmill.WindmillStructure.Pos
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 装配判定（[WindmillAssembly.step]）的单测。
 *
 * ## 业务原因：这些错都不会报错，只会让玩家看到"帆不对劲"
 *
 * 1. **门槛写松**（>= 8 写成 >= 1）：7 片帆也起渲染 ⇒ 静态帆被藏、旋转的那份却因为
 *    `isAssembled == false` 转速为 0 ⇒ 玩家看到一片**不动的隐形帆**，比不装配更糟。
 * 2. **门槛写紧**（> 8）：正好 8 片帆不转 —— 而 8 片是 Create 的默认最低配置，
 *    也就是最常见的那台风机。
 * 3. **只看帆数、不看格集**：玩家拆一片又补一片（帆数不变）时结构已经变了，
 *    不重建的话实体还按旧摆位在转，看到的是**帆错位 / 转轴偏移**。
 * 4. **重复 START**：周期复核每 5 秒走到这里一次，若每次都重建，帆会周期性闪烁。
 *
 * @author linmumua
 */
class WindmillAssemblyTest {

    private fun cells(n: Int): Set<Pos> = (0 until n).mapTo(LinkedHashSet()) { Pos(it, 64, 0) }

    // ------------------------------------------------------------------ 门槛

    @Test
    fun `没渲染过时 8 片帆起渲染`() {
        assertEquals(Step.START, WindmillAssembly.step(sails = 8, renderedCells = null, cells = cells(8)))
    }

    @Test
    fun `没渲染过时 7 片帆不装配`() {
        // Create 的 minimumWindmillSails = 8：不够就抛 notEnoughSails，不是"慢慢转"。
        assertEquals(Step.IDLE, WindmillAssembly.step(sails = 7, renderedCells = null, cells = cells(7)))
        assertEquals(Step.IDLE, WindmillAssembly.step(sails = 0, renderedCells = null, cells = emptySet()))
    }

    @Test
    fun `已经渲染着时 8 片帆保持不动`() {
        val c = cells(8)
        assertEquals(Step.IDLE, WindmillAssembly.step(sails = 8, renderedCells = c, cells = c))
    }

    @Test
    fun `已经渲染着时掉到 7 片帆要拆掉`() {
        assertEquals(
            Step.STOP,
            WindmillAssembly.step(sails = 7, renderedCells = cells(8), cells = cells(7)),
        )
    }

    @Test
    fun `帆数增加但格集没变不重建`() {
        // 不会发生（帆数变必然格集变），但语义上必须一致：格集相同就是"已经是这个样子了"。
        val c = cells(12)
        assertEquals(Step.IDLE, WindmillAssembly.step(sails = 12, renderedCells = c, cells = c))
    }

    // ------------------------------------------------------------------ 结构变化

    @Test
    fun `帆数不变但格子换了要重建`() {
        val old = cells(8)
        val moved = old.map { Pos(it.x, it.y + 1, it.z) }.toSet()
        // 玩家拆一片、在别处补一片：帆数还是 8，但摆位全变了。
        assertEquals(Step.REBUILD, WindmillAssembly.step(sails = 8, renderedCells = old, cells = moved))
    }

    @Test
    fun `帆数增加且格集变了要重建`() {
        val old = cells(8)
        assertEquals(Step.REBUILD, WindmillAssembly.step(sails = 16, renderedCells = old, cells = cells(16)))
    }

    // ------------------------------------------------------------------ 边界

    @Test
    fun `帆数够但格集为空不起渲染`() {
        // 防御性：没有格子就没有可摆位的帆，起一套空实体只是白占资源。
        assertEquals(Step.IDLE, WindmillAssembly.step(sails = 8, renderedCells = null, cells = emptySet()))
    }

    @Test
    fun `帆数够但格集变空要把已有的拆掉`() {
        assertEquals(Step.STOP, WindmillAssembly.step(sails = 8, renderedCells = cells(8), cells = emptySet()))
    }

    @Test
    fun `十六片帆与两百片帆都算装配`() {
        assertEquals(Step.START, WindmillAssembly.step(sails = 16, renderedCells = null, cells = cells(16)))
        assertEquals(Step.START, WindmillAssembly.step(sails = 200, renderedCells = null, cells = cells(200)))
    }

    @Test
    fun `格集相等按内容比而不是按实例比`() {
        val rendered = cells(8)
        // 每次收集都会新建一个 Set 实例：按实例比会把每一轮周期复核都判成"结构变了"。
        val fresh = cells(8).toSet()
        assertEquals(Step.IDLE, WindmillAssembly.step(sails = 8, renderedCells = rendered, cells = fresh))
    }

    // ------------------------------------------------------------------ 身份变化

    /**
     * **格集没变但身份变了（换色 / 换法线）必须重建。**
     *
     * 这是"只比格集"必然漏掉的一类：玩家把白帆换成红帆，格子一个没动，
     * 旧实现判 IDLE ⇒ 转起来的副本永远停在旧颜色，重登才恢复。
     * 事件驱动把"身份可能变了"传成 `signatureChanged`，判定必须据此 REBUILD。
     */
    @Test
    fun `格集不变但身份变了要重建`() {
        val same = cells(8)
        assertEquals(
            Step.REBUILD,
            WindmillAssembly.step(
                sails = 8,
                renderedCells = same,
                cells = same.toSet(),
                signatureChanged = true,
            ),
        )
    }

    /** 没有任何变化时必须是 IDLE：周期复核每 5 秒走到这里，重建会周期性闪烁。 */
    @Test
    fun `身份没变且格集没变保持空闲`() {
        val same = cells(8)
        assertEquals(
            Step.IDLE,
            WindmillAssembly.step(
                sails = 8,
                renderedCells = same,
                cells = same.toSet(),
                signatureChanged = false,
            ),
        )
    }

    /** 还没渲染过时，身份脏位不影响 START（不能因为脏位就判别的步骤）。 */
    @Test
    fun `没渲染过时身份脏位仍然从 START 开始`() {
        assertEquals(
            Step.START,
            WindmillAssembly.step(
                sails = 8,
                renderedCells = null,
                cells = cells(8),
                signatureChanged = true,
            ),
        )
    }
}
