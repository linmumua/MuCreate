package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.listener.RegionDispatcher
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import org.bukkit.World
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin

/**
 * 装配后把**静态的那一份帆**逐玩家藏起来。
 *
 * ## 这解决的是"视觉重叠"，**不是**"清零真实 Display"
 *
 * [Player#hideEntity] 是**逐玩家、仅客户端**的隐藏：服务端那件 CE 家具、
 * 以及它的真实 `ItemDisplay` 根**依然存在**。所以本类只能回答
 * "玩家会不会同时看到两片帆"，**不能**用来宣称"本插件已零真实 Display"。
 *
 * 旧家具帆的根要真正消失，只有一条路：A4/A12 的迁移链路把它们换成六态方块载体
 * （`SailMigration.apply(world, x, y, z, entity, ClaimStore)`；
 * 归属**只能**由持久 `ClaimStore` 给出，不允许按现场 id/uuid 自行认领）。
 * 在那之前，未迁移的旧帆一律**保留 + 诊断**，见 [WindmillSailRender] 的 `resolveStatics`。
 *
 * ## 为什么必须藏
 *
 * 原版 `assemble()` 会把方块从世界里删掉再变成 contraption；旧家具帆我们不动它
 * （删了就要面对掉物品 / 崩服丢结构，而且归属不由本插件认定），所以装配后世界里
 * **同时存在两份帆**：静止的原家具 + 我们新生成的旋转展示实体。不藏就是两片帆重叠、
 * 一片在转一片不动，玩家一眼就看出是假的。这是本功能能不能用的关键。
 *
 * ## 采用的手段：只藏**视觉基实体**，不动碰撞与交互
 *
 * CE 家具在服务端是**一组**真实实体：
 *
 * - **基实体**（`ItemDisplay`，`CraftEngineFurniture.isFurniture(e)` 为 true）：负责画外观；
 * - **collider 实体**（`isCollisionEntity(e)`）：负责碰撞箱；
 * - **interactable / seat 实体**：负责右键交互。
 *
 * 三者是独立实体，所以用 Bukkit 的 `player.hideEntity(plugin, e)` **只对基实体下手**，
 * 就得到"看不见、但踩得住、敲得动"的结果 —— 碰撞箱和交互都还在，玩家仍能站上去、
 * 仍能拆掉这台风车。这比 CE 的 `Furniture#hide(Player)` 更合适：那个会连 hitbox 一起藏，
 * 玩家会直接穿过帆、也点不到它。
 *
 * ## 为什么不用 `Furniture#hide(Player)`
 *
 * CE 的逐玩家可见性 API 收的是 CE 自己的 `Player` 接口。`craft-engine-bukkit` / `-core`
 * 的公开 API 里**没有**把 Bukkit `Player` 换成 CE `Player` 的入口（`CraftEngine` 只暴露
 * `furnitureManager()`，没有 playerManager），所以这条路在本插件的编译期就拿不到对象，
 * 不能依赖。
 *
 * ## 为什么每 [SWEEP_INTERVAL_TICKS] tick 要复查一次
 *
 * `hideEntity` 是**按会话**的：玩家重登、客户端重新进入跟踪范围、CE 自己 `refresh()`
 * 重发一遍家具元数据，都可能让静态帆"又出现"。所以不做一次性隐藏，而是用
 * `player.canSee(e)` 做**幂等复查**：已经看不见的玩家一个包都不发，只有真的又看见了才补一次
 * `hideEntity`。这样重登、区块重载、CE 刷新都能自愈。
 *
 * ## 这不是"闪烁的修法"，只是自愈复查
 *
 * 复查间隔**不许**被压到每 tick：把 `SWEEP_INTERVAL_TICKS` 改成 1 只会掩盖
 * "两套帆同时存在"这个真问题 —— 它会持续产生 hideEntity 包，而且旧家具根仍然真实存在。
 * 真正的解法只有一条：可信迁移（见 [com.linmumua.mucreate.sail.SailMigration]）。
 * 复查的职责仅是"已经藏住的别再冒出来"。
 *
 * ## 句柄失效必须重新解析
 *
 * 归一化后的视觉基实体是**真实实体**：区块卸载会回收它，CE `refresh()` 会重建出
 * **另一个**实体。缓存里那一个 `isValid == false`，而 [sweep] 对失效实体直接跳过 ——
 * 不重新解析的话，静态帆会永久重现、和新 packet 帆叠成两片。
 * 所以 [needsResolve] 把"缓存层"这件事显式化，由 [com.linmumua.mucreate.windmill.WindmillSailRender]
 * 按 [STATIC_RESOLVE_INTERVAL_TICKS] 重解析。
 *
 * @author linmumua
 */
