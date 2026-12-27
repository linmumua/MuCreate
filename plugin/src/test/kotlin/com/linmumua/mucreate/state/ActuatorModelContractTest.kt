package com.linmumua.mucreate.state

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 动件模型契约：Kotlin 算出来的档位名、骨骼名必须真的存在于对应的 bbmodel。
 *
 * ## 为什么必须读模型文件而不是只测 Kotlin
 *
 * 模型 的 `Tracker.animate(name)` 在 clip 名不存在时**只返回 false，不抛异常**，
 * 骨骼名不存在时同理。所以"档位算对了、但模型里没有 `rope_7`"这种错在实机里的表现是
 * "滑轮完全不动"，与"插件根本没接线"没法区分 —— 只能靠这条数据层契约拦。
 * 同一类坑在表盘上踩过一次（`needle_gNN` / `needle_N` 两套命名错开，见 `GaugeModelContractTest`）。
 *
 * ## 钉住的四件事
 *
 * 1. **骨骼在**：滑轮 `create_<id>_rope`、活塞 `create_<id>_rod`；
 * 2. **clip 齐**：`rope_0..14` / `rod_0..8`，数量与 [RopeDial.LEVELS] / [RodDial.LEVELS] 一致；
 * 3. **档位位移对**：`rope_k` 的 y = -k（向下收放），`rod_k` 的 y = 1.5k（沿轴伸出）；
 * 4. **不干扰自转**：`rope_*` / `rod_*` 里只有动件骨骼，**没有** `_root` / `_spin` 的 animator
 *    —— 否则会和 `spin` / `drive` 抢同一根骨骼，把自转或朝向顶掉。
 *
 * 另外钉住层级：绳骨骼必须是 `_root` 的**兄弟**（横放滑轮时绳子仍朝世界下方垂），
 * 杆骨骼必须是 `_root` 的**子级**（随朝向沿轴伸出）。
 *
 * @author linmumua
 */
class ActuatorModelContractTest {

    private companion object {
        /** 模型在仓库根的 models/ 下，测试工作目录是 plugin/。 */
        fun modelFile(id: String): File =
            listOf(File("../models/create_$id.bbmodel"), File("models/create_$id.bbmodel"))
                .firstOrNull { it.isFile }
                ?: error("找不到 models/create_$id.bbmodel")

        /** 一根骨骼（bbmodel 的 groups 项）。 */
        fun groups(doc: JsonObject): List<JsonObject> =
            doc.getAsJsonArray("groups")?.map { it.asJsonObject }.orEmpty()

        fun groupNamed(doc: JsonObject, name: String): JsonObject? =
            groups(doc).firstOrNull { it["name"].asString == name }

        fun animations(doc: JsonObject): Map<String, JsonObject> =
            doc.getAsJsonArray("animations")?.map { it.asJsonObject }
                ?.associateBy { it["name"].asString }.orEmpty()

        /** clip 里所有 animator 的骨骼名。 */
        fun animatorBones(clip: JsonObject): Set<String> =
            clip.getAsJsonObject("animators")?.entrySet().orEmpty()
                .map { it.value.asJsonObject["name"].asString }.toSet()

        /** clip 里某骨骼的 position 关键帧 y（单帧 clip，取第一帧）。 */
        fun positionY(clip: JsonObject, bone: String): Double? {
            val animator = clip.getAsJsonObject("animators")?.entrySet().orEmpty()
                .map { it.value.asJsonObject }
                .firstOrNull { it["name"].asString == bone } ?: return null
            val kf = animator.getAsJsonArray("keyframes").map { it.asJsonObject }
                .firstOrNull { it["channel"].asString == "position" } ?: return null
            return kf.getAsJsonArray("data_points")[0].asJsonObject["y"].asString.toDouble()
        }

        /** `_root` 的直接子骨骼 uuid 集合。 */
        fun rootChildren(doc: JsonObject, rootName: String): Set<String> {
            val root = groupNamed(doc, rootName) ?: return emptySet()
            return root.getAsJsonArray("children").map { it.asString }.toSet()
        }
    }

    /**
     * 三个滑轮：骨骼 + 全部档位 + 位移方向。
     *
     * **改坏哪一行会变红**：
     * - `tools/gen_kinetic_parts.py` 的 `ACTUATORS[cid]["levels"] / ["step"]` 与
     *   [RopeDial.LEVELS] 不一致；
     * - 或者 `build_actuator` 里 `position` 关键帧的 `y` 忘了乘 `step`（绳会朝上长）。
     */
    @Test
    fun `三个滑轮模型含绳索骨骼与全部收放档位`() {
        for (id in listOf("rope_pulley", "hose_pulley", "elevator_pulley")) {
            val model = "create_$id"
            val doc = JsonParser.parseString(modelFile(id).readText(Charsets.UTF_8)).asJsonObject
            val bone = "${model}_rope"
            assertTrue(groupNamed(doc, bone) != null, "$model 缺少动件骨骼 $bone")

            val anims = animations(doc)
            for (k in 0 until RopeDial.LEVELS) {
                val clipName = RopeDial.clipOf(k)
                val clip = anims[clipName]
                assertTrue(clip != null, "$model 缺少收放 clip $clipName")
                assertEquals(
                    setOf(bone), animatorBones(clip),
                    "$model/$clipName 只应作用于 $bone（不能碰 root / spin）",
                )
                val y = positionY(clip, bone)
                assertTrue(y != null, "$model/$clipName 缺少 position 关键帧")
                // 每档向下 1 个单位（step = -1.0）
                assertEquals(-1.0 * k, y, 1e-6, "$model/$clipName 的位移量不对")
            }
        }
    }

