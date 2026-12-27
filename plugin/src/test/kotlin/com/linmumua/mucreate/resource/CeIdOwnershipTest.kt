package com.linmumua.mucreate.resource

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [CeIdOwnership] 的纯逻辑验收。
 *
 * 钉住的是「凭什么可以动别人的文件」这件事本身：
 * 1. 作用域必须是「段 + id」，否则本包合法的 furniture/blocks 双份会被误删；
 * 2. 只有**证明无损**的重复才允许移除（逐字节相同 / 只有取值被取代）；
 * 3. 旧定义里多出 owner 没有的字段 → 一律不动、只上报（可能是服主自定义）；
 * 4. 非受管文件、owner 缺失、jar 自身重复 → 一律不动、只上报；
 * 5. 手术是块级的：注释、其它条目、顺序、缩进逐字节保留；
 * 6. 幂等：第二次调用无事可做。
 *
 * @author linmumua
 */
class CeIdOwnershipTest {

    // --- 声明清点 ---------------------------------------------------------

    @Test
    fun `声明键按段作用域区分 同名 id 在 furniture 与 blocks 下不算重复`() {
        val text = """
            furniture:
              create:shaft:
                settings:
                  item: create:shaft
            blocks:
              create:shaft:
                settings:
                  item: create:shaft
        """.trimIndent() + "\n"

        val keys = assertNotNull(CeIdOwnership.declarations(text))

        assertEquals(
            setOf(CeDeclKey("furniture", "create:shaft"), CeDeclKey("blocks", "create:shaft")),
            keys,
            "CE 的唯一性作用域是注册表类型，裸 id 去重会删掉合法的双份定义",
        )
    }

    @Test
    fun `段名去掉 CE 的井号后缀 且拒绝嵌套简写键`() {
        val text = """
            items#tools:
              create:wrench:
                data::item_name: "x"
            items:
              create:hammer:
                priority: 1
        """.trimIndent() + "\n"

        val keys = assertNotNull(CeIdOwnership.declarations(text))

        assertEquals(setOf(CeDeclKey("items", "create:wrench"), CeDeclKey("items", "create:hammer")), keys)
        assertTrue(
            keys.none { it.id == "data::item_name" },
            "data::item_name 是嵌套简写，不是 id；当成 id 会误删合法配置",
        )
    }

    @Test
    fun `解析失败返回 null 而不是空集`() {
        assertNull(CeIdOwnership.declarations("furniture:\n  a: [unclosed\n"))
    }

    // --- 块级手术 ---------------------------------------------------------

    @Test
    fun `只移除目标块 注释与其它条目逐字节保留`() {
        val text = """
            # 头部注释：这段必须原样保留
            furniture:
              # 甲：要删的
              create:dup:
                settings:
                  item: create:dup
                  hit_times: 1
              # 乙：要保留的
              create:keep:
                settings:
                  item: create:keep
                variants:
                  ground:
                    elements:
                      - type: item_display

            blocks:
              create:dup:
                settings:
                  item: create:dup
        """.trimIndent() + "\n"

        val stripped = assertNotNull(CeIdOwnership.strip(text, setOf(CeDeclKey("furniture", "create:dup"))))

        assertTrue(!stripped.contains("create:dup:\n    settings:\n      item: create:dup\n      hit_times"), "furniture 段的 dup 必须被删")
        assertTrue(stripped.contains("# 头部注释：这段必须原样保留"), "头部注释不得丢失")
        assertTrue(stripped.contains("# 乙：要保留的"), "条目间的注释不得丢失")
        assertTrue(stripped.contains("create:keep:"), "非目标条目不得丢失")
        assertTrue(
            stripped.contains("blocks:\n  create:dup:\n    settings:\n      item: create:dup"),
            "另一个段的同名 id 不属于本次目标，必须保留",
        )
    }

