package com.linmumua.mucreate.behavior

import org.bukkit.entity.Player

/**
 * 方块行为：一个 CE 方块在「被放置 / 被右键 / 被移除 / 每 tick」时要做什么。
 *
 * 设计口径：
 * - 行为只认 **CE 方块 id**（不带命名空间，如 `cogwheel`），不认坐标、不认实体；
 *   坐标由 [BehaviorContext] 带进来，因此同一个行为实例可以被任意多个方块复用；
 * - 所有钩子都假设调用方**已经把线程切到拥有该位置的 region 线程**
 *   （见 `com.linmumua.mucreate.listener.RegionDispatcher`），
 *   行为内部因此可以直接读写世界，不必再自行调度；
 * - `onInteract` 返回值表示「这个交互被我吃掉了」，用于让监听层取消事件；
 *   返回 false 时必须允许其它逻辑继续处理（例如原版的放置）。
 *
 * @author linmumua
 */
interface BlockBehavior {

    /** 该行为支持的 CE 方块 id（不带命名空间，如 "cogwheel"）。返回空集表示不支持任何。 */
    val ids: Set<String>

    /** 放置后调用（在拥有该位置的区域线程上）。 */
    fun onPlaced(ctx: BehaviorContext)

    /** 右键方块（在拥有该位置的区域线程上）。返回 true 表示已消费该交互。 */
    fun onInteract(ctx: BehaviorContext): Boolean = false

    /** 移除/破坏。 */
    fun onRemoved(ctx: BehaviorContext) {}

    /** 每 tick（可选，默认不参与）。 */
    fun tick(ctx: BehaviorContext) {}

    /**
     * 是否认领某个方块 id。
     *
     * 为什么除 [ids] 之外还要这一条：一部分行为是按**命名规律**生效的
     * （`*_seat`、`*_toolbox`、`*_encased_shaft`），这类 id 只有在拿到完整
     * CE 清单后才能逐个列举，而清单在运行期可能读不到；
     * 规则匹配则始终可用。默认实现等价于 `ids.contains`，
     * 对「显式列举型」行为没有任何影响。
     */
    fun matches(blockId: String): Boolean = blockId in ids
}

/**
 * 一次钩子调用的现场信息。
 *
 * 只放「坐标 + 身份 + 触发者」，不放 Block / Location 句柄：
 * 行为自己按需从 [world] 与坐标去取，避免跨线程持有易变对象。
 *
 * @author linmumua
 */
data class BehaviorContext(
    val world: String,
    val x: Int,
    val y: Int,
    val z: Int,
    /** 不带命名空间的 CE 方块 id。 */
    val blockId: String,
    val player: Player? = null,
)
