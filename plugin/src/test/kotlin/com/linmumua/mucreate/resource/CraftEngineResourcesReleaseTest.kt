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
 * `CraftEngineResources.release` 的安全升级行为（用假 jar + 假插件跑真代码）。
 *
 * 用真代码而不是 mock：这里要验证的正是「哪个分支真的写了盘、写到哪、有没有覆盖用户文件」，
 * mock 掉写盘就把要验的东西验没了。
 *
 * 钉住的验收条件：
 * 1. 首次安装全部写入并建立基线；
 * 2. 内容一致时一个字节都不重写；
 * 3. 用户没改过 → 允许自动替换；
 * 4. 用户改过 / 无历史基线 → 保持原样，备份 + 候选放**CE 扫描目录之外**，
 *    且 `configuration/` 里绝不出现 `.new.yml`（CE 会把它当配置加载，产生重复 id）；
 * 5. 冲突未解决前每次启动都继续上报，不会被悄悄记成「已同步」；
 * 6. jar 移除的文件只报退役，不删服务器文件；
 * 7. 插件自己改写过的着色器常量块不算用户改动，否则着色器永远升不了级。
 *
 * @author linmumua
 */
class CraftEngineResourcesReleaseTest {

    private val tmp: File = Files.createTempDirectory("mucreate-ce-release").toFile()

    /** `plugins/MuCreate`：插件的 dataFolder。 */
    private val dataFolder: File = File(tmp, "plugins/MuCreate").also { it.mkdirs() }

    /** 释放目标：`plugins/CraftEngine/resources/create`。 */
    private val target: File = File(tmp, "plugins/CraftEngine/resources/create")

    private val logger: Logger = Logger.getLogger("CeReleaseTest")

    /** 假 jar：相对路径 → 内容。 */
    private val jar = LinkedHashMap<String, ByteArray>()

    private val itemsRel = "configuration/items/x.yml"
    private val packRel = "pack.yml"

    @AfterTest
    fun reset() {
        tmp.deleteRecursively()
    }

    @Test
    fun `首次安装 全部写入并建立基线`() {
        put(packRel, "namespace: create\n")
        put(itemsRel, itemsOf("create:a" to 1))

        val result = release()

        assertEquals(2, result.released, result.summary)
        assertEquals(0, result.failed)
        assertEquals(0, result.conflicts.size)
        assertEquals(0, result.retired.size)
        assertTrue(File(target, itemsRel).isFile)
        val manifest = assertNotNull(
            CePackManifestStore.load(File(target, CePackManifestStore.FILE_NAME)),
            "首次释放必须建立基线清单，否则下一版只能全按冲突处理",
        )
        assertEquals(2, manifest.entries.size)
    }

    @Test
    fun `第二次启动内容一致 不重写任何文件`() {
        put(packRel, "namespace: create\n")
        release()

        val result = release()

        assertEquals(0, result.released)
        assertEquals(1, result.skipped)
        assertEquals(0, result.replaced)
        assertEquals(0, result.conflicts.size)
    }

    @Test
    fun `jar 内容变了但用户没改 自动替换`() {
        put(itemsRel, itemsOf("create:a" to 1))
        release()

        put(itemsRel, itemsOf("create:a" to 2))
        val result = release()

        assertEquals(1, result.replaced, result.summary)
        assertEquals(0, result.conflicts.size)
        assertEquals(itemsOf("create:a" to 2), File(target, itemsRel).readText(Charsets.UTF_8))
    }

    @Test
    fun `用户改过的文件 备份加候选 绝不覆盖`() {
        put(itemsRel, itemsOf("create:a" to 1))
        release()

        val userText = itemsOf("create:user" to 9)
        File(target, itemsRel).writeText(userText, Charsets.UTF_8)
        put(itemsRel, itemsOf("create:a" to 2))

        val result = release()

        assertEquals(1, result.conflicts.size, result.summary)
        assertEquals(CeFileAction.CONFLICT_USER_MODIFIED, result.conflicts.single().action)
        assertEquals(
            userText,
            File(target, itemsRel).readText(Charsets.UTF_8),
            "用户改过的文件不得被覆盖",
        )

        val dir = assertNotNull(result.upgradeDir)
        assertEquals(userText, File(dir, "backup/$itemsRel").readText(Charsets.UTF_8))
        assertEquals(itemsOf("create:a" to 2), File(dir, "candidate/$itemsRel").readText(Charsets.UTF_8))
        assertTrue(File(dir, "report.yml").isFile, "冲突必须落一份可读清单")

        // 候选绝不能出现在 CE 扫描目录里：configuration 下多一个 .new.yml 就是多一份重复 id
        val configFiles = File(target, "configuration").walkTopDown().filter { it.isFile }.toList()
        assertTrue(
            configFiles.none { it.name.endsWith(".new.yml") },
            "不能在 configuration 内放候选文件：${configFiles.map { it.name }}",
        )
        // 也不能凭空多出别的文件
        assertEquals(
            setOf("x.yml"),
            configFiles.map { it.name }.toSet(),
            "冲突时不得在 configuration 里新增任何文件",
        )
    }

