package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.model.TrackerRegistry
import org.joml.Quaternionf
import org.joml.Vector3f
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 旋转层的纯数学不变式。
 *
 * 这些点肉眼很难判断，但错了就会让旋转层与 模型 齿轮对不上：
 * - 角度必须是「全局 tick × 网络倍率 × 9°/tick + 啮合相位」，同 tick 同倍率角度相同；
 * - 负倍率必须真的反转；
 * - 模型局部 +Y 必须按 `merge_gear_axes.py` / `gen_hand_crank.py` 的 root 旋转映射到目标轴：
 *   Y → +Y、X → -X、Z → +Z；曲柄的 `spin_up` / `spin_neg_x` / `spin_neg_z` 必须翻到反向；
 * - 插值时长必须显著大于更新间隔（上限 16 tick，间隔 = 插值/2），否则本样板解决「卡一下转一下」的前提就不成立；
 * - 角度回退只允许按当前方向判断（正转看减、反转看增），停转不判回退。
 *
 * @author linmumua
 */
class SpinLayerMathTest {

    private val eps = 1.0e-5

    private fun assertNear(expected: Double, actual: Double, tolerance: Double = eps) {
        assertTrue(abs(expected - actual) <= tolerance, "期望 $expected，实际 $actual（容差 $tolerance）")
    }

    @Test
    fun `角度等于全局 tick 乘网络倍率乘每 tick 基准角加相位`() {
        // 1 倍速 = 30 RPM = 9°/tick；100 tick → 900°；加啮合相位 22.5°。
        assertNear(922.5, SpinLayerTicker.angleAt(100.0, 1.0f, 22.5))
        // 1.5 倍速：每 tick 13.5°。
        assertNear(1350.0, SpinLayerTicker.angleAt(100.0, 1.5f, 0.0))
        // 同一 tick、同一倍率、同一相位的两个实例必须逐位相同。
        val a = SpinLayerTicker.angleAt(12345.0, 2.0f, 11.25)
        val b = SpinLayerTicker.angleAt(12345.0, 2.0f, 11.25)
        assertEquals(a, b)
    }

    @Test
    fun `负倍率反向且相位差恒定`() {
        val forward = SpinLayerTicker.angleAt(100.0, 1.0f, 0.0)
        val reverse = SpinLayerTicker.angleAt(100.0, -1.0f, 0.0)
        assertNear(forward, -reverse)

        val withPhase = SpinLayerTicker.angleAt(100.0, -1.0f, 22.5)
        assertNear(22.5, withPhase - reverse, 1.0e-9)
    }

    @Test
    fun `停转时角度保持相位不动`() {
        assertNear(11.25, SpinLayerTicker.angleAt(99999.0, 0.0f, 11.25))
    }

    @Test
    fun `插值时长上限是更新间隔的两倍以上`() {
        // 上限 60 tick，每层实际间隔 = updateIntervalTicksFor(转速) = 插值/2，恒留 2 倍余量。
        assertEquals(60, SpinLayerDisplay.INTERPOLATION_DURATION_TICKS)
        assertEquals(2L, SpinLayerDisplay.UPDATE_INTERVAL_TICKS)
        for (rpm in listOf(1.0, 32.0, 64.0, 128.0, 256.0)) {
            val dur = SpinLayerDisplay.interpolationTicksFor(rpm)
            val iv = SpinLayerDisplay.updateIntervalTicksFor(rpm)
            assertTrue(dur >= iv * 2, "rpm=$rpm 插值 $dur 必须 >= 2x 更新间隔 $iv")
            assertTrue(dur * 0.3 * rpm <= 180.0, "rpm=$rpm 单段角位移必须 <180°")
        }
    }

    /** 验算表逐行钉住（KDoc 中 interpolationTicksFor 的表）：慢速件必须真的用上 60 tick 上限。 */
    @Test
    fun `各转速插值与间隔符合验算表`() {
        val table = mapOf(
            4.0 to (60 to 30L),
            8.0 to (60 to 30L),
            32.0 to (15 to 7L),
            64.0 to (7 to 3L),
            128.0 to (3 to 1L),
            256.0 to (2 to 1L),
        )
        for ((rpm, expected) in table) {
            assertEquals(expected.first, SpinLayerDisplay.interpolationTicksFor(rpm), "rpm=$rpm 插值")
            assertEquals(expected.second, SpinLayerDisplay.updateIntervalTicksFor(rpm), "rpm=$rpm 间隔")
        }
    }

