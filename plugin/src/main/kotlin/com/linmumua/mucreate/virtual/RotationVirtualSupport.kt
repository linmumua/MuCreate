package com.linmumua.mucreate.virtual

/**
 * 旋转层迁移专用的**最小补充件**。
 *
 * 为什么不写进 `VirtualDisplay`：`virtual/` 下已有 9 个文件是三方迁移共用的地基，
 * 同时有别的代理在读它。这里只放旋转层真正缺、而地基刻意没提供的那**一个**能力，
 * 不改任何既有文件。
 *
 * ## 缺的是什么
 *
 * 原版 `Display` 的客户端插值窗口由**两个**字段共同描述：
 * ```
 * DATA_TRANSFORMATION_INTERPOLATION_DURATION_ID      插值时长
 * DATA_TRANSFORMATION_INTERPOLATION_START_DELTA_TICKS_ID  插值起点（delay）
 * ```
 * 客户端只在**收到 delay 字段的同步**时才把插值起点重置为当前 tick
 * （`Display#onSyncedDataUpdated` 里 `lerpStartTick = tickCount`）。
 * 也就是说：**光发改动的 `leftRotation` 不会重开插值窗口**，进度会一直钳在 1.0，
 * 画面就从"连续补间"退化成"一跳一跳的台阶"。
 *
 * 现有真实实体实现正是靠每帧重写一次 `setInterpolationDelay(0)`（值不变也会发包）
 * 来重开窗口的 —— 见 `SpinLayerDisplay.updateAngle`、`MotionDisplay.apply`、
 * `SpinDisplay.update` 三处的注释。而 [VirtualDisplay] 的所有 setter 都做了
 * 「值没变就不发包」的去重（这是它的性能前提，不能改），于是 `interpolationDelay = 0`
 * 只会在第一帧发一次，之后再不重发 —— 直接迁移就会丢掉重开窗口的语义。
 *
 * [forceInterpolationRestart] 就是补这一格：把 INTERP_START 槽位重新标脏，
 * 让 [VirtualEntityHub] 在下一帧的合并包里**再发一次**当前值（`0`）。
 * 值仍然是 `0`，只是"再同步一次"，因此与真实实体的 `setInterpolationDelay(0)` 逐字等价。
 *
 * 代价：每次更新多 1 个 Int 字段（约 6 字节）。相对整包 4 个变换分量仍是净减少。
 *
 * @author linmumua
 */
internal object RotationVirtualSupport {

    /**
     * 把插值起点字段重新标脏，强制下一次合并包重发它（等价 `Display#setInterpolationDelay(0)`）。
     *
     * 任意线程可调用；未登记/已移除的实体上是空操作（[VirtualEntityHub.markDirty] 自己会挡）。
     */
    fun forceInterpolationRestart(display: VirtualDisplay) {
        VirtualEntityHub.markDirty(display, listOf(VirtualMetadata.Slot.INTERP_START))
    }

    /**
     * 旋转层/外壳/运动层创建物品展示实体的**唯一入口**。
     *
     * 与直接调 [VirtualDisplay.item] 的差别只有三点，但每一点都是必须的：
     * 1. **后端不可用时明确失败**：先过 [VirtualEntityHub.requireAvailable]，
     *    由它按 [tag] 只播报一次真实原因。返回 `null` 就是失败 —— 调用方不得伪造成功，
     *    也不得回退真实 `ItemDisplay`（本插件的展示范围已全部改为纯发包）。
     * 2. **绑定区块**：这些实体表现的是「某个方块格」，区块卸载后必须由
     *    [VirtualEntityHub] 统一摘除（虚拟实体在服务端不存在，不会自己失效）。
     *    跟随玩家的实体（悬停面板/数值框/取放点）不要走这个入口。
     * 3. **可见性口径统一**：`visibleToAll()`，由 hub 按「同世界 + viewRange」收敛，
     *    与原来「`isVisibleByDefault` + 附近 showEntity」的实际可见集合相同。
     *
     * @param configure 外观初始化（在首次下发之前执行，与 `world.spawn` 的 consumer 同语义）
     * @return 句柄；后端不可用或创建失败时 `null`
     */
    fun createChunkBoundItem(
        world: org.bukkit.World,
        location: org.bukkit.Location,
        item: org.bukkit.inventory.ItemStack,
        tag: String,
        configure: VirtualDisplay.() -> Unit,
    ): VirtualDisplay? {
        if (!VirtualEntityHub.requireAvailable(tag)) return null
        val display = runCatching {
            VirtualDisplay.item(world, location, item) {
                configure(this)
                boundToChunk()
            }
        }.getOrNull() ?: return null
        display.visibleToAll()
        return display
    }
}
