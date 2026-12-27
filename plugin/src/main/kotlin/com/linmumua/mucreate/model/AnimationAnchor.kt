package com.linmumua.mucreate.model

import com.linmumua.mucreate.gear.GearAxis

/**
 * 动画锚点：一个世界坐标 + 一个 模型 ID + 一个 clip。
 *
 * 设计口径：
 * - 只存**模型 ID 字符串**，绝不缓存 `ModelRenderer` / `DummyTracker`
 *   （`/model reload` 会关闭全部 tracker 且不恢复，缓存对象即刻失效）；
 * - 坐标是方块整数坐标（锚点钉在方块中心），旋转动画由模型自身 clip 完成；
 * - [axis] 是自转轴，啮合求解与摆放校验都要它；模型外观的横/立朝向由
 *   `modelId` 的 `_x` / `_z` 后缀表达，两者必须一致（[TrackerRegistry] 从后缀反推轴向）。
 *
 * @author linmumua
 */
data class AnimationAnchor(
    val world: String,
    val x: Int,
    val y: Int,
    val z: Int,
    val modelId: String,
    val clip: String,
    /**
     * 播放倍率的**初值**（恒正，只表示"转多快"）。
     *
     * 保留它是为了兼容 `/mucreate rate` 命令与旧锚点数据；
     * 真正的转速与**旋转方向**由传动网重算覆盖
     * （见 [TrackerRegistry.recomputeGearNetwork]，方向靠负倍率表达）。
     */
    val rate: Double = 1.0,
    /** 自转轴方向；默认 Y 与旧数据兼容（旧锚点都是立式齿轮）。 */
    val axis: GearAxis = GearAxis.Y,
    /**
     * 锚点的竖直修正量（单位：格，负数向下）。
     *
     * 只用于**纯表现**：方块坐标本身仍以 [x]/[y]/[z] 为准，
     * 传动求解、摆放校验、区块清理、按坐标删除都不看这个值。
     *
     * 雪层问题现已改为「落点吸附」处理（见 [com.linmumua.mucreate.placement.SurfaceOffset]：
     * 1~7 层雪顶面直接落到雪格本身），正常放置恒为 `0.0`；保留该字段供曲柄吸附等
     * 需要跟随宿主竖直修正的场景使用（[TrackerRegistry.hostYOffset]）。
     *
     * 默认 `0.0`：旧锚点数据（没有这个字段）与普通整方块上的行为完全不变。
     */
    val yOffset: Double = 0.0,
    /**
     * 是否为「吸附在宿主转动件上」的附属锚点（目前只有手摇曲柄）。
     *
     * 为什么需要这个标记：曲柄吸附后与宿主**共用同一个方块坐标**，但两者是独立模型
     * （宿主继续转自己的盘面，曲柄只是装在它的轴心上）。注册表必须能区分
     * 「同格的宿主」与「同格的挂载件」，否则 [TrackerRegistry.add] 的同坐标去重
     * 会把宿主锚点顶掉，整颗齿轮凭空消失。
     *
     * 与 [yOffset] 同为纯锚点属性：不动方块坐标、不影响传动求解与摆放校验，
     * 只在注册表定槽位、查询与诊断展示时使用。默认 false（旧数据与其它传动件口径）。
     */
    val mounted: Boolean = false,
    /**
     * 外壳绕竖轴的 yaw（度，90° 倍数），仅地面 / 挂顶外壳需要：clip 只表达接轴方向，
     * 表达不了放置时玩家朝向决定的外壳正面。null = 旧数据，重建时按轴推（X → 90，其余 0）。
     * 变体与贴墙 yaw 由 clip 推出，不存这里（见 `BlockPlacement.casingOrientation`）。
     */
    val casingYaw: Float? = null,
) {
    /** 同区块判定用的 key（用于区块卸载时精确清理）。 */
    val chunkKey: Pair<Int, Int> get() = (x shr 4) to (z shr 4)

    /** 人类可读标识，用于 list 命令输出；有竖直修正/挂载时附带显示，便于排查。 */
    val label: String
        get() {
            val base = "$world ($x, $y, $z) $modelId/$clip x$rate axis=$axis"
            return base +
                (if (yOffset != 0.0) " yOffset=$yOffset" else "") +
                (if (mounted) " [mounted]" else "")
        }
}
