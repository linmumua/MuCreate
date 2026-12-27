package com.linmumua.mucreate.sail

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import net.momirealms.craftengine.bukkit.api.CraftEngineBlocks
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.core.block.ImmutableBlockState
import net.momirealms.craftengine.core.util.Key
import net.momirealms.craftengine.libraries.nbt.CompoundTag
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.block.Block

/**
 * 六态透明**碰撞载体**：一格帆在世界里的真实方块。
 *
 * ## 载体是什么
 *
 * 帆的视觉来自 CE 方块 `create:<color>_sail`，但它的服务端形状必须是**薄板**而不是整格。
 * 做法是让 CE 方块把「视觉原版状态」绑到 `minecraft:iron_trapdoor` 的六个固定状态上：
 * CE 服务端碰撞取视觉原版状态的形状，客户端经 blockStateRemapper 收到的也是同一状态，
 * 所以**客户端与服务端的碰撞天然一致**，不需要任何 AIR 伪装。
 *
 * **口径（P4 修订，以下为当前事实）**：`blocks/carriers.yml` 里帆用的是
 * `states.appearances` **逐法线写死那六个原版状态串**，每个 appearance 带
 * `transparent: true`（清空原版模型）。也就是说：
 *
 * - 世界里那一格**就是铁活板门的状态**（`block.blockData` 是 `TrapDoor`），
 *   **不再是**早期的 `auto_state: non_tintable_leaves`（树叶桶）写法 ——
 *   旧代码注释里"真实方块是一块树叶"的说法已经作废；
 * - CE 本体**不画任何几何**（空模型），视觉完全由插件发包（[SailDisplay] 静态、
 *   [com.linmumua.mucreate.windmill.WindmillSailRender] 旋转），因此**一份视觉 = 一份包**；
 * - 16 色与帆框**共用同一组六个固定状态**：它们只在 CE 方块 id / 物品上不同，
 *   视觉状态完全相同。这正是"颜色只能从 CE id 读、不能从视觉状态读"的原因。
 *
 * 为什么是 `iron_trapdoor`：`BlockSetType.IRON` 手开与风弹均被禁，且下面六个状态
 * 在正常游戏中不可达（`powered=true` 恒伴随 `open=true`，所以 `powered=true,open=false`
 * 不存在；`open=true` 的那四个额外要求 `half=bottom`，天花板活版门是 `half=top`），
 * 因此**不会干扰玩家自己的普通活版门**。
 *
 * ## 六个固定状态（P0 实测，逐字照抄）
 *
 * | normal | 原版状态 | 薄板 |
 * |---|---|---|
 * | UP | `[facing=north,half=bottom,open=false,powered=true,waterlogged=false]` | `y 0..3/16` |
 * | DOWN | `[facing=north,half=top,open=false,powered=true,waterlogged=false]` | `y 13/16..1` |
 * | NORTH | `[facing=north,half=bottom,open=true,powered=false,waterlogged=false]` | `z 13/16..1` |
 * | SOUTH | `[facing=south,half=bottom,open=true,powered=false,waterlogged=false]` | `z 0..3/16` |
 * | WEST | `[facing=west,half=bottom,open=true,powered=false,waterlogged=false]` | `x 13/16..1` |
 * | EAST | `[facing=east,half=bottom,open=true,powered=false,waterlogged=false]` | `x 0..3/16` |
 *
 * **口径警告**：竖向两态的 `facing=north` 与形状无关（`open=false` 时形状只看 `half`）；
 * 横向四态的 `facing` 恰好**等于** `normal`，但这是活版门的巧合，**不是**通用规律 ——
 * 不能拿它反推 `normal`，也不能把 `normal` 当成"板在哪一侧"（板恒在 `-normal` 侧，
 * 见 [SailGeometry.plateBox]）。
 *
 * ## 身份与持久化
 *
 * 颜色即方块身份（`create:<color>_sail`），法线即 CE 方块属性 `normal`
 * （`type: direction` 六值）。**没有任何逐格持久化**：世界里那一格是什么方块、
 * 属性是什么，就是全部事实。[SailRegistry] 只是它的运行期缓存。
 *
 * ## 线程
 *
 * [place] / [remove] 会写世界，**必须在拥有该格区域的线程上调用**（Folia 硬约束）。
 * 线程不对时返回 [PlaceResult.WrongThread] 并留一行日志，不静默失败。
 * [probe] 只读方块与 CE 记录，任意线程可调。
 *
 * @author linmumua
 */
