package com.linmumua.mucreate.gear

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 全部 core 模型（models/create_*.bbmodel）的 spin 系列 clip 契约。
 *
 * 为什么要读模型：转速倍率按「spin clip 2 秒转 360° = 30 RPM」换算（[GearKinematics.SPIN_CLIP_RPM]），
 * 任何一个模型的 clip 时长或角度不同，同轴的传动杆 / 齿轮 / 曲柄在同一 RPM 下就会转得不一样快。
 *
 * 更关键的是**方向**：`spin` / `spin_x` / `spin_z` / `spin_up` / `spin_neg_x` / `spin_neg_z`
 * 的 `_root` 骨骼带不同的固定旋转，同样一段「local Y +360°」落到世界坐标后可能是 +X，也可能是 −X。
 * [GearKinematics.clipDirectionSign] 必须把这些基础 clip 统一折算成 `GearAxis` 的正方向；
 * 任何一格标错，实机就会表现为某类朝向的齿轮（尤其是大齿轮 L 形摆放里的立式那颗）反转。
 *
 * @author linmumua
 */
class SpinClipContractTest {

    private fun modelsDir(): File =
        listOf(File("../models"), File("models")).first { it.isDirectory }

    private fun models(): List<File> =
        modelsDir().listFiles { f -> f.name.startsWith("create_") && f.name.endsWith(".bbmodel") }!!.sorted()

    private fun spinClips(model: JsonObject) =
        model.getAsJsonArray("animations")?.map { it.asJsonObject }
            ?.filter { it["name"].asString.startsWith("spin") }.orEmpty()

    /** 某 clip 里名字以 suffix 结尾的骨骼的 rotation 关键帧：(time, x, y, z)。 */
    private fun rotationKeys(clip: JsonObject, suffix: String): List<DoubleArray> {
        val animators = clip.getAsJsonObject("animators") ?: return emptyList()
        val animator = animators.entrySet().map { it.value.asJsonObject }
            .firstOrNull { it["name"]?.asString?.endsWith(suffix) == true } ?: return emptyList()
        return animator.getAsJsonArray("keyframes").map { it.asJsonObject }
            .filter { it["channel"].asString == "rotation" }
            .map { k ->
                val p = k.getAsJsonArray("data_points")[0].asJsonObject
                fun c(n: String) = p[n].asString.trim().ifEmpty { "0" }.toDouble()
                doubleArrayOf(k["time"].asDouble, c("x"), c("y"), c("z"))
            }
            .sortedBy { it[0] }
    }

    /** clip 里所有 spin 骨骼（`*_spin` 或 `*_spin_*`）的 rotation 关键帧，按骨骼名。 */
    private fun spinBoneKeys(clip: JsonObject): Map<String, List<DoubleArray>> {
        val animators = clip.getAsJsonObject("animators") ?: return emptyMap()
        return animators.entrySet().map { it.value.asJsonObject }
            .mapNotNull { a -> a["name"]?.asString?.takeIf { it.endsWith("_spin") || it.contains("_spin_") } }
            .associateWith { n -> rotationKeys(clip, n) }
            .filterValues { it.size >= 2 }
    }

    /** 一组关键帧的局部角速度方向与起始角：只允许一个分量非零且绝对值 360°。 */
    private fun signedLocalRotation(keys: List<DoubleArray>): Pair<Double, DoubleArray> {
        val first = keys.first()
        val last = keys.last()
        val delta = doubleArrayOf(last[1] - first[1], last[2] - first[2], last[3] - first[3])
        val axis = delta.indices.maxBy { abs(delta[it]) }
        assertTrue(abs(abs(delta[axis]) - 360.0) < 1e-6, "自转骨骼首末差不是 ±360°：${delta.toList()}")
        for (i in delta.indices) if (i != axis) assertTrue(abs(delta[i]) < 1e-6, "自转骨骼同时绕多轴旋转：${delta.toList()}")
        return delta[axis] to doubleArrayOf(first[1], first[2], first[3])
    }

    /** 自转骨骼的局部轴单位向量（本项目的 spin 骨骼都是 local Y）。 */
    private fun localSpinAxis(keys: List<DoubleArray>): DoubleArray {
        val first = keys.first()
        val last = keys.last()
        val delta = doubleArrayOf(last[1] - first[1], last[2] - first[2], last[3] - first[3])
        val axis = delta.indices.maxBy { abs(delta[it]) }
        return DoubleArray(3).also { it[axis] = 1.0 }
    }

