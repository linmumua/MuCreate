package com.linmumua.mucreate.machine.logistics

import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 带世界名的方块坐标。 */
data class BPos(val world: String, val x: Int, val y: Int, val z: Int) {
    val chunkX: Int get() = x shr 4
    val chunkZ: Int get() = z shr 4
    val local: LPos get() = LPos(x, y, z)
    fun offset(dx: Int, dy: Int, dz: Int) = BPos(world, x + dx, y + dy, z + dz)
    fun distSq(o: BPos): Int = local.distSq(o.local)
    fun center(w: World) = Location(w, x + 0.5, y + 0.5, z + 0.5)
    fun encode() = "$world|$x|$y|$z"

    companion object {
        fun of(world: String, p: LPos) = BPos(world, p.x, p.y, p.z)
        fun decode(s: String): BPos? {
            val p = s.split('|')
            if (p.size != 4) return null
            return BPos(p[0], p[1].toIntOrNull() ?: return null, p[2].toIntOrNull() ?: return null, p[3].toIntOrNull() ?: return null)
        }
    }
}

/** 一条传送带（世界 + 直线）。 */
data class Belt(val world: String, val line: BeltLine) {
    val id: String get() = "$world|${line.start.x},${line.start.y},${line.start.z}|${line.end.x},${line.end.y},${line.end.z}"
    val cells: List<BPos> get() = line.cells.map { BPos.of(world, it) }
    val startPos: BPos get() = BPos.of(world, line.start)
    val endPos: BPos get() = BPos.of(world, line.end)
}

/** 漏斗模式：吸入（物品 → 下方容器）/ 吐出（下方容器 → 相邻传送带 / 置物台）。 */
enum class FunnelMode { PULL, PUSH }

/** 漏斗状态：模式 + 正面朝向（水平单位向量 dx,dz；由放置 yaw 决定）+ 是否黄铜（黄铜无过滤时每次 1 个）。 */
data class FunnelInfo(val mode: FunnelMode, val frontX: Int, val frontZ: Int, val brass: Boolean) {
    fun encode() = "${mode.name},$frontX,$frontZ,$brass"

    companion object {
        fun decode(s: String): FunnelInfo {
            val p = s.split(',')
            val mode = runCatching { FunnelMode.valueOf(p[0]) }.getOrDefault(FunnelMode.PULL)
            return FunnelInfo(mode, p.getOrNull(1)?.toIntOrNull() ?: 0, p.getOrNull(2)?.toIntOrNull() ?: 1, p.getOrNull(3) == "true")
        }
    }
}

/**
 * 机械臂的取放点（按选取顺序）+ 分配方法（[ArmMode]，原版「分配方法」调值框写回的值）。
 */
data class ArmTargets(
    val inputs: List<BPos>,
    val outputs: List<BPos>,
    val mode: ArmMode = ArmMode.DEFAULT,
) {
    val isEmpty: Boolean get() = inputs.isEmpty() && outputs.isEmpty()

    fun withMode(next: ArmMode) = copy(mode = next)
}

/**
 * 物流四件的登记表与持久化。
 *
 * - 结构数据（传送带 / 置物台 / 漏斗 / 溜槽 / 机械臂目标）存 `plugins/MuCreate/logistics.yml`，
 *   写入走异步调度器、1 秒去抖（口径同 `ValueBoxStore`）；
 * - 物品（置物台上的物品、机械臂手里的物品）存所在**区块 PDC**（口径同 `WorldDeployerStore`），
 *   只能在拥有该区块的区域线程读写。
 *
 * 所有表都是并发容器：全局定时器读、各区域线程写。
 *
 * @author linmumua
 */
object LogisticsStore {

    private const val FILE_NAME = "logistics.yml"

    val belts = ConcurrentHashMap<String, Belt>()
    private val beltCells = ConcurrentHashMap<BPos, String>()
    val depots: MutableSet<BPos> = ConcurrentHashMap.newKeySet()
    val funnels = ConcurrentHashMap<BPos, FunnelInfo>()
    val chutes: MutableSet<BPos> = ConcurrentHashMap.newKeySet()
    val arms = ConcurrentHashMap<BPos, ArmTargets>()

