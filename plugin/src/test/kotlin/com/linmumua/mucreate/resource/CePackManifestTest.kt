package com.linmumua.mucreate.resource

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 基线清单的读写。
 *
 * 关键安全属性：清单**读不出来就必须返回 null**（= 没有可用基线），
 * 绝不允许拿半份清单去自动覆盖用户文件。损坏、格式版本不认识、哈希字段不合法，
 * 全部按「没有基线」处理。
 *
 * @author linmumua
 */
class CePackManifestTest {

    private val tmp: File = Files.createTempDirectory("mucreate-ce-manifest").toFile()

    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    @AfterTest
    fun reset() {
        tmp.deleteRecursively()
    }

    @Test
    fun `写出再读回 条目与退役标记都不丢`() {
        val file = File(tmp, CePackManifestStore.FILE_NAME)
        val manifest = CePackManifest(
            pluginVersion = "0.1.0",
            entries = mapOf(
                "configuration/items/x.yml" to CeManifestEntry(shaA),
                "configuration/items/old.yml" to CeManifestEntry(shaB, retired = true),
            ),
        )
        assertTrue(CePackManifestStore.save(file, manifest), "清单必须落盘")

        val loaded = assertNotNull(CePackManifestStore.load(file))
        assertEquals("0.1.0", loaded.pluginVersion)
        assertEquals(shaA, loaded.baselineOf("configuration/items/x.yml"))
        assertEquals(shaB, loaded.baselineOf("configuration/items/old.yml"))
        assertEquals(listOf("configuration/items/old.yml"), loaded.retiredRels())
        assertNull(loaded.baselineOf("configuration/items/missing.yml"), "没有记录的路径没有基线")
    }

    @Test
    fun `同一份基线两次写出文本完全一致`() {
        val first = File(tmp, "a.yml")
        val second = File(tmp, "b.yml")
        val manifest = CePackManifest(
            "0.1.0",
            mapOf(
                "b/z.yml" to CeManifestEntry(shaB),
                "a/y.yml" to CeManifestEntry(shaA),
            ),
        )
        assertTrue(CePackManifestStore.save(first, manifest))
        assertTrue(CePackManifestStore.save(second, manifest))
        assertEquals(
            first.readText(Charsets.UTF_8),
            second.readText(Charsets.UTF_8),
            "键必须排序后写出，否则每次启动都会产生无意义的 diff",
        )
    }

    @Test
    fun `清单不存在时返回 null`() {
        assertNull(CePackManifestStore.load(File(tmp, "nope.yml")))
    }

    @Test
    fun `清单损坏时返回 null 而不是半份基线`() {
        val file = File(tmp, "broken.yml")
        file.writeText("format: 1\nentries: [这不是映射\n", Charsets.UTF_8)
        assertNull(CePackManifestStore.load(file), "解析失败必须当作没有基线")

        file.writeText("", Charsets.UTF_8)
        assertNull(CePackManifestStore.load(file), "空文件同样没有基线")
    }

    @Test
    fun `格式版本不认识时返回 null`() {
        val file = File(tmp, "future.yml")
        file.writeText("format: 99\nplugin_version: 1.0\nentries: {}\n", Charsets.UTF_8)
        assertNull(CePackManifestStore.load(file), "未来格式不能被当前版本误读")
    }

    @Test
    fun `哈希字段不合法的条目被丢弃 其余条目保留`() {
        val file = File(tmp, "partial.yml")
        file.writeText(
            """
            format: 1
            plugin_version: 0.1.0
            entries:
              configuration/good.yml:
                sha256: "$shaA"
              configuration/short.yml:
                sha256: "abc"
              configuration/missing.yml: {}
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
        val loaded = assertNotNull(CePackManifestStore.load(file))
        assertEquals(shaA, loaded.baselineOf("configuration/good.yml"))
        assertNull(loaded.baselineOf("configuration/short.yml"), "长度不对的哈希不能当成基线")
        assertNull(loaded.baselineOf("configuration/missing.yml"), "缺 sha256 的条目不能当成基线")
        assertEquals(1, loaded.entries.size)
    }

    @Test
    fun `重复键被拒绝 因此不会被后写的值静默覆盖`() {
        val file = File(tmp, "dup.yml")
        file.writeText(
            """
            format: 1
            plugin_version: 0.1.0
            entries:
              configuration/x.yml:
                sha256: "$shaA"
              configuration/x.yml:
                sha256: "$shaB"
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
        assertNull(CePackManifestStore.load(file), "重复键必须报错而不是择一")
    }

    @Test
    fun `with 追加条目且不修改原对象`() {
        val manifest = CePackManifest("0.1.0", mapOf("a.yml" to CeManifestEntry(shaA)))
        val grown = manifest.with("b.yml", shaB)
        assertEquals(1, manifest.entries.size, "原清单不可变")
        assertEquals(2, grown.entries.size)
        assertFalse(grown.entries.getValue("b.yml").retired)
        assertEquals(shaB, grown.baselineOf("b.yml"))
    }
}