    private fun rootEuler(clip: JsonObject): DoubleArray {
        val root = rotationKeys(clip, "_root").firstOrNull() ?: return doubleArrayOf(0.0, 0.0, 0.0)
        return doubleArrayOf(root[1], root[2], root[3])
    }

    /**
     * Blockbench / Three.js 的 Euler `XYZ` 旋转矩阵：`R = Rz · Ry · Rx`（先转 X、再 Y、最后 Z）。
     *
     * **不能直接用 JOML `Quaternionf().rotationXYZ`**：它的复合顺序相反，遇到
     * `create_speedometer` / `create_stressometer` 的 `spin_z` root `(90,0,90)` 会算出 −X 而不是 +Z。
     */
    private fun rotationMatrixXYZ(xDeg: Double, yDeg: Double, zDeg: Double): Array<DoubleArray> {
        val rx = Math.toRadians(xDeg)
        val ry = Math.toRadians(yDeg)
        val rz = Math.toRadians(zDeg)
        val cx = cos(rx); val sx = sin(rx)
        val cy = cos(ry); val sy = sin(ry)
        val cz = cos(rz); val sz = sin(rz)
        return arrayOf(
            doubleArrayOf(cz * cy, cz * sy * sx - sz * cx, cz * sy * cx + sz * sx),
            doubleArrayOf(sz * cy, sz * sy * sx + cz * cx, sz * sy * cx - cz * sx),
            doubleArrayOf(-sy, cy * sx, cy * cx),
        )
    }

    private fun apply(m: Array<DoubleArray>, v: DoubleArray): DoubleArray = doubleArrayOf(
        m[0][0] * v[0] + m[0][1] * v[1] + m[0][2] * v[2],
        m[1][0] * v[0] + m[1][1] * v[1] + m[1][2] * v[2],
        m[2][0] * v[0] + m[2][1] * v[1] + m[2][2] * v[2],
    )

    private fun dot(a: DoubleArray, b: DoubleArray): Double = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    private fun axisUnit(axis: String): DoubleArray = when (axis) {
        "X" -> doubleArrayOf(1.0, 0.0, 0.0)
        "Z" -> doubleArrayOf(0.0, 0.0, 1.0)
        else -> doubleArrayOf(0.0, 1.0, 0.0)
    }

    private val baseClips = listOf("spin", "spin_x", "spin_z", "spin_up", "spin_neg_x", "spin_neg_z")

    /** clip 名 → 它应折算到的 GearAxis 正方向。 */
    private val clipAxis = mapOf(
        "spin" to "Y", "spin_up" to "Y",
        "spin_x" to "X", "spin_neg_x" to "X",
        "spin_z" to "Z", "spin_neg_z" to "Z",
    )

    @Test
    fun `所有 spin clip 都是 2 秒线性转 360 度 根骨骼固定`() {
        var checked = 0
        for (f in models()) {
            val model = JsonParser.parseString(f.readText(Charsets.UTF_8)).asJsonObject
            for (clip in spinClips(model)) {
                val name = "${f.name}/${clip["name"].asString}"
                assertEquals(2.0, clip["length"].asDouble, 1e-9, "$name 时长")
                // 单根 `<model>_spin`；齿轮箱是 4 根 `<model>_spin_<方向>`（直通两根同号、相邻两根反号，见 SpinBones）
                val spins = spinBoneKeys(clip)
                assertTrue(spins.isNotEmpty(), "$name 缺少 spin 骨骼旋转关键帧")
                for ((bone, spin) in spins) {
                    val first = spin.first()
                    val last = spin.last()
                    assertEquals(0.0, first[0], 1e-9, "$name/$bone 首帧时间")
                    assertEquals(2.0, last[0], 1e-9, "$name/$bone 末帧时间")
                    assertEquals(360.0, kotlin.math.abs(last[2] - first[2]), 1e-6, "$name/$bone 绕 Y 的角度")
                    if (spins.size == 1) {
                        // 正向变体转 +360°；`_rev` 镜像变体转 -360°（方向由 clip 名表达，倍率恒为正）
                        val expected = if (clip["name"].asString.endsWith("_rev")) -360.0 else 360.0
                        assertEquals(expected, last[2] - first[2], 1e-6, "$name 单根 spin 方向")
                    }
                    assertEquals(0.0, last[1] - first[1], 1e-6, "$name/$bone 不应绕 X")
                    assertEquals(0.0, last[3] - first[3], 1e-6, "$name/$bone 不应绕 Z")
                }
                val root = rotationKeys(clip, "_root")
                if (root.size >= 2) {
                    for (i in 1..3) assertEquals(root.first()[i], root.last()[i], 1e-9, "$name 根骨骼必须固定")
                }
                checked++
            }
        }
        assertTrue(checked > 100, "只检查到 $checked 个 clip，模型目录可能不对")
    }

