package com.linmumua.mucreate

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 配置热重载（`/mucreate config reload`）的纯逻辑部分。
 *
 * 为什么钉死这些：
 * - 热重载存在的意义就是"改了就变"，所以"参数确实变了"必须有测试 —— 否则某天有人把
 *   `reloadFromText` 改成只打印日志，命令照样说"已重新读取"，没人会发现；
 * - 失败时必须**一个字段都不改**：半套配置被替换是最难排查的状态（服主看到某几项变了、
 *   某几项没变，就分不清生效的是哪一份）；
 * - 纯 clip 模式下只有 `pause-idle` 会触发立即重算，其余参数按"下一次触发"生效，
 *   判定是 [MuCreateSettings.requiresRecompute] 的纯函数。
 *
 * 本对象是单例，每个用例结束都 [reset]，避免污染同进程里的其它用例。
 *
 * @author linmumua
 */
class ConfigReloadTest {

    @AfterTest
    fun reset() = MuCreateSettings.apply(emptyMap<Any, Any>())

    private val reloadSource = """
        max-rotation-speed: 256
        crank-hold-seconds: 0.25
        crank-decel-seconds: 2.0
        rotation:
          pause-idle: true
    """.trimIndent()

    // ---------------------------------------------------------------- 成功路径

    @Test
    fun `热重载后最高转速确实改变 并逐项给出差异`() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
        val outcome = MuCreateSettings.reloadFromText(reloadSource.replace("max-rotation-speed: 256", "max-rotation-speed: 128"))
        assertTrue(outcome.ok, "合法配置必须成功：${outcome.error}")
        assertEquals(128.0, MuCreateSettings.maxRotationSpeed, 1e-9)
        assertEquals(
            listOf("max-rotation-speed: 256.0 → 128.0"),
            outcome.changes,
            "差异必须逐项、按配置文件的键名原文给出，服主才能直接对着文件改",
        )
    }

    @Test
    fun `曲柄两项与 pause-idle 一次全改 差异逐项列出`() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
        val outcome = MuCreateSettings.reloadFromText(
            """
            crank-hold-seconds: 0.5
            crank-decel-seconds: 3
            rotation:
              pause-idle: false
            """.trimIndent(),
        )
        assertTrue(outcome.ok)
        assertEquals(500L, MuCreateSettings.crankHoldMillis)
        assertEquals(3_000L, MuCreateSettings.crankDecelMillis)
        assertFalse(MuCreateSettings.pauseIdle)
        assertEquals(
            listOf(
                "crank-hold-seconds: 0.25 → 0.5",
                "crank-decel-seconds: 2.0 → 3.0",
                "rotation.pause-idle: true → false",
            ),
            outcome.changes,
        )
    }

    @Test
    fun `内容没变时差异为空 但仍然算成功`() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
        assertTrue(MuCreateSettings.reloadFromText(reloadSource).ok)
        val second = MuCreateSettings.reloadFromText(reloadSource)
        assertTrue(second.ok)
        assertTrue(second.changes.isEmpty(), "没有变化就不该列出任何项：${second.changes}")
    }

    @Test
    fun `空文件按全默认值处理 不是失败`() {
        MuCreateSettings.apply(mapOf("rotation" to mapOf("pause-idle" to false)))
        val outcome = MuCreateSettings.reloadFromText("")
        assertTrue(outcome.ok, "空文件等于'全部用默认值'，与启动时的口径一致")
        assertTrue(MuCreateSettings.pauseIdle)
        assertEquals(listOf("rotation.pause-idle: false → true"), outcome.changes)
    }

    // ---------------------------------------------------------------- 失败路径（保留旧值）

    @Test
    fun `YAML 语法错误时一个字段都不改`() {
        MuCreateSettings.apply(
            mapOf(
                "max-rotation-speed" to 128,
                "rotation" to mapOf("pause-idle" to false),
            ),
        )
        val outcome = MuCreateSettings.reloadFromText("rotation:\n  pause-idle: [没闭合\n")
        assertFalse(outcome.ok, "语法错必须是失败")
        assertNotNull(outcome.error)
        // 关键：旧值原样保留，不进入"半配置"状态
        assertEquals(128.0, MuCreateSettings.maxRotationSpeed, 1e-9, "解析失败不能改动旧值")
        assertFalse(MuCreateSettings.pauseIdle, "解析失败不能改动旧值")
        assertEquals(outcome.before, outcome.after, "失败时 before 与 after 必须一模一样")
        assertTrue(outcome.changes.isEmpty())
    }

    @Test
    fun `顶层不是键值对时同样保留旧值`() {
        MuCreateSettings.apply(mapOf("max-rotation-speed" to 128))
        // 整份文件写成一个列表：读不出任何参数，必须失败而不是静默按默认值跑
        val outcome = MuCreateSettings.reloadFromText("- 1\n- 2\n")
        assertFalse(outcome.ok)
        assertEquals(128.0, MuCreateSettings.maxRotationSpeed, 1e-9)
    }

    @Test
    fun `单个键写错不算失败 只回落该键并告警`() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
        val outcome = MuCreateSettings.reloadFromText(
            """
            rotation:
              pause-idle: 是
            """.trimIndent(),
        )
        // 一个键写错不该让整份配置白改：整体仍然成功
        assertTrue(outcome.ok)
        assertTrue(MuCreateSettings.pauseIdle, "非法布尔回落默认值")
        assertEquals(1, outcome.warnings.size, "告警要能被命令原样转给服主：${outcome.warnings}")
        assertTrue(outcome.warnings.single().contains("rotation.pause-idle"))
    }

    @Test
    fun `告警是整体替换而不是累积`() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
        MuCreateSettings.reloadFromText("rotation:\n  pause-idle: 是\n")
        assertEquals(1, MuCreateSettings.warnings.size)
        MuCreateSettings.reloadFromText(reloadSource)
        assertTrue(MuCreateSettings.warnings.isEmpty(), "上一轮的告警不能遗留到这一轮")
    }

    // ---------------------------------------------------------------- 哪些参数要重新应用

    @Test
    fun `rotation-mode 与 pause-idle 变化需要重应用 其余参数按下一次触发`() {
        val base = MuCreateSettings.parse(emptyMap<Any, Any>())
        // 下次触发才生效 → 不需要重算
        assertFalse(MuCreateSettings.requiresRecompute(base, base.copy(maxRotationSpeed = 128.0)))
        assertFalse(MuCreateSettings.requiresRecompute(base, base.copy(crankHoldMillis = 900L)))
        assertFalse(MuCreateSettings.requiresRecompute(base, base.copy(crankDecelMillis = 900L)))
        // modifier / clip 的动画载体不同 → 必须重建 tracker
        assertTrue(MuCreateSettings.requiresRecompute(base, base.copy(rotationMode = MuCreateSettings.RotationMode.CLIP)))
        // 暂停态只在重算里忘 tracker 上对账 → 必须重算
        assertTrue(MuCreateSettings.requiresRecompute(base, base.copy(pauseIdle = false)))
    }

    // ---------------------------------------------------------------- 废弃键 / 与启动同一条解析路径

    @Test
    fun `旧 modifier 配置仍能加载 三个采样参数只留提示 rotation-mode 正常生效`() {
        MuCreateSettings.apply(emptyMap<Any, Any>())
        val outcome = MuCreateSettings.reloadFromText(
            """
            rotation-mode: modifier
            max-rotation-speed: 256
            rotation:
              degrees-per-tick-at-1x: 12.5
              look-ahead-ticks: 0.5
              quantize-to-tick: false
              pause-idle: true
            """.trimIndent(),
        )
        assertTrue(outcome.ok, "老配置必须能加载：${outcome.error}")
        assertTrue(MuCreateSettings.pauseIdle)
        assertEquals(MuCreateSettings.RotationMode.MODIFIER, MuCreateSettings.rotationMode)
        assertTrue(outcome.warnings.isEmpty())
        assertEquals(3, outcome.notices.size, "三个旧采样键各应有一条提示：${outcome.notices}")
        assertEquals(MuCreateSettings.notices, outcome.notices)
    }

    @Test
    fun `reloadFromRoot 与 apply 走同一套解析规则`() {
        val root = MuCreateSettings.rootOf(reloadSource)
        MuCreateSettings.apply(root)
        val viaApply = MuCreateSettings.current()
        // 换一份不同的值再走 reloadFromRoot，必须得到同一份结果
        MuCreateSettings.apply(emptyMap<Any, Any>())
        assertTrue(MuCreateSettings.reloadFromRoot(root).ok)
        assertEquals(viaApply, MuCreateSettings.current(), "热重载不能是第二套解析规则")
    }

    @Test
    fun `随包 config 热重载后仍是出厂值`() {
        val text = javaClass.classLoader.getResourceAsStream("config.yml")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        MuCreateSettings.apply(mapOf("rotation" to mapOf("pause-idle" to false), "max-rotation-speed" to 64))
        val outcome = MuCreateSettings.reloadFromText(text)
        assertTrue(outcome.ok)
        assertEquals(256.0, MuCreateSettings.maxRotationSpeed, 1e-9)
        assertTrue(MuCreateSettings.pauseIdle)
        assertEquals(250L, MuCreateSettings.crankHoldMillis)
        assertEquals(2_000L, MuCreateSettings.crankDecelMillis)
        assertTrue(MuCreateSettings.warnings.isEmpty(), "随包配置必须无告警：${MuCreateSettings.warnings}")
        assertTrue(outcome.notices.isEmpty(), "随包配置不该带废弃键：${outcome.notices}")
        assertEquals(setOf(MuCreateSettings.KEY_PAUSE_IDLE), MuCreateSettings.rotationKeysFromFile)
    }
}
