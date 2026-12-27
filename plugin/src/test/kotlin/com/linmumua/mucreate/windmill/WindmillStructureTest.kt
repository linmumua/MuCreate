package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.windmill.WindmillStructure.CellKind
import com.linmumua.mucreate.windmill.WindmillStructure.Pos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 风车结构收集算法的单测。
 *
 * ## 业务原因
 *
 * 帆数直接决定转速（`clamp(sails/8, 1, 16)`）。数错一片帆就是错的转速，
 * 而玩家看不出来"为什么我这台只有 1 RPM"。三类错误必须各自被钉住：
 *
 * 1. **数漏**：连通判定写窄了（比如只沿一个平面扩散），远处那片帆不算；
 * 2. **数多**：重复计数（多波收集时 visited 没共享），帆数虚高 ⇒ 白赚转速；
 * 3. **跨区静默截断**：`UNREADABLE` 当成墙，跨 region 的风车帆数悄悄变少。
 *    这是 Folia 下最危险的形态 —— 它不报错，只是转速偏低。
 *
 * 用注入的 `readAt` lambda，这些都不需要服务端就能测（与
 * `CrushingWheelPairing.pairsIn(wheels, emptyCheck)` 同一套路）。
 *
 * @author linmumua
 */
class WindmillStructureTest {

    /** 用字符串地图模拟世界：`#` = 墙，`S` = 帆，`.` = 空气，`B` = 轴承，`?` = 读不到。 */
    private fun world(vararg rows: String): (Pos) -> CellKind {
        val cells = HashMap<Pos, Char>()
        rows.forEachIndexed { y, row ->
            row.forEachIndexed { z, ch -> cells[Pos(0, y, z)] = ch }
        }
        return { p ->
            when (cells[p]) {
                'S' -> CellKind.SAIL
                '.' -> CellKind.PASSABLE
                '#' -> CellKind.WALL
                'B' -> CellKind.ANCHOR
                '?' -> CellKind.UNREADABLE
                // 地图之外一律当墙，避免用例不小心依赖"无限空气"
                else -> CellKind.WALL
            }
        }
    }

    @Test
    fun `数满一整片帆面`() {
        // 3×3 帆面，起点是正中
        val read = world(
            "SSS",
            "SSS",
            "SSS",
        )
        val r = WindmillStructure.collect(listOf(Pos(0, 1, 1)), HashSet(), readAt = read)
        assertEquals(9, r.sails, "3×3 帆面应数到 9 片")
        assertFalse(r.truncated)
        assertTrue(r.deferred.isEmpty())
    }

    @Test
    fun `遇到轴承锚点停下不越界`() {
        // 帆 | 轴承 | 帆：轴承是边界，右侧那片帆不属于本结构
        val read = world("SBS")
        val r = WindmillStructure.collect(listOf(Pos(0, 0, 0)), HashSet(), readAt = read)
        assertEquals(1, r.sails, "轴承是锚点边界，不能穿过去继续数")
    }

    @Test
    fun `墙挡住连通`() {
        // 帆 墙 帆：断开
        val read = world("S#S")
        val r = WindmillStructure.collect(listOf(Pos(0, 0, 0)), HashSet(), readAt = read)
        assertEquals(1, r.sails)
    }

    @Test
    fun `空气可通行但不算帆`() {
        // 帆 . 帆：靠空气连通，帆数 2（空气本身不计数）
        val read = world("S.S")
        val r = WindmillStructure.collect(listOf(Pos(0, 0, 0)), HashSet(), readAt = read)
        assertEquals(2, r.sails, "空气连通两侧帆，但空气不计入帆数")
        assertEquals(3, r.cells.size, "可通行格 = 2 帆 + 1 空气")
    }

    @Test
    fun `读不到的格子进 deferred 且不计数`() {
        val read = world("S?S")
        val r = WindmillStructure.collect(listOf(Pos(0, 0, 0)), HashSet(), readAt = read)
        assertEquals(1, r.sails, "读不到的格既不算帆也不算墙，本波只数到起点")
        assertEquals(listOf(Pos(0, 0, 1)), r.deferred, "中间那格读不到，必须交给下一波重读")
    }

