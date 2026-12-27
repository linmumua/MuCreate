package com.linmumua.mucreate.machine.processing

import com.linmumua.mucreate.machine.core.ProcessingKey
import org.bukkit.inventory.ItemStack
import java.util.concurrent.ConcurrentHashMap

/**
 * 石磨的内存库存：每台石磨一个输入槽 + 一个产物槽。
 *
 * ## 为什么是「一进一出」而不是完整容器
 *
 * Create 的石磨内部就是两个 `ItemStackHandler`（输入 / 输出），
 * 右键放入是往输入槽塞，右键空手是把输出槽掏出来。这里保持同样口径，
 * 不引入 Bukkit 的 Inventory —— 石磨是 CE 自定义方块，没有原版方块实体可挂容器，
 * 用内存槽位是最少代价的实现。
 *
 * ## 数据寿命
 *
 * 只存内存：石磨被拆时由 [drain] 取出全部内容由调用方掉落（见
 * `MillstoneBehavior.onRemoved`），所以正常拆除不会丢东西。
 * **重启会丢**：这是明确的简化点，没有做持久化。
 *
 * ## 线程
 *
 * 并发容器 + 每个条目只在拥有该坐标的 region 线程上读写（`RegionDispatcher` 保证）。
 *
 * @author linmumua
 */
object MillstoneInventoryStore {

    /** 单台石磨的两个槽。 */
    data class Slots(val input: ItemStack?, val output: ItemStack?)

    /** 输入槽上限：与原版漏斗单槽一致，避免一次塞进一整个潜影盒的量。 */
    const val INPUT_CAPACITY = 64

    /** 产物槽上限。 */
    const val OUTPUT_CAPACITY = 64

    private val slots = ConcurrentHashMap<ProcessingKey, Slots>()

    fun slotsOf(key: ProcessingKey): Slots = slots[key] ?: Slots(null, null)

    /**
     * 尝试往输入槽放入物品。
     *
     * @return 实际放入的数量（0 表示槽位类型不符或已满）
     */
    fun insert(key: ProcessingKey, stack: ItemStack): Int {
        if (stack.amount <= 0) return 0
        val current = slotsOf(key)
        val input = current.input
        if (input != null && !input.isSimilar(stack)) return 0
        val held = input?.amount ?: 0
        val room = INPUT_CAPACITY - held
        if (room <= 0) return 0
        val moved = minOf(room, stack.amount)
        val merged = (input ?: stack.clone().apply { amount = 0 }).clone().apply { amount = held + moved }
        slots[key] = current.copy(input = merged)
        return moved
    }

    /** 消耗输入槽 [count] 个；不足则不消耗并返回 false。 */
    fun consumeInput(key: ProcessingKey, count: Int): Boolean {
        val current = slotsOf(key)
        val input = current.input ?: return false
        if (input.amount < count) return false
        val left = input.amount - count
        slots[key] = current.copy(input = if (left <= 0) null else input.clone().apply { amount = left })
        return true
    }

    /**
     * 往产物槽堆入产物。
     *
     * @return true 表示放下了；false 表示产物槽被别的物品占着或已满
     *         （调用方应当据此**不要**消耗输入，与 Create 的"输出堵住就停机"一致）
     */
    fun offerOutput(key: ProcessingKey, stack: ItemStack): Boolean {
        if (stack.amount <= 0) return true
        val current = slotsOf(key)
        val output = current.output
        if (output == null) {
            if (stack.amount > OUTPUT_CAPACITY) return false
            slots[key] = current.copy(output = stack.clone())
            return true
        }
        if (!output.isSimilar(stack)) return false
        if (output.amount + stack.amount > OUTPUT_CAPACITY) return false
        slots[key] = current.copy(output = output.clone().apply { amount = output.amount + stack.amount })
        return true
    }

    /**
     * 产物槽能否放下 [stack]（不实际放入）。
     *
     * 驱动层必须能**先问再做**：一条配方有多份产物时，只有全部放得下才允许消耗输入，
     * 否则会出现"输入扣了、第二份产物丢了"的半成品状态。
     */
    fun canOffer(key: ProcessingKey, stack: ItemStack): Boolean {
        if (stack.amount <= 0) return true
        val output = slotsOf(key).output ?: return stack.amount <= OUTPUT_CAPACITY
        if (!output.isSimilar(stack)) return false
        return output.amount + stack.amount <= OUTPUT_CAPACITY
    }

    /** 取走全部产物（没有则返回 null）。 */
    fun takeOutput(key: ProcessingKey): ItemStack? {
        val current = slotsOf(key)
        val output = current.output ?: return null
        slots[key] = current.copy(output = null)
        return output
    }

    /**
     * 清空并返回该石磨的全部物品（输入 + 产物）。
     *
     * 被拆时调用：Create 的石磨同样会把内部物品全部吐出来，
     * 否则玩家往里塞了一叠小麦再拆掉就等于凭空销毁。
     */
    fun drain(key: ProcessingKey): List<ItemStack> {
        val current = slots.remove(key) ?: return emptyList()
        return listOfNotNull(current.input, current.output)
    }

    /** 清掉某个世界的全部库存（世界卸载，不掉落 —— 区块已经不在了）。 */
    fun clearWorld(world: String) {
        slots.keys.removeIf { it.world == world }
    }

    fun clearAll() {
        slots.clear()
    }

    /** 当前有库存的石磨数（诊断用）。 */
    val size: Int get() = slots.size
}
