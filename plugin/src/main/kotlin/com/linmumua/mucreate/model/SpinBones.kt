package com.linmumua.mucreate.model

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearDirection
import org.bukkit.block.BlockFace

/**
 * 哪些骨骼挂角度修饰器、各自乘什么符号。
 *
 * - 普通件：一根 `<model>_spin`，符号 +1。
 * - 齿轮箱：四根 `<model>_spin_<d>`，每根的局部 +Y 已由 `orient_<d>` 骨骼转到朝外方向 `d̂`，
 *   角度按"绕朝外方向"计。
 *
 * ## 齿轮箱的符号由**来源面**决定，不是固定的四根
 *
 * 符号的唯一来源是 [GearDirection.gearboxPortOutwardSign]，它落地的是 Create
 * `RotationPropagator.getAxisModifier` 与 `GearboxVisual.getSpeed` 那条共同公式
 * （两处逐句一致，已核字节码，见 [GearDirection] 的 KDoc）。
 *
 * 旧实现把 `{E/W: +1, S/N: -1}` 写死，那只是"动力从 EAST 或 NORTH 进"时的取值；
 * 来源面换成 WEST / SOUTH 时整张表要**整体取反**。漏掉的那一半在游戏里表现为
 * "齿轮箱四根半轴相对输入轴全部反转"。
 *
 * 每根半轴的取值（A/B = 垂直于自转轴的两个轴）：
 * ```
 * 来源面 ∈ {+A, -B}  →  +A:+1  -A:+1  +B:-1  -B:-1
 * 来源面 ∈ {-A, +B}  →  上表整体取反
 * 来源面未知         →  按 [GearDirection.baseSourceFace] 的代表面渲染（见该函数 KDoc）
 * ```
 * 以 AXIS = Y 为例：来源 EAST → E+1/W+1/S-1/N-1；来源 WEST → E-1/W-1/S+1/N+1。
 *
 * @author linmumua
 */
object SpinBones {

    /**
     * 齿轮箱**基准**四根半轴骨骼（后缀）及其符号。
     *
     * 符号值与 `gearboxFaces(modelId, Y, null)` **逐面相同**，但**键是后缀、不是骨骼全名**：
     * 这张表模型无关（不含 modelId），[faces] / [gearboxFaces] 才交出
     * `<modelId>_spin_<后缀>` 形式的全名。两者是同一张表的两种命名，不能直接对等比较 ——
     * 要比对请先按 [single] + 后缀拼回全名。
     *
     * 真正要按来源面取符号的调用方必须用 [gearboxFaces] / [resolve]，不要直接用这张表 ——
     * 它只是"来源面属于基准类"时的特例。
     */
    val GEARBOX_FACES: Map<String, Double> = linkedMapOf(
        "east" to 1.0,
        "west" to 1.0,
        "south" to -1.0,
        "north" to -1.0,
    )

    /** 半轴骨骼后缀：面 → 后缀（与模型 `orient_<d>` 的命名一致）。 */
    fun suffixOf(face: BlockFace): String = when (face) {
        BlockFace.EAST -> "east"
        BlockFace.WEST -> "west"
        BlockFace.SOUTH -> "south"
        BlockFace.NORTH -> "north"
        BlockFace.UP -> "up"
        BlockFace.DOWN -> "down"
        // 六向之外（SELF、1.13+ 的斜向面）没有 `orient_<d>` 骨骼：给一个确定的名字，
        // 由下游 `exists()` 查不到即丢弃，不在这里抛异常、也不猜一个"最接近"的朝向。
        else -> face.name.lowercase()
    }

    /** 单骨骼件的骨骼名。 */
    fun single(modelId: String): String = modelId.lowercase() + "_spin"

    /**
     * 多骨骼件（齿轮箱）的候选骨骼名 → 符号，**按自转轴与来源面求值**。
     *
     * @param modelId 模型 id（骨骼名 = `<modelId>_spin_<后缀>`）
     * @param rotationAxis 该齿轮箱的自转轴（方块 AXIS 属性）：决定 4 个半轴落在哪些面上
     *   —— AXIS = Y 是 E/W/S/N，AXIS = X 是 U/D/S/N，AXIS = Z 是 U/D/E/W
     * @param sourceFace 上游来源面（[com.linmumua.mucreate.gear.GearNetwork.SolveResult.gearboxSourceFaces]
     *   给出的方向）；`null` 表示尚未确定，按 [GearDirection.baseSourceFace] 渲染
     */
    fun gearboxFaces(modelId: String, rotationAxis: GearAxis, sourceFace: BlockFace?): Map<String, Double> {
        val effective = sourceFace ?: GearDirection.baseSourceFace(rotationAxis)
        return GearDirection.gearboxPorts(rotationAxis).associate { face ->
            "${single(modelId)}_${suffixOf(face)}" to
                GearDirection.gearboxPortOutwardSign(rotationAxis, effective, face).toDouble()
        }
    }

    /** 旧口径：AXIS = Y、来源面未知时的四根水平半轴。等价于 `gearboxFaces(modelId, Y, null)`。 */
    fun faces(modelId: String): Map<String, Double> =
        gearboxFaces(modelId, GearAxis.Y, null)

    /**
     * 解析模型里实际存在的 spin 骨骼：先找 `<model>_spin`，找不到再找四根 `<model>_spin_<d>`。
     *
     * @param exists 骨骼是否存在（生产里查 tracker，单测注入）
     * @return 骨骼名 → 符号；一根都没有时为空
     */
    fun resolve(modelId: String, exists: (String) -> Boolean): Map<String, Double> =
        resolve(modelId, GearAxis.Y, null, exists)

    /**
     * [resolve] 的按轴向 / 来源面重载（齿轮箱半轴符号的真正入口）。
     *
     * @param rotationAxis 该齿轮箱的自转轴；非齿轮箱件可传 [GearAxis.Y]（不影响单骨骼路径）
     * @param sourceFace 上游来源面；`null` 表示尚未确定
     */
    fun resolve(
        modelId: String,
        rotationAxis: GearAxis,
        sourceFace: BlockFace?,
        exists: (String) -> Boolean,
    ): Map<String, Double> {
        val one = single(modelId)
        if (exists(one)) return mapOf(one to 1.0)
        return gearboxFaces(modelId, rotationAxis, sourceFace).filterKeys(exists)
    }
}