    @Test
    fun `移除后段内不再有条目时 与 YAML 语义一致（段变 null）`() {
        val text = "furniture:\n  create:a:\n    x: 1\nblocks:\n  create:b:\n    y: 2\n"

        val stripped = assertNotNull(CeIdOwnership.strip(text, setOf(CeDeclKey("furniture", "create:a"))))

        assertEquals("furniture:\nblocks:\n  create:b:\n    y: 2\n", stripped)
    }

    @Test
    fun `会把文件掏空时拒绝改动`() {
        val text = "furniture:\n  create:a:\n    x: 1\n"

        assertNull(
            CeIdOwnership.strip(text, setOf(CeDeclKey("furniture", "create:a"))),
            "删成空文件等于把配置掏空，必须拒绝",
        )
    }

    @Test
    fun `键不存在时不动文件`() {
        val text = "furniture:\n  create:a:\n    x: 1\n"
        assertNull(CeIdOwnership.strip(text, setOf(CeDeclKey("furniture", "create:missing"))))
    }

    @Test
    fun `重复调用幂等 第二次无事可做`() {
        val text = "furniture:\n  create:a:\n    x: 1\n  create:b:\n    x: 2\nblocks:\n  create:c:\n    y: 3\n"
        val keys = setOf(CeDeclKey("furniture", "create:a"))

        val once = assertNotNull(CeIdOwnership.strip(text, keys))
        assertNull(CeIdOwnership.strip(once, keys), "第二次必须无事可做（幂等）")
    }

    // --- 仲裁方案 ---------------------------------------------------------

    @Test
    fun `两侧定义逐字节相同 安全移除`() {
        val body = "    settings:\n      item: create:a\n"
        val plan = CeIdOwnership.plan(
            files = listOf(
                CeOwnershipFile("configuration/furniture/owner.yml", "furniture:\n  create:a:\n$body", managed = true),
                CeOwnershipFile("configuration/furniture/stale.yml", "furniture:\n  create:a:\n$body", managed = true),
            ),
            jarOwners = mapOf(CeDeclKey("furniture", "create:a") to setOf("configuration/furniture/owner.yml")),
        )

        val fix = plan.fixes.single()
        assertEquals("configuration/furniture/stale.yml", fix.rel)
        assertEquals(listOf(CeDeclKey("furniture", "create:a")), fix.removed)
        assertTrue(fix.differences.isEmpty(), "逐字节相同不应报差异")
        assertTrue(plan.manual.isEmpty())
    }

    @Test
    fun `同键不同值 默认不删 转人工裁决（用户可能只改了取值）`() {
        // 关键回归：服主完全可能只把某个已有字段的值改掉。结构上看不出「插件旧版本」
        // 与「服主手改」的区别，因此**不得**泛化成自动移除。
        val plan = CeIdOwnership.plan(
            files = listOf(
                CeOwnershipFile(
                    "configuration/furniture/owner.yml",
                    "furniture:\n  create:thing:\n    settings:\n      hit_times: 1\n",
                    managed = true,
                ),
                CeOwnershipFile(
                    "configuration/furniture/stale.yml",
                    "furniture:\n  create:thing:\n    settings:\n      hit_times: 5\n",
                    managed = true,
                ),
            ),
            jarOwners = mapOf(CeDeclKey("furniture", "create:thing") to setOf("configuration/furniture/owner.yml")),
        )

        assertTrue(plan.fixes.isEmpty(), "同键不同值不得自动删除")
        val manual = plan.manual.single()
        assertEquals("configuration/furniture/stale.yml", manual.rel)
        assertTrue(manual.reason.contains("同键不同值"), manual.reason)
        assertTrue(manual.reason.contains("hit_times"), "原因必须点名差异字段：${manual.reason}")
    }

