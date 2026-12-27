package com.linmumua.mucreate.preview

import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.placement.PlacementHelper
import com.linmumua.mucreate.sail.SailIdentity

/**
 * 放置预览的准入判定（纯函数，不依赖 Bukkit）。
 *
 * 两道门，任一不过就不显示预览、也不写 [PreviewTarget] 快照：
 * 1. [isTransmission] / [isSail]：手持物必须是**传动元件或帆**。水车 / 飞轮 / 加工机械 / 仪表 /
 *    外壳 / 其余家具都不显示预览 —— 它们要么是动力源或负载，要么不走这套落点规则；
 * 2. [canPlace]：预览指向的落点必须是**真实放置此刻会接受**的落点。判定与真实放置
 *    （[com.linmumua.mucreate.placement.BlockPlacement.placeAt] 与
 *    [com.linmumua.mucreate.listener.CustomBlockListener.onAttemptPlace]）逐条同口径，
 *    否则会出现"预览亮着、右键却放不下"。
 *
 * 帆的第 2 道门不在这里：它的"能不能放"就是
 * [com.linmumua.mucreate.sail.SailPlacement.resolve] 的结果本身（四邻全占 / 目标被占），
 * 不再另写一份 [PlacementRules] 口径的复核 —— 两份判据必然漂移。
 *
 * 区域线程归属（Folia）不在这里判：它依赖运行时调度器，由 [PlacementPreview] 的 apply 在同一处校验。
 *
 * @author linmumua
 */
object PreviewEligibility {

    /**
     * 传动元件白名单（CE id，不含 `create:` 命名空间）。
     *
     * 显式枚举而不是按 [GearType] 属性推导：GearType 里同时有动力源、负载、仪表，
     * 没有一个字段恰好等于"传动元件"，推导规则一旦随 GearType 演化就会悄悄把机器放进来。
     */
    val TRANSMISSION_IDS: Set<String> = setOf(
        // 轴 / 齿轮 / 齿轮箱
        "shaft",
        "cogwheel",
        "large_cogwheel",
        "gearbox",
        // 带壳变体
        "andesite_encased_shaft",
        "brass_encased_shaft",
        "andesite_encased_cogwheel",
        "brass_encased_cogwheel",
        "andesite_encased_large_cogwheel",
        "brass_encased_large_cogwheel",
        "metal_girder_encased_shaft",
        // 换向 / 变速 / 链传动
        "clutch",
        "gearshift",
        "encased_chain_drive",
        "adjustable_chain_gearshift",
        "rotation_speed_controller",
        "sequenced_gearshift",
        "gantry_shaft",
        // 手摇曲柄
        "hand_crank",
    )

    /** [ceId]（不含命名空间）是否为传动元件。 */
    fun isTransmission(ceId: String?): Boolean = ceId != null && ceId in TRANSMISSION_IDS

    /**
     * 手持物是不是**帆**（16 色之一或帆框）。
     *
     * 与 [isTransmission] 并列而不是把帆塞进那个白名单：帆的落点规则完全另一套
     * （[com.linmumua.mucreate.sail.SailPlacement.resolve] 的"平面内四邻 + 继承法线"），
     * 而 [canPlace] 的判据（[GearType] + [PlacementRules]）对帆恒不成立。
     * 塞进白名单的结果会是"帆永远没预览"，且不会有任何编译错误提醒。
     *
     * 判据用 [SailIdentity.fromCeId]：它按精确颜色集合剥 `_sail` 后缀，
     * 因此 `light_blue_sail` 不会被认成 `blue_sail`，`create:sail` 也不会被误认。
     */
    fun isSail(ceId: String?): Boolean = SailIdentity.fromCeId(ceId) != null

    /**
     * 落点 [target] 是否会被真实放置接受。
     *
     * 与真实放置逐条对应的拒绝条件：
     * - 手持物不是 [GearType] 认得的传动件 → `placeAt` 拒绝（`GearType.byId` 为 null）；
     * - 落点格不可替换（有方块 / 已登记家具或 lore / 已有传动件锚点）→ CE `canPlace` 与
     *   [PlacementHelper.resolve] 均拒绝；
     * - [PlacementRules.validate] 不通过 → `placeAt` 与 `onAttemptPlace` 均拒绝。
     *
     * @param cellAt     与 [PlacementHelper.resolve] 同一个格子查询
     * @param neighborAt 按**绝对坐标**查已登记传动件（真实放置用 `registry.gearAt`）
     */
    fun canPlace(
        ceId: String,
        target: PlacementHelper.PlacementTarget,
        cellAt: (x: Int, y: Int, z: Int) -> PlacementHelper.Cell,
        neighborAt: (x: Int, y: Int, z: Int) -> PlacementRules.Placed?,
    ): Boolean {
        val type = GearType.byId(ceId) ?: return false
        if (!cellAt(target.x, target.y, target.z).replaceable) return false
        return PlacementRules.validate(type, target.axis) { dx, dy, dz ->
            neighborAt(target.x + dx, target.y + dy, target.z + dz)
        }.allowed
    }
}
