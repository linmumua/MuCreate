package com.linmumua.mucreate.message

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [MuText] 的加载 / 覆盖 / 重载口径测试。
 *
 * 这一层的存在理由有两个，对应两组断言：
 * 1. **三份旧加载器合并成一份**（crank / drivetrain / hover），键名换成 `章节.键`，
 *    但服主现有的覆盖文件必须原样继续生效 —— 所以覆盖优先级与"只覆盖写到的键"
 *    要用临时目录真正写文件来验；
 * 2. **可热重载**：旧实现是 `by lazy` 一次性读取，改文案只能重启服务器。
 *    [重载之后改动立刻生效] 就是这条的唯一可观察证据。
 *
 * 这里不用 MockBukkit：`MuText.reloadFrom(dir)` 只依赖 [File]，所以能在纯单测里
 * 真读真写磁盘，测的是**真实加载路径**而不是替身。
 *
 * @author linmumua
 */
class MuTextTest {

    /** 每个用例自己建临时目录，用完在 finally 里把全局状态恢复成"只用 jar 内置值"。 */
    private fun <T> withDataDir(block: (File) -> T): T {
        val dir = Files.createTempDirectory("mucreate-messages").toFile()
        return try {
            block(dir)
        } finally {
            MuText.reloadFrom(null)
            dir.deleteRecursively()
        }
    }

    /** 往临时目录写一份文案文件（父目录自动建）。 */
    private fun write(dir: File, path: String, text: String) {
        val file = File(dir, path)
        file.parentFile?.mkdirs()
        file.writeText(text, Charsets.UTF_8)
    }

    // ---------------------------------------------------------------- 基本取值

    @Test
    fun `未知键返回键名本身`() {
        MuText.reloadFrom(null)
        // 旧实现的口径：漏配时把键名甩出来，便于一眼看出漏了哪条
        assertEquals("arm.no_such_key", MuText.line("arm.no_such_key"))
    }

    @Test
    fun `占位符逐一替换且重复占位都换`() {
        MuText.reloadFrom(null)
        val text = MuText.line("arm.extract_from", "target" to "置物台")
        assertTrue(text.contains("置物台"), text)
        assertFalse(text.contains("{target}"), "占位符必须被替换干净：$text")
    }

    @Test
    fun `带兜底取值时键不存在用兜底`() {
        MuText.reloadFrom(null)
        assertEquals("兜底 {n}", MuText.lineOr("arm.no_such_key", "兜底 {n}"))
        assertEquals("兜底 1", MuText.lineOr("arm.no_such_key", "兜底 {n}", "n" to "1"))
    }

    // ---------------------------------------------------------------- 官方口径

    /**
     * 动力臂文案必须与官方 zh_cn 一致（本地 `create-1.21.1-6.0.10.jar`）：
     * 措辞、强调色都要对得上，否则玩家会觉得"这插件抄错了"。
     */
    @Test
    fun `动力臂取放文案是官方口径`() {
        MuText.reloadFrom(null)

        val take = MuText.line("arm.extract_from", "target" to "置物台")
        assertTrue(take.contains("拿取物品"), take)
        assertTrue(take.contains("#7FCDE0"), "取用官方 TAKE 色：$take")

        val deposit = MuText.line("arm.deposit_to", "target" to "置物台")
        assertTrue(deposit.contains("存储至"), deposit)
        assertTrue(deposit.contains("#DDD9A6"), "放用官方 DEPOSIT 色：$deposit")

        val summary = MuText.line("arm.summary", "inputs" to "2", "outputs" to "3")
        assertTrue(summary.contains("2") && summary.contains("3"), summary)
        assertTrue(summary.contains("个输入") && summary.contains("个输出"), summary)

        val outOfRange = MuText.line("arm.points_outside_range", "count" to "4")
        assertTrue(outOfRange.contains("距离限制"), outOfRange)
        assertTrue(outOfRange.contains("4"), outOfRange)
    }

    /** 三个旧章节必须仍然可读（键名换成 `章节.键` 之后，旧覆盖文件不受影响）。 */
    @Test
    fun `旧三个章节的键都还在`() {
        MuText.reloadFrom(null)
        assertTrue(MuText.has("crank.snap.success"))
        assertTrue(MuText.has("drivetrain.name.cogwheel"))
        assertTrue(MuText.has("drivetrain.place.occupied"))
        assertTrue(MuText.has("hover.header.title"))
        assertTrue(MuText.has("hover.line.rpm"))
        assertTrue(MuText.has("hover.goggles.item"))
    }

    /**
     * 延伸放置失败是**聊天消息**（不是动作栏）：玩家要能回看具体原因。
     *
     * 钉两件事：键存在（否则会退化成代码兜底，服主改不动），以及失败原因里的
     * CE id 真的被替换进去（漏替换时玩家看到的是一句没有信息量的通用拒绝）。
     */
    @Test
    fun `延伸失败文案带出具体方块 id`() {
        MuText.reloadFrom(null)
        assertTrue(MuText.has("placement.extend_failed"), "缺少 placement 章节")

        val text = MuText.line("placement.extend_failed", "id" to "andesite_encased_shaft")
        assertTrue(text.contains("andesite_encased_shaft"), text)
        assertTrue(text.contains("无法延伸"), text)
        assertFalse(text.contains("{id}"), "占位符必须被替换：$text")
    }

