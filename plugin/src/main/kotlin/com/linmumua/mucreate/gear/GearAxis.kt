package com.linmumua.mucreate.gear

/**
 * 齿轮/传动件的自转轴方向。
 *
 * 为什么需要它：Create 的齿轮支持三轴（x/y/z），轴向既决定模型外观（`_x`/`_z` 后缀），
 * 也决定啮合关系与放置校验。原实现只有 axis=y 的隐含假设，无法表达立式/卧式齿轮。
 *
 * 对应 Create 的 `Direction.Axis`：X/Z 为水平轴，Y 为立式（竖直）轴。
 *
 * @author linmumua
 */
enum class GearAxis {
    X,
    Y,
    Z,
    ;

    /** 是否为水平轴（X/Z）。立式齿轮 axis = Y。 */
    val isHorizontal: Boolean get() = this != Y

    /** 是否为竖直轴。 */
    val isVertical: Boolean get() = this == Y

    companion object {
        /**
         * 由玩家点击的方块面推导轴向。
         *
         * 口径对齐 Create 的 `CogWheelBlock.getAxisForPlacement`：
         * 点到顶面/底面 → Y（立式齿轮），点到东西面 → X，点到南北面 → Z。
         */
        fun of(face: org.bukkit.block.BlockFace): GearAxis = when (face) {
            org.bukkit.block.BlockFace.UP, org.bukkit.block.BlockFace.DOWN -> Y
            org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST -> X
            org.bukkit.block.BlockFace.NORTH, org.bukkit.block.BlockFace.SOUTH -> Z
            // SELF 等非方向面在放块场景不会出现，兜底按立式齿轮处理（与旧实现一致）。
            else -> Y
        }

        /** 由 Bukkit 的 [org.bukkit.Axis] 转换。 */
        fun of(axis: org.bukkit.Axis): GearAxis = when (axis) {
            org.bukkit.Axis.X -> X
            org.bukkit.Axis.Y -> Y
            org.bukkit.Axis.Z -> Z
        }
    }
}
