package com.linmumua.mucreate.valuebox

import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 数值框的设定值存储：`世界|x|y|z → 值`（带符号，|v| ∈ [1, 256]）。
 *
 * 没有记录的坐标按 Create 默认 [ValueBoxMath.DEFAULT_VALUE]（16）。
 * 持久化到 `plugins/MuCreate/valuebox.yml`（SnakeYAML），变更后异步落盘，关服再强制写一次。
 *
 * @author linmumua
 */
object ValueBoxStore {

    private const val FILE_NAME = "valuebox.yml"

    private val values = ConcurrentHashMap<String, Int>()
    private val dirty = AtomicBoolean(false)
    private var file: File? = null
    private var plugin: Plugin? = null

    fun key(world: String, x: Int, y: Int, z: Int) = "$world|$x|$y|$z"

    fun get(world: String, x: Int, y: Int, z: Int): Int =
        values[key(world, x, y, z)] ?: ValueBoxMath.DEFAULT_VALUE

    /**
     * 创造马达的输出转速（RPM，**带符号**：负值 = 反转）。
     *
     * 供传动求解的 `sourceRpm` 回调使用。[set] 写进来的是**带符号**的值（面板左键确认时
     * 会写 `-254` 这类负值表示反转），这里必须原样返回，符号才能进入求解、影响旋转层与下游方向。
     *
     * 历史 bug：旧实现返回 `abs(get(...))`，把负号丢掉，于是无论面板怎么调正/反转，
     * 马达都只按正转同一方向转（“调负值方向不变”的根因）。符号由 [GearNetwork.solveDetailed]
     * 折算成 `Speed.reversed`，`Speed.rpm` 仍恒为非负。
     */
    fun rpm(world: String, x: Int, y: Int, z: Int): Double =
        get(world, x, y, z).toDouble()

    /** 写入新值；值没变返回 false（调用方据此决定是否重算 / 重发）。 */
    fun set(world: String, x: Int, y: Int, z: Int, value: Int): Boolean {
        val v = ValueBoxMath.clamp(value)
        val prev = values.put(key(world, x, y, z), v)
        if (prev == v) return false
        markDirty()
        return true
    }

    fun remove(world: String, x: Int, y: Int, z: Int) {
        if (values.remove(key(world, x, y, z)) != null) markDirty()
    }

    fun load(plugin: Plugin) {
        this.plugin = plugin
        val f = File(plugin.dataFolder, FILE_NAME).also { file = it }
        values.clear()
        if (!f.isFile) return
        runCatching {
            val raw = f.reader(Charsets.UTF_8).use { Yaml().load<Any?>(it) } as? Map<*, *> ?: return
            for ((k, v) in raw) {
                val n = (v as? Number)?.toInt() ?: continue
                values[k.toString()] = ValueBoxMath.clamp(n)
            }
        }.onFailure { plugin.logger.warning("[valuebox] 读取 $FILE_NAME 失败: ${it.message}") }
    }

    private fun markDirty() {
        if (!dirty.compareAndSet(false, true)) return
        val p = plugin ?: return
        // 文件 IO 不放在区域线程：交给异步调度器，攒 1 秒内的连续滚动一次写
        runCatching {
            Bukkit.getAsyncScheduler().runDelayed(p, { save() }, 1, TimeUnit.SECONDS)
        }.onFailure { save() }
    }

    @Synchronized
    fun save() {
        dirty.set(false)
        val f = file ?: return
        val snapshot = java.util.TreeMap(values)
        runCatching {
            f.parentFile?.mkdirs()
            val opts = DumperOptions().apply { defaultFlowStyle = DumperOptions.FlowStyle.BLOCK }
            f.writer(Charsets.UTF_8).use { Yaml(opts).dump(snapshot, it) }
        }.onFailure { plugin?.logger?.warning("[valuebox] 保存 $FILE_NAME 失败: ${it.message}") }
    }
}
