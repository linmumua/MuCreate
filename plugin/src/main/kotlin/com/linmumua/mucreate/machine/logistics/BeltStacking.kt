package com.linmumua.mucreate.machine.logistics

/**
 * 带上条目内的**数量堆叠**规则。
 *
 * ## 为什么需要它
 * 用户要求「一个位置放一个物品堆（数量可 >1，最多 64）」。这与既有的
 * 「一格只能一个条目（[BeltInventory.INSERT_GAP] = 1 格）」**不冲突**：
 * 条目不叠（同一格仍然只有一个 [BeltEntry]），但**条目内部的数量可以堆到 maxStackSize**。
 *
 * 于是三件事必须同时成立，否则会丢物品或复制：
 * 1. 掉落物整堆吸入：一个 [org.bukkit.entity.Item] 的**全部 count** 进入同一个条目；
 * 2. 同格同种合并：漏斗 / 机械臂 / 溜槽插入时，若该格已有同种条目且没堆满，就并进去；
 * 3. 放不下的留在来源：合并只吃掉「剩余容量」，调用方拿回余量，不许凭空吞掉。
 *
 * ## 为什么做成纯函数
 * 「数量守恒」是最容易在改动里悄悄坏掉、又最难在实机发现的属性（丢几个物品没人注意，
 * 复制几个却会毁掉存档经济）。把它抽成不碰世界的纯函数后，可以用单测穷举
 * 「放入 → 合并 → 余量」的每一种组合，直接断言 `放入量 = 进带量 + 余量`。
 *
 * @author linmumua
 */
object BeltStacking {

    /** 单个条目的数量上限（原版 `ItemStack.getMaxStackSize()` 的常规值；不可堆叠物品由调用方传 1）。 */
    const val MAX_STACK = 64

    /**
     * 一件物品的数量上限：可堆叠用 [MAX_STACK]，不可堆叠（工具/盔甲等 `maxStackSize == 1`）用 1。
     *
     * @param maxStackSize 该物品的 `ItemStack.getMaxStackSize()`；传 ≤0 时按 [MAX_STACK] 处理
     */
    fun capOf(maxStackSize: Int): Int = if (maxStackSize <= 0) MAX_STACK else maxStackSize.coerceAtMost(MAX_STACK)

    /**
     * 把 [incoming] 个同种物品并进一个已有 [current] 个的条目，返回 `(合并后的数量, 放不下的数量)`。
     *
     * 这是**唯一的合并口径**：所有入口（掉落物吸入 / 漏斗 / 溜槽 / 机械臂）都必须走这里，
     * 免得某条路径自己算一遍、少算一格容量或多算一次。
     */
    fun merge(current: Int, incoming: Int, cap: Int): Pair<Int, Int> {
        if (incoming <= 0) return current to 0
        val room = (cap - current).coerceAtLeast(0)
        val moved = minOf(room, incoming)
        return (current + moved) to (incoming - moved)
    }

    /** 该条目还能再装多少个（已满返回 0）。 */
    fun roomOf(current: Int, cap: Int): Int = (cap - current).coerceAtLeast(0)
}
