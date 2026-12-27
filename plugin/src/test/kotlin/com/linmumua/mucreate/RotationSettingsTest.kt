package com.linmumua.mucreate

import com.linmumua.mucreate.gear.GearType
import org.yaml.snakeyaml.Yaml
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `config.yml` 的转动参数口径：`rotation-mode`（默认 modifier）与 `rotation.pause-idle`。
 *
 * 钉住四件事：
 * - 现有键的默认值与解析结果（`rotation-mode` / `crank-hold-seconds` / `crank-decel-seconds` /
 *   `max-rotation-speed` / `rotation.pause-idle`）；
 * - `rotation-mode` 支持 `modifier` / `clip`，非法值回落默认并告警；
 * - 旧的三个 modifier 采样参数（每 tick 转角 / 前视量 / 时间轴量化）已固定为常量，
 *   写进配置只会得到一条 info 级"已废弃"提示，值被忽略；
 * - `rotation` 段只有 `pause-idle` 一个合法键，多写的键会被点名提示。
 *
 * 本对象是单例，每个用例结束都 [reset]，避免污染同进程里的其它用例。
 *
 * @author linmumua
 */
class RotationSettingsTest {

    @AfterTest
    fun reset() = MuCreateSettings.apply(emptyMap<Any, Any>())

    private fun rotation(block: Map<String, Any?>): Map<String, Any> = mapOf("rotation" to block)

    private fun packaged(): Map<*, *> {
        val text = javaClass.classLoader.getResourceAsStream("config.yml")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        return Yaml().load(text)
    }

    // ---------------------------------------------------------------- 缺省 / 合法 / 非法

