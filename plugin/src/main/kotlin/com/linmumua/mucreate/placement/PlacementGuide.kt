package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.virtual.VirtualDisplay
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.BlockData
import org.bukkit.entity.BlockDisplay
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

// ---------------------------------------------------------------- 延伸点击的语义（纯判定，可单测）

/**
 * 一次延伸点击的最终处置。
 *
 * ## 为什么需要这个类型
 * [PlacementGuide.tryExtend] 只返回一个布尔值，而调用方（`BlockBehaviorListener`）把它理解为
 * 「这次点击归引导所有 → 取消原事件」。历史实现却把「命中但拒绝」也返回 true，
 * 于是只要准星瞄着一颗可延伸的齿轮，右键事件就被取消，
 * `DrivetrainBehavior`（摇曲柄 / 回显转速）、`StorageBehavior`（打开存储）、`SeatBehavior`（坐下）
 * 一次都收不到——现场表现就是「右键只有放置」。
 *
 * 所以这里把结论显式分成三态，并让「是否吞点击」只由 [consumesClick] 一处回答：
 * 只有 [Placed] 是 true，其余两种调用方都必须继续派发正常交互。
 *
 * 注意：这里说的是**点击归谁**，不是「有没有命中引导」。命中了引导但什么都没做，
 * 依然不算归引导——因为玩家失去了一次本该属于方块的交互，却什么也没换来。
 */
internal enum class ExtendOutcome {
    /**
     * 这次点击与放置引导无关：没有箭头状态、世界不符，或点的不是锚点齿轮 / 箭头格。
     *
     * 不吞点击：玩家可能只是路过，也可能点的是旁边另一颗齿轮，那一下右键理应按普通交互处理。
     */
    NotGuide,

    /**
     * 命中了引导，但**世界没有任何变更**：放置回调未注入、手持物不是锚点方块、
     * 摆放规则拒绝，或放置回调返回失败。
     *
     * 不吞点击：没有发生的事不该由引导「认领」。这不是审美问题——吞掉它就等于
     * 把同一颗方块上的曲柄 / 转速回显 / 存储交互一并吃掉，而玩家什么也没得到。
     * 项目内同样的口径见 `CustomBlockListener.onAttemptPlace`：
     * 「`placeAt` 返回 false …… 这种情况下不 cancel，玩家至少还能按老行为放下一个方块，
     * 而不是提示了一句、却什么都没发生。」
     */
    Refused,

    /**
     * 延伸放置**真的成功了**（放置回调返回 true，方块已落地、锚点已登记）。
     *
     * 必须吞点击：否则同一次右键会继续流到 CE 放置链与方块行为上，
     * 在刚落地的目标格再登记一次锚点，或者在锚点齿轮上再摇一次曲柄。
     */
    Placed,
    ;

    /**
     * 是否应取消原事件（= 吞掉这次右键）。
     *
     * 唯一口径：**只有真的放下去了才吞**。判断集中在这里，避免每个分支各写一个
     * `return true/false`、后续维护时又走样成「命中即消费」。
     */
    val consumesClick: Boolean get() = this == Placed
}

/**
 * 命中锚点后、调用放置回调前的准入判定（纯函数，不依赖 Bukkit，可单测）。
 *
 * 两条拒绝分支之所以都算「拒绝」而不是「已处理」，理由见 [ExtendOutcome.Refused]：
 * 它们都没有改动世界，调用方必须继续派发原有交互。
 *
 * 拒绝是**静默**的：本判定不向玩家输出任何文字（右键链路的反馈只有箭头的有无与放置成功的一声轻响），
 * 唯一后果是「这一下右键不归引导、世界保持原样」。
 *
 * [verdict] 是惰性求值的：手持物不匹配时直接短路，不会平白做 6 次邻居查询——
 * 而「手持物不匹配」恰恰是右键传动件时最常见的一次进入（玩家空手 / 拿着别的工具）。
 *
 * @param heldCeId   主手物品的 CE id；null 表示空手或非 CE 物品
 * @param anchorCeId 锚点方块的 CE id（[PlacementGuide.ArrowState.ceId]）
 * @param verdict    摆放规则校验；只有手持物匹配时才会被调用
 * @return true 表示拒绝，调用方必须**不吞点击**地结束本次尝试；
 *         false 表示前置条件全部满足、可以调用放置回调
 */