object SailCarrier {

    /** CE 方块上表示法线的属性名（A5 的 yml 必须用这个名字）。 */
    const val NORMAL_PROPERTY: String = "normal"

    /** 命名空间（与 `BlockPlacement` / `WindmillFurniture` 同口径）。 */
    private const val NS = "create"

    /** 载体所用的原版方块。 */
    const val VANILLA_BLOCK: String = "minecraft:iron_trapdoor"

    /** 六个固定原版状态的完整字符串（A5 的 yml `appearances` 逐个绑这些状态）。 */
    val STATE_STRINGS: Map<SailNormal, String> = mapOf(
        SailNormal.UP to
            "minecraft:iron_trapdoor[facing=north,half=bottom,open=false,powered=true,waterlogged=false]",
        SailNormal.DOWN to
            "minecraft:iron_trapdoor[facing=north,half=top,open=false,powered=true,waterlogged=false]",
        SailNormal.NORTH to
            "minecraft:iron_trapdoor[facing=north,half=bottom,open=true,powered=false,waterlogged=false]",
        SailNormal.SOUTH to
            "minecraft:iron_trapdoor[facing=south,half=bottom,open=true,powered=false,waterlogged=false]",
        SailNormal.WEST to
            "minecraft:iron_trapdoor[facing=west,half=bottom,open=true,powered=false,waterlogged=false]",
        SailNormal.EAST to
            "minecraft:iron_trapdoor[facing=east,half=bottom,open=true,powered=false,waterlogged=false]",
    )

    /** 该法线的载体原版状态字符串。 */
    fun stateString(normal: SailNormal): String = STATE_STRINGS.getValue(normal)

    // ---------------------------------------------------------------- 识别

    /**
     * **所有权证据只能是 CE 自己的记录**：这格是 CE 方块、它的 id 是帆、且它真的带 `normal` 属性。
     *
     * ## 为什么不能拿原版视觉状态当判据
     *
     * 载体在 `blocks/carriers.yml` 里是 `states.appearances` 逐法线绑定的六个
     * `minecraft:iron_trapdoor` 固定状态（`transparent: true` 清空模型）。
     * 这带来一个比早期"树叶载体"更强的陷阱：
     *
     * 1. 世界里的帆格**真的就是**那六个铁活板门状态之一（`blockData` 就是 `TrapDoor`），
     *    于是"判形状/判状态串"看上去**能用** —— 但它同时会把**玩家自己放的门**判成帆。
     *    管理员用 `/setblock`、结构方块或别的插件造出这几个状态时更是如此，而那些方块
     *    会被本插件锁死、甚至在拆除时被删掉；
     * 2. 16 色与帆框**共用同一组六个状态**，状态串里根本不含颜色信息 ——
     *    拿它当身份来源只可能得出"所有帆都是同一种"。
     *
     * 所以这里先问 CE「这格是不是你的方块」（[CraftEngineBlocks.isCustomBlock]），
     * 再取 id 与 `normal` 属性。**未知方块、原版铁活版门一律返回 null**，
     * 不登记、不锁定、不删除。
     *
     * ## 线程与开销
     *
     * 只读，任意线程可调。高频事件（[SailLockListener]）先查 [SailRegistry] 缓存命中，
     * 未命中才走到这里，所以稳态下每格只 probe 一次。
     *
     * @return 不是帆、CE 读不到、id 不是帆、缺 `normal` 属性 都返回 null
     */
    fun probe(block: Block): SailState? {
        if (!runCatching { CraftEngineBlocks.isCustomBlock(block) }.getOrDefault(false)) return null
        val state = runCatching { CraftEngineBlocks.getCustomBlockState(block) }.getOrNull() ?: return null
        val id = runCatching { state.owner().value().id() }.getOrNull() ?: return null
        if (id.namespace() != NS) return null
        val identity = SailIdentity.fromCeId(id.value()) ?: return null
        val normal = normalOf(state) ?: return null
        return SailState(block.x, block.y, block.z, identity, normal)
    }

    /** 该格是不是帆（[probe] 的布尔版）。 */
    fun isCarrier(block: Block): Boolean = probe(block) != null

