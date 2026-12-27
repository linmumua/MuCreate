package com.linmumua.mucreate.machine.logistics

/**
 * 机械臂「分配方法」（原版 `create.logistics.when_multiple_outputs_available`）。
 *
 * 口径取自 Create 6.0.10 反编译：
 * - `ArmBlockEntity.SelectionMode` 三个取值：`ROUND_ROBIN` / `FORCED_ROUND_ROBIN` / `PREFER_FIRST`，
 *   中文名来自 `create.mechanical_arm.selection_mode.*`（轮询调度 / 强制轮询调度 / 第一目标优先）；
 * - 每个取值的图标是 `AllIcons.I_ARM_*`（icons.png 第 (4,4)/(5,4)/(6,4) 格），面板里用同一张字形；
 * - 世界内数值框由 `ArmBlockEntity.SelectionModeValueBox`（`CenteredSideValueBoxTransform`）贴在水平侧面，
 *   正是截图里「金盘 + 暗盘 + 分配方法 + 轮询调度 + 松开右键以确认」那块界面。
 *
 * @param label 界面显示的中文名（与 zh_cn 一致）
 * @param glyph ArcMenu 图片路径（`arcmenu/images/armmode/` 下的 PNG，由 tools/gen_armmode_menu.py 从原版 icons.png 裁出）
 * @author linmumua
 */
enum class ArmMode(val label: String, val glyph: String) {

    /** 轮询调度：从上一个点继续往后找，找到末尾就绕回开头；一个都没有时从头再扫。 */
    ROUND_ROBIN("轮询调度", "/armmode/mode_round_robin.png"),

    /** 强制轮询调度：只看「上一个点的下一个」，那一个不收就一直等，绝不跳过。 */
    FORCED_ROUND_ROBIN("强制轮询调度", "/armmode/mode_forced_round_robin.png"),

    /** 第一目标优先：永远从列表第一个开始扫，谁先能收就用谁。 */
    PREFER_FIRST("第一目标优先", "/armmode/mode_prefer_first.png");

    /** 面板左键点一次切到下一个模式（循环）。 */
    fun next(): ArmMode = entries[(ordinal + 1) % entries.size]

    /** 面板左键点一次切到上一个模式（循环）。 */
    fun previous(): ArmMode = entries[(ordinal + entries.size - 1) % entries.size]

    companion object {

        /** 原版 `ScrollOptionBehaviour` 的默认取值 0 = `ROUND_ROBIN`。 */
        val DEFAULT: ArmMode = ROUND_ROBIN

        /** 存档里读回来；未知 / 空值落回 [DEFAULT]（旧存档没有这个字段）。 */
        fun decode(raw: String?): ArmMode = entries.firstOrNull { it.name == raw } ?: DEFAULT
    }
}

/**
 * 机械臂选点算法（原版 `ArmBlockEntity.searchForItem` / `searchForDestination` 的纯函数化）。
 *
 * 原版对输入点和输出点用同一套扫描规则，只有「判断这一点能不能用」的谓词不同，
 * 所以这里只抽扫描区间与游标推进，谓词交给调用方：
 * ```
 * for (i in startIndex(..) until scanEnd(..)) if (可用(i)) { 选定 i; break }
 * lastIndex = afterSearch(..)
 * ```
 *
 * 三个模式的差别就在于这两个端点：
 * - `PREFER_FIRST`：起点恒为 0，终点为整表长度 → 永远用第一个可用的；
 * - `ROUND_ROBIN`：起点为上一个 + 1，终点为整表长度 → 往后顺着找，扫不到就把游标清回 -1；
 * - `FORCED_ROUND_ROBIN`：起点为上一个 + 1，终点为起点 + 1 → 只看下一个，不收就等。
 *
 * @author linmumua
 */
object ArmSelection {

    /** 扫描起点：`PREFER_FIRST` 恒为 0，其余从上一个选中点的下一个开始。 */
    fun startIndex(mode: ArmMode, lastIndex: Int): Int =
        if (mode == ArmMode.PREFER_FIRST) 0 else lastIndex + 1

    /** 扫描终点（不含）：`FORCED_ROUND_ROBIN` 只看一个点，其余扫到表尾。 */
    fun scanEnd(mode: ArmMode, lastIndex: Int, size: Int): Int =
        minOf(if (mode == ArmMode.FORCED_ROUND_ROBIN) lastIndex + 2 else size, size)

    /**
     * 扫描结束后的游标：
     * - 选中了第 [foundIndex] 个 → 游标指向它；它是最后一个时清回 -1（原版在表尾自动绕回，否则
     *   `FORCED_ROUND_ROBIN` 会在末尾卡死不再前进）；
     * - 没选中：`ROUND_ROBIN` 清回 -1（下一轮从 0 重扫），其余模式保持原游标
     *   （`FORCED_ROUND_ROBIN` 的语义就是「等这一个」）。
     */
    fun afterSearch(mode: ArmMode, lastIndex: Int, foundIndex: Int, size: Int): Int = when {
        foundIndex >= 0 -> if (foundIndex >= size - 1) -1 else foundIndex
        mode == ArmMode.ROUND_ROBIN -> -1
        else -> lastIndex
    }
}
