package com.linmumua.mucreate.resource

import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginDescriptionFile
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 「每 ID 仅一个 owner」在**释放流程里**的端到端验收，用**真实的第 18 轮配置**当 fixture。
 *
 * 复现的是实服现场（第 18 轮，2026-11-13 12:18:07 日志）：
 * - `configuration/furniture/generated.yml` 是**搬迁前**的旧内容（还声明着 65 个已搬走的 id），
 *   基线清单里没有它的记录 → 逐文件判定只能保守保留；
 * - `legacy_sail_compat.yml` / `legacy_carrier_compat.yml` 是新文件，被写入并登记基线；
 * - 于是 17 + 48 = 65 个 `furniture.*` id 在两个文件里同时存在，CE 每次加载都报重复。
 *
 * 钉住的验收条件：
 * 1. **新装**：jar 里本来就没有重复，释放后也不会有，且 65 个 id 全部存在；
 * 2. **旧文件残留**（实服形态）：释放后**所有**配置文件的 furniture 重复数 = 0，
 *    且旧文件被逐字节修回与 jar 一致（→ 当次即建立基线，不留冲突）；
 * 3. **两次 reload**：第二次不再去重、不再冲突，幂等；
 * 4. **服主自定义条目/非目标条目保留**：去重只删目标 id，其它条目与注释逐字节不变；
 * 5. **旧定义里有 owner 没有的字段**：不动文件，只上报 + 给候选（绝不擅自丢）。
 *
 * @author linmumua
 */
class CraftEngineResourcesIdOwnershipTest {

    private val tmp: File = Files.createTempDirectory("mucreate-ce-ownership").toFile()
    private val dataFolder: File = File(tmp, "plugins/MuCreate").also { it.mkdirs() }
    private val target: File = File(tmp, "plugins/CraftEngine/resources/create")
    private val logger: Logger = Logger.getLogger("CeOwnershipReleaseTest")
    private val jar = LinkedHashMap<String, ByteArray>()

    /** 真实配置根（`<repo>/craftengine/create/configuration`）。 */
    private val realConfig: File = run {
        val candidates = listOf(
            File("../craftengine/create/configuration"),
            File("craftengine/create/configuration"),
        )
        candidates.firstOrNull { File(it, "furniture/generated.yml").isFile }
            ?: error(
                "找不到真实配置根，测试无法用第 18 轮 fixture 验收；" +
                    "候选路径：${candidates.joinToString { it.absolutePath }}",
            )
    }

    private val generatedRel = "configuration/furniture/generated.yml"
    private val sailRel = "configuration/furniture/legacy_sail_compat.yml"
    private val carrierRel = "configuration/furniture/legacy_carrier_compat.yml"

    private val generatedText: String by lazy { File(realConfig, "furniture/generated.yml").readText() }
    private val sailText: String by lazy { File(realConfig, "furniture/legacy_sail_compat.yml").readText() }
    private val carrierText: String by lazy { File(realConfig, "furniture/legacy_carrier_compat.yml").readText() }

    /** 65 个旧家具身份：17 个帆（16 色 + 帆框）+ 48 个载体（16 色 × 邮箱/座椅/工具箱）。 */
    private val legacyIds: Set<String> by lazy {
        (CeIdOwnership.declarations(sailText).orEmpty() + CeIdOwnership.declarations(carrierText).orEmpty())
            .filter { it.section == "furniture" }
            .map { it.id }
            .toSet()
    }

    @AfterTest
    fun reset() {
        tmp.deleteRecursively()
    }

    // --- 验收 1：新装 -----------------------------------------------------

    @Test
    fun `新装 没有重复 且 65 个旧身份全部存在`() {
        putJar()

        val result = release()

        assertEquals(0, result.reconciled.size, "jar 内本来就没有重复，不该有去重动作：${result.summary}")
        assertEquals(0, result.manualIds.size, result.summary)
        assertEquals(4, result.released, result.summary)
        assertEquals(0, furnitureDuplicates().size, "新装不得出现重复：${furnitureDuplicates()}")
        assertTrue(legacyIds.size == 65, "fixture 本身必须正好是 65 个旧身份，实际 ${legacyIds.size}")
        assertEquals(legacyIds, furnitureIds().filter { it in legacyIds }.toSet(), "65 个旧身份必须全部存在")
    }

    // --- 验收 2/3/4：实服形态（旧 generated 残留）------------------------

