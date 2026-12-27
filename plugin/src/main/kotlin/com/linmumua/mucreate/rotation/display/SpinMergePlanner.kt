package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.model.AnimationAnchor

/**
 * 同轴连续堆叠合并（第 3 步 A）的**纯规划器**。
 *
 * 目标：把沿同一旋转轴首尾紧挨、且"属于同一整体"的若干件，合并成一个旋转层实体
 * （用一个 `_spin_xN` 模型 + 轴向放大 N 倍的实体 Transformation 渲染整段），把 N 个实体的
 * 发包量降成 1 个。N 只取 2/4/8（贪心切段，见 [chunkSizes]）。
 *
 * ## "同一整体"的判定（六条，必须全部满足）
 *
 * 1. **同一世界、同一 CE id（同一模型），且该 id 在白名单 [MERGE_AXIAL_THICKNESS] 里**
 *    （单轴、轴向厚度为整数格的件；仅 `large_water_wheel` / `water_wheel` / `shaft`；
 *    gearbox、带静态层的轴承、沿轴堆叠会互相穿插的齿轮不放）。`mounted`（吸附曲柄）不参与。
 * 2. **同一旋转轴、同一 clip/朝向、同一 yOffset**（三者相同即 [SpinLayerDisplay.baseRotationForClip]
 *    得到的 baseRotation 相同，渲染姿态一致）。
 * 3. **沿轴首尾相邻**：相邻两件的方块坐标在轴向上相差恰好"该件轴向厚度"格，其余两轴坐标完全相同；
 *    中间缺一格就断开。
 * 4. **实际计算出的角度函数完全相同**（见 [AngleSignature]：驱动时钟代际、倍率 ratio、啮合相位 phase、
 *    角度补偿 offset、带符号倍率 multiplier、LOD 全相等）。**不能只按"同一网络"判断** ——
 *    同网不同件可能有不同 ratio / 相位补偿 / 转向。
 * 5. **同一 Folia 分段 [SpinLayerTicker.SectionKey]**（跨分段在边界断开，不跨区合并）。
 * 6. 任何成员被拆/换朝向/转速方向相位变化/区块卸载时，整段立即拆开重新分组（由运行层按
 *    本规划器每轮重算实现）；重新分组只在 [AngleSignature] 完全相同的成员间发生，因此角度连续、不跳角。
 *
 * 本对象只做纯计算，不碰 Bukkit；单测可直接构造 [MergeCandidate] 覆盖相邻/断开/不同相位/不同朝向/
 * 跨分段/拆中间一件重分组/20 件切成 8+8+4 等场景。
 *
 * @author linmumua
 */
internal object SpinMergePlanner {

    /**
     * 允许合并的白名单：`ceId → 轴向厚度（格）`。
     *
     * 逐个核对了 `craftengine/.../models/block/<id>_spin.json` 的包围盒：这几件的自转轴都是模型局部 +Y，
     * 且在轴向（Y）上厚度恰为 1 格（16 像素，`Y[0,16]`），沿轴首尾相接即可拼成长轴/长串轮，几何不重叠。
     *
     * 不收录（"不确定的不放"）：
     * - `gearbox`：4 根 `_spin_<方向>` 半轴，多轴；
     * - `mechanical_bearing` / `clockwork_bearing` / `windmill_bearing`：双层（旋转层 + 静态顶板），
     *   合并后静态顶板无法一一对应；
     * - `cogwheel` / `large_cogwheel` 等齿轮：沿自转轴堆叠会互相穿插（啮合发生在垂直于轴的平面内），
     *   且玩家不会把同款齿轮沿轴串成一柱；
     * - 其余机器件（press/drill/saw…）是整机、不应沿轴串接。
     */
    val MERGE_AXIAL_THICKNESS: Map<String, Int> = linkedMapOf(
        "large_water_wheel" to 1,
        "water_wheel" to 1,
        "shaft" to 1,
    )

    /** 该 ceId 是否允许参与纵向合并。 */
    fun isMergeableCeId(ceId: String): Boolean = ceId.lowercase() in MERGE_AXIAL_THICKNESS

    /** 该 ceId 的轴向厚度（格）；不在白名单返回 null。 */
    fun axialThicknessOf(ceId: String): Int? = MERGE_AXIAL_THICKNESS[ceId.lowercase()]