    /**
     * 方向契约（核心）：对每个**单骨骼**模型、每个基础 clip，从 `_root` 的固定旋转
     * 把 local +Y 转到世界，再乘上自转关键帧的符号，得到「基础 clip 的世界转向」。
     * 断言 `clipDirectionSign(clip) × 基础转向` 恒为 +1：正 RPM 在所有朝向上都往
     * `GearAxis` 的正方向转。
     *
     * 这条断言直接钉住 [GearKinematics.clipDirectionSign] 的六个返回值：
     * 把 `spin_x` 从 −1 改回 +1、或把 `spin_neg_x` 从 +1 改回 −1，本测试都会变红。
     */
    @Test
    fun `单骨骼模型每个基础 clip 折算后世界转向一致`() {
        var checked = 0
        for (f in models()) {
            val model = JsonParser.parseString(f.readText(Charsets.UTF_8)).asJsonObject
            val byName = spinClips(model).associateBy { it["name"].asString }
            for (name in baseClips) {
                val clip = byName[name] ?: continue
                val spins = spinBoneKeys(clip)
                if (spins.size != 1) continue // 齿轮箱单独测
                val keys = spins.values.first()
                val (delta, _) = signedLocalRotation(keys)
                val root = rootEuler(clip)
                val worldAxis = apply(rotationMatrixXYZ(root[0], root[1], root[2]), localSpinAxis(keys))
                val expected = axisUnit(clipAxis.getValue(name))
                val projection = dot(worldAxis, expected)
                assertTrue(
                    abs(abs(projection) - 1.0) < 1e-6,
                    "${f.name}/$name 的 root=$root 把 local +Y 映射到 ${worldAxis.toList()}，不落在 ${clipAxis[name]} 轴上",
                )
                val baseDirection = (if (delta > 0) 1 else -1) * (if (projection > 0) 1 else -1)
                val sign = GearKinematics.clipDirectionSign(name)
                assertEquals(
                    1,
                    sign * baseDirection,
                    "${f.name}/$name：基础世界转向=$baseDirection（root=$root，delta=$delta），" +
                        "clipDirectionSign=$sign；两者相乘必须为 +1（正 RPM 一律往 GearAxis 正方向转）",
                )
                checked++
            }
        }
        assertTrue(checked > 50, "只检查到 $checked 个单骨骼基础 clip")
    }

    /**
     * 反向变体契约：每个 `<base>_rev`（以及相位反向变体）的每个自转骨骼，
     * 首末角差必须恰好是基础 clip 的相反数；相位变体（不反向）必须保持同一角速度。
     */
    @Test
    fun `每个 _rev 变体与基础 clip 局部转向相反`() {
        var checked = 0
        for (f in models()) {
            val model = JsonParser.parseString(f.readText(Charsets.UTF_8)).asJsonObject
            val byName = spinClips(model).associateBy { it["name"].asString }
            for (name in baseClips) {
                val base = byName[name] ?: continue
                val baseSpins = spinBoneKeys(base)
                for (revName in listOf(name + "_rev", name + "_p225_rev", name + "_p1125_rev")) {
                    val rev = byName[revName] ?: continue
                    val revSpins = spinBoneKeys(rev)
                    assertEquals(baseSpins.keys, revSpins.keys, "${f.name}/$revName 的自转骨骼集合与 $name 不同")
                    for ((bone, keys) in baseSpins) {
                        val baseDelta = signedLocalRotation(keys).first
                        val revDelta = signedLocalRotation(revSpins.getValue(bone)).first
                        assertEquals(-baseDelta, revDelta, 1e-6, "${f.name}/$revName/$bone 必须与 $name 反向")
                        checked++
                    }
                }
            }
        }
        assertTrue(checked > 80, "只检查到 $checked 组反向变体骨骼")
    }