    /**
     * 从 CE 方块状态里读 `normal` 属性。
     *
     * 用 `getPropertiesAsString()` 而不是泛型 `getProperty/get`：CE 的
     * `Property<T : Comparable<T>>` 在 Kotlin 侧没法干净地强转，而这条串是 CE 自己
     * 给诊断用的稳定输出（`normal=north` 这种 `k=v` 逗号列表）。
     *
     * **读不到属性就是 null**：这说明该 CE 方块不是帆载体（或 yml 漏了
     * `states.properties.normal`），不能拿"默认朝向"顶上去 —— 那会让一格没有法线的
     * 方块被静默当成朝上。
     */
    fun normalOf(state: ImmutableBlockState): SailNormal? {
        val text = runCatching { state.getPropertiesAsString() }.getOrNull() ?: return null
        return normalFromProperties(text)
    }

    /**
     * 解析 `k=v,k=v` 形式的属性串，取 `normal` 的值。
     *
     * 纯函数，单测直接覆盖（CE 状态对象没法离线构造）。
     */
    fun normalFromProperties(properties: String?): SailNormal? {
        if (properties.isNullOrBlank()) return null
        for (part in properties.split(',')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            if (part.substring(0, eq).trim() != NORMAL_PROPERTY) continue
            return SailNormal.fromCeValue(part.substring(eq + 1).trim())
        }
        return null
    }

    /**
     * 该格此刻的**实际**视觉原版状态字符串（诊断用）；读不到返回 null。
     *
     * 拿它和 [stateString] 比，就能立刻发现 A5 的 yml 把某个法线绑错了状态 ——
     * 这种错在游戏里只表现为"帆的碰撞箱位置不对"，没有这条日志几乎无法定位。
     *
     * **它只是诊断**：视觉状态永远不参与所有权判定（见 [probe]）。
     */
    fun actualVisualState(block: Block): String? =
        runCatching { CraftEngineBlocks.getCustomBlockState(block)?.visualBlockState()?.getAsString() }.getOrNull()

    // ---------------------------------------------------------------- 放置 / 拆除

    /** 放置结果。失败分支各自可区分，调用方据此决定是否扣物品。 */
    sealed interface PlaceResult {
        data class Placed(val state: SailState) : PlaceResult

        /** 目标格被别的方块占着：**不覆盖**原方块，调用方不得扣物品。 */
        data object Occupied : PlaceResult

        /** CE 侧没有 `create:<color>_sail` 这个方块定义（A5 的 yml 还没落盘）。 */
        data object NotRegistered : PlaceResult

        /** 定义存在但没有 `normal` 属性：yml 的 `states.properties` 漏了。 */
        data object MissingProperty : PlaceResult

        /** CE 拒绝把方块写进世界。 */
        data object CeRefused : PlaceResult

        /** 当前线程不拥有该格区域（Folia）：世界一个字节都没改。 */
        data object WrongThread : PlaceResult
    }

    /** 拆除结果。 */
    sealed interface RemoveResult {
        /**
         * 确认该格**已经不再是原来那片帆**，且是本次拆除造成的；[dropped] 表示是否掉了物品。
         */
        data class Removed(val state: SailState, val dropped: Boolean) : RemoveResult

        /** 预检时该格就不是本插件的帆：什么都没做。 */
        data object NotSail : RemoveResult

        /**
         * 拆除**没有确认成功**，且世界可能已被部分改动。
         *
         * 两种来源：
         * - 回读仍是**原来那片帆**（移除未生效）：本类不清理缓存、不摘视觉、不掉物品；
         * - 回读变成了**别的方块**（被别人替换）：缓存与视觉已清（我们的记录确实过期了），
         *   但**不掉物品** —— 不是我们拆的。
         *
         * 调用方必须把它当**失败**处理，不得当成"已完成"。
         */
        data class Failed(val reason: String) : RemoveResult

        data object WrongThread : RemoveResult
    }