    @Test
    fun `白名单命中的座椅旧值 0_98 才可移除`() {
        fun seatBlock(scale: String) = "furniture:\n  create:white_seat:\n    variants:\n" +
            "      ground:\n        hitboxes:\n          - type: shulker\n            scale: $scale\n"
        val plan = CeIdOwnership.plan(
            files = listOf(
                CeOwnershipFile("configuration/furniture/owner.yml", seatBlock("1.0"), managed = true),
                CeOwnershipFile("configuration/furniture/stale.yml", seatBlock("0.98"), managed = true),
            ),
            jarOwners = mapOf(CeDeclKey("furniture", "create:white_seat") to setOf("configuration/furniture/owner.yml")),
        )

        val fix = plan.fixes.single()
        assertEquals(listOf(CeDeclKey("furniture", "create:white_seat")), fix.removed)
        val diff = assertNotNull(fix.differences[CeDeclKey("furniture", "create:white_seat")])
        assertTrue(
            diff.any { it.contains("0.98") && it.contains("1.0") },
            "旧值 0.98 与新值 1.0 都必须出现在报告里，否则服主无从核对：$diff",
        )
    }

    @Test
    fun `白名单 id 但旧值不是 0_98 时不删`() {
        fun seatBlock(scale: String) = "furniture:\n  create:white_seat:\n    variants:\n" +
            "      ground:\n        hitboxes:\n          - type: shulker\n            scale: $scale\n"
        val plan = CeIdOwnership.plan(
            files = listOf(
                CeOwnershipFile("configuration/furniture/owner.yml", seatBlock("1.0"), managed = true),
                // 服主自己把 scale 改成了 0.5：不是那个已证实的旧值 → 不许删
                CeOwnershipFile("configuration/furniture/stale.yml", seatBlock("0.5"), managed = true),
            ),
            jarOwners = mapOf(CeDeclKey("furniture", "create:white_seat") to setOf("configuration/furniture/owner.yml")),
        )

        assertTrue(plan.fixes.isEmpty(), "只有 0.98 → 1.0 那条已证实的差异才放行")
        assertTrue(plan.manual.single().reason.contains("同键不同值"), plan.manual.toString())
    }

    @Test
    fun `白名单 id 但还改了别的字段时不删`() {
        val owner = "furniture:\n  create:white_seat:\n    variants:\n      ground:\n" +
            "        hitboxes:\n          - type: shulker\n            scale: 1.0\n"
        // scale 是 0.98，但额外把 peek 也改了 → 不满足「除白名单字段外完全一致」
        val loser = "furniture:\n  create:white_seat:\n    variants:\n      ground:\n" +
            "        hitboxes:\n          - type: shulker\n            scale: 0.98\n            peek: 50\n"
        val plan = CeIdOwnership.plan(
            files = listOf(
                CeOwnershipFile("configuration/furniture/owner.yml", owner, managed = true),
                CeOwnershipFile("configuration/furniture/stale.yml", loser, managed = true),
            ),
            jarOwners = mapOf(CeDeclKey("furniture", "create:white_seat") to setOf("configuration/furniture/owner.yml")),
        )

        assertTrue(plan.fixes.isEmpty(), "白名单只放行单一字段差异，多改一处就必须转人工")
        assertTrue(plan.manual.isNotEmpty())
    }

    @Test
    fun `旧定义多出 owner 没有的字段 不擅自丢 转为待裁决`() {
        val plan = CeIdOwnership.plan(
            files = listOf(
                CeOwnershipFile(
                    "configuration/furniture/owner.yml",
                    "furniture:\n  create:a:\n    settings:\n      item: create:a\n",
                    managed = true,
                ),
                CeOwnershipFile(
                    "configuration/furniture/stale.yml",
                    "furniture:\n  create:a:\n    settings:\n      item: create:a\n" +
                        "      custom_note: 服主自己加的字段\n",
                    managed = true,
                ),
            ),
            jarOwners = mapOf(CeDeclKey("furniture", "create:a") to setOf("configuration/furniture/owner.yml")),
        )

        assertTrue(plan.fixes.isEmpty(), "含服主自定义字段的旧定义不得自动删除")
        val manual = plan.manual.single()
        assertEquals("configuration/furniture/stale.yml", manual.rel)
        assertTrue(manual.reason.contains("custom_note"), "原因必须点名多出来的字段：${manual.reason}")
    }