    @Test
    fun `冲突未解决前 每次启动都继续上报`() {
        put(itemsRel, itemsOf("create:a" to 1))
        release()
        File(target, itemsRel).writeText(itemsOf("create:user" to 9), Charsets.UTF_8)
        put(itemsRel, itemsOf("create:a" to 2))

        assertEquals(1, release().conflicts.size)
        val second = release()

        assertEquals(1, second.conflicts.size, "冲突未解决就不得被悄悄记成已同步")
        assertEquals(CeFileAction.CONFLICT_USER_MODIFIED, second.conflicts.single().action)
    }

    @Test
    fun `没有历史基线时 即使内容像出厂也不覆盖`() {
        put(itemsRel, itemsOf("create:a" to 1))
        release()

        // 模拟「旧版升级上来」：目录里有文件，但没有历史哈希
        assertTrue(File(target, CePackManifestStore.FILE_NAME).delete())
        File(target, itemsRel).writeText(itemsOf("create:a" to 2), Charsets.UTF_8)
        put(itemsRel, itemsOf("create:a" to 3))

        val result = release()

        assertEquals(1, result.conflicts.size, result.summary)
        assertEquals(CeFileAction.CONFLICT_UNKNOWN_BASELINE, result.conflicts.single().action)
        assertEquals(itemsOf("create:a" to 2), File(target, itemsRel).readText(Charsets.UTF_8))
    }

    @Test
    fun `首次接管已有目录时 与 jar 一致的文件不算冲突`() {
        put(itemsRel, itemsOf("create:a" to 1))
        // 目录里已经有一份和 jar 一模一样的文件（例如上一次发布留下的），但没有清单
        File(target, itemsRel).apply { parentFile.mkdirs() }.writeText(itemsOf("create:a" to 1), Charsets.UTF_8)

        val result = release()

        assertEquals(0, result.conflicts.size, "内容一致的文件必须静默补记基线，不能刷一堆假冲突")
        assertEquals(1, result.skipped)
        assertNotNull(CePackManifestStore.load(File(target, CePackManifestStore.FILE_NAME)))
    }

    @Test
    fun `jar 移除的文件只报退役 不删服务器文件`() {
        put(packRel, "namespace: create\n")
        put(itemsRel, itemsOf("create:a" to 1))
        release()

        jar.remove(itemsRel)
        val result = release()

        assertEquals(listOf(itemsRel), result.retired)
        assertTrue(File(target, itemsRel).isFile, "退役文件不得删除：删文件不是本插件的权力")
        assertEquals(1, result.released + result.skipped, "其余文件照常处理")
        // 文件还在，CE 仍会加载它 → 下次启动继续提醒
        assertEquals(listOf(itemsRel), release().retired)
    }

    @Test
    fun `插件自己改写过的着色器常量块不算用户改动`() {
        val rel = CeSelfManagedFiles.HUD_SHADER
        put(rel, shader(constBlock("1.0")))
        release()

        // 运行期按 hover.shader.* 改写了常量块
        File(target, rel).writeText(shader(constBlock("2.5")), Charsets.UTF_8)

        val same = release()
        assertEquals(0, same.conflicts.size, "自己改写的常量块不能被判成用户修改")
        assertEquals(1, same.skipped)

        // 真升级：常量块之外变了 → 允许自动替换（常量块由 HoverTicker 稍后重新写入）
        put(rel, shader(constBlock("1.0"), body = "void main() {\n    fragColor = vec4(0.5);\n}"))
        val upgraded = release()
        assertEquals(1, upgraded.replaced, upgraded.summary)
        assertEquals(0, upgraded.conflicts.size)
    }

    @Test
    fun `删项勘察给出磁盘仍有但 jar 已不声明的 id`() {
        put(itemsRel, itemsOf("create:a" to 1, "create:b" to 1))
        release()

        // 服主磁盘上还留着旧条目
        File(target, itemsRel).writeText(itemsOf("create:a" to 1, "create:legacy" to 1), Charsets.UTF_8)
        put(itemsRel, itemsOf("create:a" to 1))

        val report = CraftEngineResources.inspectIdChanges(fakePlugin(), logger)

        assertEquals(setOf("create:legacy"), report.removedFromDisk[itemsRel])
        assertTrue(report.render().contains("create:legacy"))
    }

    // --- 测试脚手架 -------------------------------------------------------

    private fun put(rel: String, text: String) {
        jar[rel] = text.toByteArray(Charsets.UTF_8)
    }

    private fun release(): CraftEngineResources.Result =
        CraftEngineResources.release(fakePlugin(), logger)

    private fun itemsOf(vararg entries: Pair<String, Int>): String = buildString {
        append("items:\n")
        for ((id, priority) in entries) {
            append("  ").append(id).append(":\n    priority: ").append(priority).append('\n')
        }
    }

    private fun constBlock(scale: String): String = buildString {
        append(com.linmumua.mucreate.hud.HudShaderWriter.BEGIN).append('\n')
        append("const float MC_HUD_SCALE = ").append(scale).append(";\n")
        append(com.linmumua.mucreate.hud.HudShaderWriter.END)
    }

    private fun shader(
        constBlock: String,
        body: String = "void main() {\n    fragColor = vec4(1.0);\n}",
    ): String = "#version 150\n\n$body\n\n$constBlock\n"

    @Suppress("DEPRECATION")
    private fun description(): PluginDescriptionFile =
        PluginDescriptionFile("MuCreate", "0.1.0", "com.linmumua.mucreate.MuCreatePlugin")

    private fun fakePlugin(): Plugin {
        val description = description()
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
