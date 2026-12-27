package com.linmumua.mucreate.windmill

/**
 * 「装配状态」→「渲染该做什么」的纯判定。
 *
 * ## 装配在这里是什么意思
 *
 * Create 的风车轴承是**自动装配**的：帆数达到 `minimumWindmillSails`（默认 8）就装上，
 * 装不上时抛 `AssemblyException.notEnoughSails` —— 即"不够帆就根本不装配"，
 * 而不是"以很低的转速转"。门槛判定已经由 [WindmillSpeed.isAssembled] 表达，
 * 本文件只负责把那个结论翻译成渲染层的动作。
 *
 * ## 为什么单独一个纯函数
 *
 * 装配/拆卸的**时机**散在触发层里（轴承放置、帆增减、周期复核、区块加载……），
 * 但"这一刻该起渲染、该拆渲染、还是什么都不用做"是**同一个判定**。
 * 把它写成纯函数，才能在没有服务端的情况下把边界钉住 —— 尤其是
 * **"帆数没变、格子变了"**（玩家拆一片又补一片）这种只在实机上偶发的情况：
 * 只看帆数会认为没变化、渲染停在上一次的摆位上，玩家看到的是"帆错位"。
 *
 * @author linmumua
 */
object WindmillAssembly {

    /** 渲染层这一刻该做的动作。 */
    enum class Step {
        /** 已经是对的：不重复建实体，也不重复隐藏静态帆（周期复核每 5 秒都会走到这里）。 */
        IDLE,

        /** 从"没渲染"到"渲染"：起一套帆的展示实体。 */
        START,

        /** 结构变了（帆增减 / 换了位置）：拆掉旧的再起新的，否则摆位与实体下标对不上。 */
        REBUILD,

        /** 从"渲染"退回"没渲染"：移除展示实体、把静态帆还回可见。 */
        STOP,
    }

    /**
     * 判定下一步。
     *
     * @param sails 本次收集到的帆数（未截断的结论）
     * @param renderedCells 当前**正在渲染**的帆格集；`null` = 没在渲染
     * @param cells 本次收集到的结构格集（即该渲染的帆格）
     * @param motionAssembled 这套结构**应当处于装配态**吗。
     *        装配态快照存在但已标记为"待恢复"（[com.linmumua.mucreate.windmill.WindmillSnapshot.assembled] = false）时
     *        传 `false`：此时帆数仍是快照里的数（不该被判成"帆不够"），但结论必须是 STOP
     *        —— 把方块放回去，而不是继续转。
     * @param signatureChanged 这一格的**身份**变了（换色 / 换法线 / 换帆框），但格集没变。
     *        这是"只比格集"必然漏掉的一类变化：玩家把白帆换成红帆，格集一模一样，
     *        旧实现判 IDLE，转起来的副本永远停在旧颜色。
     */
    fun step(
        sails: Int,
        renderedCells: Set<WindmillStructure.Pos>?,
        cells: Set<WindmillStructure.Pos>,
        motionAssembled: Boolean = true,
        signatureChanged: Boolean = false,
    ): Step {
        // 帆不够 = 原版 notEnoughSails = 不装配。已经起过渲染的要收回去。
        // cells 为空同样不能起渲染（没有可摆位的格子，起了也只是一套空实体）。
        val assembled = motionAssembled && WindmillSpeed.isAssembled(sails) && cells.isNotEmpty()
        if (!assembled) return if (renderedCells == null) Step.IDLE else Step.STOP
        if (renderedCells == null) return Step.START
        if (renderedCells != cells) return Step.REBUILD
        // 格集没变但身份变了（换色 / 换法线）：也必须重建，否则外观永远停在旧的
        return if (signatureChanged) Step.REBUILD else Step.IDLE
    }
}
