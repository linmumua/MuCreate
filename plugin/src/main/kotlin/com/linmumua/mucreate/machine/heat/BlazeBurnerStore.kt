package com.linmumua.mucreate.machine.heat

import org.bukkit.Chunk
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.persistence.PersistentDataType

/**
 * 燃烧室燃料状态的持久化：存进燃烧室所在**区块的 PDC**（口径同 `WorldDeployerStore`）。
 *
 * 每台一个 `LONG_ARRAY`：`[燃料档位序号, 剩余 tick, 上次结算时的 gameTime]`。
 * 键存在即「这一格有燃烧室」，放置时由 [mark] 写入，拆除时 [remove]。
 *
 * ## 惰性结算
 *
 * 不给每台燃烧室挂定时器：读的时候按「距上次结算过了多少 tick」一次性 [BurnerState.advance]。
 * Create 的燃烧室只在区块加载时 tick，所以：
 * - 区块卸载时把所有燃烧室结算一次（[BurnerChunkListener.onUnload]）；
 * - 区块加载时把结算时间戳重置为当前时间（卸载期间不扣燃料）。
 *
 * 线程：只能在拥有该区块的 region 线程上调用（PDC 是区域数据）。
 *
 * @author linmumua
 */
object BlazeBurnerStore {

    private const val NAMESPACE = "mucreate"
    private const val PREFIX = "burner_"

    /** 单次结算的上限：防止时间戳异常（例如换存档）一次性烧光。 */
    private const val MAX_ELAPSED = 1_000_000L

    private fun key(x: Int, y: Int, z: Int) =
        NamespacedKey(NAMESPACE, "$PREFIX${x}_${y}_${z}".replace('-', 'n'))

    private fun pdcOf(world: World, x: Int, z: Int) = world.getChunkAt(x shr 4, z shr 4).persistentDataContainer

    fun exists(world: World, x: Int, y: Int, z: Int): Boolean =
        pdcOf(world, x, z).has(key(x, y, z), PersistentDataType.LONG_ARRAY)

    /** 放置时登记一台空燃烧室；已存在则保留原燃料。 */
    fun mark(world: World, x: Int, y: Int, z: Int) {
        if (exists(world, x, y, z)) return
        write(world, x, y, z, BurnerState.EMPTY)
    }

    /** 读出并结算到当前时间；不是燃烧室返回 null。 */
    fun stateAt(world: World, x: Int, y: Int, z: Int): BurnerState? {
        val raw = pdcOf(world, x, z).get(key(x, y, z), PersistentDataType.LONG_ARRAY) ?: return null
        val (state, stamp) = decode(raw) ?: return BurnerState.EMPTY
        val elapsed = (world.gameTime - stamp).coerceIn(0L, MAX_ELAPSED)
        val settled = state.advance(elapsed)
        write(world, x, y, z, settled)
        return settled
    }

    fun put(world: World, x: Int, y: Int, z: Int, state: BurnerState) = write(world, x, y, z, state)

    fun remove(world: World, x: Int, y: Int, z: Int) {
        pdcOf(world, x, z).remove(key(x, y, z))
    }

    /** 该格的加热等级；没有燃烧室为 [HeatLevel.NONE]。 */
    fun heatAt(world: World, x: Int, y: Int, z: Int): HeatLevel =
        stateAt(world, x, y, z)?.heatLevel() ?: HeatLevel.NONE

    private fun write(world: World, x: Int, y: Int, z: Int, state: BurnerState) {
        pdcOf(world, x, z).set(
            key(x, y, z), PersistentDataType.LONG_ARRAY,
            longArrayOf(state.fuel.ordinal.toLong(), state.remaining.toLong(), world.gameTime),
        )
    }

    private fun decode(raw: LongArray): Pair<BurnerState, Long>? {
        if (raw.size < 3) return null
        val fuel = BurnerFuel.entries.getOrNull(raw[0].toInt()) ?: return null
        val remaining = raw[1].coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val state = if (fuel == BurnerFuel.NONE) BurnerState.EMPTY else BurnerState(fuel, remaining)
        return state to raw[2]
    }

    private fun burnerKeys(chunk: Chunk): List<NamespacedKey> =
        chunk.persistentDataContainer.keys.filter { it.namespace == NAMESPACE && it.key.startsWith(PREFIX) }

    /**
     * 该区块里所有已登记的燃烧室坐标（按 PDC 键反解）。
     *
     * `BlazeBurnerDisplay` 区块加载时用它重建小烈焰人展示实体；键格式见 [key]，
     * 负号被替换成 `n`，解析时要还原。
     */
    fun positionsIn(chunk: Chunk): List<Triple<Int, Int, Int>> =
        burnerKeys(chunk).mapNotNull { key ->
            val parts = key.key.removePrefix(PREFIX).split('_')
            if (parts.size != 3) return@mapNotNull null
            runCatching {
                Triple(
                    parts[0].replace('n', '-').toInt(),
                    parts[1].replace('n', '-').toInt(),
                    parts[2].replace('n', '-').toInt(),
                )
            }.getOrNull()
        }

    /** 区块卸载：按卸载前的时间结算一次。 */
    internal fun settleChunk(chunk: Chunk) {
        val pdc = chunk.persistentDataContainer
        val now = chunk.world.gameTime
        burnerKeys(chunk).forEach { key ->
            val raw = pdc.get(key, PersistentDataType.LONG_ARRAY) ?: return@forEach
            val (state, stamp) = decode(raw) ?: return@forEach
            val settled = state.advance((now - stamp).coerceIn(0L, MAX_ELAPSED))
            pdc.set(key, PersistentDataType.LONG_ARRAY,
                longArrayOf(settled.fuel.ordinal.toLong(), settled.remaining.toLong(), now))
        }
    }

    /** 区块加载：时间戳重置为当前时间（卸载期间不扣燃料）。 */
    internal fun restampChunk(chunk: Chunk) {
        val pdc = chunk.persistentDataContainer
        val now = chunk.world.gameTime
        burnerKeys(chunk).forEach { key ->
            val raw = pdc.get(key, PersistentDataType.LONG_ARRAY) ?: return@forEach
            if (raw.size < 3) return@forEach
            pdc.set(key, PersistentDataType.LONG_ARRAY, longArrayOf(raw[0], raw[1], now))
        }
    }
}

/**
 * 区块加载 / 卸载时维护燃烧室的结算时间戳。
 *
 * 区块事件在拥有该区块的 region 线程上派发（Folia 同样），可以直接读写区块 PDC。
 */
class BurnerChunkListener : Listener {

    @EventHandler(priority = EventPriority.MONITOR)
    fun onLoad(event: ChunkLoadEvent) {
        runCatching { BlazeBurnerStore.restampChunk(event.chunk) }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onUnload(event: ChunkUnloadEvent) {
        runCatching { BlazeBurnerStore.settleChunk(event.chunk) }
    }
}