    /**
     * 放一片帆：校验 → CE 放置 → 登记缓存 → 复核视觉状态。
     *
     * 不在这里扣物品：扣物品属于玩家交互链路（A7 预览放置），与"世界是否真的改了"
     * 必须由调用方按 [PlaceResult] 决定，避免"没放成却扣了东西"。
     */
    fun place(
        world: World,
        x: Int, y: Int, z: Int,
        identity: SailIdentity,
        normal: SailNormal,
    ): PlaceResult {
        val logger = MuCreatePlugin.plugin.logger
        val where = "${world.name}($x,$y,$z)"
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        if (!RegionDispatcher.ownsCurrentThread(loc)) {
            logger.warning("[sail] 在 $where 放帆 ${identity.ceId} 失败：不在该格所属区域线程（Folia 下不能跨区写世界）")
            return PlaceResult.WrongThread
        }
        val block = world.getBlockAt(x, y, z)
        if (!runCatching { block.isReplaceable }.getOrDefault(false)) {
            // 有冲突就不覆盖原方块（也不扣物品，扣物品由调用方按返回值决定）
            logger.info("[sail] 在 $where 放帆 ${identity.ceId} 跳过：该格被 ${block.type} 占用")
            return PlaceResult.Occupied
        }
        val definition = runCatching { CraftEngineBlocks.byId(Key.of(NS, identity.ceId)) }.getOrNull()
            ?: run {
                logger.warning("[sail] 在 $where 放帆失败：CE 未注册方块 create:${identity.ceId}（yml 未落盘或 id 不符）")
                return PlaceResult.NotRegistered
            }
        if (!definition.hasProperty(NORMAL_PROPERTY)) {
            logger.warning(
                "[sail] 在 $where 放帆失败：create:${identity.ceId} 没有 `$NORMAL_PROPERTY` 属性" +
                    "（yml 的 states.properties 漏了 direction 类型属性）",
            )
            return PlaceResult.MissingProperty
        }
        val state = stateFor(definition, normal) ?: run {
            logger.warning("[sail] 在 $where 放帆失败：create:${identity.ceId} 取不到 $NORMAL_PROPERTY=${normal.ceValue} 的状态")
            return PlaceResult.MissingProperty
        }
        val ok = runCatching { CraftEngineBlocks.place(loc, state, true) }.getOrDefault(false)
        if (!ok) {
            logger.warning("[sail] 在 $where 放帆失败：CraftEngineBlocks.place 返回 false（create:${identity.ceId}）")
            return PlaceResult.CeRefused
        }
        val sail = SailState(x, y, z, identity, normal)
        SailRegistry.remember(world.name, sail)
        verifyPlaced(world, sail)
        // 载体方块透明:true，客户端不画几何 —— 视觉必须由包显示补上，
        // 否则玩家看到的是"能站、看不见"的空气板
        SailDisplay.publish(world, sail)
        return PlaceResult.Placed(sail)
    }

    /**
     * 放置后**回读身份**：CE 记录读回来的 id 与 `normal` 必须与刚写的完全一致。
     *
     * ## 为什么必须回读"身份"而不只是"视觉状态"
     *
     * 16 色与帆框**共用同一组六个视觉状态**，所以视觉状态串里不含颜色信息 ——
     * 只比视觉状态的话，"红色帆被写成白色帆"这类错**永远不会被发现**，
     * 而玩家看到的是颜色不对、拆除时掉错物品。
     *
     * 反过来，身份错了但视觉对了也应当报出来：它说明 CE 侧的方块定义/属性映射有问题。
     * 这里只告警不失败（放置**确实**已经落地，回滚一个已成功写入的方块比留着它更危险），
     * 但绝不静默。
     */
    private fun verifyPlaced(world: World, sail: SailState) {
        val actual = probe(world.getBlockAt(sail.x, sail.y, sail.z))
        if (!identityMatches(sail, actual)) {
            MuCreatePlugin.plugin.logger.warning(
                "[sail] ${world.name}(${sail.x},${sail.y},${sail.z}) 放置后身份回读不符：" +
                    "期望 create:${sail.identity.ceId}(normal=${sail.normal.ceValue})，" +
                    "实际 ${actual?.let { "create:${it.identity.ceId}(normal=${it.normal.ceValue})" } ?: "不是帆"}",
            )
        }
        verifyVisual(world, sail)
    }

    /**
     * 回读的身份是否与写入的一致（**纯函数**，单测直接覆盖）。
     *
     * @param expected 刚写下去的那一片
     * @param actual 回读结果；`null` = 该格已经不是帆
     */
    fun identityMatches(expected: SailState, actual: SailState?): Boolean =
        actual != null &&
            actual.x == expected.x && actual.y == expected.y && actual.z == expected.z &&
            actual.identity == expected.identity && actual.normal == expected.normal