internal fun isExtendRefused(
    heldCeId: String?,
    anchorCeId: String,
    verdict: () -> PlacementRules.Verdict,
): Boolean {
    // 与 Create 一致：手里拿着同一个方块才能沿轴延伸（encased 变体算不同 id，各自延伸自己）。
    // 不匹配说明玩家不是来延伸的——他要的是右键这颗方块本身，所以不消费点击。
    if (heldCeId != anchorCeId) return true
    return !verdict().allowed
}

/**
 * 放置回调返回后，把「有没有真的放下去」翻译成最终结论（纯函数，可单测）。
 *
 * 单列出来的原因：这是最后一道语义关口。历史实现无条件 `return true`，
 * 连放置失败都被当成「已处理」——玩家既没看到方块，也失去了原有交互。
 */
internal fun outcomeAfterPlace(placed: Boolean): ExtendOutcome =
    if (placed) ExtendOutcome.Placed else ExtendOutcome.Refused

/**
 * 放置引导：瞄准齿轮时在轴向空位显示箭头，点击即沿该方向延伸放置。
 *
 * 设计口径（对标 Create）：
 * 1. 箭头只出现在**轴向**相邻位（齿轮的自转轴方向），因为沿轴延伸才构成同一传动链；
 * 2. 箭头本身不可见碰撞，不占方块，只是一个非持久的展示实体；
 * 3. 点击箭头走与普通放置**完全相同**的校验（PlacementRules），不绕过任何规则；
 * 4. 箭头用方块模型渲染（项目无粒子先例，且粒子不可点击）。
 *
 * ## 渲染实现与当前开关
 *
 * 箭头视觉**只**走 [VirtualDisplay]（发包虚拟实体，服务端世界里没有它，`/kill` 打不到）。
 * 发包后端不可用时直接不显示并留 debug 诊断，**没有**真实 [BlockDisplay] 兜底路径
 * （r18 冻结目标：本插件所属真实 Display 归零，不接受"休眠的降级分支"）。
 *
 * **注意 [SHOW_ARROW] 当前为 `false`**：产品上已经去掉绿色玻璃箭头（延伸落点由
 * [com.linmumua.mucreate.preview.PlacementPreview] 显示），所以 [respawnArrow] 在
 * `if (!SHOW_ARROW) return` 处就返回、根本不会创建视觉。
 *
 * 为什么用方块模型而不是 Interaction + ItemDisplay：
 * - 展示实体天生无碰撞、无声音、可通过 `viewRange` 收窄可见距离，
 *   且数量极少（每个玩家至多一个），比"粒子 + 隐形交互实体"更省且更好调试；
 * - 粒子既不能表达"这一格可以放"，也无法命中点击。
 *
 * 为什么用注入回调而不是直接查 [com.linmumua.mucreate.model.TrackerRegistry]：
 * - 本类只做"看哪里 → 箭头在哪 → 能不能放"的纯引导，不认识锚点表与 CE 家具 API；
 * - 锚点查询（[setLookup]）与真正放置（[setPlacer]）由主类注入，
 *   这样 CE 换实现时只改主类，引导逻辑不动。
 *
 * Folia 兼容：所有实体创建/销毁/变换更新都经 [RegionDispatcher] 切到拥有该位置的区域线程；
 * [tick] 与 [tryExtend] 期望被调用在**玩家所在区域线程**上（由调度层/事件层保证）。
 *
 * @author linmumua
 */
