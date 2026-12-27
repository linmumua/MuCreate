package com.linmumua.mucreate.preview

import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.sail.SailCarrier
import com.linmumua.mucreate.sail.SailIdentity
import com.linmumua.mucreate.sail.SailState
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player

/**
 * 「右键把手里那件帆放到预览显示的那一格」—— 预览链路的收尾动作。
 *
 * ## 为什么这一段要给 A12 一个现成入口
 *
 * 帆的落地分成三段、各有明确归属：
 * 1. **落点**：A4 的 `SailPlacement.resolve`（经 [com.linmumua.mucreate.placement.PlacementHelper.resolveSail]），
 *    预览与放置共用；
 * 2. **写世界**：A4 的 [SailCarrier.place]，它明确**不扣物品**（见其 KDoc：扣物品属于交互链路）；
 * 3. **扣物品**：只能在"世界真的改了"之后 —— 这一段既不属于 A4 的载体层，也不该由 A12 在
 *    监听器里现写一遍（那样 A12 与 A7 就各有一份"什么算成功"的判据）。
 *
 * 本类就是第 3 段，加上"快照必须新鲜且对得上手持物"的前置。A12 的 PlaceByPreview 只需调用
 * [place] 并按 [Result] 决定是否 cancel 事件，不需要知道帆的任何细节。
 *
 * ## 线程
 *
 * 必须在玩家所在区域线程同步调用：写世界（[SailCarrier.place] 自己也会校验）与读手持物都是
 * 区域数据。跨区时返回 [Result.WrongThread]，世界与物品栏一个字节都没动。
 *
 * ## 失败一律不扣物品
 *
 * 每个失败分支都对应一个**世界没变**的事实，因此都不扣物品、都不覆盖原方块。
 * 反过来"先扣再放"会让 CE 未注册 / 区域不对 / 目标被占这几种情况下白吃玩家的帆。
 *
 * @author linmumua
 */
object SailPreviewPlacement {

    /** 一次"按预览放帆"的结果。每个失败分支都可区分，便于精确日志与提示。 */
    sealed interface Result {
        /**
         * 已经放下并登记（[sail] 是权威记录），物品已按需扣除。
         *
         * 顺带把预览收起了：帆已经落地，幽灵模型再停在同一格就是"刚放下的东西上又叠了一层"。
         * 这是幂等操作，A12 在事件末尾再调一次 [PlacementPreview.hide] 也无副作用。
         */
        data class Placed(val sail: SailState) : Result

        /** 没有新鲜快照（玩家没在看预览 / 刚从别的物品切过来）：应让给 CE 的原生流程。 */
        data object NoSnapshot : Result

        /** 快照与手持物 / 世界对不上：同上，不当作"预览过的放置"。 */
        data object SnapshotMismatch : Result

        /** 当前线程不拥有目标格区域（Folia）：没有写世界。 */
        data object WrongThread : Result

        /** 目标格被别的方块占着：不覆盖、不扣物品。 */
        data object Occupied : Result

        /** CE 没有注册这个帆方块、或没有 `normal` 属性：配置缺口，不扣物品。 */
        data object NotRegistered : Result

        /** CE 拒绝把方块写进世界：不扣物品。 */
        data object Refused : Result
    }

    /**
     * 按预览快照放一片帆。
     *
     * @param player     放帆的玩家（手持物、游戏模式、所属区域线程都取自他）
     * @param world      右键点击所在世界
     * @param heldCeId   主手物品的 CE id（不含命名空间）；由调用方从 `CeItemId.of` 取
     * @param now        当前毫秒时刻，与 [PlacementPreview.tick] 的时钟同源
     */
    fun place(player: Player, world: World, heldCeId: String?, now: Long): Result {
        val identity = SailIdentity.fromCeId(heldCeId) ?: return Result.SnapshotMismatch
        val snapshot = PlacementPreview.sailTargetOf(player.uniqueId, now) ?: return Result.NoSnapshot
        // 世界 / 手持件必须都对得上：快照可能来自上一件物品、或玩家刚换了世界。
        if (snapshot.world != world.name || snapshot.ceId != identity.ceId) return Result.SnapshotMismatch

        // 线程先行：跨区写世界会抛异常，扣物品则已经发生 —— 顺序反了就会出现"东西没放下、
        // 帆却少了一个"。因此这里先判线程，再判任何别的东西。
        val at = Location(world, snapshot.x.toDouble(), snapshot.y.toDouble(), snapshot.z.toDouble())
        if (!RegionDispatcher.ownsCurrentThread(at)) return Result.WrongThread

        return when (val placed = SailCarrier.place(world, snapshot.x, snapshot.y, snapshot.z, identity, snapshot.normal)) {
            is SailCarrier.PlaceResult.Placed -> {
                consumeHeldItem(player)
                PlacementPreview.hide(player)
                Result.Placed(placed.state)
            }
            SailCarrier.PlaceResult.Occupied -> Result.Occupied
            SailCarrier.PlaceResult.NotRegistered -> Result.NotRegistered
            SailCarrier.PlaceResult.MissingProperty -> Result.NotRegistered
            SailCarrier.PlaceResult.CeRefused -> Result.Refused
            SailCarrier.PlaceResult.WrongThread -> Result.WrongThread
        }
    }

    /**
     * 扣一个手持帆；创造模式不扣（与 [com.linmumua.mucreate.placement.BlockPlacement] 同一口径）。
     *
     * 只在 [SailCarrier.place] 返回 `Placed` 之后调用。
     */
    private fun consumeHeldItem(player: Player) {
        if (player.gameMode == GameMode.CREATIVE) return
        val hand = player.inventory.itemInMainHand
        if (hand.amount <= 1) player.inventory.setItemInMainHand(null) else hand.amount = hand.amount - 1
    }
}