    /**
     * 一个层的**角度函数签名**（条件 4）。只有完全相等才可合并。
     *
     * - [clockGeneration]：驱动 Clock 的代际号（`null` = 无 Drive，走 clip 回退公式）；
     * - [ratio] / [phase] / [offset]：Drive 的倍率 / 啮合相位 / 角度补偿；
     * - [multiplier]：`appliedMultiplier`（带符号，正反号与幅值都进签名）；
     * - [highSpeed]：所在网络是否已高速解耦（决定第 2 步的视觉降速系数，影响实际下发角度）。
     *
     * **LOD 不进签名**（曾经的 bug）：若把距离 LOD 系数放进签名，同一柱水车跨越 16/32 格
     * LOD 边界时相邻两件的签名就会不同 → 一柱被硬生生断成多段，永远合并不起来。
     * 正确做法：LOD 只影响"已合并段"这一整层的下发节流，统一按**段中心**（合并实体
     * 显示位置 = 整段中心）计算（见 `SpinLayerTicker` 的 tickAll / lodFactorFor）。
     *
     * 运行层构造签名时把 [phase] / [offset] 量化到 1e-9°（见 `SpinLayerTicker.signatureOf`），
     * 只为吸收 `(a + o) - a` 这类浮点舍入噪声；1e-9° 远低于任何可见差异。
     */
    data class AngleSignature(
        val clockGeneration: Long?,
        val ratio: Double,
        val phase: Double,
        val offset: Double,
        val multiplier: Float,
        val highSpeed: Boolean = false,
    )

    /**
     * 一个可参与合并的候选（一个已加载、已接管、在白名单内的层）。
     *
     * @property anchor 锚点（取坐标/轴向/clip/yOffset）
     * @property ceId 去掉命名空间与朝向后缀的 CE id（`large_water_wheel` 等）
     * @property section 所属 Folia 分段（条件 5）
     * @property signature 角度函数签名（条件 4）
     */
    data class MergeCandidate(
        val anchor: AnimationAnchor,
        val ceId: String,
        val section: SpinLayerTicker.SectionKey,
        val signature: AngleSignature,
    )

    /**
     * 一个合并段（一段连续成员，长度 2/4/8 才是真正合并的实体；长度 1 表示回退成独立层）。
     *
     * [members] 已沿轴向排好序。轴向厚度取自 [ceId]。
     */
    data class MergeChunk(val members: List<MergeCandidate>) {
        init {
            require(members.isNotEmpty()) { "MergeChunk 不能为空" }
        }

        val size: Int get() = members.size
        val ceId: String get() = members.first().ceId
        val axialThickness: Int get() = axialThicknessOf(ceId) ?: 1
        val first: MergeCandidate get() = members.first()
        val last: MergeCandidate get() = members.last()
    }

    /** 轴向坐标（沿旋转轴的那一维）。 */
    fun axialCoordinate(axis: GearAxis, x: Int, y: Int, z: Int): Int = when (axis) {
        GearAxis.X -> x
        GearAxis.Y -> y
        GearAxis.Z -> z
    }

    /** 垂直于轴的两维坐标（顺序固定，用于判定"其余两轴完全相同"）。 */
    fun inPlaneCoordinates(axis: GearAxis, x: Int, y: Int, z: Int): Pair<Int, Int> = when (axis) {
        GearAxis.X -> y to z
        GearAxis.Y -> x to z
        GearAxis.Z -> x to y
    }

    /**
     * 分组：返回若干"极大连续段"（每段已按轴向排序）。
     *
     * 同一 identity（世界/分段、ceId、轴、clip、yOffset、角度签名、垂直轴坐标）内，按轴向排序后
     * 相邻两件轴向差 == 厚度且垂直轴坐标相同 → 连成一段；否则断开。
     */
    fun group(candidates: List<MergeCandidate>): List<List<MergeCandidate>> {
        val eligible = candidates.filter { isMergeableCeId(it.ceId) && !it.anchor.mounted }
        // identity 桶：同世界分段 + 同 ceId + 同轴/clip/yOffset + 同角度函数 + 同垂直轴坐标。
        val buckets = LinkedHashMap<Any, MutableList<MergeCandidate>>()
        for (c in eligible) {
            val axis = c.anchor.axis
            val (i1, i2) = inPlaneCoordinates(axis, c.anchor.x, c.anchor.y, c.anchor.z)
            val key = listOf(
                c.section, c.ceId.lowercase(), axis, c.anchor.clip, c.anchor.yOffset,
                c.signature, i1, i2,
            )
            buckets.getOrPut(key) { ArrayList() } += c
        }
        val runs = ArrayList<List<MergeCandidate>>()
        for (members in buckets.values) {
            val axis = members.first().anchor.axis
            val thickness = axialThicknessOf(members.first().ceId) ?: 1
            val sorted = members.sortedBy { axialCoordinate(axis, it.anchor.x, it.anchor.y, it.anchor.z) }
            var run = ArrayList<MergeCandidate>()
            for (c in sorted) {
                if (run.isEmpty()) {
                    run.add(c)
                    continue
                }
                val prev = run.last()
                val prevAxial = axialCoordinate(axis, prev.anchor.x, prev.anchor.y, prev.anchor.z)
                val curAxial = axialCoordinate(axis, c.anchor.x, c.anchor.y, c.anchor.z)
                if (curAxial - prevAxial == thickness) {
                    run.add(c)
                } else {
                    runs.add(run)
                    run = ArrayList<MergeCandidate>().also { it.add(c) }
                }
            }
            if (run.isNotEmpty()) runs.add(run)
        }
        return runs
    }

