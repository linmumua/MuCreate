package com.linmumua.mucreate.placement

import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.type.Snow
import kotlin.math.abs

/**
 * 雪层放置吸附：把「点在 1~7 层雪顶面」统一按「替换雪所在格」处理。
 *
 * 问题链路（已按 CE 字节码核对）：
 * - CE 的 `FurnitureItemBehavior.place` 用 `UseOnContext.getClickedLocation()`，
 *   点 L 层雪顶面时家具实体落在 `snowY + L × 0.125`，而不是雪格底面；
 * - 本插件 `PlacementListener` 原本用 `clicked.getRelative(UP)`，锚点在 `snowY + 1`；
 * - 两边一个贴雪面、一个抬一整格，表现为模型抬高、与相邻家具重叠；
 *   只给动画模型加负偏移无法同时对齐 CE 本体，且 L≠4 时怎么算都对不上。
 *
 * 现行口径：**1~7 层雪的顶面点击等同于点击雪所在格**，与原版「雪是可替换方块、
 * 放方块会替换雪」一致：
 * - 预览与放置锚点都落到雪格 `snowY`；
 * - CE 侧由 [com.linmumua.mucreate.listener.SnowPlacementListener] 把家具实体 Y 改成 `snowY`；
 * - 8 层雪是完整方块，行为与普通整方块相同，不做特殊处理（家具放在 `snowY + 1`）。
 *
 * 侧面点击不吸附：只有 `face == UP` 才是「站在雪面上放」；点侧面时落点仍是侧面外侧那一格。
 *
 * @author linmumua
 */
object SurfaceOffset {

    /** 雪层每层的高度：2 像素 = 0.125 格。 */
    const val SNOW_LAYER_HEIGHT: Double = 0.125

    /** 雪层最大层数：8 层即完整方块高度 1.0。 */
    const val MAX_SNOW_LAYERS: Int = 8

    /** 可吸附的最大雪层数：1~7 层是不完整方块，8 层按完整方块处理。 */
    const val MAX_SNAP_LAYERS: Int = MAX_SNOW_LAYERS - 1

    /** 雪层最小层数（`minecraft:snow` 的 `layers` 属性范围是 1..8）。 */
    const val MIN_SNOW_LAYERS: Int = 1

    /** 雪面高度比较容差：客户端命中点可能有 1e-4 级误差。 */
    const val SURFACE_EPSILON: Double = 1.0e-3

    /**
     * 纯函数：这次点击是否应吸附到「雪所在格」。
     *
     * 抽成纯函数是为了单测覆盖全部边界（1/3/7 层、8 层、侧面、非雪），
     * 不需要启动 Bukkit 服务器。
     *
     * @param face   点击的方块面
     * @param isSnow 被点击方块是否是 `minecraft:snow`
     * @param layers 雪层数（非雪时传任意值，但 [isSnow] 必须为 false）
     * @return true 表示落点应取被点击的雪格本身，而不是 `getRelative(face)`
     */
    fun shouldSnapToSnow(face: BlockFace, isSnow: Boolean, layers: Int): Boolean =
        face == BlockFace.UP && isSnow && layers in MIN_SNOW_LAYERS..MAX_SNAP_LAYERS

    /**
     * 纯函数：CE 家具位置是否需要从「雪面高度」改到「雪格底面」。
     *
     * @param locationY CE 传入的家具 Y（通常是鼠标命中的表面点）
     * @param blockY    该位置所在雪格的最小角 Y
     * @param layers    雪层数
     * @return 需要修正时返回 `blockY.toDouble()`；不满足条件返回 null
     */
    fun snowSnapY(locationY: Double, blockY: Int, layers: Int): Double? {
        if (layers !in MIN_SNOW_LAYERS..MAX_SNAP_LAYERS) return null
        val snowTop = blockY + layers * SNOW_LAYER_HEIGHT
        return if (abs(locationY - snowTop) < SURFACE_EPSILON) blockY.toDouble() else null
    }

    /**
     * 取某格的雪层数；不是雪层返回 `null`。
     *
     * 1.21+ 的雪层是 `org.bukkit.block.data.type.Snow`，`layers` 为 1..8。
     * 拿不到 BlockData 时按 1 层处理（雪层的最小值），不抛异常。
     */
    fun snowLayersAt(block: Block): Int? {
        if (block.type != Material.SNOW) return null
        val layers = (block.blockData as? Snow)?.layers ?: MIN_SNOW_LAYERS
        return layers.coerceIn(MIN_SNOW_LAYERS, MAX_SNOW_LAYERS)
    }

    /**
     * 计算真正的放置落点：1~7 层雪顶面 → 雪格本身；其余 → 点击面外侧那一格。
     *
     * 这是放置监听器与放置预览**唯一**的落点口径，避免两处各写一套。
     * 内部读 `Block` / `BlockData`，必须在拥有该区块的 region 线程上调用。
     *
     * @param clicked 射线/事件命中的方块
     * @param face    命中的方块面
     */
    fun placementTarget(clicked: Block, face: BlockFace): Block {
        val layers = snowLayersAt(clicked)
        return if (shouldSnapToSnow(face, layers != null, layers ?: 0)) {
            clicked
        } else {
            clicked.getRelative(face)
        }
    }
}

/** 顶层简写：调用点保持一行，不暴露 object 细节。 */
fun placementTarget(clicked: Block, face: BlockFace): Block =
    SurfaceOffset.placementTarget(clicked, face)