    @Test
    fun `系统属性 all 命中全部支持件 cogwheel 只开小齿轮 off 全关`() {
        assertTrue(SpinLayerTicker.switchMatches("all", "cogwheel"))
        assertTrue(SpinLayerTicker.switchMatches("all", "large_cogwheel"))
        assertTrue(SpinLayerTicker.switchMatches("ALL", "andesite_encased_shaft"))
        assertTrue(SpinLayerTicker.switchMatches("cogwheel", "cogwheel"))
        assertTrue(SpinLayerTicker.switchMatches("  COGWHEEL  ", "cogwheel"))
        assertFalse(SpinLayerTicker.switchMatches("cogwheel", "shaft"))
        assertFalse(SpinLayerTicker.switchMatches("off", "cogwheel"))
        assertFalse(SpinLayerTicker.switchMatches(null, "cogwheel"))
        assertFalse(SpinLayerTicker.switchMatches("", "cogwheel"))
        assertFalse(SpinLayerTicker.switchMatches("all", "gearbox"))
    }

    @Test
    fun `支持集合 接管集合与提取脚本的模型清单三方一致`() {
        val expected = setOf(
            // 原有 10 个
            "cogwheel",
            "large_cogwheel",
            "shaft",
            "hand_crank",
            "andesite_encased_cogwheel",
            "brass_encased_cogwheel",
            "andesite_encased_large_cogwheel",
            "brass_encased_large_cogwheel",
            "andesite_encased_shaft",
            "brass_encased_shaft",
            // 第 2 批：单根 _spin 的 cube 几何传动件
            "encased_chain_drive",
            "adjustable_chain_gearshift",
            "clutch",
            "gearshift",
            "mechanical_press",
            "creative_motor",
            "encased_fan",
            "mechanical_drill",
            "mechanical_saw",
            "mechanical_mixer",
            "millstone",
            "sequenced_gearshift",
            "rotation_speed_controller",
            "gantry_shaft",
            "metal_girder_encased_shaft",
            "mechanical_pump",
            "turntable",
            "deployer",
            "mechanical_crafter",
            "weighted_ejector",
            "mechanical_roller",
            "water_wheel", "large_water_wheel", "flywheel", "crushing_wheel",
            // 第 4 批：轴承双层（旋转层 Axis + 静态层 Top）
            "mechanical_bearing", "clockwork_bearing", "windmill_bearing",
        )
        assertEquals(expected, SpinLayerTicker.SUPPORTED_CE_IDS, "Kotlin 支持集合与几何清单不一致")
        // B6：支持集合必须与接管集合完全一致 —— 多一个会「支持但继续 模型」，少一个会「接管但无几何」。
        assertEquals(
            SpinLayerTicker.SUPPORTED_CE_IDS,
            TrackerRegistry.TAKEOVER_CE_IDS,
            "支持集合与接管集合必须一致：${SpinLayerTicker.SUPPORTED_CE_IDS} != ${TrackerRegistry.TAKEOVER_CE_IDS}",
        )

        // B6：再与 tools/extract_spin_model.py 的 DEFAULT_MODELS 对拍。
        // 测试运行目录是 plugin/（Gradle 默认），脚本在仓库根 tools/；向上逐级找，
        // 找不到时退化为只钉两个 Kotlin 常量，并在断言信息里说明 Python 侧未覆盖。
        val script = locateExtractScript()
        if (script == null) {
            println("[清单一致性] 未找到 tools/extract_spin_model.py，跳过 Python 侧对拍（只验证 Kotlin 两常量）")
            return
        }
        assertEquals(expected, pythonDefaultModels(script), "Python DEFAULT_MODELS 与 Kotlin SUPPORTED_CE_IDS 不一致")
    }