    /**
     * 拆除的回读判定（**纯函数**，单测直接覆盖）。
     *
     * 把"回读看到什么"映射成"该怎么收尾"，是本次修复的核心决策表；
     * 抽出来是为了能在没有任何服务端的情况下逐格验证，而不是只靠实机。
     *
     * @param before 预检时读到的帆（非空）
     * @param after 移除后回读到的帆；`null` = 该格已不是帆
     */
    fun classifyRemoval(before: SailState, after: SailState?): RemovalOutcome = when {
        // 仍是同一片帆（id 与 normal 都没变）：移除没有生效
        after != null && after.identity == before.identity && after.normal == before.normal ->
            RemovalOutcome.NotRemoved
        // 变成了别的方块：被别人替换，我们的记录过期了，但不是我们拆的
        after != null -> RemovalOutcome.Replaced
        // 已不是帆：本次确实移除
        else -> RemovalOutcome.Removed
    }

    /** [classifyRemoval] 的三种结论。 */
    enum class RemovalOutcome {
        /** 确实移除：清缓存 + 摘视觉 +（按请求）掉物品。 */
        Removed,

        /** 移除未生效：**什么都不清、不掉物品**，旧视觉与快照保留。 */
        NotRemoved,

        /** 被别的方块替换：清缓存 + 摘视觉，但**不掉物品**。 */
        Replaced,
    }

    /**
     * 拆一片帆：精确预检 → 无掉落移除 → **回读校验** → 只有确实移除才收尾。
     *
     * ## 为什么不信任 `CraftEngineBlocks.remove` 的返回值（有实证）
     *
     * CE 26.8.2 的 `remove(Block, boolean)` 是「`isCustomBlock` 为真 → 调 `removeBlock` →
     * 无条件 `return true`」，它**不检查方块到底有没有被移除**。直接把 `true` 当成功，
     * 会让拆除报告成功、世界里却还留着载体（A2 的 `BeltCollision.removeCeBlock` 已踩过同一个坑）。
     * 所以这里以**回读**为准，返回值只用于日志。
     *
     * ## 三种回读结果
     *
     * | 回读 | 结论 | 缓存/视觉 | 掉落 |
     * |---|---|---|---|
     * | 仍是原帆（id+normal 相同） | 移除未生效 | **不动**（不丢旧视觉/快照） | **不掉** |
     * | 变成别的方块 | 被别人替换 | 清缓存 + 摘视觉（记录确实过期） | **不掉**（不是我们拆的） |
     * | 已不是帆 | 本次确实移除 | 清缓存 + 摘视觉 | 按 [dropItem] |
     *
     * 物品按**身份**给（`create:<color>_sail` / `create:sail_frame`），不是按载体方块给 ——
     * 掉铁活版门会让玩家白捡方块，且帆再也拼不回来。
     */
    fun remove(world: World, x: Int, y: Int, z: Int, dropItem: Boolean = true): RemoveResult {
        val logger = MuCreatePlugin.plugin.logger
        val where = "${world.name}($x,$y,$z)"
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        if (!RegionDispatcher.ownsCurrentThread(loc)) {
            logger.warning("[sail] 拆帆 $where 失败：不在该格所属区域线程")
            return RemoveResult.WrongThread
        }
        // 精确预检：必须是本插件的帆；记下原 CE id + normal，用于回读比对
        val before = probe(world.getBlockAt(x, y, z)) ?: return RemoveResult.NotSail
        val called = runCatching { CraftEngineBlocks.remove(world.getBlockAt(x, y, z)) }.getOrDefault(false)

        // 回读：以世界事实为准，不信返回值
        val after = probe(world.getBlockAt(x, y, z))
        when (classifyRemoval(before, after)) {
            RemovalOutcome.NotRemoved -> {
                // 移除未生效：什么都不清、不掉物品，旧静态视觉与快照原样保留
                logger.warning(
                    "[sail] 拆帆 $where 未生效：回读仍是 create:${before.identity.ceId}" +
                        "(normal=${before.normal.ceValue})；CraftEngineBlocks.remove 返回 $called（该返回值不可信）",
                )
                return RemoveResult.Failed("回读该格仍是原帆，移除未生效")
            }

            RemovalOutcome.Replaced -> {
                // 被别的方块替换：我们的登记与视觉已过期，必须清掉；但不是我们拆的，绝不掉物品
                SailRegistry.forget(world.name, x, y, z)
                SailDisplay.retract(world, x, y, z)
                val replaced = after
                logger.warning(
                    "[sail] 拆帆 $where：该格已被 create:${replaced?.identity?.ceId}" +
                        "(normal=${replaced?.normal?.ceValue}) 替换，视为非本插件拆除，不掉物品",
                )
                return RemoveResult.Failed("该格已被其他方块替换，原帆未由本次拆除")
            }

            RemovalOutcome.Removed -> {
                SailRegistry.forget(world.name, x, y, z)
                // 视觉成员必须先摘掉，否则方块没了、帆布还挂在空气里
                SailDisplay.retract(world, x, y, z)
            }
        }

        var dropped = false
        if (dropItem) {
            val item = runCatching {
                CraftEngineItems.byId(Key.of(NS, before.identity.ceId))?.buildBukkitItem()
            }.getOrNull()
            if (item == null) {
                logger.warning("[sail] 拆帆 $where 后取不到物品 create:${before.identity.ceId}，该片帆没有掉落")
            } else {
                runCatching { world.dropItemNaturally(Location(world, x + 0.5, y + 0.5, z + 0.5), item) }
                dropped = true
            }
        }
        return RemoveResult.Removed(before, dropped)
    }