object WindmillSailsHider {

    /** 可见性复查间隔（tick）。1 秒一次足够，且几乎不产生发包。**不要**改成 1。 */
    const val SWEEP_INTERVAL_TICKS: Long = 20L

    /**
     * 重新解析视觉基实体的间隔（tick）：5 秒一次。
     *
     * 只在句柄**已失效**时才真的去 `getNearbyEntities`（见 [needsResolve]），
     * 所以这个间隔只是"多久检查一次句柄是否过期"，本身不产生发包。
     */
    const val STATIC_RESOLVE_INTERVAL_TICKS: Long = 100L

    /** 在方块中心多大范围内找家具基实体（格，半边长）。半个方块即可，留点余量。 */
    private const val SEARCH_RADIUS: Double = 0.75

    /**
     * 缓存的视觉基实体句柄是否需要**重新解析**。
     *
     * 纯函数（不碰实体），因为两种"要重解析"的成因都只在布尔上体现：
     * - 从来没解析到过（装配时区块还没加载 / 家具还没生成）；
     * - 解析到过，但那个实体已经失效（区块卸载回收，或 CE `refresh()` 换了一个实体）。
     *
     * 反过来"有句柄且有效"就**不该**重解析：每轮都 `getNearbyEntities` 是纯浪费，
     * 而且会把同一个格上新出现的、属于别人的家具误认成我们的。
     *
     * @param hasHandle 缓存里是否有句柄
     * @param handleValid 该句柄当前是否有效（`Entity.isValid`）
     */
    fun needsResolve(hasHandle: Boolean, handleValid: Boolean): Boolean = !hasHandle || !handleValid

    /**
     * 在 [cell] 所在区域线程上解析出那格帆的**视觉基实体**。
     *
     * `getNearbyEntities` 必须在拥有该区块的线程上调用（Folia），所以本函数由调用方
     * 用 [RegionDispatcher.runAt] 派发。找不到返回 null（帆被拆了 / 还没加载）。
     *
     * 只认 `isFurniture`：它对 collider / seat 返回 false，所以拿到的就是画外观那个。
     */
    fun findVisualEntity(world: World, cell: WindmillStructure.Pos): Entity? {
        val center = org.bukkit.Location(world, cell.x + 0.5, cell.y + 0.5, cell.z + 0.5)
        val nearby = runCatching {
            world.getNearbyEntities(center, SEARCH_RADIUS, SEARCH_RADIUS, SEARCH_RADIUS)
        }.getOrNull() ?: return null
        return nearby.firstOrNull { e ->
            runCatching { CraftEngineFurniture.isFurniture(e) }.getOrDefault(false)
        }
    }

    /**
     * 对 [player] 复查一遍 [visuals]：看得见就藏起来。
     *
     * **必须在 [player] 所属区域线程上调用**（`hideEntity` 要给他发包）。
     *
     * @param visuals 该结构所有帆的视觉基实体（由 [findVisualEntity] 解析后缓存）
     * @return 本次实际发出 `hideEntity` 的个数（诊断 / 单测用）
     */
    fun sweep(plugin: Plugin, player: Player, visuals: Collection<Entity>): Int {
        var hidden = 0
        for (e in visuals) {
            // 实体已失效（帆被拆 / 区块卸载重建）：跳过，调用方下一轮会重新解析。
            if (!e.isValid) continue
            val seen = runCatching { player.canSee(e) }.getOrDefault(false)
            if (!seen) continue
            val ok = runCatching { player.hideEntity(plugin, e) }.isSuccess
            if (ok) hidden++
        }
        return hidden
    }

    /**
     * 把之前藏起来的帆**还回去**（拆卸风车 / 轴承被拆 / 插件停用）。
     *
     * 与 [sweep] 对称：看不见的就 `showEntity`。必须在玩家所属区域线程上调用。
     *
     * @return 本次实际发出 `showEntity` 的个数
     */
    fun restore(plugin: Plugin, player: Player, visuals: Collection<Entity>): Int {
        var shown = 0
        for (e in visuals) {
            if (!e.isValid) continue
            val seen = runCatching { player.canSee(e) }.getOrDefault(true)
            if (seen) continue
            val ok = runCatching { player.showEntity(plugin, e) }.isSuccess
            if (ok) shown++
        }
        return shown
    }
}
