package com.linmumua.mucreate.machine.logistics

/**
 * 溜槽内物品**下落一格时**的去向判定（纯逻辑）。
 *
 * ## 为什么需要它
 * 溜槽最容易被忽略的不是速度（原版无风扇时 `getItemMotion()` = -4/20 = 0.2 格/tick，
 * 一格 5 tick，[LogisticsModule.CHUTE_SPEED] 已对齐），而是**下不去的时候怎么办**。
 *
 * 原版 `ChuteBlockEntity.handleDownwardOutput` 的判定顺序是：
 * 1. 下方有容器能力 → 塞进去（塞不完就留在槽里）；
 * 2. 下方是溜槽 → 交给下一节；
 * 3. 下方是「横向朝向 / 朝下的漏斗 / 能支撑刚性方块的方块」→ **返回 false，物品留在槽里等**；
 * 4. 都不是（下方是空气/水等）→ 从槽底掉出。
 *
 * 第 3 条是「满仓/被堵就停机」的那一条。少了它，溜槽会把物品往实心方块里掉：
 * 物品在方块内部生成后立刻被顶出、甚至卡在方块缝里，看起来像「溜槽吐东西」而不是「堵住了」。
 * 这里把「下方一格是什么 → 物品该去哪」抽成一张表，`SOLID → HOLD`（而不是 DROP）就是那一条。
 *
 * 表里不写「漏斗朝下」这一格：本插件的溜槽是纯竖直件，下方格若是漏斗会被
 * [LogisticsModule] 按容器/置物台/传送带分支先接走，走不到 HOLD。
 *
 * @author linmumua
 */
object ChuteLogic {

    /** 溜槽下方一格的类型（调用方按 [sinkFor] 的语义查出来；彼此互斥）。 */
    enum class Below {
        /** 另一节溜槽。 */
        CHUTE,

        /** 置物台。 */
        DEPOT,

        /** 传送带（本插件的带是带内库存，不是原版容器）。 */
        BELT,

        /** 原版容器（箱子 / 木桶 / 漏斗等 `Container`）。 */
        CONTAINER,

        /** 实心方块（原版 `Block.canSupportRigidBlock`）：物品必须**留在槽里等**，不许掉出去。 */
        SOLID,

        /** 空气 / 水 / 非实心（原版允许从槽底掉出）。 */
        OPEN,
    }

    /** 这一格溜槽里物品的去向。 */
    enum class Sink {
        TO_CHUTE,
        TO_DEPOT,
        TO_BELT,
        TO_CONTAINER,

        /** 下不去也吐不出：物品留在本格溜槽里，下一轮再试（原版返回 false 的那一支）。 */
        HOLD,

        /** 从槽底掉出为掉落物。 */
        DROP,
    }

    /** 下方一格是什么 → 物品去向。 */
    fun sinkFor(below: Below): Sink = when (below) {
        Below.CHUTE -> Sink.TO_CHUTE
        Below.DEPOT -> Sink.TO_DEPOT
        Below.BELT -> Sink.TO_BELT
        Below.CONTAINER -> Sink.TO_CONTAINER
        Below.SOLID -> Sink.HOLD
        Below.OPEN -> Sink.DROP
    }
}