    @Test
    fun `缺省时五个现存参数都是出厂值 且不算配置文件来源`() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
        assertEquals(MuCreateSettings.RotationMode.MODIFIER, MuCreateSettings.rotationMode)
        assertEquals(256.0, MuCreateSettings.maxRotationSpeed, 1e-9)
        assertEquals(250L, MuCreateSettings.crankHoldMillis)
        assertEquals(2_000L, MuCreateSettings.crankDecelMillis)
        assertTrue(MuCreateSettings.pauseIdle)
        // rotation 段只有 pause-idle 会被标记为"配置文件来源"
        assertTrue(MuCreateSettings.rotationKeysFromFile.isEmpty())
        assertFalse(MuCreateSettings.rotationModeFromFile)
        assertTrue(MuCreateSettings.warnings.isEmpty(), "缺项不该告警")
        assertTrue(MuCreateSettings.notices.isEmpty())
    }

    @Test
    fun `rotation-mode 支持 modifier 与 clip 非法值回落默认并告警`() {
        MuCreateSettings.apply(mapOf("rotation-mode" to "clip"))
        assertEquals(MuCreateSettings.RotationMode.CLIP, MuCreateSettings.rotationMode)
        assertTrue(MuCreateSettings.rotationModeFromFile)
        assertTrue(MuCreateSettings.warnings.isEmpty())

        MuCreateSettings.apply(mapOf("rotation-mode" to "CLIP"))
        assertEquals(MuCreateSettings.RotationMode.CLIP, MuCreateSettings.rotationMode)

        MuCreateSettings.apply(mapOf("rotation-mode" to "modifier"))
        assertEquals(MuCreateSettings.RotationMode.MODIFIER, MuCreateSettings.rotationMode)

        MuCreateSettings.apply(mapOf("rotation-mode" to "spin"))
        assertEquals(MuCreateSettings.RotationMode.MODIFIER, MuCreateSettings.rotationMode, "非法值必须回落到默认值")
        assertEquals(1, MuCreateSettings.warnings.size)
        assertTrue(MuCreateSettings.warnings.single().contains("rotation-mode"))
    }

    @Test
    fun `合法值写进设置 pause-idle 标记为配置文件来源`() {
        MuCreateSettings.apply(
            mapOf(
                "max-rotation-speed" to 128,
                "crank-hold-seconds" to 0.5,
                "crank-decel-seconds" to 3,
                "rotation" to mapOf("pause-idle" to false),
            ),
        )
        assertEquals(128.0, MuCreateSettings.maxRotationSpeed, 1e-9)
        assertEquals(500L, MuCreateSettings.crankHoldMillis)
        assertEquals(3_000L, MuCreateSettings.crankDecelMillis)
        assertFalse(MuCreateSettings.pauseIdle)
        assertEquals(setOf(MuCreateSettings.KEY_PAUSE_IDLE), MuCreateSettings.rotationKeysFromFile)
        assertTrue(MuCreateSettings.warnings.isEmpty())
    }

    @Test
    fun `数字字符串与整数都能解析`() {
        MuCreateSettings.apply(
            mapOf(
                "max-rotation-speed" to " 128 ",
                "crank-hold-seconds" to "0.5",
                "crank-decel-seconds" to 3,
            ),
        )
        assertEquals(128.0, MuCreateSettings.maxRotationSpeed, 1e-9)
        assertEquals(500L, MuCreateSettings.crankHoldMillis)
        assertEquals(3_000L, MuCreateSettings.crankDecelMillis)
    }

    @Test
    fun `pause-idle 非法值回落 true 并告警`() {
        MuCreateSettings.apply(rotation(mapOf("pause-idle" to "是")))
        assertTrue(MuCreateSettings.pauseIdle, "读不懂就按默认值，绝不能静默当成 false")
        assertEquals(1, MuCreateSettings.warnings.size)
        assertTrue(MuCreateSettings.warnings.single().contains("rotation.pause-idle"))
    }

    @Test
    fun `布尔接受原生值与字符串`() {
        // SnakeYAML 只在值不带引号时才给 Boolean，带引号的 "false" 会是 String
        MuCreateSettings.apply(rotation(mapOf("pause-idle" to "False")))
        assertFalse(MuCreateSettings.pauseIdle)
        assertTrue(MuCreateSettings.warnings.isEmpty())
        MuCreateSettings.apply(rotation(mapOf("pause-idle" to true)))
        assertTrue(MuCreateSettings.pauseIdle)
    }

    @Test
    fun `max-rotation-speed 非数字回落默认 低于下限钳到 64`() {
        assertEquals(GearType.MAX_RPM, MuCreateSettings.maxRotationSpeedOf("abc"), 1e-9)
        assertEquals(GearType.MIN_MAX_RPM.toDouble(), MuCreateSettings.maxRotationSpeedOf(10), 1e-9)
        assertEquals(512.0, MuCreateSettings.maxRotationSpeedOf(512), 1e-9)
    }

    @Test
    fun `曲柄两项按秒解析 负数钳到 0 超长钳到 3600 秒`() {
        MuCreateSettings.apply(mapOf("crank-hold-seconds" to -1, "crank-decel-seconds" to 9_999))
        assertEquals(0L, MuCreateSettings.crankHoldMillis)
        assertEquals(3_600_000L, MuCreateSettings.crankDecelMillis)
    }

    @Test
    fun `旧键 crank-active-seconds 仍兼容 出厂值 3_0 按新默认处理`() {
        // 旧出厂值 3.0 是被替换掉的行为本身，原样沿用会让升级后的服务器看不到平滑减速
        MuCreateSettings.apply(mapOf("crank-active-seconds" to 3.0))
        assertEquals(250L, MuCreateSettings.crankHoldMillis)
        assertEquals(2_000L, MuCreateSettings.crankDecelMillis)

        // 服主手改过的旧值继续尊重：作为保持段，减速段取默认
        MuCreateSettings.apply(mapOf("crank-active-seconds" to 1.5))
        assertEquals(1_500L, MuCreateSettings.crankHoldMillis)
        assertEquals(2_000L, MuCreateSettings.crankDecelMillis)

        // 新键优先于旧键
        MuCreateSettings.apply(mapOf("crank-active-seconds" to 1.5, "crank-hold-seconds" to 0.5))
        assertEquals(500L, MuCreateSettings.crankHoldMillis)
    }

    @Test
    fun `rotation 段写成标量时按默认值跑且不崩`() {
        MuCreateSettings.apply(mapOf("rotation" to 9.0))
        assertTrue(MuCreateSettings.pauseIdle)
        assertTrue(MuCreateSettings.rotationKeysFromFile.isEmpty())
    }

    // ---------------------------------------------------------------- 废弃键（旧 modifier 采样参数）

    @Test
    fun `旧的三个 modifier 采样参数被忽略并逐项提示 rotation-mode 正常生效`() {
        MuCreateSettings.apply(
            mapOf(
                "rotation-mode" to "modifier",
                "rotation" to mapOf(
                    "degrees-per-tick-at-1x" to 12.5,
                    "look-ahead-ticks" to 0.5,
                    "quantize-to-tick" to false,
                    "pause-idle" to false,
                ),
            ),
        )
        // rotation-mode 现在是正式配置项，必须生效且不产生废弃提示
        assertEquals(MuCreateSettings.RotationMode.MODIFIER, MuCreateSettings.rotationMode)
        assertTrue(MuCreateSettings.rotationModeFromFile)
        // 三个旧采样参数仍然不能复活：pause-idle 是 rotation 段唯一生效的键
        assertFalse(MuCreateSettings.pauseIdle)
        assertEquals(setOf(MuCreateSettings.KEY_PAUSE_IDLE), MuCreateSettings.rotationKeysFromFile)
        assertTrue(MuCreateSettings.warnings.isEmpty(), "废弃键不是错误，不该 warning")
        val notices = MuCreateSettings.notices.joinToString("\n")
        listOf(
            "rotation.degrees-per-tick-at-1x",
            "rotation.look-ahead-ticks",
            "rotation.quantize-to-tick",
        ).forEach { key ->
            assertTrue(notices.contains(key), "提示里必须点名 $key：\n$notices")
        }
        assertFalse(notices.contains("rotation-mode"), "rotation-mode 已恢复为正式配置项，不该再提示废弃：\n$notices")
    }

    @Test
    fun `rotation 段写未知键会被点名 而不是静默吞掉`() {
        MuCreateSettings.apply(rotation(mapOf("pause-idle" to true, "make-it-spin" to 1)))
        val notices = MuCreateSettings.notices.joinToString("\n")
        assertTrue(notices.contains("rotation.make-it-spin"), notices)
        assertTrue(notices.contains("只支持：pause-idle"), notices)
    }

    // ---------------------------------------------------------------- 随包配置

    @Test
    fun `随包默认配置带 rotation 段 且解析回默认值`() {
        val root = packaged()
        assertTrue(root.containsKey("rotation"), "随包 config.yml 必须带 rotation: 段")
        MuCreateSettings.apply(root)
        assertEquals(MuCreateSettings.RotationMode.MODIFIER, MuCreateSettings.rotationMode, "随包默认必须是 modifier")
        assertTrue(MuCreateSettings.rotationModeFromFile)
        assertEquals(256.0, MuCreateSettings.maxRotationSpeed, 1e-9)
        assertEquals(250L, MuCreateSettings.crankHoldMillis)
        assertEquals(2_000L, MuCreateSettings.crankDecelMillis)
        assertTrue(MuCreateSettings.pauseIdle)
        assertEquals(setOf(MuCreateSettings.KEY_PAUSE_IDLE), MuCreateSettings.rotationKeysFromFile)
        assertTrue(MuCreateSettings.warnings.isEmpty(), "随包配置必须无告警：${MuCreateSettings.warnings}")
        assertTrue(MuCreateSettings.notices.isEmpty(), "随包配置不该带废弃键：${MuCreateSettings.notices}")
    }

    @Test
    fun `rotation 段是随包配置的最后一段`() {
        // 老服务器缺这一段时，启动会把"随包 config.yml 从 rotation: 到文件末尾"整块追加过去
        // （见 MuCreateSettings.ensureRotationSection）。它必须真的是最后一段，否则会多抄一份别的键。
        val lines = javaClass.classLoader.getResourceAsStream("config.yml")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }.lines()
        val head = lines.indexOfFirst { it.startsWith("rotation:") }
        assertTrue(head >= 0)
        val tail = lines.subList(head + 1, lines.size).filter { it.isNotBlank() }
        assertTrue(tail.all { it.startsWith(" ") || it.startsWith("#") }, "rotation 段之后不该再有顶层键")
    }

    @Test
    fun `补段把 rotation 段连同注释切出来 且追加后仍是合法配置`() {
        val packaged = javaClass.classLoader.getResourceAsStream("config.yml")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val block = MuCreateSettings.rotationSectionOf(packaged)!!
        assertTrue(block.startsWith("# ----"), "段头注释要一起带走，否则服主看不懂这几行在干什么：\n$block")
        assertTrue(block.contains("rotation:"))
        assertFalse(block.contains("max-rotation-speed"), "不该把别的顶层键也抄过去")

        // 模拟老配置：没有 rotation 段 → 追加后必须能解析出默认值
        val old = "# 旧配置\nrotation-mode: modifier\nmax-rotation-speed: 256\n"
        val appended = old.trimEnd() + "\n\n" + block + "\n"
        val root = Yaml().load<Map<String, Any?>>(appended)!!
        assertEquals("modifier", root["rotation-mode"])
        assertEquals(256, root["max-rotation-speed"])
        MuCreateSettings.apply(root)
        assertTrue(MuCreateSettings.pauseIdle)
        assertEquals(MuCreateSettings.RotationMode.MODIFIER, MuCreateSettings.rotationMode)
        assertTrue(MuCreateSettings.rotationModeFromFile)
        assertEquals(setOf(MuCreateSettings.KEY_PAUSE_IDLE), MuCreateSettings.rotationKeysFromFile)
        assertTrue(MuCreateSettings.warnings.isEmpty(), "补出来的段必须是合法值：${MuCreateSettings.warnings}")
        assertTrue(MuCreateSettings.notices.isEmpty(), "rotation-mode 已是正式配置项，不该有废弃提示：${MuCreateSettings.notices}")
    }

    @Test
    fun `没有 rotation 段的文本切不出东西`() {
        assertNull(MuCreateSettings.rotationSectionOf("rotation-mode: modifier\nmax-rotation-speed: 256\n"))
    }

    // ---------------------------------------------------------------- 重应用判定

    @Test
    fun `rotation-mode 与 pause-idle 变化需要立刻重应用`() {
        val base = MuCreateSettings.parse(emptyMap<Any, Any>())
        assertFalse(MuCreateSettings.requiresRecompute(base, base.copy(maxRotationSpeed = 128.0)))
        assertFalse(MuCreateSettings.requiresRecompute(base, base.copy(crankHoldMillis = 900L)))
        assertFalse(MuCreateSettings.requiresRecompute(base, base.copy(crankDecelMillis = 900L)))
        assertTrue(MuCreateSettings.requiresRecompute(base, base.copy(pauseIdle = false)))
        assertTrue(
            MuCreateSettings.requiresRecompute(base, base.copy(rotationMode = MuCreateSettings.RotationMode.CLIP)),
            "rotation-mode 变化必须重建 tracker",
        )
    }
}