    /**
     * 机械件的持久朝向：`chute` / `depot` / `mechanical_arm` 三台的 yaw（度，已量化到 90°）。
     *
     * ## 为什么这三台的朝向存在这里
     *
     * 它们原本是 CE 家具，yaw 由 CE 家具实例携带。改成 CE 方块载体后方块状态**没有朝向**，
     * 朝向只能由插件保管；而这三台的业务登记表本来就在 `logistics.yml`，
     * 所以朝向跟着同介质走（父代理裁决口径），**不为 yaw 另开第三份文件**。
     *
     * `basin` / `blaze_burner` 不走这里：它们的业务数据在区块 PDC，
     * 朝向也走区块 PDC（见 `MachinePose`）。
     *
     * ## 向后兼容
     *
     * `logistics.yml` 里没有 `machine_yaw:` 段时就是空表 —— 旧存档照常加载，
     * 不需要迁移代码；读取端拿不到值时必须"保留身份、跳过重建"，不得默认 0°。
     */
    val machineYaw = ConcurrentHashMap<BPos, Float>()

    private var plugin: Plugin? = null
    private var file: File? = null
    private val dirty = AtomicBoolean(false)

    // ---------------------------------------------------------------- 传送带

    fun addBelt(belt: Belt) {
        belts[belt.id] = belt
        belt.cells.forEach { beltCells[it] = belt.id }
        markDirty()
    }

    fun removeBelt(belt: Belt) {
        belts.remove(belt.id)
        belt.cells.forEach { beltCells.remove(it, belt.id) }
        markDirty()
    }

    fun beltAt(p: BPos): Belt? = beltCells[p]?.let { belts[it] }

    // ---------------------------------------------------------------- 其它

    fun kindAt(p: BPos): String? = when {
        p in depots -> "depot"
        funnels.containsKey(p) -> "funnel"
        p in chutes -> "chute"
        beltCells.containsKey(p) -> "belt"
        else -> null
    }

    fun markDirty() {
        if (!dirty.compareAndSet(false, true)) return
        val p = plugin ?: return
        runCatching { Bukkit.getAsyncScheduler().runDelayed(p, { save() }, 1, TimeUnit.SECONDS) }
            .onFailure { save() }
    }

    // ---------------------------------------------------------------- 机械臂分配方法

    /**
     * 该机械臂当前的分配方法；**未登记返回 `null`**。
     *
     * `null` 不是「默认值」而是「这台臂不存在」：调用方（分配方法面板）据此拒绝打开，
     * 否则对着一格空气点右键也能弹出面板。这与 `FunnelInfo` / `machineYaw` 的
     * 「读不到就跳过」口径一致，不拿 [ArmMode.DEFAULT] 冒充已登记。
     */
    fun armMode(pos: BPos): ArmMode? = arms[pos]?.mode

    /**
     * 写回分配方法。
     *
     * @return `false` = 该格没有机械臂登记（**不新建记录**：没有取放点的臂不该因为
     *         打开过面板就多一条空记录，那会让拆掉后的登记残留在 `logistics.yml` 里）；
     *         同值视为幂等成功、且不触发落盘去抖。
     *
     * 只改登记表：状态机每 tick 从 `LogisticsStore.arms[pos].mode` 读模式
     * （见 `LogisticsModule.tickArm`），所以下一次 tick 就按新模式选点，
     * 不需要在这里碰 `ArmCycle`。
     */
    fun setArmMode(pos: BPos, mode: ArmMode): Boolean {
        val current = arms[pos] ?: return false
        if (current.mode == mode) return true
        arms[pos] = current.withMode(mode)
        markDirty()
        return true
    }

    // ---------------------------------------------------------------- 机械件持久朝向

    /**
     * 写一台机械件的朝向（已量化）。
     *
     * 同值不重复标记：否则每次右键 / 每次重放都会触一次 1 秒去抖落盘。
     * 注意 `ConcurrentHashMap.put` 返回的是**旧值**（不是布尔），所以判同值必须显式比较。
     */
    fun putMachineYaw(pos: BPos, yaw: Float) {
        val previous = machineYaw.put(pos, yaw)
        if (previous != null && previous == yaw) return
        markDirty()
    }

    /** 读朝向；没有记录返回 `null`（**不默认 0°**，理由见 [machineYaw]）。 */
    fun machineYawAt(pos: BPos): Float? = machineYaw[pos]

    /** 拆除 / 拆掉重放时清朝向，避免同格新放的机器继承旧朝向。 */
    fun clearMachineYaw(pos: BPos) {
        if (machineYaw.remove(pos) != null) markDirty()
    }

