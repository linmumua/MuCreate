package com.linmumua.mucreate.gear

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 工厂仪表（CE 家具 `create:factory_gauge`）指针模型的契约测试。
 *
 * ## 为什么要有这一组
 *
 * 这台仪表的驱动**还没接**（见下），所以世界里的表现是"外壳照常渲染、指针不动" ——
 * 和"接好了但 clip 名写错"在肉眼上**完全一样**，都不报错、不打日志。
 * 因此模型的档位 clip 名、骨骼名、角度必须在这里与 Kotlin 侧的 [GaugeDial] 钉死，
 * 等驱动接上时不会因为"模型早就漂了"而白查一轮。
 *
 * ## 与 [GaugeModelContractTest] 的分工
 *
 * 那一组管速度表 / 应力表（竖直、双面指针 `needle_pos` + `needle_neg`、带 `spin` 轴）。
 * 工厂仪表是**平放**的一块 6×6 面板，只有朝上的一面有刻度，所以：
 * - 只有一根指针 `needle_pos`，**没有** `needle_neg`；
 * - **没有** `spin` / `spin_x` / `spin_z`（它自己不是传动件，没有轴穿过去）。
 *
 * ## 驱动的归属
 *
 * 工厂仪表的指针读数是"工厂面板网络的产出率"，本插件目前既不参与工厂网络、
 * 也没有任何东西给这台家具下发转速 —— 它既不是 [GaugeDial.read] 覆盖的
 * `SPEEDOMETER` / `STRESSOMETER`，也不该被 `TrackerRegistry` 当成传动锚点。
 * 所以现在只做**模型 + 骨骼 + 档位 clip**（档位编号与 `GaugeDial.clipOf` 完全一致），
 * 驱动留给后续接产出率的那一环。
 *
 * @author linmumua
 */
class FactoryGaugeModelContractTest {

    private companion object {
        const val MODEL = "create_factory_gauge"

        /** 指针骨骼名（Kotlin 侧按 `name.startsWith("needle")` 选骨骼，族内约定见 tools/gen_kinetic_parts.py）。 */
        const val NEEDLE_BONE = "needle_pos"

        /** 档位 clip 的时长：与速度表/应力表同口径，`applyGaugeNow` 用 HOLD_ON_LAST 播。 */
        const val CLIP_LENGTH = 0.25
    }

    private fun modelsDir(): File =
        listOf(File("../models"), File("models")).first { it.isDirectory }

    private fun model(): JsonObject =
        JsonParser.parseString(
            File(modelsDir(), "$MODEL.bbmodel").readText(Charsets.UTF_8),
        ).asJsonObject

    private fun animations(): Map<String, JsonObject> =
        model().getAsJsonArray("animations").map { it.asJsonObject }
            .associateBy { it["name"].asString }

    private fun boneNames(): Set<String> =
        model().getAsJsonArray("groups").map { it.asJsonObject["name"].asString }.toSet()

    /** clip 里每根骨骼的 rotation 关键帧 (time, x, y, z)。 */
    private fun rotationKeys(clip: JsonObject): Map<String, List<DoubleArray>> =
        clip.getAsJsonObject("animators").entrySet().associate { e ->
            val a = e.value.asJsonObject
            a["name"].asString to a.getAsJsonArray("keyframes").map { it.asJsonObject }
                .filter { it["channel"].asString == "rotation" }
                .map { k ->
                    val p = k.getAsJsonArray("data_points")[0].asJsonObject
                    fun c(n: String) = p[n].asString.trim().ifEmpty { "0" }.toDouble()
                    doubleArrayOf(k["time"].asDouble, c("x"), c("y"), c("z"))
                }
                .sortedBy { it[0] }
        }

    /**
     * 19 个档位 clip 必须齐全，且绕 **Y** 轴的角度与 [GaugeDial.angleOf] 逐档一致。
     *
     * 为什么角度也要验：工厂仪表是平盘，指针绕 Y 转（速度表那两只是绕各自面法线 Z 转）。
     * 轴写错时指针会绕着自己翻跟头而不是扫过刻度盘 —— 只有实机能看出来。
     *
     * 改坏点：把 `tools/gen_factory_gauge.py` 的 `kf(...)` 里 Y 与 Z 的位置对调
     * （改成 `kf(..., 0.0, 0.0, angle)`），本用例立刻变红。
     */
    @Test
    fun `十九个档位 clip 齐全且指针绕 Y 轴转到与 GaugeDial 一致的角度`() {
        val anims = animations()
        for (k in 0 until GaugeDial.LEVELS) {
            val name = GaugeDial.clipOf(k)
            val clip = anims[name] ?: error("$MODEL 缺少指针 clip $name（实际 ${anims.keys}）")
            val keys = rotationKeys(clip)
            assertEquals(setOf(NEEDLE_BONE), keys.keys, "$name 只该给指针骨骼打关键帧")
            val frames = keys.getValue(NEEDLE_BONE)
            assertTrue(frames.isNotEmpty(), "$name 没有 rotation 关键帧")
            for (f in frames) {
                assertEquals(0.0, f[1], 1e-9, "$name 的 X 必须为 0（指针只该平扫，不该翻面）")
                assertEquals(GaugeDial.angleOf(k), f[2], 1e-9, "$name 的 Y 角度必须等于 GaugeDial.angleOf($k)")
                assertEquals(0.0, f[3], 1e-9, "$name 的 Z 必须为 0")
            }
            // hold + 0.25s：与速度表/应力表同构，切档用 HOLD_ON_LAST 播完停在末帧
            assertEquals("hold", clip["loop"].asString, "$name 必须用 hold（切档靠 HOLD_ON_LAST）")
            assertEquals(CLIP_LENGTH, clip["length"].asDouble, 1e-9, "$name 时长")
        }
        assertEquals(GaugeDial.LEVELS, anims.size, "$MODEL 只该有 ${GaugeDial.LEVELS} 条指针 clip")
    }

    /**
     * 骨骼名必须与"驱动侧怎么找指针"一致：`needle_pos` 在，且**没有**多出来的 needle_neg / spin。
     *
     * 多一根空骨骼不会报错，只会让"档位 clip 到底作用在哪根骨骼上"变得无法判断；
     * 少一根则 `animate()` 直接返回 false（指针永远停在零位）。
     */
    @Test
    fun `骨骼只有根与单根指针`() {
        val bones = boneNames()
        assertTrue(NEEDLE_BONE in bones, "$MODEL 缺少指针骨骼 $NEEDLE_BONE（实际 $bones）")
        assertTrue("${MODEL}_root" in bones, "$MODEL 缺少根骨骼 ${MODEL}_root（实际 $bones）")
        assertTrue("needle_neg" !in bones, "工厂仪表是单面平盘，不该有 needle_neg（实际 $bones）")
        assertTrue("${MODEL}_spin" !in bones, "工厂仪表不是传动件，不该有 ${MODEL}_spin（实际 $bones）")
        assertEquals(setOf("${MODEL}_root", NEEDLE_BONE), bones, "$MODEL 多出了未预期的骨骼")
    }
}