    /**
     * 8/4/2/1 贪心切段：把长度 [n] 的连续段切成若干块，每块大小 ∈ {8,4,2,1}，尽量用大块。
     *
     * 例：20 → [8,8,4]；12 → [8,4]；10 → [8,2]；7 → [4,2,1]；5 → [4,1]；3 → [2,1]；1 → [1]。
     */
    fun chunkSizes(n: Int): List<Int> {
        require(n >= 0) { "n 不能为负：$n" }
        val parts = IntArray(0).toMutableList()
        var remaining = n
        val steps = intArrayOf(8, 4, 2, 1)
        while (remaining > 0) {
            val pick = steps.first { remaining >= it }
            parts.add(pick)
            remaining -= pick
        }
        return parts
    }

    /**
     * 完整规划：对 [candidates] 分组后，每个连续段按 [chunkSizes] 切块。
     *
     * 返回**全部**块（含 size==1 的块）。运行层据此：size>=2 的块合并成一个实体；size==1 的块回退为独立层。
     */
    fun plan(candidates: List<MergeCandidate>): List<MergeChunk> {
        val chunks = ArrayList<MergeChunk>()
        for (run in group(candidates)) {
            var index = 0
            for (size in chunkSizes(run.size)) {
                chunks.add(MergeChunk(run.subList(index, index + size).toList()))
                index += size
            }
        }
        return chunks
    }

    /**
     * 纯函数：合并段实体的**世界中心坐标**（与 [SpinLayerDisplay.entityCenter] 同口径，但按整段算）。
     *
     * - 轴向：`首件轴向坐标 + N/2`（覆盖 N 个厚度为 t 的格，实体居中；等价于单件时的 `coord+0.5`）；
     * - 垂直轴：`coord + 0.5`；
     * - 竖直修正 `yOffset` 加到 Y 上。
     *
     * 例（轴 Y，N=8，首件 y=64）：Y 中心 = 64 + 8/2 = 68.0，X/Z = 各自 +0.5。
     */
    fun segmentCenter(chunk: MergeChunk): Triple<Double, Double, Double> {
        val a = chunk.first.anchor
        val axis = a.axis
        val n = chunk.size
        val thickness = chunk.axialThickness
        val yOffset = a.yOffset
        val firstAxial = axialCoordinate(axis, a.x, a.y, a.z).toDouble()
        val centerAxial = firstAxial + thickness * n / 2.0
        return when (axis) {
            GearAxis.X -> Triple(centerAxial, a.y + 0.5 + yOffset, a.z + 0.5)
            GearAxis.Y -> Triple(a.x + 0.5, centerAxial + yOffset, a.z + 0.5)
            GearAxis.Z -> Triple(a.x + 0.5, a.y + 0.5 + yOffset, centerAxial)
        }
    }

    /** 量化粒度（度）：只吸收浮点舍入噪声，远低于任何可见差异。 */
    const val SIGNATURE_QUANTUM: Double = 1.0e-9

    /** 把角度类数值量化到 [SIGNATURE_QUANTUM]，用于签名比较。 */
    fun quantize(value: Double): Double =
        if (!value.isFinite()) value else Math.round(value / SIGNATURE_QUANTUM) * SIGNATURE_QUANTUM

    /** offset 先按 360° 取模到 `[0,360)` 再量化：相差整圈的两件画面完全相同。 */
    fun normalizedOffset(offset: Double): Double {
        if (!offset.isFinite()) return offset
        val wrapped = ((offset % 360.0) + 360.0) % 360.0
        val q = quantize(wrapped)
        return if (q >= 360.0) 0.0 else q
    }

    /**
     * 合并段的稳定 key：`world|首件x|y|z|ceId|axis|clip|yOffset|xN`。
     * 规划不变时 key 不变，运行层据此复用已有实体（不重建）。
     */
    fun segmentKey(chunk: MergeChunk): String {
        val a = chunk.first.anchor
        return "merged|${a.world}|${a.x}|${a.y}|${a.z}|${chunk.ceId.lowercase()}|${a.axis}|${a.clip}|${a.yOffset}|x${chunk.size}"
    }

}
