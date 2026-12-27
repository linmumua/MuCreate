package com.linmumua.mucreate.listener

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 右键归属判定：手持 create 传动件时必须整体让给「预览快照 → 放置」。
 *
 * ## 回归背景（现场两句话，指向同一处判定）
 * - **「右键只有放置」**：`tryExtend` 曾在「命中引导但没放下去」时也返回 true，
 *   于是传动件上的摇曲柄 / 转速回显 / 打开存储全部失效；
 * - **「右键没法直接在预览的地方放置」**：修好上一处之后方向反了过来 ——
 *   玩家手持齿轮对准预览格右键，放置引导先按自己的「沿轴延伸格」口径放了一颗
 *   （与预览的助手格不是同一格）；引导拒绝时，被点格的
 *   `DrivetrainBehavior.onInteract` 又会消费右键并 cancel 事件，
 *   而 CE 的放置入口是 `HIGHEST + ignoreCancelled = true`，被取消后一次都不会跑。
 *
 * 所以「手持传动件」必须由 [InteractRoute.PlaceByPreview] 独占：延伸与行为派发都不参与。
 *
 * ## 为什么钉住的是路由而不是监听器本身
 * [BlockBehaviorListener.onInteract] 需要 `PlayerInteractEvent` 与在线世界才能跑，
 * 单测起不了服务器。能被单测钉死的是这次分叉的**唯一判定点** ——
 * [routeOf]。监听器里只有一处调用它，改坏那一处等价于改坏这里的返回值，
 * 而下面的用例已经把这个返回值的语义钉死了。
 *
 * 全部不碰服务器：判据只用到 [com.linmumua.mucreate.gear.GearType.byId]。
 *
 * @author linmumua
 */
class BlockBehaviorRouteTest {

    /** 典型传动件 id（小齿轮）。 */
    private val cogwheel = "cogwheel"

    /** 另一种传动件 id（传动杆）：同属 `GearType`，必须同样接管。 */
    private val shaft = "shaft"

    /**
     * 手持 create 传动件 → 只走快照放置，不碰放置引导。
     *
     * 改坏 `routeOf` 的判据（例如无条件返回 [InteractRoute.GuideThenBehavior]，
     * 也就是恢复到改动前「任何手持物都先试延伸」的行为），本用例立刻变红。
     */
    @Test
    fun `手持齿轮时只走快照放置不走延伸`() {
        assertEquals(
            InteractRoute.PlaceByPreview,
            routeOf(cogwheel),
            "手持传动件右键必须只做快照放置；否则引导会先按沿轴格放，与预览不是同一格",
        )
    }

    /**
     * 所有传动件同一口径：不因为「这件 id 叫什么」而分叉。
     *
     * 这一条防的是「只对 cogwheel 特判」式的偷懒修法 ——
     * 那样手持传动杆 / 齿轮箱 / encased 变体时问题会原样复现。
     */
    @Test
    fun `所有传动件都走快照放置`() {
        assertEquals(InteractRoute.PlaceByPreview, routeOf(shaft), "传动杆也必须走快照放置")
        assertEquals(
            InteractRoute.PlaceByPreview,
            routeOf("andesite_encased_cogwheel"),
            "encased 变体同样是传动件，不能漏",
        )
        assertEquals(
            InteractRoute.PlaceByPreview,
            routeOf("andesite_encased_shaft"),
            "encased 传动杆同样是传动件，不能漏",
        )
    }

    /**
     * 空手：必须保留「右键摇曲柄」。
     *
     * 用户明确要求保留这一条（空手 / 拿非 create 物品右键仍可摇）。改坏 `routeOf` 为
     * 「一律 PlaceByPreview」（例如把 null 也当成手持传动件），本用例变红 ——
     * 现场表现会是「空手右键齿轮什么都不发生」。
     */
    @Test
    fun `空手仍然走延伸与行为派发以保留摇曲柄`() {
        assertEquals(
            InteractRoute.GuideThenBehavior,
            routeOf(null),
            "空手右键必须继续派发方块行为，否则摇曲柄失效",
        )
    }

    /**
     * 非传动件的 create 物品：维持原路径（它们由 CE 家具路径放置，不在本次改动范围内）。
     *
     * 这一条把判据钉在「是不是传动件」而不是「是不是 create 物品」上：
     * 若有人把判据放宽成 `CeItemId.of(...) != null`，`storage_box` 会被误判成
     * [InteractRoute.PlaceByPreview]，本用例变红，同时提醒「放宽判据会顺手挡掉
     * 手持任何 create 物品时的摇曲柄」。
     */
    @Test
    fun `非传动件的create物品维持原有路径`() {
        assertEquals(
            InteractRoute.GuideThenBehavior,
            routeOf("storage_box"),
            "存储箱等非传动件由 CE 家具路径放置，不能被这条分支接管",
        )
        assertEquals(
            InteractRoute.GuideThenBehavior,
            routeOf(""),
            "空白 id 不是传动件，必须回退到原路径",
        )
        assertEquals(
            InteractRoute.GuideThenBehavior,
            routeOf("not_a_create_part"),
            "未知 id 必须回退到原路径",
        )
    }
}
