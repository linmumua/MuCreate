package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearType

/**
 * 传动件格子的放置守卫（纯函数，不依赖 Bukkit）。
 *
 * 传动件是 CE 透明方块（`non_tintable_leaves` 树叶载体 + 空模型）。原版树叶**不是**可替换方块，
 * 所以手持石头点齿轮 / 传动杆的面，原版会把石头放进相邻格 —— 这是允许的（普通方块可以贴着传动件摆）。
 *
 * 守卫只拦一件事：**落点格本身就是传动件**（无论来源是 CE 状态还是锚点表兜底），
 * 即不许任何放置把传动件所在格覆盖掉。
 *
 * 手持传动件时的落点由 [PlacementHelper.resolve] + [com.linmumua.mucreate.gear.PlacementRules]
 * 决定（预览同源），助手保证传动件之间不重叠，守卫不改变这条路径。
 *
 * 不碰交互：守卫只挂在 BlockPlaceEvent 上，空手 / 工具 / 手摇曲柄右键 / 机器 GUI
 * 都不会产生放置事件，因此不受影响。
 *
 * @author linmumua
 */
object PartCellGuard {

    enum class Verdict {
        /** 落点格不是传动件（含贴着传动件放到相邻格），交给原版 / 原有预览流程。 */
        ALLOW,

        /** 落点格本身就是传动件，放置会覆盖它。 */
        DENY_REPLACE_PART,
    }

    /** 手持物是否是传动件物品（任何 [GearType] 能识别的 create 物品）。 */
    fun isKineticItem(heldCeId: String?): Boolean = heldCeId != null && GearType.byId(heldCeId) != null

    /**
     * @param replacedPartId 落点格原有的传动件 ceId；不是传动件为 null
     */
    fun decide(replacedPartId: String?): Verdict =
        if (replacedPartId != null) Verdict.DENY_REPLACE_PART else Verdict.ALLOW

    /**
     * 原版落点口径：被点方块可替换 → 放进它自己那格；否则放进被点面的相邻格。
     * 传动件载体是树叶（不可替换），所以点传动件的面落点恒为相邻格；
     * 若某天载体变成可替换方块，落点就会是传动件格，[decide] 会拦下。
     */
    fun landingCell(x: Int, y: Int, z: Int, dx: Int, dy: Int, dz: Int, clickedReplaceable: Boolean): Triple<Int, Int, Int> =
        if (clickedReplaceable) Triple(x, y, z) else Triple(x + dx, y + dy, z + dz)
}
