package com.linmumua.mucreate.gear

/**
 * 摆放校验：传动件之间的相邻规则。
 *
 * 规则逐条对标 Create 的 `CogWheelBlock.isValidCogwheelPosition`：
 * 1. **同轴方向不校验**——沿齿轮自转轴方向可以任意堆叠/对接；
 * 2. 邻居沿接触方向有轴（即同轴对接）→ 允许；
 * 3. 邻居是大齿轮 → 拒绝（大齿轮半径是小的 2 倍，正交并排会互相穿插）；
 * 4. 自己是大齿轮且邻居是小齿轮 → 拒绝。
 * 只要不满足上述拒绝条件就允许，因此小齿轮之间正交相邻、大小齿轮斜向相邻都可放。
 *
 * 斜向啮合不需要在这里校验：斜向不占方块空间，永远不会穿插。
 *
 * **手摇曲柄（[GearType.CRANK]）为什么不需要特例**：
 * 曲柄不是齿轮（[GearType.meshes] = false，与传动杆同口径），所以
 * - 第 3 条只看**邻居**是不是大齿轮：大齿轮盘面占两格，曲柄那块地照样会被压住，
 *   所以"曲柄贴着大齿轮放"必须跟其它部件一样被拒绝 —— 这条与曲柄是不是齿轮无关；
 * - 第 4 条的前提是 `neighbour.type.meshes`：曲柄不在名单里，
 *   因此"大齿轮旁边放曲柄"不会触发大齿轮的并排限制。这正是"曲柄本身不是齿轮"的口径，
 *   （传动杆早就是这个行为，曲柄沿用同一口径，不新增分支。）
 * - 曲柄旁边的齿轮仍按上面四条正常校验，没有任何短路。
 *
 * 已知遗留：大齿轮与"占满一格的轴类部件"（传动杆 / 曲柄）正交相邻时，
 * 只有从大齿轮侧发起会被第 4 条挡住，反过来从轴件侧发起会被第 3 条挡住 ——
 * 判定结果取决于先放哪一个。这是本文件早于曲柄就存在的口径，本次不改。
 *
 * 纯函数，不依赖 Bukkit，便于单测。
 *
 * @author linmumua
 */
object PlacementRules {

    /** 已放置的传动件：类型 + 轴向。 */
    data class Placed(val type: GearType, val axis: GearAxis)

    /**
     * 校验结果。
     *
     * @param allowed 是否允许
     * @param reason  不允许时的中文原因（可直接发玩家）
     */
    data class Verdict(val allowed: Boolean, val reason: String? = null) {
        companion object {
            val OK = Verdict(true)
        }
    }

    /**
     * 6 个正交方向。
     *
     * 每项是「单位偏移 -> 该偏移所沿的轴」。轴要按偏移本身算，不能取邻居的轴：
     * 判断「同轴方向跳过」必须用偏移方向的轴（沿 Y 堆叠时偏移方向的轴是 Y）。
     */
    private val DIRECTIONS: List<Pair<Triple<Int, Int, Int>, GearAxis>> = listOf(
        Triple(1, 0, 0) to GearAxis.X,
        Triple(-1, 0, 0) to GearAxis.X,
        Triple(0, 1, 0) to GearAxis.Y,
        Triple(0, -1, 0) to GearAxis.Y,
        Triple(0, 0, 1) to GearAxis.Z,
        Triple(0, 0, -1) to GearAxis.Z,
    )

    /**
     * 判断在目标位置放 [placing]（轴向 [placingAxis]）是否合法。
     *
     * 只沿 6 个正交方向查询邻居，斜向永远不查——斜向不占方块空间，不会穿插。
     *
     * @param neighborAt 查询相对偏移处已放置的传动件；没有则返回 null。偏移为 6 个正交单位向量。
     */
    fun validate(
        placing: GearType,
        placingAxis: GearAxis,
        neighborAt: (dx: Int, dy: Int, dz: Int) -> Placed?,
    ): Verdict {
        // 第 1 批动力部件（离合器 / 链盒 / 水车 / 加工机械等）没有齿圈，
        // 不参与"相邻齿轮必须同尺寸"的限制，直接放行。
        // 反方向（旁边是新部件、放的是齿轮）也不受影响：新部件 meshes = false，不触发第 4 条。
        if (placing.isBatchPart) return Verdict.OK

        for ((offset, dirAxis) in DIRECTIONS) {
            // 1. 沿自己的自转轴方向不校验：同轴堆叠/对接永远合法
            if (dirAxis == placingAxis) continue

            val neighbour = neighborAt(offset.first, offset.second, offset.third) ?: continue

            // 2. 邻居沿接触方向有轴 —— 相当于同轴对接，不与本齿轮的盘面抢同一格空间
            if (neighbour.axis == dirAxis) continue

            // 3. 邻居是大齿轮：半径 2×，正交并排必穿插，一律拒绝
            if (neighbour.type == GearType.LARGE) {
                return Verdict(
                    false,
                    "§c旁边是${cnName(neighbour.type)}，不能正对着贴齿轮§7" +
                        "（大齿轮占两格，会互相穿插）；§7请斜向错开一格，或沿轴向对接",
                )
            }

            // 4. 自己是大齿轮、邻居是小齿轮（含齿轮箱）：同样穿插。
            //    传动杆不参与啮合（meshes = false），不算齿轮，不触发这条。
            if (placing == GearType.LARGE && neighbour.type.meshes) {
                return Verdict(
                    false,
                    "§c大齿轮旁边不能贴${cnName(neighbour.type)}§7；请斜向错开一格，或改成同尺寸",
                )
            }
        }

        return Verdict.OK
    }

    /** 中文名，用于提示文案。 */
    private fun cnName(type: GearType): String = DrivetrainText.displayName(type)
}