    @Test
    fun `旧 generated 残留 释放后重复归零 且旧文件被修回与 jar 一致`() {
        putJar()
        // 实服形态：磁盘上是搬迁前的旧内容（仍声明 65 个已搬走的 id），且没有基线记录
        writeTarget(generatedRel, staleGenerated())

        val result = release()

        assertEquals(
            listOf(generatedRel),
            result.reconciled.map { it.rel },
            "必须从旧 generated 里移除重复声明：${result.summary}",
        )
        assertEquals(65, result.reconciled.single().removed.size, "17 帆 + 48 载体，一条都不能少")
        assertTrue(result.reconciled.single().backedUp, "改动前必须备份")

        // 关键：旧文件被修成与 jar 逐字节一致 → 主循环当次判 SKIP_IDENTICAL 并建立基线
        assertEquals(
            generatedText,
            File(target, generatedRel).readText(),
            "去重后必须与 jar 内容逐字节一致，否则这个文件永远停在冲突态、升不上去",
        )
        assertEquals(0, furnitureDuplicates().size, "释放后重复必须为 0：${furnitureDuplicates()}")
        assertEquals(legacyIds, furnitureIds().filter { it in legacyIds }.toSet(), "65 个旧身份必须仍然存在")
        assertEquals(0, result.conflicts.size, "修回一致后不该再报冲突：${result.conflicts.map { it.rel }}")

        // 备份就是改动前的旧内容，服主可回滚
        val dir = assertNotNull(result.upgradeDir)
        assertEquals(staleGenerated(), File(dir, "backup/$generatedRel").readText())
    }

    @Test
    fun `两次 reload 幂等 第二次不再去重也不再冲突`() {
        putJar()
        writeTarget(generatedRel, staleGenerated())

        val first = release()
        assertEquals(1, first.reconciled.size, first.summary)

        val second = release()

        assertEquals(0, second.reconciled.size, "第二次不该再有去重动作：${second.summary}")
        assertEquals(0, second.conflicts.size, second.summary)
        assertEquals(0, second.manualIds.size, second.summary)
        assertEquals(0, furnitureDuplicates().size)
        assertEquals(generatedText, File(target, generatedRel).readText())
        // 内容一致 → 全部跳过，不重写
        assertEquals(0, second.released + second.replaced, "内容已一致，不得重写任何文件：${second.summary}")
    }

    @Test
    fun `服主自定义条目与非目标条目逐字节保留`() {
        putJar()
        val custom = "  create:my_custom_chair:\n" +
            "    settings:\n" +
            "      item: create:my_custom_chair\n" +
            "    variants:\n" +
            "      ground:\n" +
            "        elements:\n" +
            "          - type: item_display\n" +
            "            item: create:my_custom_chair\n"
        // 旧文件里既有 65 个待搬走的旧身份，也有服主自己加的一条
        val stale = staleGenerated().replaceFirst("furniture:\n", "furniture:\n$custom")
        writeTarget(generatedRel, stale)

        val result = release()

        val healed = File(target, generatedRel).readText()
        assertEquals(65, result.reconciled.single().removed.size, result.summary)
        assertTrue(
            healed.contains("create:my_custom_chair:"),
            "服主自定义条目绝不能被一起去掉",
        )
        assertEquals(
            generatedText.replaceFirst("furniture:\n", "furniture:\n$custom"),
            healed,
            "去重只删 65 个目标 id，其余内容（含自定义条目、注释、顺序）必须逐字节不变",
        )
        assertEquals(0, furnitureDuplicates().size, furnitureDuplicates().toString())
    }

    @Test
    fun `旧定义里有 owner 没有的字段 不动文件 只上报并给候选`() {
        putJar()
        // 服主在旧 generated 的 white_sail 里加了 owner 没有的字段 → 可能是自定义，不能擅自丢
        val stale = staleGenerated().replaceFirst(
            "  create:white_sail:\n    settings:\n",
            "  create:white_sail:\n    settings:\n      owner_note: 我自己的说明\n",
        )
        assertTrue(stale != staleGenerated(), "fixture 改写失败")
        writeTarget(generatedRel, stale)

        val result = release()

        val healed = File(target, generatedRel).readText()
        assertTrue(
            healed.contains("owner_note: 我自己的说明"),
            "含服主自定义字段的旧定义不得被自动移除（其余 64 条照常去重）",
        )
        assertTrue(healed.contains("  create:white_sail:"), "white_sail 必须原样留在旧文件里，等服主裁决")
        assertTrue(result.manualIds.any { it.rel == generatedRel }, result.summary)
        assertTrue(
            result.manualIds.flatMap { it.keys }.any { it.id == "create:white_sail" },
            "必须点名是哪个 id 待裁决：${result.manualIds}",
        )
        // 其余 64 条仍然照常去重（不能因为一条待裁决就全部停下）
        assertEquals(64, result.reconciled.sumOf { it.removed.size }, result.summary)

        // 候选放在 CE 扫描目录之外，供服主裁决（冲突路径也会给一份 jar 新内容候选，
        // 两者同路径，取到哪一份都能用：都指向「去掉重复后的 generated」）
        val dir = assertNotNull(result.upgradeDir)
        assertTrue(File(dir, "candidate/$generatedRel").isFile, "必须给出可裁决的候选文件")
        assertTrue(
            File(target, "configuration").walkTopDown().none { it.name.endsWith(".new.yml") },
            "候选绝不能出现在 CE 扫描目录里（会变成又一份重复 id）",
        )
        // 待裁决必须落到 report.yml，不能只打日志
        val report = File(dir, "report.yml").readText()
        assertTrue(report.contains("awaiting_arbitration"), "report.yml 必须列出待裁决项：$report")
        assertTrue(report.contains("create:white_sail"), "report.yml 必须点名具体 id")
    }

