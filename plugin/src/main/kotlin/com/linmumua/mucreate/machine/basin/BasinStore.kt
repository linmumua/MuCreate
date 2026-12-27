package com.linmumua.mucreate.machine.basin

import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType

/**
 * 工作盆的库存：9 个输入槽 + 9 个产物槽（与 Create `BasinBlockEntity` 的两个 9 槽 handler 同口径），
 * 存进盆所在**区块的 PDC**（做法同 `WorldDeployerStore`），随区块持久化，重启不丢。
 *
 * 为什么输入 / 产物分开：配方只吃输入槽，产物不会被下一轮当原料吃掉（Create 同样如此）。
 *
 * PDC 键存在 = 这一格有盆（放置时 [mark]，拆除时 [drain]）。CE 家具在服务端是空气，
 * 驱动层判断「机器下方有没有盆」只能靠这个标记。
 *
 * 线程：区块 PDC 是区域数据，调用方必须已在拥有该区块的 region 线程上。
 *
 * @author linmumua
 */
object BasinStore {

    const val SLOTS = 9

    data class Contents(val inputs: List<ItemStack>, val outputs: List<ItemStack>) {
        companion object {
            val EMPTY = Contents(emptyList(), emptyList())
        }
    }

    private const val PREFIX = "basin_"

    private fun key(x: Int, y: Int, z: Int) =
        NamespacedKey("mucreate", "$PREFIX${x}_${y}_${z}".replace('-', 'n'))

    private fun pdcOf(world: World, x: Int, z: Int) = world.getChunkAt(x shr 4, z shr 4).persistentDataContainer

    /**
     * 该区块里所有已登记工作盆的坐标（按 PDC 键反解）。
     *
     * 用途与 `BlazeBurnerStore.positionsIn` 相同：这是**本模块自己的身份账本**，
     * 供基座视觉在区块加载/启动兜底时按"原生 CE 方块 id + 可信坐标"复建，
     * 从而不必扫世界、也不必读 CE 家具根。
     *
     * 键格式见 [key]：负号被替换成 `n`，解析时要还原。
     */
    fun positionsIn(chunk: org.bukkit.Chunk): List<Triple<Int, Int, Int>> =
        chunk.persistentDataContainer.keys
            .filter { it.namespace == "mucreate" && it.key.startsWith(PREFIX) }
            .mapNotNull { k ->
                val parts = k.key.removePrefix(PREFIX).split('_')
                if (parts.size != 3) return@mapNotNull null
                runCatching {
                    Triple(
                        parts[0].replace('n', '-').toInt(),
                        parts[1].replace('n', '-').toInt(),
                        parts[2].replace('n', '-').toInt(),
                    )
                }.getOrNull()
            }

    fun exists(world: World, x: Int, y: Int, z: Int): Boolean =
        pdcOf(world, x, z).has(key(x, y, z), PersistentDataType.BYTE_ARRAY)

    /** 放置时登记：已有内容不覆盖。 */
    fun mark(world: World, x: Int, y: Int, z: Int) {
        if (!exists(world, x, y, z)) save(world, x, y, z, Contents.EMPTY)
    }

    fun load(world: World, x: Int, y: Int, z: Int): Contents? {
        val raw = pdcOf(world, x, z).get(key(x, y, z), PersistentDataType.BYTE_ARRAY) ?: return null
        val all = runCatching { ItemStack.deserializeItemsFromBytes(raw) }.getOrNull() ?: return Contents.EMPTY
        fun part(range: IntRange) = range.mapNotNull { all.getOrNull(it) }.filter { !it.type.isAir && it.amount > 0 }
        return Contents(part(0 until SLOTS), part(SLOTS until SLOTS * 2))
    }

    fun save(world: World, x: Int, y: Int, z: Int, contents: Contents) {
        val layout = Array(SLOTS * 2) { ItemStack.empty() }
        contents.inputs.take(SLOTS).forEachIndexed { i, s -> layout[i] = s }
        contents.outputs.take(SLOTS).forEachIndexed { i, s -> layout[SLOTS + i] = s }
        pdcOf(world, x, z).set(key(x, y, z), PersistentDataType.BYTE_ARRAY, ItemStack.serializeItemsAsBytes(layout))
    }

    /** 拆除：取出全部内容并删掉标记。 */
    fun drain(world: World, x: Int, y: Int, z: Int): List<ItemStack> {
        val c = load(world, x, y, z) ?: return emptyList()
        pdcOf(world, x, z).remove(key(x, y, z))
        return c.inputs + c.outputs
    }

    // ------------------------------------------------------------ 纯库存运算（不碰世界）

    /**
     * 把 [stack] 并入 [slots]（上限 [SLOTS] 槽、每槽按物品最大堆叠）。
     *
     * @return 新槽位列表与实际并入的个数
     */
    fun merge(slots: List<ItemStack>, stack: ItemStack): Pair<List<ItemStack>, Int> {
        if (stack.type.isAir || stack.amount <= 0) return slots to 0
        val out = slots.map { it.clone() }.toMutableList()
        var left = stack.amount
        for (s in out) {
            if (left <= 0) break
            if (!s.isSimilar(stack)) continue
            val room = s.maxStackSize - s.amount
            if (room <= 0) continue
            val moved = minOf(room, left)
            s.amount += moved
            left -= moved
        }
        while (left > 0 && out.size < SLOTS) {
            val moved = minOf(stack.maxStackSize, left)
            out += stack.clone().apply { amount = moved }
            left -= moved
        }
        return out to (stack.amount - left)
    }

    /** 产物能否全部放进 [slots]（先问再做：放不下就不消耗原料）。 */
    fun canFit(slots: List<ItemStack>, products: List<ItemStack>): Boolean {
        var cur = slots
        for (p in products) {
            val (next, moved) = merge(cur, p)
            if (moved < p.amount) return false
            cur = next
        }
        return true
    }

    /** 按 [consume]（物品 id → 个数）从 [slots] 扣除；[idOf] 由调用方注入。 */
    fun take(slots: List<ItemStack>, consume: Map<String, Int>, idOf: (ItemStack) -> String): List<ItemStack> {
        val need = consume.toMutableMap()
        val out = ArrayList<ItemStack>(slots.size)
        for (s in slots) {
            val id = idOf(s)
            val want = need[id] ?: 0
            if (want <= 0) {
                out += s
                continue
            }
            val used = minOf(want, s.amount)
            need[id] = want - used
            if (s.amount - used > 0) out += s.clone().apply { amount = s.amount - used }
        }
        return out
    }

    /** 物品 id → 个数（配方匹配用）。 */
    fun countById(slots: List<ItemStack>, idOf: (ItemStack) -> String): Map<String, Int> {
        val map = HashMap<String, Int>()
        slots.forEach { map[idOf(it)] = (map[idOf(it)] ?: 0) + it.amount }
        return map
    }

    /** 原版物品 id → ItemStack；不是原版物品返回 null。 */
    fun vanillaStack(id: String, count: Int): ItemStack? =
        Material.matchMaterial(id)?.takeIf { it.isItem }?.let { ItemStack(it, count) }
}
