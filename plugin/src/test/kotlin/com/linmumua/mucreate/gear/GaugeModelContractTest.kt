package com.linmumua.mucreate.gear

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 表盘模型契约：Kotlin 播放的 clip 名、指针骨骼名必须真的存在于 models/create_<g>.bbmodel。
 *
 * 为什么要读模型文件：clip 名不一致时 模型 的 animate 只会静默返回 false，
 * 指针永远停在 0 档，单看 Kotlin 的单测发现不了（上一轮就是 needle_gNN / needle_N 两套命名错开）。
 *
 * 只做字符串级检查（`"name": "<x>"` 是否出现），不引入 JSON 依赖。
 *
 * @author linmumua
 */
class GaugeModelContractTest {

    private fun model(gauge: String): String {
        // 测试工作目录是 plugin/，模型在仓库根的 models/ 下
        val file = listOf(File("../models/create_$gauge.bbmodel"), File("models/create_$gauge.bbmodel"))
            .firstOrNull { it.isFile }
        assertTrue(file != null, "找不到 models/create_$gauge.bbmodel")
        return file.readText(Charsets.UTF_8)
    }

    private fun hasName(text: String, name: String): Boolean =
        Regex("\"name\"\\s*:\\s*\"${Regex.escape(name)}\"").containsMatchIn(text)

    @Test
    fun `两种表的模型含全部指针clip与轴clip`() {
        for (g in listOf("speedometer", "stressometer")) {
            val text = model(g)
            for (k in 0 until GaugeDial.LEVELS) {
                val clip = GaugeDial.clipOf(k)
                assertTrue(hasName(text, clip), "create_$g 缺少指针 clip $clip")
            }
            for (clip in listOf("spin", "spin_x", "spin_z")) {
                assertTrue(hasName(text, clip), "create_$g 缺少轴 clip $clip")
            }
        }
    }

    @Test
    fun `两种表的模型骨骼名与契约一致`() {
        for (g in listOf("speedometer", "stressometer")) {
            val text = model(g)
            for (bone in listOf("create_${g}_root", "create_${g}_spin", "create_${g}_dial", "needle_pos", "needle_neg")) {
                assertTrue(hasName(text, bone), "create_$g 缺少骨骼 $bone")
            }
        }
    }
}
