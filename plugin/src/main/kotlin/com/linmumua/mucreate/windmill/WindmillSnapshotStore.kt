package com.linmumua.mucreate.windmill

import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 风车快照的**持久化**（`plugins/MuCreate/windmill-snapshots.yml`）。
 *
 * ## 写盘时机是正确性的一部分
 *
 * 装配事务在动世界之前必须有一个**已经落盘**的快照（见 [WindmillSnapshot] 的类注释）。
 * 所以本类对外有两个入口：
 *
 * - [saveNow]：同步写盘。**装配/拆卸事务开始前调用**，保证崩服后可人工/自动恢复；
 * - [requestSave]：1 秒去抖的异步写。用于相位、代数这类"丢了不影响方块"的更新。
 *
 * 为什么不全用同步：装配不是每 tick 发生的事，同步可以；而相位每 tick 都变，
 * 同步写盘会直接卡死区域线程。所以相位只在**拆卸/停用**时随事务同步落盘。
 *
 * ## 格式
 *
 * ```yaml
 * windmills:
 *   "world|1,2,3":
 *     axis: X
 *     generation: 3
 *     sails: 21
 *     phase: 128.4
 *     assembled: true
 *     cells:
 *       - "2,64,0,CARRIER,white_sail,up,-"
 * ```
 *
 * 用 YAML 而不是自定义格式，是因为运维需要能手工看一眼、必要时手工删一条坏记录；
 * 解析走 SnakeYAML（项目统一口径）。
 *
 * ## 线程
 *
 * [load] 必须在插件启用线程上；[get] / [put] / [remove] 可在任意线程（并发 map）；
 * [saveNow] 会阻塞 IO，区域线程上不要直接调 —— 装配事务先派一次异步前置落盘再动世界
 * （见 [WindmillFeature] 的装配事务）。
 *
 * @author linmumua
 */
object WindmillSnapshotStore {

    private const val FILE_NAME = "windmill-snapshots.yml"

    private val snapshots = ConcurrentHashMap<String, WindmillSnapshot>()

    @Volatile
    private var plugin: Plugin? = null

    @Volatile
    private var file: File? = null

    private val dirty = AtomicBoolean(false)

    /** 快照（任意线程可调）。 */
    fun get(key: String): WindmillSnapshot? = snapshots[key]

    /** 该轴承是否有**装配态**快照（= 结构权威从世界转移到快照）。 */
    fun isAuthoritative(world: String, x: Int, y: Int, z: Int): Boolean =
        snapshots["$world|$x|$y|$z"]?.assembled == true

    /** 写入内存并请求异步落盘。 */
    fun put(snapshot: WindmillSnapshot) {
        snapshots[snapshot.key] = snapshot
        requestSave()
    }

    /** 移除一条（拆卸完成 / 轴承被拆且已恢复）。 */
    fun remove(world: String, x: Int, y: Int, z: Int) {
        if (snapshots.remove("$world|$x|$y|$z") != null) requestSave()
    }

    /** 世界卸载时丢弃该世界的内存记录（磁盘保留）。 */
    fun forgetWorld(world: String) {
        val prefix = "$world|"
        val removed = snapshots.keys.filter { it.startsWith(prefix) }
        removed.forEach { snapshots.remove(it) }
    }

    /** 全部快照（诊断用）。 */
    fun all(): List<WindmillSnapshot> = snapshots.values.sortedBy { it.key }

    fun clear() {
        snapshots.clear()
        plugin = null
        file = null
    }

    // ------------------------------------------------------------------ 读写盘

    fun load(plugin: Plugin) {
        this.plugin = plugin
        val f = File(plugin.dataFolder, FILE_NAME)
        file = f
        if (!f.isFile) return
        runCatching {
            @Suppress("UNCHECKED_CAST")
            val root = f.reader(Charsets.UTF_8).use { Yaml().load<Any?>(it) } as? Map<*, *> ?: return
            val windmills = root["windmills"] as? Map<*, *> ?: return
            for ((rawKey, rawValue) in windmills) {
                val key = rawKey?.toString() ?: continue
                val parts = key.split('|')
                if (parts.size != 2) continue
                val world = parts[0]
                // 三个分量都必须能解析成整数：任何一个是垃圾就整条跳过（不"跳过坏分量硬凑"）
                val coords = parts[1].split(',').map { it.toIntOrNull() }
                if (coords.size != 3) continue
                val cx = coords[0] ?: continue
                val cy = coords[1] ?: continue
                val cz = coords[2] ?: continue
                @Suppress("UNCHECKED_CAST")
                val node = rawValue as? Map<*, *> ?: continue
                val snap = WindmillSnapshot.decode(world, cx, cy, cz, node) ?: continue
                snapshots[snap.key] = snap
            }
        }.onFailure { plugin.logger.warning("[windmill] 读取 $FILE_NAME 失败: ${it.message}") }
        if (snapshots.isNotEmpty()) {
            plugin.logger.info("[windmill] 已载入 ${snapshots.size} 台风车的装配快照（装配态结构以快照为权威）")
        }
    }

    /** 1 秒去抖的异步落盘（口径同 `LogisticsStore.markDirty`）。 */
    fun requestSave() {
        if (!dirty.compareAndSet(false, true)) return
        val p = plugin ?: return
        runCatching { Bukkit.getAsyncScheduler().runDelayed(p, { saveNow() }, 1, TimeUnit.SECONDS) }
            .onFailure { saveNow() }
    }

    /** 同步落盘。装配/拆卸事务在**动世界之前**调用它。 */
    @Synchronized
    fun saveNow() {
        dirty.set(false)
        val f = file ?: return
        val root = linkedMapOf<String, Any>(
            "windmills" to snapshots.entries
                .sortedBy { it.key }
                .associate { (k, v) -> k to v.encode() },
        )
        runCatching {
            f.parentFile?.mkdirs()
            val opts = DumperOptions().apply { defaultFlowStyle = DumperOptions.FlowStyle.BLOCK }
            f.writer(Charsets.UTF_8).use { Yaml(opts).dump(root, it) }
        }.onFailure { plugin?.logger?.warning("[windmill] 保存 $FILE_NAME 失败: ${it.message}") }
    }
}