    /**
     * 实服的旧 generated 是 **CRLF**（10744 行全是 CRLF），而 jar 内是 **LF**。
     *
     * 这条钉住两件事：
     * 1. 行尾不同**不影响去重**（手术是逐字节保留的，CRLF 原样留着）；
     * 2. 但也不能因此谎报「已与 jar 一致」—— 行尾不同时哈希就不同，该文件仍按冲突上报，
     *    交给服主决定要不要统一行尾。宁可如实报冲突，也不假装愈合。
     */
    @Test
    fun `磁盘是 CRLF 时 照样去重 但不谎报已与 jar 一致`() {
        putJar()
        writeTarget(generatedRel, staleGenerated().replace("\n", "\r\n"))

        val result = release()

        assertEquals(65, result.reconciled.single().removed.size, result.summary)
        assertEquals(0, furnitureDuplicates().size, furnitureDuplicates().toString())
        assertEquals(legacyIds, furnitureIds().filter { it in legacyIds }.toSet(), "65 个旧身份必须仍然存在")
        assertEquals(
            generatedText.replace("\n", "\r\n"),
            File(target, generatedRel).readText(),
            "只删 65 段，其余行尾与内容必须逐字节保留",
        )
        assertTrue(
            result.conflicts.any { it.rel == generatedRel },
            "行尾与 jar 不同时不能声称已一致，必须如实按冲突上报",
        )
    }

    /**
     * 回归：**服主只改了已有字段的取值**（不是新增字段）时，不得自动移除。
     *
     * 这是最容易越界的一类：旧块的字段集合与 owner 完全相同，只有值不同。
     * 结构上无法证明那是「插件旧版本」而不是「服主手改」，所以必须转人工裁决。
     */
    @Test
    fun `服主只改了已有字段取值 不自动删 转待裁决`() {
        putJar()
        // 把旧 generated 里某个 sail 的 loot 物品改掉 —— 字段还是那些字段，只有值不同
        val stale = staleGenerated().replaceFirst(
            "  create:white_sail:\n    settings:\n      item: create:white_sail\n",
            "  create:white_sail:\n    settings:\n      item: create:white_table_cloth\n",
        )
        assertTrue(stale != staleGenerated(), "fixture 改写失败")
        writeTarget(generatedRel, stale)

        val result = release()

        val healed = File(target, generatedRel).readText()
        assertTrue(
            healed.contains("item: create:white_table_cloth"),
            "服主改过的取值不得被自动覆盖",
        )
        assertTrue(
            result.manualIds.flatMap { it.keys }.any { it.id == "create:white_sail" },
            "必须转人工裁决：${result.manualIds}",
        )
        assertTrue(
            result.manualIds.any { it.reason.contains("同键不同值") },
            "原因必须说明是同键不同值：${result.manualIds.map { it.reason }}",
        )
        // 其余 64 条（逐字节相同）照常去重
        assertEquals(64, result.reconciled.sumOf { it.removed.size }, result.summary)
    }

    // --- 验收：旧值被取代时仍可安全统一，但必须逐条留档 -------------------

    @Test
    fun `座椅碰撞盒旧值 0_98 被新定义 1_0 取代 去重并逐条留档`() {
        putJar()
        // 实服的旧 generated 里，16 个座椅是 0.98；新 legacy 定义是用户批准的 1.0
        val stale = staleGenerated()
        val withOldScale = replaceSeatScale(stale, from = "1.0", to = "0.98")
        assertTrue(withOldScale != stale, "fixture 改写失败：旧座椅必须是 0.98")
        writeTarget(generatedRel, withOldScale)

        val result = release()

        val fix = result.reconciled.single()
        assertEquals(65, fix.removed.size, result.summary)
        assertEquals(16, fix.differences.size, "16 个座椅的旧值与新定义不同，必须逐条留档：${fix.differences.size}")
        assertTrue(
            fix.differences.values.flatten().any { it.contains("0.98") && it.contains("1.0") },
            "留档必须写明 0.98 → 1.0，否则服主无从核对：${fix.differences}",
        )
        assertEquals(generatedText, File(target, generatedRel).readText())
        assertEquals(0, furnitureDuplicates().size, furnitureDuplicates().toString())
        // 座椅最终用的是新定义（1.0）
        val seat = CeIdOwnership.definitions(File(target, carrierRel).readText())
            .orEmpty()[CeDeclKey("furniture", "create:white_seat")]
        assertTrue(seat.toString().contains("1.0"), "座椅应采用新定义的 1.0：$seat")
    }