    @Test
    fun `非受管文件里的重复 绝不修改 只上报`() {
        val plan = CeIdOwnership.plan(
            files = listOf(
                CeOwnershipFile("configuration/furniture/owner.yml", "furniture:\n  create:a:\n    x: 1\n", managed = true),
                CeOwnershipFile("configuration/furniture/my_own.yml", "furniture:\n  create:a:\n    x: 1\n", managed = false),
            ),
            jarOwners = mapOf(CeDeclKey("furniture", "create:a") to setOf("configuration/furniture/owner.yml")),
        )

        assertTrue(plan.fixes.isEmpty())
        assertTrue(plan.manual.single().reason.contains("非受管"))
    }

    @Test
    fun `owner 当前内容未声明该 id 时保留重复侧`() {
        val plan = CeIdOwnership.plan(
            files = listOf(
                // owner 这份被服主改掉了，已经没有 create:a
                CeOwnershipFile("configuration/furniture/owner.yml", "furniture:\n  create:other:\n    x: 1\n", managed = true),
                CeOwnershipFile("configuration/furniture/stale.yml", "furniture:\n  create:a:\n    x: 1\n", managed = true),
                CeOwnershipFile("configuration/furniture/stale2.yml", "furniture:\n  create:a:\n    x: 1\n", managed = true),
            ),
            jarOwners = mapOf(CeDeclKey("furniture", "create:a") to setOf("configuration/furniture/owner.yml")),
        )

        assertTrue(plan.fixes.isEmpty(), "删掉重复侧会让 id 彻底消失，必须保留")
        assertTrue(plan.problems.any { it.contains("owner") }, "必须上报 owner 未声明：${plan.problems}")
    }

    @Test
    fun `jar 内自身重复时只上报 不猜该删哪份`() {
        val plan = CeIdOwnership.plan(
            files = listOf(
                CeOwnershipFile("configuration/furniture/a.yml", "furniture:\n  create:a:\n    x: 1\n", managed = true),
                CeOwnershipFile("configuration/furniture/b.yml", "furniture:\n  create:a:\n    x: 1\n", managed = true),
            ),
            jarOwners = mapOf(
                CeDeclKey("furniture", "create:a") to
                    setOf("configuration/furniture/a.yml", "configuration/furniture/b.yml"),
            ),
        )

        assertTrue(plan.fixes.isEmpty())
        assertTrue(plan.problems.any { it.contains("jar 内自身重复") }, plan.problems.toString())
    }

    @Test
    fun `jar 已不再声明该 id 时只上报`() {
        val plan = CeIdOwnership.plan(
            files = listOf(
                CeOwnershipFile("configuration/furniture/a.yml", "furniture:\n  create:gone:\n    x: 1\n", managed = true),
                CeOwnershipFile("configuration/furniture/b.yml", "furniture:\n  create:gone:\n    x: 1\n", managed = true),
            ),
            jarOwners = emptyMap(),
        )

        assertTrue(plan.fixes.isEmpty())
        assertTrue(plan.problems.any { it.contains("jar 内已无任何文件声明") }, plan.problems.toString())
    }

    @Test
    fun `同一文件的多个重复合并成一条动作`() {
        val plan = CeIdOwnership.plan(
            files = listOf(
                CeOwnershipFile("configuration/furniture/owner.yml", "furniture:\n  create:a:\n    x: 1\n  create:b:\n    x: 2\n", managed = true),
                CeOwnershipFile("configuration/furniture/stale.yml", "furniture:\n  create:a:\n    x: 1\n  create:b:\n    x: 2\n", managed = true),
            ),
            jarOwners = mapOf(
                CeDeclKey("furniture", "create:a") to setOf("configuration/furniture/owner.yml"),
                CeDeclKey("furniture", "create:b") to setOf("configuration/furniture/owner.yml"),
            ),
        )

        val fix = plan.fixes.single()
        assertEquals(
            listOf(CeDeclKey("furniture", "create:a"), CeDeclKey("furniture", "create:b")),
            fix.removed,
            "同文件多条重复必须合并：一次备份、一次写入",
        )
    }
}
