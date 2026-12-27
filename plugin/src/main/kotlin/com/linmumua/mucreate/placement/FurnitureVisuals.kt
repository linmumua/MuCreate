package com.linmumua.mucreate.placement

import org.yaml.snakeyaml.Yaml
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 读 CE 家具配置里每个变体第一个 `item_display` 元素的 position / translation / rotation，
 * 让放置预览与 CE 放出来的外壳逐项一致（CE 的元素姿态只存在于配置里，运行期 API 不稳定）。
 * 整体转动的部件家具里没有 item_display（转动部分由 模型 显示），预览改用
 * [rotorElement] 给出的姿态显示手持物品模型，见 [element]。
 *
 * 数据源：`plugins/CraftEngine/resources/create/configuration/furniture/` 下全部 yml
 * （本插件启动时释放的同一份）。按需加载一次并缓存；`/ce reload` 后改动需重启本插件才生效。
 *
 * @author linmumua
 */
object FurnitureVisuals {

    /** 一个变体的展示元素（CE 默认值：position / translation / rotation 都是 0）。 */
    data class Element(
        val px: Double, val py: Double, val pz: Double,
        val tx: Float, val ty: Float, val tz: Float,
        val rx: Float, val ry: Float, val rz: Float,
    )

    /** `<id 不含命名空间>|<variant>` → 元素；变体没有元素时不入表。 */
    private val cache = ConcurrentHashMap<String, Element>()

    @Volatile
    private var loadedFrom: File? = null

    /**
     * 取预览要用的元素姿态。
     *
     * 先读 CE 家具配置里的 item_display；没有时（整体转动的部件为避免与 模型 重影，
     * 家具里**不放** item_display，只留碰撞箱）退回 [rotorElement]：用手持物品本身的模型，
     * 按它被去掉之前那份 CE 姿态摆。两边都查不到才返回 null（调用方退回旧预览口径）。
     */
    fun element(dataRoot: File, ceId: String, variant: String): Element? {
        ensureLoaded(dataRoot)
        return cache["$ceId|$variant"] ?: rotorElement(ceId, variant)
    }

    /**
     * 整体转动部件的预览姿态（家具里没有 item_display，预览用手持物品模型代替）。
     *
     * 姿态就是去掉 item_display 之前 CE 实际用的那份，锚点口径与 gen_ce_config.py 的
     * ANCHOR_OFFSETS 一致：
     *   ground  原点在格底面 → translation 0,0.5,0
     *   wall    原点在墙面、局部 +Z 指向格内 → position 0,0,0.5
     *   ceiling 原点在格顶面 → position 0,-0.5,0
     * 旋转按物品模型的原生朝向：
     *   原生轴 Y（齿轮 / 传动杆 / 轮子 / 转盘 / 龙门轴）：wall 绕 X 转 90° 把轴放倒成墙面法线；
     *   手摇曲柄（物品模型对接端朝 +Z）：ground X+90 朝下、wall Y180 朝回墙面、ceiling X-90 朝上。
     */
    fun rotorElement(ceId: String, variant: String): Element? {
        val kind = ROTOR_PREVIEW[ceId] ?: return null
        val rot = (if (kind == RotorKind.CRANK) CRANK_ROTATION else AXIS_Y_ROTATION)[variant] ?: return null
        val (p, t) = ANCHOR[variant] ?: return null
        return Element(p[0], p[1], p[2], t[0], t[1], t[2], rot[0], rot[1], rot[2])
    }

    /** 物品模型的原生朝向类别（决定三个锚点各自的旋转）。 */
    enum class RotorKind { AXIS_Y, CRANK }

    /**
     * 家具里没有 item_display 的整体转动部件 → 物品模型朝向类别。
     * 新增这类部件时要同步这里，`FurnitureVisualsTest` 会拿真实家具配置逐个核对。
     */
    val ROTOR_PREVIEW: Map<String, RotorKind> = mapOf(
        "cogwheel" to RotorKind.AXIS_Y,
        "large_cogwheel" to RotorKind.AXIS_Y,
        "shaft" to RotorKind.AXIS_Y,
        "water_wheel" to RotorKind.AXIS_Y,
        "large_water_wheel" to RotorKind.AXIS_Y,
        "flywheel" to RotorKind.AXIS_Y,
        "crushing_wheel" to RotorKind.AXIS_Y,
        "turntable" to RotorKind.AXIS_Y,
        "gantry_shaft" to RotorKind.AXIS_Y,
        "hand_crank" to RotorKind.CRANK,
    )