    // --- fixture 与脚手架 -------------------------------------------------

    /**
     * 实服那份旧 `generated.yml`：搬迁前的 265 条 = 现 jar 的 200 条 + 65 个已搬走的旧身份。
     *
     * 构造方式与实服一致（旧身份插在 `furniture:` 之后），因此「去重后」可以要求
     * **逐字节**等于现 jar 内容 —— 这正是实服那份文件的 sha256 与第 18 轮 P0 基线相同的原因。
     */
    private fun staleGenerated(): String {
        val headerEnd = generatedText.indexOf("furniture:\n") + "furniture:\n".length
        val header = generatedText.substring(0, headerEnd)
        val body = generatedText.substring(headerEnd)
        return header + legacyBlocks() + body
    }

    /** 把两个 legacy 文件里 `furniture:` 之后的条目原样取出（保持各自的块与空行）。 */
    private fun legacyBlocks(): String = buildString {
        for (text in listOf(sailText, carrierText)) {
            val start = text.indexOf("furniture:\n") + "furniture:\n".length
            append(text.substring(start))
        }
    }

    /** 把 16 个座椅块里的 `scale:` 改回旧值（模拟实服搬迁前的内容）。 */
    private fun replaceSeatScale(text: String, from: String, to: String): String {
        val lines = text.split("\n").toMutableList()
        var inSeat = false
        for ((i, line) in lines.withIndex()) {
            if (line.startsWith("  create:") && line.trimEnd().endsWith(":")) {
                inSeat = line.trim().removeSuffix(":").endsWith("_seat")
                continue
            }
            if (inSeat && line.trim() == "scale: $from") lines[i] = line.replace("scale: $from", "scale: $to")
        }
        return lines.joinToString("\n")
    }

    private fun putJar() {
        put("pack.yml", "namespace: create\n")
        put(generatedRel, generatedText)
        put(sailRel, sailText)
        put(carrierRel, carrierText)
    }

    private fun put(rel: String, text: String) {
        jar[rel] = text.toByteArray(Charsets.UTF_8)
    }

    private fun writeTarget(rel: String, text: String) {
        File(target, rel).apply { parentFile.mkdirs() }.writeText(text, Charsets.UTF_8)
    }

    private fun release(): CraftEngineResources.Result = CraftEngineResources.release(fakePlugin(), logger)

    /** 收集**所有**发布文件里的 furniture id（按文件出现次数），用来查重复。 */
    private fun furnitureOccurrences(): Map<String, List<String>> {
        val out = LinkedHashMap<String, MutableList<String>>()
        val root = File(target, "configuration")
        if (!root.isDirectory) return emptyMap()
        for (file in root.walkTopDown().filter { it.isFile && it.name.endsWith(".yml") }) {
            val rel = file.relativeTo(target).invariantSeparatorsPath
            for (key in CeIdOwnership.declarations(file.readText()).orEmpty()) {
                if (key.section != "furniture") continue
                out.getOrPut(key.id) { ArrayList() } += rel
            }
        }
        return out
    }

    /** 跨文件重复的 furniture id → 出现在哪些文件。 */
    private fun furnitureDuplicates(): Map<String, List<String>> =
        furnitureOccurrences().filterValues { it.size > 1 }

    private fun furnitureIds(): Set<String> = furnitureOccurrences().keys

    @Suppress("DEPRECATION")
    private fun fakePlugin(): Plugin {
        val description = PluginDescriptionFile("MuCreate", "0.1.0", "com.linmumua.mucreate.MuCreatePlugin")
        return Proxy.newProxyInstance(
            Plugin::class.java.classLoader,
            arrayOf(Plugin::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getDataFolder" -> dataFolder
                "getDescription" -> description
                "getResource" -> resourceOf(args?.getOrNull(0) as? String)
                "toString" -> "FakePlugin"
                "hashCode" -> 1
                "equals" -> false
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Double.TYPE -> 0.0
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as Plugin
    }

    private fun resourceOf(name: String?): InputStream? {
        val prefix = "craftengine/create/"
        if (name == null || !name.startsWith(prefix)) return null
        val rel = name.removePrefix(prefix)
        if (rel == ".index") {
            val index = jar.keys.sorted().joinToString("\n") + "\n"
            return ByteArrayInputStream(index.toByteArray(Charsets.UTF_8))
        }
        return jar[rel]?.let { ByteArrayInputStream(it) }
    }
}