    // ---------------------------------------------------------------- CE 状态

    /**
     * CE 是否注册了该身份的帆方块（`create:<color>_sail` / `create:sail_frame`）。
     *
     * 帆框与 16 色共用同一套六态载体，所以这里**不为帆框开特例**：A5 的
     * `carriers.yml` 补上 `create:sail_frame` 条目后，本方法自然返回 true。
     */
    fun declaresCarrier(identity: SailIdentity): Boolean =
        runCatching { CraftEngineBlocks.byId(Key.of(NS, identity.ceId)) }.getOrNull() != null

    /** 该身份的 CE 方块是否声明了 `normal` 属性（yml 的 `states.properties` 是否到位）。 */
    fun declaresNormalProperty(identity: SailIdentity): Boolean = runCatching {
        CraftEngineBlocks.byId(Key.of(NS, identity.ceId))?.hasProperty(NORMAL_PROPERTY) == true
    }.getOrDefault(false)

    /** 由 CE 定义 + 法线构造具体方块状态（只覆盖 `normal`，其余取默认值）。 */
    private fun stateFor(
        definition: net.momirealms.craftengine.core.block.BlockDefinition,
        normal: SailNormal,
    ): ImmutableBlockState? = runCatching {
        val tag = CompoundTag()
        tag.putString(NORMAL_PROPERTY, normal.ceValue)
        definition.getBlockState(tag)
    }.getOrNull()

    /**
     * 放置后复核：世界里的视觉原版状态必须等于 [stateString]。
     *
     * 不一致说明 yml 的 `appearances` 把该法线绑到了别的状态（或者 CE 没按预期重映射），
     * 表现是碰撞箱位置与视觉不符 —— 直接告警，不静默。
     */
    private fun verifyVisual(world: World, sail: SailState) {
        val want = stateString(sail.normal)
        val actual = actualVisualState(world.getBlockAt(sail.x, sail.y, sail.z)) ?: return
        if (!sameState(actual, want)) {
            MuCreatePlugin.plugin.logger.warning(
                "[sail] ${world.name}(${sail.x},${sail.y},${sail.z}) 的 ${sail.identity.ceId}" +
                    "(normal=${sail.normal.ceValue}) 视觉状态是 $actual，期望 $want —— " +
                    "CE yml 的 appearances 绑错了状态，碰撞箱会与视觉错位",
            )
        }
    }

    /**
     * 两个原版状态串是否等价（方块 id 相同、属性集合相同）。
     *
     * 不直接 `==`：属性在串里的顺序由实现决定，顺序不同就会在每次放置时刷一条假警告，
     * 而假警告会让真问题被忽略。
     */
    internal fun sameState(a: String, b: String): Boolean {
        fun split(s: String): Pair<String, Set<String>> {
            val id = s.substringBefore('[')
            val props = if (s.contains('[')) {
                s.substringAfter('[').substringBefore(']')
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
            } else {
                emptySet()
            }
            return id to props
        }
        val (idA, propsA) = split(a)
        val (idB, propsB) = split(b)
        return idA == idB && propsA == propsB
    }
}