    private val ANCHOR: Map<String, Pair<DoubleArray, FloatArray>> = mapOf(
        "ground" to (doubleArrayOf(0.0, 0.0, 0.0) to floatArrayOf(0f, 0.5f, 0f)),
        "wall" to (doubleArrayOf(0.0, 0.0, 0.5) to floatArrayOf(0f, 0f, 0f)),
        "ceiling" to (doubleArrayOf(0.0, -0.5, 0.0) to floatArrayOf(0f, 0f, 0f)),
    )
    private val AXIS_Y_ROTATION: Map<String, FloatArray> = mapOf(
        "ground" to floatArrayOf(0f, 0f, 0f),
        "wall" to floatArrayOf(90f, 0f, 0f),
        "ceiling" to floatArrayOf(0f, 0f, 0f),
    )
    private val CRANK_ROTATION: Map<String, FloatArray> = mapOf(
        "ground" to floatArrayOf(90f, 0f, 0f),
        "wall" to floatArrayOf(0f, 180f, 0f),
        "ceiling" to floatArrayOf(-90f, 0f, 0f),
    )

    /** 已加载的条目数（诊断用）。 */
    fun size(): Int = cache.size

    private fun ensureLoaded(dataRoot: File) {
        val dir = File(dataRoot, "CraftEngine/resources/create/configuration/furniture")
        if (loadedFrom == dir) return
        synchronized(this) {
            if (loadedFrom == dir) return
            cache.clear()
            dir.listFiles { f -> f.isFile && f.name.endsWith(".yml") }?.forEach { f ->
                runCatching { f.bufferedReader(Charsets.UTF_8).use { parse(it.readText()) } }
            }
            loadedFrom = dir
        }
    }

    /** 解析一个 yml 文本并写入缓存（单测直接调）。 */
    fun parse(text: String): Map<String, Element> {
        val out = HashMap<String, Element>()
        val root = runCatching { Yaml().load<Any?>(text) }.getOrNull() as? Map<*, *> ?: return out
        val furniture = root["furniture"] as? Map<*, *> ?: return out
        for ((rawId, def) in furniture) {
            val id = (rawId as? String)?.substringAfter(':') ?: continue
            val variants = (def as? Map<*, *>)?.get("variants") as? Map<*, *> ?: continue
            for ((rawVariant, v) in variants) {
                val variant = rawVariant as? String ?: continue
                val elements = (v as? Map<*, *>)?.get("elements") as? List<*> ?: continue
                val e = elements.firstOrNull { (it as? Map<*, *>)?.get("type") == "item_display" } as? Map<*, *>
                    ?: continue
                val p = vec(e["position"])
                val t = vec(e["translation"])
                val r = vec(e["rotation"])
                out["$id|$variant"] = Element(
                    p[0], p[1], p[2],
                    t[0].toFloat(), t[1].toFloat(), t[2].toFloat(),
                    r[0].toFloat(), r[1].toFloat(), r[2].toFloat(),
                )
            }
        }
        cache.putAll(out)
        return out
    }

    /** `"0,0.5,0"` / 单个数字 / 缺省 → 三元组（与 CE `getVector3f` 同口径：单个数字表示三轴同值）。 */
    private fun vec(value: Any?): DoubleArray {
        if (value == null) return doubleArrayOf(0.0, 0.0, 0.0)
        if (value is Number) return doubleArrayOf(value.toDouble(), value.toDouble(), value.toDouble())
        val parts = value.toString().split(',').map { it.trim().toDoubleOrNull() ?: 0.0 }
        return when (parts.size) {
            3 -> parts.toDoubleArray()
            1 -> doubleArrayOf(parts[0], parts[0], parts[0])
            else -> doubleArrayOf(0.0, 0.0, 0.0)
        }
    }
}