class PlacementGuide(
    private val plugin: Plugin,
    private val logger: Logger,
) {

    /**
     * 传动件查询结果。
     *
     * @param type 传动件类型（决定尺寸校验与放置规则）
     * @param axis 该方块的自转轴（决定延伸方向）
     * @param ceId 该方块的 CE id（如 `cogwheel`、`andesite_encased_shaft`），
     *             延伸放置时要用**它**而不是基础类型，否则 encased 变体会退化成裸齿轮
     */
    data class GearQuery(val type: GearType, val axis: GearAxis, val ceId: String)

    /**
     * 玩家当前箭头指向的目标。
     *
     * 用 data class 而非可变对象：`tick` 靠**值相等**判断"位置没变"，值相等就完全不触碰实体，
     * 避免每 tick 重建或每 tick 写一次 transformation。
     *
     * 坐标有两组，**必须都参与相等性**：
     * - [x]/[y]/[z]：箭头所在的**空格**，也就是延伸放置的落点；
     * - [gearX]/[gearY]/[gearZ]：锚点齿轮本身。
     * 点击判定必须用齿轮坐标 —— 箭头那一格是空的，客户端射线打不到，右键命中的永远是齿轮
     * （见 [tryExtend]）。少了齿轮坐标，换一颗齿轮而落点恰好相同时不会重建箭头，
     * 点击"新齿轮"就会沿用旧锚点的 ceId/轴向。
     */
    private data class ArrowState(
        /** 世界名（与 [GearQuery] 同口径，避免持有 World 引用） */
        val world: String,
        /** 箭头所在方块坐标（= 延伸放置的落点） */
        val x: Int,
        val y: Int,
        val z: Int,
        /** 锚点齿轮所在方块坐标（= 右键实际命中的那一格） */
        val gearX: Int,
        val gearY: Int,
        val gearZ: Int,
        /** 锚点方块的 CE id，延伸时要求主手同名 */
        val ceId: String,
        /** 轴向，延伸时原样透传给 placer */
        val axis: GearAxis,
        /** 锚点类型，用于 PlacementRules 校验 */
        val type: GearType,
    )

    /**
     * 一个玩家当前的箭头实体**及其生成时的坐标**。
     *
     * 为什么把坐标一起存下来：[removeEntity] 必须在拥有该位置的区域线程上 remove，
     * 而 Folia 下**读** `display.location` 本身就是跨区读（会抛异常被 runCatching 吞掉，
     * 结果实体没删掉、永久泄漏）。所以坐标在 spawn 时就记在这里，删除时只读这份副本。
     *
     * [display] 与 [virtual] 互斥：优先走发包虚拟实体，ProtocolLib / NMS 不可用时回退真实
     * [BlockDisplay]（见 [respawnArrow]）。
     */
    private class ArrowHandle(
        val display: BlockDisplay?,
        val virtual: VirtualDisplay?,
        val loc: Location,
    ) {
        /** 箭头是否还活着；虚拟实体被摘除 / 真实实体被区块卸载时转 false。 */
        val isValid: Boolean
            get() = virtual?.isValid ?: runCatching { display?.isValid == true }.getOrDefault(false)
    }

    /** 每个玩家当前的箭头目标（与 [arrows] 一一对应）。 */
    private val states = ConcurrentHashMap<UUID, ArrowState>()

    /** 每个玩家当前的箭头实体（含生成时坐标，删除时不再读实体位置）。 */
    private val arrows = ConcurrentHashMap<UUID, ArrowHandle>()

    /**
     * 正在异步生成箭头的玩家 → 标记时刻（毫秒）。
     *
     * 为什么要带时刻：清理在 `runAtSmart` 的 finally 里，若那个任务**永远不执行**
     * （例如插件停用、区域线程被回收），UUID 会永久卡在集合里，该玩家的箭头再也不出现。
     * 因此超过 [SPAWN_TIMEOUT_MILLIS] 的标记视为失效，下次 tick 直接接管。
     */
    private val spawning = ConcurrentHashMap<UUID, Long>()

    /** 传动件查询函数，由主类注入；为 null 时本类整体静默（不产生任何箭头）。 */
    private var lookup: ((world: String, x: Int, y: Int, z: Int) -> GearQuery?)? = null

    /** 延伸放置的执行回调，由主类注入；为 null 时点击不放置（静默放弃，不吞点击）。 */
    private var placer: ((player: Player, target: Location, ceId: String, axis: GearAxis, face: BlockFace) -> Boolean)? = null

    /**
     * 该格是否有已登记的家具（CE 家具在服务端是空气）。
     *
     * 两处用：准星射线在家具格停下（否则射线穿过齿轮打到后面的方块，箭头永远不出现）；
     * 选箭头落点时把家具格当作被占。由主类注入，未注入时视为没有家具。
     */
    private var furnitureAt: ((world: String, x: Int, y: Int, z: Int) -> Boolean)? = null

    /** 箭头方块外观：半透明绿玻璃，像"可放置指示块"。仅创建一次，setBlock 时 clone。 */
    private val arrowBlockData: BlockData by lazy { Material.LIME_STAINED_GLASS.createBlockData() }

    /**
     * 注入传动件查询函数。由主类在装配阶段调用一次。
     *
     * @param lookup 按坐标查传动件；返回 null 表示该格不是传动件（本类随即清除箭头）
     */
    fun setLookup(lookup: (world: String, x: Int, y: Int, z: Int) -> GearQuery?) {
        this.lookup = lookup
    }

    /**
     * 注入延伸放置的执行回调。
     *
     * 本类只判断可行性，真正的放置（CE 家具 / 方块 + 锚点注册 + 传动网重算）
     * 由主类实现，因为它才知道当前用哪套落地方式。回调在**目标方块所属区域线程**上调用。
     *
     * @param placer 参数依次为：玩家、目标方块位置（最小角坐标，与 [Block.getLocation] 同口径）、
     *               CE id、轴向、延伸方向（从锚点指向目标格）；返回 true 表示已放置成功
     */
    fun setPlacer(placer: (player: Player, target: Location, ceId: String, axis: GearAxis, face: BlockFace) -> Boolean) {
        this.placer = placer
    }

    /** 注入家具格查询（见 [furnitureAt]）。 */
    fun setFurnitureLookup(lookup: (world: String, x: Int, y: Int, z: Int) -> Boolean) {
        this.furnitureAt = lookup
    }

    /**
     * 延伸查询结果：锚点信息 + 箭头落点。
     *
     * 放置预览与家具点击都用它，与 [tick] 画箭头是同一套计算，所以三者不会指向不同的格。
     */
    data class ExtendTarget(val gear: GearQuery, val x: Int, val y: Int, val z: Int)

    /**
     * (x, y, z) 处的传动件沿轴可延伸到哪一格；不是传动件或两侧都被占返回 null。
     *
     * 读目标格方块，须在该区域线程上调用（与 [tick] 同约定）。
     */
    fun extendTargetFor(world: World, x: Int, y: Int, z: Int): ExtendTarget? {
        val info = lookup?.invoke(world.name, x, y, z) ?: return null
        val target = pickTarget(world, world.getBlockAt(x, y, z), info.axis) ?: return null
        return ExtendTarget(info, target.x, target.y, target.z)
    }

    /**
     * 点击家具格 (x, y, z) 时的沿轴延伸（由家具点击监听在路由为 EXTEND 后调用）。
     *
     * 与 [tryExtend] 同一套校验与放置回调，区别是不依赖上一 tick 的箭头状态，
     * 而是当场重算一次 [extendTargetFor]，保证与预览看到的落点一致。
     *
     * @return true 表示已放置
     */
    fun extendAt(player: Player, world: World, x: Int, y: Int, z: Int): Boolean {
        val place = placer ?: return false
        val ext = extendTargetFor(world, x, y, z) ?: return false
        val verdict = PlacementRules.validate(ext.gear.type, ext.gear.axis) { dx, dy, dz ->
            lookup?.invoke(world.name, ext.x + dx, ext.y + dy, ext.z + dz)
                ?.let { PlacementRules.Placed(it.type, it.axis) }
        }
        // 规则拒绝时世界没有任何变更：不放、也不输出任何文字，把这一下点击还给方块本身。
        if (!verdict.allowed) return false
        val face = FurniturePlacementPlan.extendFace(x, y, z, ext.x, ext.y, ext.z)
        val target = Location(world, ext.x.toDouble(), ext.y.toDouble(), ext.z.toDouble())
        val ok = runCatching { place(player, target, ext.gear.ceId, ext.gear.axis, face) }
            .onFailure { logger.warning("[place-guide] 延伸放置异常: ${it.message}") }
            .getOrDefault(false)
        if (ok) {
            feedback(player)
            clear(player)
        }
        return ok
    }

    /**
     * 每 tick 由 HoverTicker 或独立任务调用：根据玩家视线更新箭头。
     *
     * 调用约定：必须在玩家所在区域线程上调用（与 [com.linmumua.mucreate.hover.HoverPanelRenderer.tick] 一致）。
     *
     * @param player 目标玩家
     */
    fun tick(player: Player) {
        val query = lookup ?: return
        runCatching {
            val world = player.world

            // 射线检测：与悬停面板同口径（12 格、忽略液体、跳过可穿透方块），并在已登记的家具格停下
            // ——齿轮是 CE 家具，服务端那一格是空气，只查方块的话射线会穿过齿轮
            val aim = AimTrace.aim(player, MAX_DISTANCE) { x, y, z -> isFurniture(world.name, x, y, z) }
            if (aim == null) {
                clear(player)
                return
            }
            val gear = world.getBlockAt(aim.x, aim.y, aim.z)

            val info: GearQuery = query(world.name, gear.x, gear.y, gear.z) ?: run {
                clear(player)
                return
            }

            val target = pickTarget(world, gear, info.axis)
            if (target == null) {
                // 轴向两侧都被占：没有可延伸的空位，与"没瞄准"同样处理
                clear(player)
                return
            }

            val next = ArrowState(
                world = world.name,
                x = target.x, y = target.y, z = target.z,
                gearX = gear.x, gearY = gear.y, gearZ = gear.z,
                ceId = info.ceId, axis = info.axis, type = info.type,
            )
            val prev = states[player.uniqueId]
            val live = arrows[player.uniqueId]?.isValid == true

            // 目标没变且实体还在（或正在生成）→ 什么都不做：不重建、不写 transformation
            if (prev == next && (live || isSpawning(player.uniqueId))) return

            states[player.uniqueId] = next
            respawnArrow(player, next)
        }.onFailure { logger.fine("[place-guide] tick 跳过: ${it.message}") }
    }

    /**
     * 玩家点击某方块时调用。若点击的是**锚点齿轮**（或箭头所在格），则尝试沿该方向延伸放置。
     *
     * 为什么点击判定认的是**齿轮**而不是箭头：箭头画在齿轮轴向相邻的**空格**里
     * （[pickTarget] 只返回 `isEmpty` 的格子），客户端射线穿不过空气，右键命中的永远是
     * 那颗齿轮本身。旧实现拿 clicked 与箭头空格比较，恒不相等，整条延伸链路永远返回 false。
     * 保留"点击箭头格"这一条只是为了向后兼容，正常玩法下不会命中。
     *
     * ## 返回值语义（本方法最容易写错的地方）
     * 返回值只回答一个问题：**这次点击要不要从调用方手里吞掉**（调用方据此取消原事件）。
     * 因此它不能表示「我命中了引导」，只能表示「我真的放下去了」：
     * - 命中但拒绝（[ExtendOutcome.Refused]）→ false。世界没有任何变更，
     *   调用方必须继续派发原有交互（摇曲柄 / 回显转速 / 打开存储 / 坐下）；
     * - 真的延伸成功（[ExtendOutcome.Placed]）→ true。必须取消事件，
     *   否则 CE 还会按自己的口径再放一颗，或在锚点方块上再摇一次曲柄。
     *
     * 历史回归：这里曾对「手持物不符」「规则拒绝」「放置失败」一律返回 true，
     * 而 [tick] 生成箭头状态时**完全不看手持物**——于是玩家瞄着任何一排传动件右键，
     * 事件都会被取消，行为派发一次都跑不到，现场就是「右键只有放置」。
     * 副作用也解释了「为什么不是每次都坏」：轴向两侧都被占时 [tick] 不会建状态，
     * [tryExtend] 在第一个 `?: return false` 就退出，右键自然恢复。
     *
     * 调用约定：需在玩家所在区域线程上调用；目标格通常与之同区，
     * 跨区时会退化为"仅校验不放置"（记录 debug 日志），不会跨线程写方块。
     *
     * @return true 表示**已放置成功**，调用方应取消原事件；false 表示本次没有放下任何东西，
     *         调用方必须继续派发正常交互
     */
    fun tryExtend(player: Player, clicked: Block): Boolean {
        // 没有箭头状态 = 准星不在任何可延伸的传动件上，这次点击与引导无关
        val state = states[player.uniqueId] ?: return ExtendOutcome.NotGuide.consumesClick
        if (clicked.world.name != state.world) return ExtendOutcome.NotGuide.consumesClick

        // 主判定：点到锚点齿轮即延伸；次判定：点到箭头空格（向后兼容，正常不会命中）
        val onGear = clicked.x == state.gearX && clicked.y == state.gearY && clicked.z == state.gearZ
        val onArrow = clicked.x == state.x && clicked.y == state.y && clicked.z == state.z
        if (!onGear && !onArrow) return ExtendOutcome.NotGuide.consumesClick

        // 回调没注入 = 引导根本没接通，这一下不可能放下任何东西。
        // 仍然按「拒绝」返回（不吞点击）：否则玩家连原有交互都拿不到。
        val place = placer ?: return ExtendOutcome.Refused.consumesClick

        // 手持物不符 / 摆放规则不过都在 isExtendRefused 里判定；
        // verdict 是惰性的，手持物不匹配时不会白做 6 次邻居查询。
        val refused = isExtendRefused(
            heldCeId = ceIdOf(player.inventory.itemInMainHand),
            anchorCeId = state.ceId,
        ) {
            // 与普通放置完全同一套规则：正交相邻必须同尺寸，沿轴方向不校验
            PlacementRules.validate(state.type, state.axis) { dx, dy, dz ->
                lookup?.invoke(state.world, state.x + dx, state.y + dy, state.z + dz)
                    ?.let { PlacementRules.Placed(it.type, it.axis) }
            }
        }
        if (refused) {
            // 拒绝分支统一不吞点击：世界没有变化，这次右键仍属于方块自己的交互。
            // 这里刻意不按"手持物是否相同"再分叉——放置被规则拒绝时，玩家同样没得到任何结果，
            // 不该再额外损失一次交互（口径与 CustomBlockListener.onAttemptPlace 的"没放就不 cancel"一致）。
            // 也刻意不输出聊天文字：右键只负责放置，拒绝就是「什么都没发生」。
            return ExtendOutcome.Refused.consumesClick
        }

        val world = clicked.world
        val target = Location(world, state.x.toDouble(), state.y.toDouble(), state.z.toDouble())
        val face = FurniturePlacementPlan.extendFace(state.gearX, state.gearY, state.gearZ, state.x, state.y, state.z)
        val ok = runCatching { place(player, target, state.ceId, state.axis, face) }.getOrDefault(false)

        if (ok) {
            feedback(player)
            // 箭头让位：下一 tick 会在新的前沿（再往前一格）重新生成
            clear(player)
        }
        return outcomeAfterPlace(ok).consumesClick
    }

    /**
     * 清理某玩家的箭头状态与实体（视线离开锚点 / 放置成功 / 玩家退出时）。
     *
     * 本方法既是 `PlayerQuitEvent` 的清理入口（见 `HoverTicker.onQuit`），
     * 也是 [tick] 里"视线离开锚点"的清理入口。
     */
    fun clear(player: Player) {
        val id = player.uniqueId
        states.remove(id)
        spawning.remove(id)
        removeArrow(player)
    }

    /** 插件关闭时清理全部。 */
    fun shutdown() {
        val all = arrows.values.toList()
        arrows.clear()
        states.clear()
        spawning.clear()
        for (handle in all) {
            removeEntity(handle)
        }
    }

    // ---------------------------------------------------------------- 内部实现

    /**
     * 选箭头落点：优先轴向正方向，被占则退到反方向；两侧都占返回 null。
     *
     * 只取**轴向**，因为正交相邻的齿轮是啮合关系，不是同一条传动链。
     *
     * 计算本身已并入 [PlacementHelper.axisExtension]（放置助手与放置预览共用同一份规则），
     * 这里只负责把"这一格是什么"翻译成 [PlacementHelper.Cell]：
     * 轴向相邻格必须是空格且没有登记家具/传动件。
     */
    private fun pickTarget(world: World, gear: Block, axis: GearAxis): Block? {
        val (x, y, z) = PlacementHelper.axisExtension(gear.x, gear.y, gear.z, axis) { cx, cy, cz ->
            val info = lookup?.invoke(world.name, cx, cy, cz)
            PlacementHelper.Cell(
                ceId = info?.ceId,
                gear = info?.let { PlacementRules.Placed(it.type, it.axis) },
                replaceable = world.getBlockAt(cx, cy, cz).isEmpty && !isFurniture(world.name, cx, cy, cz),
            )
        } ?: return null
        return world.getBlockAt(x, y, z)
    }

    private fun isFurniture(world: String, x: Int, y: Int, z: Int): Boolean =
        furnitureAt?.invoke(world, x, y, z) == true

    /**
     * 在 [state] 位置重建箭头：先销毁旧实体，再在新位置生成。
     *
     * 为什么不是 teleport：Folia 不支持把实体跨区域搬走，而箭头会随视线的变化在相邻格里移动，
     * 相邻格可能属于另一个区域。重建只在**目标变化时**发生（不是每 tick），代价可忽略。
     */
    private fun respawnArrow(player: Player, state: ArrowState) {
        removeArrow(player)
        // 用户要求去掉绿色玻璃箭头：延伸落点已由放置预览直接显示，这里只保留状态（tryExtend 仍用它），不再生成实体。
        if (!SHOW_ARROW) return
        val id = player.uniqueId
        val stamp = System.currentTimeMillis()
        if (!markSpawning(id, stamp)) return

        val world = player.world
        val loc = Location(world, state.x.toDouble(), state.y.toDouble(), state.z.toDouble())
        RegionDispatcher.runAtSmart(plugin, loc) {
            try {
                // 期间目标又变了：交给下一次 tick 处理，避免在旧位置留实体
                if (states[id] != state) return@runAtSmart
                // 发包虚拟实体：服务端不生成实体，`/kill` 打不到，也不占实体追踪表。
                // 不可用时**不生成真实 BlockDisplay 兜底**（r18 冻结目标：本插件真实 Display 归零），
                // 只留 debug 诊断 —— 箭头是纯提示，缺它不影响放置本身。
                val virtual = VirtualDisplay.block(world, loc, arrowBlockData.clone()) {
                    transformation = arrowTransformation()
                    viewRange = VIEW_RANGE
                    // 等价 isVisibleByDefault = true
                    visibleToAll()
                    label = "place-guide:${player.name}"
                }
                if (virtual == null) {
                    logger.fine("[place-guide] 发包后端不可用，本次不显示箭头（不回退真实 BlockDisplay）")
                    return@runAtSmart
                }
                val handle = ArrowHandle(null, virtual, loc)
                // 覆盖前先收掉可能残留的旧实体，避免 arrows 被覆盖后旧实体永久泄漏
                arrows.put(id, handle)?.let { old -> removeEntity(old) }
            } catch (t: Throwable) {
                // 展示实体创建失败属于可降级情形（例如区块正在卸载）：不上报警告，只留 debug
                logger.fine("[place-guide] 生成箭头失败: ${t.message}")
            } finally {
                // 只删自己这一次的标记：可能已被超时接管，删掉别人的标记会让两代生成并行
                spawning.remove(id, stamp)
            }
        }
    }

    /**
     * 标记"该玩家正在生成箭头"。已有**未失效**标记时返回 false（本次跳过）。
     *
     * 失效判定见 [SPAWN_TIMEOUT_MILLIS]：任务若不执行（插件停用 / 区域线程被回收），
     * finally 永远不跑，标记必须能自己过期，否则该玩家的箭头永久不再出现。
     *
     * @param stamp 本次标记的时刻，调用方在 finally 里用同一个值做条件删除
     */
    private fun markSpawning(id: UUID, stamp: Long): Boolean {
        val existing = spawning.putIfAbsent(id, stamp) ?: return true
        if (stamp - existing <= SPAWN_TIMEOUT_MILLIS) return false
        // 失效标记：直接接管（并发下 replace 失败也无妨，标记本身会再次过期）
        spawning.replace(id, existing, stamp)
        return true
    }

    /** 该玩家是否有**未失效**的生成进行中；顺带清掉过期标记。 */
    private fun isSpawning(id: UUID): Boolean {
        val since = spawning[id] ?: return false
        if (System.currentTimeMillis() - since <= SPAWN_TIMEOUT_MILLIS) return true
        spawning.remove(id, since)
        return false
    }

    /**
     * 缩放 0.4 并把 1×1×1 的方块挪到格子中心（显示实体的变换是 位移 × 旋转 × 缩放，
     * 缩放以实体位置为原点，所以位移取 (1 - 0.4) / 2 = 0.3）。
     */
    private fun arrowTransformation(): Transformation {
        val shift = (1.0f - SCALE) / 2.0f
        return Transformation(
            Vector3f(shift, shift, shift),
            Quaternionf(),
            Vector3f(SCALE, SCALE, SCALE),
            Quaternionf(),
        )
    }

    /** 销毁某玩家的箭头实体（线程安全：切到**记录下来的**坐标所在区域再 remove）。 */
    private fun removeArrow(player: Player) {
        val handle = arrows.remove(player.uniqueId) ?: return
        removeEntity(handle)
    }

    /**
     * 在实体所属区域的线程上销毁它；任何异常都吞掉（区块已卸载等情况）。
     *
     * 坐标必须由调用方传入（spawn 时记下的副本），**不能**在这里读 `display.location`：
     * Folia 下那是跨区读，会抛 `IllegalStateException` 并被 runCatching 吞掉，
     * 表现就是实体没删掉、箭头永久泄漏。
     *
     * 虚拟实体的 [VirtualDisplay.remove] 本身可在任意线程调用（它只给已下发的玩家发销毁包），
     * 因此不需要再派发到区域线程。
     */
    private fun removeEntity(handle: ArrowHandle) {
        val virtual = handle.virtual
        if (virtual != null) {
            runCatching { virtual.remove() }
            return
        }
        val display = handle.display ?: return
        runCatching {
            RegionDispatcher.runAtSmart(plugin, handle.loc) { runCatching { display.remove() } }
        }.onFailure { logger.fine("[place-guide] 清理箭头失败: ${it.message}") }
    }

    /** 成功反馈：一个短促的"咔哒"声，玩家所在区域线程上播放。 */
    private fun feedback(player: Player) {
        runCatching {
            RegionDispatcher.runAtSmart(plugin, player.location) {
                runCatching { player.playSound(player.location, Sound.BLOCK_LEVER_CLICK, 0.6f, 1.4f) }
            }
        }
    }

    /** 取物品的 CE id（不含命名空间），口径见 [com.linmumua.mucreate.gear.CeItemId]。 */
    private fun ceIdOf(item: ItemStack?): String? = com.linmumua.mucreate.gear.CeItemId.of(item)

    companion object {
        /** 射线最大距离（格），与悬停面板保持一致。 */
        const val MAX_DISTANCE = 12.0

        /** 箭头缩放（1 格 = 1.0）。 */
        const val SCALE = 0.4f

        /** 箭头可见距离系数：只对贴近的玩家可见，避免远处凭空多出绿色方块。 */
        const val VIEW_RANGE = 0.5f

        /** 是否显示绿色玻璃延伸箭头；关闭后延伸放置照常可用，落点由放置预览显示。 */
        private const val SHOW_ARROW = false

        /**
         * "正在生成箭头"标记的存活时长：5 秒 = 100 tick。
         *
         * 正常生成是同一 tick 内完成的，这个上限只用来兜底
         * "调度任务永远不执行（插件停用等）导致标记永久卡住"的情形。
         */
        const val SPAWN_TIMEOUT_MILLIS = 5_000L
    }
}