    /** 相位变体契约：首帧在基础 clip 的相位上叠加 22.5° / 11.25°，角速度不变。 */
    @Test
    fun `相位变体首帧在基础 clip 的相位上叠加`() {
        var checked = 0
        for (f in models().filter { GearType.byModelId(it.nameWithoutExtension)?.needsPhaseVariants == true }) {
            val model = JsonParser.parseString(f.readText(Charsets.UTF_8)).asJsonObject
            val byName = spinClips(model).associateBy { it["name"].asString }
            for (name in baseClips) {
                val base = byName[name] ?: continue
                val baseSpins = spinBoneKeys(base)
                for ((suffix, phase) in listOf("_p225" to 22.5, "_p1125" to 11.25)) {
                    val variant = byName[name + suffix] ?: throw AssertionError("${f.name} 缺少 $name$suffix")
                    val variantSpins = spinBoneKeys(variant)
                    assertEquals(baseSpins.keys, variantSpins.keys, "${f.name}/$name$suffix 的自转骨骼集合不同")
                    for ((bone, keys) in baseSpins) {
                        val (baseDelta, baseStart) = signedLocalRotation(keys)
                        val (variantDelta, variantStart) = signedLocalRotation(variantSpins.getValue(bone))
                        assertEquals(baseDelta, variantDelta, 1e-6, "${f.name}/$name$suffix/$bone 角速度必须与基础 clip 相同")
                        val axis = localSpinAxis(keys).indexOfFirst { it != 0.0 }
                        assertEquals(
                            baseStart[axis] + phase,
                            variantStart[axis],
                            1e-6,
                            "${f.name}/$name$suffix/$bone 首帧相位应为 ${baseStart[axis] + phase}",
                        )
                        checked++
                    }
                }
            }
        }
        assertTrue(checked > 30, "只检查到 $checked 组相位变体骨骼")
    }

    /**
     * 齿轮箱例外：一个 clip 同时驱动四根半轴。基础 clip 的模型数据必须保持
     * E/W 同号、S/N 同号、两组反号；且 [GearKinematics.clipDirectionSign] 对 GEARBOX
     * 必须返回 +1（四根半轴的符号已在 clip 里逐骨骼编码，不能再乘全局镜像）。
     */
    @Test
    fun `齿轮箱四根半轴在三个轴 clip 下保持 E-W 同号 S-N 同号 且两组反号`() {
        val f = models().firstOrNull { it.name == "create_gearbox.bbmodel" }
            ?: throw AssertionError("找不到 create_gearbox.bbmodel")
        val model = JsonParser.parseString(f.readText(Charsets.UTF_8)).asJsonObject
        val byName = spinClips(model).associateBy { it["name"].asString }
        for (name in listOf("spin", "spin_x", "spin_z")) {
            val clip = byName[name] ?: throw AssertionError("create_gearbox 缺少 $name")
            val root = rootEuler(clip)
            val rootMatrix = rotationMatrixXYZ(root[0], root[1], root[2])
            val signs = LinkedHashMap<String, Int>()
            for (face in listOf("east", "west", "south", "north")) {
                val orient = rotationKeys(clip, "_orient_$face").firstOrNull()
                    ?: throw AssertionError("create_gearbox/$name 缺少 orient_$face")
                val orientMatrix = rotationMatrixXYZ(orient[1], orient[2], orient[3])
                val spinKeys = rotationKeys(clip, "_spin_$face")
                val delta = signedLocalRotation(spinKeys).first
                // spin 骨骼的 local +Y 经 orient / root 两级父骨骼后的世界方向（= 朝外方向）
                val spinWorld = apply(rootMatrix, apply(orientMatrix, doubleArrayOf(0.0, 1.0, 0.0)))
                val outwardLength = dot(spinWorld, spinWorld)
                assertEquals(1.0, outwardLength, 1e-9, "create_gearbox/$name/$face 朝外方向不是单位向量")
                signs[face] = if (delta > 0) 1 else -1
            }
            assertEquals(signs["east"], signs["west"], "create_gearbox/$name：E/W 必须同号")
            assertEquals(signs["south"], signs["north"], "create_gearbox/$name：S/N 必须同号")
            assertEquals(-signs.getValue("east"), signs.getValue("south"), "create_gearbox/$name：E/W 与 S/N 必须反号")
            assertEquals(
                1,
                GearKinematics.clipDirectionSign(name, GearType.GEARBOX) * signs.getValue("east"),
                "create_gearbox/$name：齿轮箱不套全局镜像，E/W 基准方向必须为正",
            )
        }
    }

    @Test
    fun `同一 RPM 下所有 clip 倍率绝对值相同`() {
        // 倍率只取决于 RPM，不取决于 clip：传动杆 / 齿轮 / 曲柄同轴同速时看上去一样快
        val rpm = 32.0
        val base = GearKinematics.rpmToSignedMultiplier(rpm, false)
        for (clip in listOf("spin", "spin_x", "spin_z", "spin_up", "spin_neg_x", "spin_neg_z")) {
            assertEquals(abs(base), abs(base * GearKinematics.clipDirectionSign(clip)), "$clip")
        }
    }
}