    fun load(plugin: Plugin) {
        this.plugin = plugin
        val f = File(plugin.dataFolder, FILE_NAME)
        file = f
        if (!f.isFile) return
        runCatching {
            val root = f.reader(Charsets.UTF_8).use { Yaml().load<Any?>(it) } as? Map<*, *> ?: return
            (root["belts"] as? List<*>)?.forEach { s -> decodeBelt(s.toString())?.let(::putBeltQuiet) }
            (root["depots"] as? List<*>)?.forEach { s -> BPos.decode(s.toString())?.let(depots::add) }
            (root["chutes"] as? List<*>)?.forEach { s -> BPos.decode(s.toString())?.let(chutes::add) }
            (root["funnels"] as? Map<*, *>)?.forEach { (k, v) ->
                val pos = BPos.decode(k.toString()) ?: return@forEach
                funnels[pos] = FunnelInfo.decode(v.toString())
            }
            (root["arms"] as? Map<*, *>)?.forEach { (k, v) ->
                val pos = BPos.decode(k.toString()) ?: return@forEach
                val m = v as? Map<*, *> ?: return@forEach
                fun list(key: String) = (m[key] as? List<*>).orEmpty().mapNotNull { BPos.decode(it.toString()) }
                arms[pos] = ArmTargets(list("inputs"), list("outputs"), ArmMode.decode(m["mode"]?.toString()))
            }
            // 机械件朝向（向后兼容：旧文件没有这一段 → 空表，不报错、不迁移）
            (root["machine_yaw"] as? Map<*, *>)?.forEach { (k, v) ->
                val pos = BPos.decode(k.toString()) ?: return@forEach
                val yaw = (v as? Number)?.toFloat() ?: v.toString().toFloatOrNull() ?: return@forEach
                machineYaw[pos] = yaw
            }
        }.onFailure { plugin.logger.warning("[logistics] 读取 $FILE_NAME 失败: ${it.message}") }
    }

    private fun putBeltQuiet(b: Belt) {
        belts[b.id] = b
        b.cells.forEach { beltCells[it] = b.id }
    }

    private fun decodeBelt(s: String): Belt? {
        val p = s.split('|')
        if (p.size != 3) return null
        fun pos(t: String): LPos? {
            val c = t.split(',').map { it.toIntOrNull() ?: return null }
            return if (c.size == 3) LPos(c[0], c[1], c[2]) else null
        }
        return Belt(p[0], BeltLine(pos(p[1]) ?: return null, pos(p[2]) ?: return null))
    }

    @Synchronized
    fun save() {
        dirty.set(false)
        val f = file ?: return
        val root = linkedMapOf<String, Any>(
            "belts" to belts.keys.sorted(),
            "depots" to depots.map { it.encode() }.sorted(),
            "chutes" to chutes.map { it.encode() }.sorted(),
            "funnels" to funnels.entries.associate { it.key.encode() to it.value.encode() }.toSortedMap(),
            "arms" to arms.entries.associate { (k, v) ->
                k.encode() to mapOf(
                    "inputs" to v.inputs.map { it.encode() },
                    "outputs" to v.outputs.map { it.encode() },
                    "mode" to v.mode.name,
                )
            }.toSortedMap(),
            // 机械件朝向：新增段，旧版本读到未知键也只是忽略（YAML 字典），不破坏兼容
            "machine_yaw" to machineYaw.entries.associate { it.key.encode() to it.value }.toSortedMap(),
        )
        runCatching {
            f.parentFile?.mkdirs()
            val opts = DumperOptions().apply { defaultFlowStyle = DumperOptions.FlowStyle.BLOCK }
            f.writer(Charsets.UTF_8).use { Yaml(opts).dump(root, it) }
        }.onFailure { plugin?.logger?.warning("[logistics] 保存 $FILE_NAME 失败: ${it.message}") }
    }

    fun clear() {
        belts.clear(); beltCells.clear(); depots.clear(); funnels.clear(); chutes.clear(); arms.clear()
        machineYaw.clear()
        plugin = null
        file = null
    }

    // ---------------------------------------------------------------- 区块 PDC 物品

    private fun key(prefix: String, x: Int, y: Int, z: Int) =
        NamespacedKey("mucreate", "${prefix}_${x}_${y}_${z}".replace('-', 'n'))

    /** 读物品（调用方须在拥有该区块的区域线程）。 */
    fun peekItem(world: World, prefix: String, x: Int, y: Int, z: Int): ItemStack? {
        val pdc = world.getChunkAt(x shr 4, z shr 4).persistentDataContainer
        val bytes = pdc.get(key(prefix, x, y, z), PersistentDataType.BYTE_ARRAY) ?: return null
        return runCatching { ItemStack.deserializeBytes(bytes) }.getOrNull()?.takeIf { !it.type.isAir && it.amount > 0 }
    }

    fun putItem(world: World, prefix: String, x: Int, y: Int, z: Int, stack: ItemStack?) {
        val pdc = world.getChunkAt(x shr 4, z shr 4).persistentDataContainer
        if (stack == null || stack.type.isAir || stack.amount <= 0) {
            pdc.remove(key(prefix, x, y, z))
        } else {
            pdc.set(key(prefix, x, y, z), PersistentDataType.BYTE_ARRAY, stack.serializeAsBytes())
        }
    }
}
