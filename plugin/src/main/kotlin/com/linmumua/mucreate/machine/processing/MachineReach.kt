package com.linmumua.mucreate.machine.processing

/**
 * 压机 / 搅拌器"够到下方"的几何口径与产物合并（纯函数，便于单测）。
 *
 * Create 的压机 / 搅拌器机头悬在加工位上方：置物台 / 盆在机器下方 1~2 格，
 * 掉落物躺在机器正下方那一格（或再往下一格）里。
 *
 * @author linmumua
 */
object MachineReach {

    /** 机器向下找加工位的最大距离（格）。 */
    const val MAX_DEPTH = 2

    /** 机器 y 坐标 → 依次检查的加工格 y（近的优先）。 */
    fun workCellYs(machineY: Int): List<Int> = (1..MAX_DEPTH).map { machineY - it }

    /**
     * 同种产物按数量合并，再按 [maxStack] 拆成若干堆；保持首次出现的顺序。
     *
     * 数量守恒是硬约束：合并只改变堆的划分，总数一个都不能多也不能少。
     *
     * @param items (种类, 个数) 列表
     * @return (种类, 个数) 列表，每堆 1..maxStack
     */
    fun <K> mergeCounts(items: List<Pair<K, Int>>, maxStack: (K) -> Int): List<Pair<K, Int>> {
        val totals = LinkedHashMap<K, Int>()
        items.forEach { (k, n) -> if (n > 0) totals[k] = (totals[k] ?: 0) + n }
        val out = ArrayList<Pair<K, Int>>()
        totals.forEach { (k, total) ->
            val cap = maxStack(k).coerceAtLeast(1)
            var left = total
            while (left > 0) {
                val n = minOf(cap, left)
                out += k to n
                left -= n
            }
        }
        return out
    }

    /**
     * 石磨"多产物进单槽"的路由模拟（纯逻辑，不触碰世界）。
     *
     * 石磨的产物槽只能存**一种**物品。旧实现用"逐份对空槽 canOffer 预检"，
     * 一条配方摇了两种产物（如面粉 + 种子）时两个都对空槽判定通过，
     * 但实际只有第一种进槽，第二种被 `offerOutput` 静默丢弃 —— 产物凭空消失。
     *
     * 这里先把每一份产物的去向算清楚：能进槽的标记 true（进产物槽），
     * 放不进去的标记 false（由调用方转投下方容器，再不行落到地面），
     * 从而保证"任何情况下都不静默销毁产物"。
     *
     * 模拟严格按顺序：某份判定进槽后，会占用槽的容量与类型，影响后续判定，
     * 与真实 `offerOutput` 的堆叠语义一致。
     *
     * @param products     依次尝试放入的产物（元素, 数量）
     * @param occupant     槽里现有的同种物品（null 表示空槽）
     * @param occupantAmount 现有物品数量
     * @param capacity     单槽上限
     * @param sameItem     判定两份产物是否可堆叠（[org.bukkit.inventory.ItemStack] 用 `isSimilar`）
     * @return 与 [products] 等长的布尔表：true=进产物槽，false=走外部去向
     */
    fun <T> routeIntoMailSlot(
        products: List<Pair<T, Int>>,
        occupant: T?,
        occupantAmount: Int,
        capacity: Int,
        sameItem: (T, T) -> Boolean,
    ): List<Boolean> {
        var cur: T? = occupant
        var curAmount = if (occupant == null) 0 else occupantAmount
        return products.map { (item, amount) ->
            if (amount <= 0) return@map true
            val existing = cur
            val fits = if (existing == null) {
                amount <= capacity
            } else {
                sameItem(existing, item) && curAmount + amount <= capacity
            }
            if (fits) {
                cur = item
                curAmount += amount
            }
            fits
        }
    }

    /**
     * 地面多输入扣料的分配计划（纯逻辑）。
     *
     * 搅拌器 / 压机要吃掉地上若干掉落物的数量。这里先把"每堆该扣多少"算出来：
     * - 跳过无效实体（`isValid == false`，可能已被别的逻辑移除）；
     * - 同一实体因下方两格搜索框重叠被返回两次时，第二份不会重复扣（第一份已满足即移出 need）；
     * - **只有所有原料都凑齐**（[need] 扣空）才返回计划；否则返回 null，
     *   调用方据此"扣料归零失败就回滚、本周期不产出"，避免"料没扣齐却产了东西"的复制。
     *
     * @param stacks 每堆掉落物：(种类标识, 数量, 是否有效)，按实体在列表中的顺序
     * @param need   配方所需：种类标识 → 数量
     * @return 与 [stacks] 等长的扣减数量表；原料不齐备时返回 null
     */
    fun <K> planGroundDeduction(
        stacks: List<Triple<K, Int, Boolean>>,
        need: Map<K, Int>,
    ): List<Int>? {
        val remaining = HashMap(need)
        val takes = IntArray(stacks.size)
        for ((i, s) in stacks.withIndex()) {
            val kind = s.first
            val amount = s.second
            val valid = s.third
            if (!valid || amount <= 0) continue
            val n = remaining[kind] ?: continue
            val take = minOf(n, amount)
            if (take <= 0) continue
            takes[i] = take
            val still = n - take
            if (still <= 0) remaining.remove(kind) else remaining[kind] = still
            if (remaining.isEmpty()) break
        }
        return if (remaining.isEmpty()) takes.toList() else null
    }
}
