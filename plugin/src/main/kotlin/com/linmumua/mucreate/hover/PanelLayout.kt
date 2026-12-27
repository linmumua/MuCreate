package com.linmumua.mucreate.hover

/**
 * 悬停面板的布局求解：把「指针位置 + 文本尺寸 + 屏幕尺寸」算成最终面板矩形。
 *
 * 纯逻辑，不依赖 Bukkit/GL，便于单测。着色器只负责把给定矩形画好看，
 * 「放哪、怎么换边、怎么钳制」全部在这里决定。
 *
 * 参考图口径（Create 护目镜）：面板贴在准星右侧，间距 12px 左右。
 *
 * @author linmumua
 */
object PanelLayout {

    /** 指针到面板的间距（像素）。 */
    const val GAP = 12f

    /** 面板与屏幕边框的最小留白（像素）。 */
    const val MARGIN = 8f

    /** 换边迟滞（像素）：避免在临界点来回抖动。 */
    const val HYSTERESIS = 8f

    /** 面板矩形（屏幕像素，左上原点、y 向下）。 */
    data class Rect(val x: Float, val y: Float, val w: Float, val h: Float) {
        val right: Float get() = x + w
        val bottom: Float get() = y + h
    }

    /**
     * 求解结果。
     *
     * @param side +1 表示面板在指针右侧，-1 表示换到了左侧（喂给着色器做高光镜像）
     * @param clipped 内容是否因高度不足被裁剪（着色器据此启用底部渐隐）
     */
    data class Solution(val rect: Rect, val side: Int, val clipped: Boolean)

    /**
     * @param cursorX 指针 x（像素）
     * @param cursorY 指针 y（像素）
     * @param contentW 内容期望宽度（像素）
     * @param contentH 内容期望高度（像素）
     * @param screenW 屏幕宽
     * @param screenH 屏幕高
     * @param previousSide 上一帧的 side，用于迟滞；首次传 0
     */
    fun solve(
        cursorX: Float,
        cursorY: Float,
        contentW: Float,
        contentH: Float,
        screenW: Float,
        screenH: Float,
        previousSide: Int = 0,
    ): Solution {
        val availW = (screenW - 2 * MARGIN).coerceAtLeast(1f)
        val availH = (screenH - 2 * MARGIN).coerceAtLeast(1f)

        // 宽度超界时钳到可用宽度（不缩放字体，只裁剪容器）
        val w = contentW.coerceAtMost(availW)
        // 高度超界时钳到可用高度，并标记裁剪
        val clipped = contentH > availH
        val h = contentH.coerceAtMost(availH)

        // ---- 水平：默认右侧，越界换左侧（带迟滞）----
        val rightX = cursorX + GAP
        val wouldOverflowRight = rightX + w > screenW - MARGIN
        val wouldOverflowLeft = cursorX - GAP - w < MARGIN

        val side = when {
            // 上一帧在左侧且左侧仍放得下 -> 保持左侧（迟滞，不抖回）
            previousSide < 0 && !wouldOverflowLeft -> -1
            // 放得下右侧 -> 右侧
            !wouldOverflowRight -> 1
            // 右侧放不下、左侧放得下 -> 左侧
            !wouldOverflowLeft -> -1
            // 两侧都放不下（屏幕太窄）：选溢出更少的一侧
            else -> if (rightX + w <= MARGIN + w) 1 else -1
        }

        var x = if (side > 0) rightX else cursorX - GAP - w
        x = x.coerceIn(MARGIN, (screenW - MARGIN - w).coerceAtLeast(MARGIN))

        // ---- 垂直：略高于准星，上下钳制 ----
        var y = cursorY - 8f
        y = y.coerceIn(MARGIN, (screenH - MARGIN - h).coerceAtLeast(MARGIN))

        return Solution(Rect(x, y, w, h), side, clipped)
    }

    /** 是否应该换边（供 UI 调试显示用；逻辑已含在 [solve] 里）。 */
    fun shouldFlip(cursorX: Float, panelW: Float, screenW: Float): Boolean =
        cursorX + GAP + panelW > screenW - MARGIN
}