    /** 点分键写在 yml 里（`crank.yml` 的 `snap.success`）也必须被识别，不能被当成嵌套。 */
    @Test
    fun `点分键与嵌套键两种写法都能取到`() {
        MuText.reloadFrom(null)
        val crank = MuText.line("crank.reject.already-mounted", "host" to "齿轮箱")
        assertTrue(crank.contains("齿轮箱"), crank)
        val name = MuText.line("drivetrain.name.gearbox")
        assertEquals("齿轮箱", name)
    }

    // ---------------------------------------------------------------- 覆盖与重载

    @Test
    fun `覆盖文件只覆盖写到的键其余继续用内置值`() = withDataDir { dir ->
        MuText.reloadFrom(null)
        val originalDeposit = MuText.line("arm.deposit_to", "target" to "X")

        write(
            dir,
            "messages/arm.yml",
            """
            arm:
              extract_from: "<red>自定义取</red>"
            """.trimIndent(),
        )
        val stats = MuText.reloadFrom(dir)

        assertEquals("<red>自定义取</red>", MuText.line("arm.extract_from", "target" to "X"))
        // 没写到的键必须继续用内置值：整份替换会让服主少写一条就丢一条默认文案
        assertEquals(originalDeposit, MuText.line("arm.deposit_to", "target" to "X"))
        assertTrue(stats.overridden.contains("arm"), stats.overridden.toString())
    }

    /** 这条就是「改完文案重载即生效」的证据：同一个键，重载前后取值不同。 */
    @Test
    fun `重载之后改动立刻生效`() = withDataDir { dir ->
        MuText.reloadFrom(null)
        assertTrue(MuText.line("hover.header.title").contains("动力学状态"))

        write(
            dir,
            "messages/hover.yml",
            """
            hover:
              header:
                title: "动力状态（改过）"
            """.trimIndent(),
        )
        MuText.reloadFrom(dir)
        assertEquals("动力状态（改过）", MuText.line("hover.header.title"))

        // 一次 reload 不是"粘住"：清掉覆盖后必须回到内置值
        MuText.reloadFrom(null)
        assertTrue(MuText.line("hover.header.title").contains("动力学状态"))
    }

    /** 服主只改一条，`§` 颜色码的老写法也必须照旧工作（旧覆盖文件不能被新实现改坏）。 */
    @Test
    fun `旧写法颜色码覆盖仍然生效`() = withDataDir { dir ->
        write(
            dir,
            "messages/drivetrain.yml",
            """
            drivetrain:
              place:
                occupied: "§c改过的占用提示"
            """.trimIndent(),
        )
        MuText.reloadFrom(dir)
        assertEquals("§c改过的占用提示", MuText.line("drivetrain.place.occupied"))
        assertTrue(MuText.line("drivetrain.place.rejected").isNotBlank(), "同章节其它键不受影响")
    }

    /**
     * 坏文件只让**那一份**回落：一份 YAML 写错不该把整层文案打没，
     * 更不能让玩家看到键名。
     */
    @Test
    fun `坏文件只让那一份回落并记进诊断`() = withDataDir { dir ->
        write(dir, "messages/arm.yml", "arm: [1, 2\n  - 坏掉的缩进")
        val stats = MuText.reloadFrom(dir)

        assertTrue(stats.problems.isNotEmpty(), "解析问题必须被报告出来")
        // 内置（jar）值仍然生效，玩家看到的是正常文案而不是键名
        val take = MuText.line("arm.extract_from", "target" to "置物台")
        assertTrue(take.contains("拿取物品"), take)
        assertFalse(take.contains("{"))
    }

    @Test
    fun `没有数据目录时用内置值且不报错`() {
        val stats = MuText.reloadFrom(null)
        assertTrue(stats.keys > 0, stats.summary())
        assertTrue(stats.overridden.isEmpty())
        assertTrue(stats.problems.isEmpty(), stats.problems.toString())
        // summary 要被命令层直接用，空实现会让 /mucreate config reload 的回显变成空行
        assertTrue(stats.summary().contains("消息层"), stats.summary())
    }

    // ---------------------------------------------------------------- 渲染

    /** 组件渲染要按内容自动选反序列化器：`§` 走 legacy，其余走 MiniMessage。 */
    @Test
    fun `渲染识别两种语法`() {
        MuText.reloadFrom(null)
        // legacy：反序列化后是"红色文字"而不是带 § 的字面量
        val legacy = MuText.componentOf("§c失败")
        assertFalse(legacy.toString().contains("§"), legacy.toString())

        // MiniMessage：颜色标签被解析，标签本身不残留在文本里
        val mini = MuText.componentOf("<color:#7FCDE0>置物台</color>")
        assertTrue(mini.toString().contains("置物台"), mini.toString())
        assertFalse(mini.toString().contains("<color"), mini.toString())
    }
}