    /**
     * 两个活塞：骨骼 + 全部伸缩档位 + 位移方向。
     *
     * **改坏哪一行会变红**：`ACTUATORS[cid]["step"]`（1.5）与 [RodDial] 不一致，
     * 或 `build_actuator` 把活塞杆挂到了 `_root` 之外（杆就不随朝向伸出）。
     */
    @Test
    fun `两个活塞模型含活塞杆骨骼与全部伸缩档位`() {
        for (id in listOf("mechanical_piston", "sticky_mechanical_piston")) {
            val model = "create_$id"
            val doc = JsonParser.parseString(modelFile(id).readText(Charsets.UTF_8)).asJsonObject
            val bone = "${model}_rod"
            assertTrue(groupNamed(doc, bone) != null, "$model 缺少动件骨骼 $bone")

            val anims = animations(doc)
            for (k in 0 until RodDial.LEVELS) {
                val clipName = RodDial.clipOf(k)
                val clip = anims[clipName]
                assertTrue(clip != null, "$model 缺少伸缩 clip $clipName")
                assertEquals(
                    setOf(bone), animatorBones(clip),
                    "$model/$clipName 只应作用于 $bone（不能碰 root / spin）",
                )
                val y = positionY(clip, bone)
                assertTrue(y != null, "$model/$clipName 缺少 position 关键帧")
                // 每档沿轴 +1.5 个单位（step = 1.5）
                assertEquals(1.5 * k, y, 1e-6, "$model/$clipName 的位移量不对")
            }
        }
    }

    /**
     * 层级：绳骨骼是 `_root` 的兄弟，杆骨骼是 `_root` 的子级。
     *
     * **改坏哪一行会变红**：`ACTUATORS[...]["under_root"]` 被改反 ——
     * 绳子挂进 `_root` 后，横放滑轮时绳会被 root 的 ±90° 朝向旋转甩到侧面；
     * 杆不挂进 `_root` 时，活塞换了朝向杆仍朝原来的方向伸。
     */
    @Test
    fun `绳骨骼不随轴向旋转而活塞杆随轴向旋转`() {
        for (id in listOf("rope_pulley", "hose_pulley", "elevator_pulley")) {
            val model = "create_$id"
            val doc = JsonParser.parseString(modelFile(id).readText(Charsets.UTF_8)).asJsonObject
            // 绳骨骼必须是顶层：不在 root 的 children 里，但在 outliner 顶层出现
            val ropeUuid = groupNamed(doc, "${model}_rope")!!["uuid"].asString
            assertTrue(
                ropeUuid !in rootChildren(doc, "${model}_root"),
                "$model 的绳骨骼被挂进了 _root：横放时绳会被朝向旋转甩到侧面",
            )
            val topLevel = doc.getAsJsonArray("outliner").map { it.asJsonObject["uuid"].asString }
            assertTrue(ropeUuid in topLevel, "$model 的绳骨骼不在 outliner 顶层")
        }
        for (id in listOf("mechanical_piston", "sticky_mechanical_piston")) {
            val model = "create_$id"
            val doc = JsonParser.parseString(modelFile(id).readText(Charsets.UTF_8)).asJsonObject
            val rodUuid = groupNamed(doc, "${model}_rod")!!["uuid"].asString
            assertTrue(
                rodUuid in rootChildren(doc, "${model}_root"),
                "$model 的活塞杆骨骼必须挂在 _root 下，否则不随朝向沿轴伸出",
            )
        }
    }

    /**
     * 动件 clip 不能含 `_root` / `_spin` 的 animator。
     *
     * **改坏哪一行会变红**：`build_actuator` 往 `animators` 里多塞了一个 root/spin ——
     * 那会让 `rope_k` 与 `spin` / `drive` 同时驱动同一根骨骼，
     * 模型 按优先级取一条，自转或朝向会被随机顶掉。
     */
    @Test
    fun `动件 clip 不碰根骨骼与自转骨骼`() {
        val cases = listOf(
            "rope_pulley" to "rope", "hose_pulley" to "rope", "elevator_pulley" to "rope",
            "mechanical_piston" to "rod", "sticky_mechanical_piston" to "rod",
        )
        var checked = 0
        for ((id, boneKey) in cases) {
            val model = "create_$id"
            val doc = JsonParser.parseString(modelFile(id).readText(Charsets.UTF_8)).asJsonObject
            for (clip in animations(doc).values.filter { it["name"].asString.startsWith("$boneKey") }) {
                for (b in animatorBones(clip)) {
                    assertTrue(
                        b !in setOf("${model}_root", "${model}_spin"),
                        "$model/${clip["name"].asString} 不应作用于 $b",
                    )
                    checked++
                }
            }
        }
        assertTrue(checked >= 60, "只检查到 $checked 个动件 animator，模型目录可能不对")
    }
}