    /** 向上逐级寻找仓库内的提取脚本；plugin 单模块构建（没有 tools/）时返回 null。 */
    private fun locateExtractScript(): File? {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "tools/extract_spin_model.py")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        return null
    }

    /** 解析 Python `DEFAULT_MODELS: tuple[str, ...] = (...)` 里的模型 id 集合。 */
    private fun pythonDefaultModels(script: File): Set<String> {
        val text = script.readText(Charsets.UTF_8)
        val declaration = text.indexOf("DEFAULT_MODELS")
        check(declaration >= 0) { "extract_spin_model.py 里找不到 DEFAULT_MODELS" }
        val open = text.indexOf('(', declaration)
        check(open >= 0) { "DEFAULT_MODELS 缺少左括号" }
        val close = text.indexOf("\n)", open)
        check(close > open) { "DEFAULT_MODELS 缺少右括号" }
        return Regex("\"([A-Za-z0-9_]+)\"")
            .findAll(text.substring(open + 1, close))
            .map { it.groupValues[1] }
            .toSet()
    }

    @Test
    fun `局部加Y按轴向映射到世界轴`() {
        // 与 tools/merge_gear_axes.py 的 CLIPS 一致：
        // spin_x root = (0,0,90) → Y 映射到 -X；spin_z root = (90,0,0) → Y 映射到 +Z。
        assertVec(Vector3f(0f, 1f, 0f), transformY(SpinLayerDisplay.baseRotationForClip("spin", SpinAxis.Y)))
        assertVec(Vector3f(-1f, 0f, 0f), transformY(SpinLayerDisplay.baseRotationForClip("spin_x", SpinAxis.X)))
        assertVec(Vector3f(0f, 0f, 1f), transformY(SpinLayerDisplay.baseRotationForClip("spin_z", SpinAxis.Z)))
    }

    @Test
    fun `曲柄的六向 clip 固定旋转`() {
        // 与 tools/gen_hand_crank.py 的 CLIPS 一致：
        // spin_up = X180（+Y → -Y）、spin_neg_x = Z-90（+Y → +X）、spin_neg_z = X-90（+Y → -Z）。
        assertVec(Vector3f(0f, -1f, 0f), transformY(SpinLayerDisplay.baseRotationForClip("spin_up", SpinAxis.Y)))
        assertVec(Vector3f(1f, 0f, 0f), transformY(SpinLayerDisplay.baseRotationForClip("spin_neg_x", SpinAxis.X)))
        assertVec(Vector3f(0f, 0f, -1f), transformY(SpinLayerDisplay.baseRotationForClip("spin_neg_z", SpinAxis.Z)))
        assertVec(Vector3f(-1f, 0f, 0f), transformY(SpinLayerDisplay.baseRotationForClip("spin_x", SpinAxis.X)))
        assertVec(Vector3f(0f, 0f, 1f), transformY(SpinLayerDisplay.baseRotationForClip("spin_z", SpinAxis.Z)))
        assertVec(Vector3f(0f, 1f, 0f), transformY(SpinLayerDisplay.baseRotationForClip("spin", SpinAxis.Y)))
    }

    @Test
    fun `角度回退按方向判断`() {
        // 正转：角度减少才是回退。
        assertTrue(SpinLayerTicker.isAngleRegression(10.0, 9.0, 1))
        assertFalse(SpinLayerTicker.isAngleRegression(10.0, 11.0, 1))
        // 反转：角度增加才是回退。
        assertTrue(SpinLayerTicker.isAngleRegression(10.0, 11.0, -1))
        assertFalse(SpinLayerTicker.isAngleRegression(10.0, 9.0, -1))
        // 停转不判回退（浮点误差由容差吸收）。
        assertFalse(SpinLayerTicker.isAngleRegression(10.0, 9.0, 0))
    }

    private fun transformY(rotation: Quaternionf): Vector3f = rotation.transform(Vector3f(0f, 1f, 0f))

    private fun assertVec(expected: Vector3f, actual: Vector3f) {
        assertNear(expected.x.toDouble(), actual.x.toDouble())
        assertNear(expected.y.toDouble(), actual.y.toDouble())
        assertNear(expected.z.toDouble(), actual.z.toDouble())
    }
}
