package com.linmumua.mucreate.resource

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 删项迁移契约：配置 ID 清点 + 各领域变更清单登记。
 *
 * 钉住的行为：
 * 1. 清点只看「顶层段下面的 `命名空间:id` 键」，不绑定具体段名（加新段不用改代码）；
 * 2. 差集只作为**推断**上报，权威映射来自各领域登记的 [CeIdChangeSource]；
 * 3. 同一 `oldId` 被重复登记时必须报冲突，不能静默择一 —— 否则删项迁移会按错的映射改写世界数据。
 *
 * @author linmumua
 */
class CeIdMigrationTest {

    private val tmp: File = Files.createTempDirectory("mucreate-ce-ids").toFile()

    @AfterTest
    fun reset() {
        CeIdChanges.clear()
        tmp.deleteRecursively()
    }

    @Test
    fun `清点段下面的命名空间 id`() {
        val ids = CeConfigIds.collect(
            """
            items:
              create:andesite_casing:
                material: paper
              create:cogwheel:
                material: paper
            blocks:
              create:shaft:
                a: 1
            """.trimIndent(),
        )
        assertEquals(
            setOf("create:andesite_casing", "create:cogwheel", "create:shaft"),
            ids,
        )
    }

    @Test
    fun `没有段包裹时顶层 id 也要清点到`() {
        val ids = CeConfigIds.collect(
            """
            create:foo:
              a: 1
            """.trimIndent(),
        )
        assertTrue("create:foo" in ids)
    }

    @Test
    fun `非映射段与列表内容不会被误当成 id`() {
        val ids = CeConfigIds.collect(
            """
            pack:
              namespace: create
            categories:
              create:root:
                source:
                  type: list
                  list:
                    - '#create:components'
                    - '#create:furniture'
            """.trimIndent(),
        )
        assertEquals(setOf("create:root"), ids, "namespace / list 里的引用都不是 id 声明")
    }

    @Test
    fun `解析失败返回空集而不是抛异常`() {
        assertEquals(emptySet(), CeConfigIds.collect("items: [未闭合\n"))
        assertEquals(emptySet(), CeConfigIds.collect(""))
    }

    @Test
    fun `从文件清点 文件不存在返回空集`() {
        val file = File(tmp, "items.yml")
        file.writeText("items:\n  create:x:\n    a: 1\n", Charsets.UTF_8)
        assertEquals(setOf("create:x"), CeConfigIds.collectFromFile(file))
        assertEquals(emptySet(), CeConfigIds.collectFromFile(File(tmp, "nope.yml")))
    }

    @Test
    fun `差集给出磁盘还有但新版本已不声明的 id`() {
        val removed = CeConfigIds.removedFrom(
            diskIds = setOf("create:kept", "create:gone", "create:gone2"),
            jarIds = setOf("create:kept"),
        )
        assertEquals(setOf("create:gone", "create:gone2"), removed)
    }

    @Test
    fun `领域清单登记后可按领域与 id 排序取出`() {
        CeIdChanges.register(source("belt", CeIdChange("belt", "create:belt_old", "create:belt")))
        CeIdChanges.register(source("sail", CeIdChange("sail", "create:sail_old", null, "退役")))

        assertEquals(listOf("belt", "sail"), CeIdChanges.domains())
        val merged = CeIdChanges.merged()
        assertEquals(listOf("create:belt_old", "create:sail_old"), merged.map { it.oldId })
        assertEquals(1, merged.count { it.retired })
        assertEquals(emptyList(), CeIdChanges.conflicts())
    }

    @Test
    fun `同一 oldId 被不同领域映射到不同后继 必须报冲突`() {
        CeIdChanges.register(source("belt", CeIdChange("belt", "create:shared", "create:a")))
        CeIdChanges.register(source("catalog", CeIdChange("catalog", "create:shared", "create:b")))

        val conflicts = CeIdChanges.conflicts()
        assertEquals(1, conflicts.size, "重复登记不得静默择一")
        assertTrue(conflicts.single().contains("create:shared"))
        assertEquals(1, CeIdChanges.merged().size, "合并清单只保留首次登记")
    }

    @Test
    fun `同一领域重复登记同一映射不算冲突`() {
        CeIdChanges.register(source("belt", CeIdChange("belt", "create:x", "create:y")))
        CeIdChanges.register(source("belt", CeIdChange("belt", "create:x", "create:y")))
        assertEquals(emptyList(), CeIdChanges.conflicts())
    }

    @Test
    fun `注销与清空`() {
        CeIdChanges.register(source("belt", CeIdChange("belt", "create:x", null)))
        assertTrue(CeIdChanges.unregister("belt"))
        assertEquals(emptyList(), CeIdChanges.merged())
        CeIdChanges.register(source("belt", CeIdChange("belt", "create:x", null)))
        CeIdChanges.clear()
        assertEquals(emptyList(), CeIdChanges.domains())
    }

    @Test
    fun `报告为空时 isEmpty 为真 有内容时渲染出推断差集与冲突`() {
        assertTrue(CeIdMigrationReport(emptyList(), emptyMap(), emptyList()).isEmpty)

        val report = CeIdMigrationReport(
            changes = listOf(CeIdChange("belt", "create:old", null, "退役")),
            removedFromDisk = mapOf("configuration/items/x.yml" to setOf("create:old")),
            conflicts = listOf("同一 oldId create:old 被重复登记"),
        )
        val text = report.render()
        assertTrue(text.contains("create:old"))
        assertTrue(text.contains("configuration/items/x.yml"))
        assertTrue(text.contains("退役 1 条"))
        assertTrue(text.contains("清单冲突"))
    }

    private fun source(domainName: String, vararg declared: CeIdChange): CeIdChangeSource =
        object : CeIdChangeSource {
            override val domain: String = domainName
            override fun changes(): List<CeIdChange> = declared.toList()
        }
}
