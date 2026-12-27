package com.linmumua.mucreate.preview

import com.linmumua.mucreate.placement.PlacementHelper
import com.linmumua.mucreate.sail.SailNormal

/**
 * 一次预览的只读快照：**玩家眼睛里看到的那个落点**，供放置端直接复用。
 *
 * ## 为什么需要它
 * 预览（[PlacementPreview.tick]）与放置（[com.linmumua.mucreate.listener.CustomBlockListener]）
 * 原本各做一次「射线 + [PlacementHelper.resolve]」。两次调用之间只要有任一项输入变了
 * —— 玩家视线挪了半个像素、脚下走了半步、邻格齿轮刚被拆掉、雪层刚被踩平 ——
 * 就会算出不同的落点，表现为「预览在这一格，方块却放到了另一格」。
 * 放置端改成优先读这份快照后，右键那一下用的就是预览已经算过、并且正在显示的那个结果。
 *
 * ## 组成
 * - [state]：预览渲染用的状态（世界名、目标格坐标、CE id、轴、CE 姿态、啮合相位）；
 * - [placement]：[PlacementHelper.resolve] 的原始结果（落点 + clip + 等效点击面 + 命中的规则）。
 *   放置端还需要 `clip` / `face` 才能把锚点与外壳摆成与预览相同的样子，因此不能只存坐标；
 * - [timestamp]：写入时刻（毫秒）。由 [PlacementPreview.targetOf] 做新鲜度校验——
 *   超过存活期的快照必须丢弃，否则会拿一份「玩家早就转开视线」的落点去放方块。
 *
 * 不可变值对象：整份快照以替换引用的方式发布（tick 线程写、放置事件线程读），
 * 读到的永远是一个完整一致的值，不会看到「坐标更新了、placement 还是旧的」这种半成品。
 *
 * @param state      预览渲染状态
 * @param placement  放置助手解算结果
 * @param timestamp  快照写入时刻（毫秒，通常是 `System.currentTimeMillis()`）
 * @author linmumua
 */
data class PreviewTarget(
    val state: PreviewState,
    val placement: PlacementHelper.PlacementTarget,
    val timestamp: Long,
) {

    /** 目标所在世界名。 */
    val world: String get() = state.world

    /** 目标格 X（方块最小角坐标，与 `Block.getX` 同口径）。 */
    val x: Int get() = state.x

    /** 目标格 Y。 */
    val y: Int get() = state.y

    /** 目标格 Z。 */
    val z: Int get() = state.z

    /** 手持传动件的 CE id（不含 `create:` 命名空间）。 */
    val ceId: String get() = state.ceId

    /**
     * 这份快照是否还在存活期内。
     *
     * 判据只有一条：写入时刻距今不超过 [ttlMillis]。预览每 tick 会整份替换快照，
     * 因此「活着」等价于「上一两 tick 真的算过这个落点」。
     * 时钟回拨（`now < timestamp`）按新鲜处理——宁可放过一次，也不要因为时间源异常
     * 让玩家右键永远放不下去。
     *
     * @param now       当前毫秒时刻
     * @param ttlMillis 允许的最大陈旧时间；由 [PlacementPreview.SNAPSHOT_TTL_MILLIS] 给出
     */
    fun isFresh(now: Long, ttlMillis: Long): Boolean = now - timestamp <= ttlMillis
}

/**
 * 一次**帆**预览的只读快照：与 [PreviewTarget] 同职同义，只是成果物不同。
 *
 * ## 为什么不复用 [PreviewTarget]
 *
 * 帆的放置结果不是"落点 + 轴 + clip + 点击面"，而是"**落点 + 身份 + 六向法线**"。
 * 硬套 [PreviewTarget] 需要把法线塞进 `axis`（丢掉正负，UP/DOWN 与 NORTH/SOUTH 分不开）
 * 并把身份从 `ceId` 反推回颜色 —— 两处都要再猜一次，正是本轮要消灭的重复推导。
 *
 * ## 组成与含义
 * - [ceId]：手持那件帆的 CE id（不含 `create:` 命名空间），放置端必须与手持物一致才允许复用，
 *   否则玩家在预览之后换了另一种颜色的帆会放到错的身份上；
 * - [normal]：**模型可见面法线**（不是安装侧，也不是活版门 facing）。放置端照它写 CE 方块的
 *   `normal` 属性、预览照它渲染，因此"预览朝哪面、放下就朝哪面"只有这一个值；
 * - [timestamp]：写入时刻，新鲜度判据与 [PreviewTarget] 完全一致
 *   （同一个 [PlacementPreview.SNAPSHOT_TTL_MILLIS]）。
 *
 * 不可变值对象：整份替换发布，tick 线程写、右键线程读，不会读到半成品。
 *
 * @author linmumua
 */
data class SailPreviewTarget(
    /** 目标所在世界名。 */
    val world: String,
    /** 目标格 X（方块最小角坐标，与 `Block.getX` 同口径）。 */
    val x: Int,
    /** 目标格 Y。 */
    val y: Int,
    /** 目标格 Z。 */
    val z: Int,
    /** 手持帆的 CE id（不含 `create:` 命名空间，例如 `white_sail` / `sail_frame`）。 */
    val ceId: String,
    /** 帆面法线。 */
    val normal: SailNormal,
    /** 快照写入时刻（毫秒）。 */
    val timestamp: Long,
) {

    /** 与 [PreviewTarget.isFresh] 同一条判据：写入时刻距今不超过 [ttlMillis]。 */
    fun isFresh(now: Long, ttlMillis: Long): Boolean = now - timestamp <= ttlMillis
}