    @Test
    fun `读不到的格子不进 visited 以便下一波重读`() {
        val visited = HashSet<Pos>()
        val read = world("S?")
        val target = Pos(0, 0, 1)
        val r1 = WindmillStructure.collect(listOf(Pos(0, 0, 0)), visited, readAt = read)
        assertEquals(listOf(target), r1.deferred)
        assertFalse(target in visited, "deferred 的格子必须能从下一波重新进入")

        // 第二波（模拟换到拥有该区域的线程）能读到它了。读取口径必须收敛，
        // 否则"全都是帆"会让 BFS 无限扩散到 cap。
        val r2 = WindmillStructure.collect(
            listOf(target), visited,
            readAt = { p -> if (p == target) CellKind.SAIL else CellKind.WALL },
        )
        assertEquals(1, r2.sails, "第二波应在另一个区域线程上补数到这片帆")
        assertTrue(r2.deferred.isEmpty())
    }

    @Test
    fun `多波累加且不重复计数`() {
        // 线性结构：帆 帆 ? 帆 帆（? 在第 1 波读不到）
        val read = world("SS?SS")
        val visited = HashSet<Pos>()
        val w1 = WindmillStructure.collect(listOf(Pos(0, 0, 0)), visited, readAt = read)
        assertEquals(2, w1.sails)
        assertEquals(listOf(Pos(0, 0, 2)), w1.deferred)

        // 第二波在"拥有那一格"的线程上重读：这格现在能读成帆了
        val read2: (Pos) -> CellKind = { p ->
            if (p == Pos(0, 0, 2)) CellKind.SAIL else read(p)
        }
        val w2 = WindmillStructure.collect(w1.deferred, visited, readAt = read2)
        assertEquals(3, w2.sails, "第二波数到中间 + 右侧两片")
        // 合计 = 5，且没有任何一片被数两次（visited 跨波共享）
        assertEquals(5, w1.sails + w2.sails)
    }

    @Test
    fun `超过上限时报截断`() {
        val read = world(
            "SSSSS",
            "SSSSS",
            "SSSSS",
        )
        val r = WindmillStructure.collect(listOf(Pos(0, 1, 2)), HashSet(), cap = 4, readAt = read)
        assertTrue(r.truncated, "被 cap 截断必须能被调用方看见，否则转速会偏低而无人知情")
        assertEquals(4, r.cells.size)
    }

    @Test
    fun `上限截断后未展开的格子可被下一波继续`() {
        val read = world("SSS")
        val visited = HashSet<Pos>()
        val r1 = WindmillStructure.collect(listOf(Pos(0, 0, 0)), visited, cap = 1, readAt = read)
        assertTrue(r1.truncated)
        assertTrue(r1.frontier.isNotEmpty(), "截断时必须交出前沿，否则结构会被悄悄丢掉一半")

        // 截断时前沿已从 visited 撤回，下一波直接用 frontier 续跑即可数满
        val r2 = WindmillStructure.collect(r1.frontier, visited, readAt = read)
        assertEquals(3, r1.sails + r2.sails, "两波合起来应数满 3 片帆")
    }

    @Test
    fun `帆 id 判定只认原版 tag 成员`() {
        // 16 色帆 + 帆框
        for (c in WindmillStructure.DYE_COLORS) {
            assertTrue(WindmillStructure.isSailId("create:${c}_sail"), "$c 色帆应算帆")
            assertTrue(WindmillStructure.isSailId("${c}_sail"), "无命名空间同判")
            assertTrue(WindmillStructure.isSailId("minecraft:${c}_wool"), "$c 色羊毛在原版 tag 里")
        }
        assertTrue(WindmillStructure.isSailId("create:sail_frame"), "帆框是 tag 成员")
        assertTrue(WindmillStructure.isSailId("sail_frame"))

        // 反例：不能因为 endsWith("_sail") 就把别的 id 当成帆
        assertFalse(WindmillStructure.isSailId("create:sail"), "裸 sail 不是 tag 成员")
        assertFalse(WindmillStructure.isSailId("create:windmill_bearing"))
        assertFalse(WindmillStructure.isSailId("create:shaft"))
        assertFalse(WindmillStructure.isSailId("minecraft:stone"))
        assertFalse(WindmillStructure.isSailId("create:orange_sail_frame"), "颜色+框的组合不存在")
    }
}
