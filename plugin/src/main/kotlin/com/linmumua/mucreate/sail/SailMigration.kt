package com.linmumua.mucreate.sail

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.placement.FurniturePlacementPlan
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import net.momirealms.craftengine.core.util.Key
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Entity
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 旧 CE **家具**帆 → 新 CE **方块**帆的兼容迁移。
 *
 * ## 所有权：CE 的 id/uuid 不等于「本插件所有」
 *
 * `create:white_sail` 是整个 `create` 命名空间共享的 id，任何插件/玩家摆的帆都叫这个；
 * CE 的家具 `uuid()` 只证明"这是一件 CE 家具"，不证明"它是本插件管的帆"。
 *
 * 因此 [apply] **不接受调用方给的归属对象**，而是自己从 [ClaimStore]（本插件的**持久**
 * 归属来源，由 A12 提供）取该格的 [Claim]，再与实体的 CE 证据逐字段比对：
 *
 * ```
 * claim = store.claimAt(world, x, y, z)   // 必须存在
 * claim.furnitureId == legacy.id
 * claim.rootUuid    == legacy.uuid
 * ```
 *
 * 调用方**无法**凭 `entity` 自己的 id/uuid 现填一条归属来冒充"已登记所属"。
 * 任一条件不成立就**拒绝并保持世界不变**；本类不按 id、不按半径、不猜"附近有家具"。
 *
 * ## 可行性闸门：按运行期注册判断，不硬判
 *
 * A5 已把旧帆家具恢复在 `furniture/legacy_sail_compat.yml`（16 色 + `sail_frame`，共 17 条），
 * 所以 [availability] 在正常加载后对全部帆身份为 Ready；它查的是 CE **运行期注册表**，
 * 文件缺失或 reload 未完成时会明确返回 Unavailable 并拒绝迁移。
 *
 * **未加载区块不影响定义可用性**：它只影响能否枚举实体，不得据此撤销兼容定义，
 * 也不得把未加载区块计入"已清零"。
 *
 * ## 顺序：预检 → 快照 → 放方块 → 成功后才删旧根
 *
 * 任何一步失败都不丢东西：
 *
 * | 步 | 失败后果 |
 * |---|---|
 * | 预检（CE 方块/normal/姿态/格子） | 世界不变 |
 * | 认领（adoptLegacy：UUID 凭据 + 拒绝被他人认领） | 世界不变 |
 * | 放方块 | 注销认领，**旧家具原样保留** |
 * | 删旧根 | **回滚刚放的方块**，旧家具保留 |
 *
 * ## 变体 → 法线（保视觉，不猜语义）
 *
 * `ground → UP`、`ceiling → DOWN`、`wall → yaw 对应水平向`。
 * **未知变体明确失败**（[convert] 返回 null），不默认成 `ground`。
 *
 * @author linmumua
 */
object SailMigration {

    /** 本模块在 [PacketFurnitureHost] 里的所有权标记。 */
    const val OWNER_TAG: String = "sail"

    /**
     * 已登记归属的**持久记录来源**（由 A12 在升级流程中提供，A4 只读）。
     *
     * 这是迁移唯一的授权来源：调用方**不能**凭实体自己的 CE id / `uuid()` 自证归属，
     * 因为那些字段对任何插件摆的帆都成立。必须存在一条**本插件持久化下来的**记录，
     * 说明"这一格曾经被本插件登记为帆，它的根是哪个 UUID"。
     *
     * 实现方（A12）应当从真实持久化数据读取（例如 anchors/索引存档，或管理员在升级前
     * 导出的清单）；**不得**用"现场扫到的实体 id + uuid 现造一条"来充数 —— 那就等于没有归属。
     */
    fun interface ClaimStore {

        /**
         * 该格已登记的旧帆归属。
         *
         * @return `null` = 本插件从未登记过这一格（**不迁移**）
         */
        fun claimAt(world: String, x: Int, y: Int, z: Int): Claim?
    }

    /**
     * 一条持久归属记录（由 [ClaimStore] 给出，**不由调用方临时构造**）。
     *
     * @param furnitureId 旧家具 id（不含命名空间），如 `white_sail`
     * @param rootUuid 旧家具根实体 UUID
     */
    data class Claim(val furnitureId: String, val rootUuid: UUID)

    /** 一次转换的纯结果。 */
    data class Conversion(
        val identity: SailIdentity,
        val normal: SailNormal,
        val legacyCeId: String,
        val variant: String,
    )

    /** 一条迁移快照（放方块成功后提交，供诊断与回滚）。 */
    data class Snapshot(
        val world: String,
        val x: Int,
        val y: Int,
        val z: Int,
        val legacyRootUuid: UUID,
        val identity: SailIdentity,
        val normal: SailNormal,
        val variant: String,
        val committed: Boolean,
    )

    /** 迁移可行性。 */
    sealed interface Availability {
        /** 可执行。 */
        data object Ready : Availability

        /** 不可执行，附原因（**世界不会被动**）。 */
        data class Unavailable(val reason: String) : Availability
    }

    /** 迁移结果。 */
    sealed interface Result {
        data class Migrated(val state: SailState, val snapshot: Snapshot) : Result

        /** 该格已经是新载体：不再迁移（幂等）。 */
        data object AlreadyConverted : Result

        /** 迁移失败，**旧家具与目标格都没有被破坏**。 */
        data class Failed(val reason: String) : Result
    }

    private val snapshots = CopyOnWriteArrayList<Snapshot>()

    /** 全部快照（诊断用）。 */
    fun snapshots(): List<Snapshot> = snapshots.toList()

    /**
     * 旧家具的 (id, variant, yaw) → 新帆；未知变体返回 null（明确失败）。
     */
    fun convert(furnitureId: String, variant: String, yawDegrees: Float): Conversion? {
        val identity = SailIdentity.fromCeId(furnitureId) ?: return null
        val normal = when (variant.lowercase()) {
            FurniturePlacementPlan.GROUND -> SailNormal.UP
            FurniturePlacementPlan.CEILING -> SailNormal.DOWN
            // 贴墙帆：yaw 决定朝外方向，与 CE 家具贴墙同一口径（南 0 / 西 90 / 北 180 / 东 270）
            FurniturePlacementPlan.WALL ->
                SailNormal.fromBlockFace(FurniturePlacementPlan.facingOfYaw(yawDegrees))
            else -> return null
        } ?: return null
        return Conversion(identity, normal, "create:${identity.ceId}", variant.lowercase())
    }

    /**
     * 迁移可行性：CE **此刻**是否注册了旧帆家具定义。
     *
     * 判据是运行期注册表（`CraftEngineFurniture.byId` → `BukkitFurnitureManager.furnitureById`），
     * **不是**硬编码"16 色不可用"。A5 已在
     * `furniture/legacy_sail_compat.yml` 恢复 17 条旧家具（16 色 + `sail_frame`），
     * 所以正常加载后这里对全部帆身份返回 [Availability.Ready]；只有在
     * 该文件缺失 / 未被 CE 加载 / reload 未完成时才会返回 [Availability.Unavailable]。
     *
     * 与本方法无关、但容易混淆的一点：**区块未加载不等于定义不可用**。
     * 未加载区块只影响"能否枚举到实体"，不构成撤销兼容定义的依据；
     * 迁移计数必须把未加载区块算作"待迁移"，不得算作"已清零"。
     *
     * @param identity 要迁移的帆身份（16 色或帆框）
     */
    fun availability(identity: SailIdentity): Availability {
        val definition = runCatching {
            CraftEngineFurniture.byId(Key.of("create", identity.ceId))
        }.getOrNull()
        if (definition == null) {
            return Availability.Unavailable(
                "CE 运行期未注册旧家具 create:${identity.ceId}。" +
                    "检查 craftengine/create/configuration/furniture/legacy_sail_compat.yml 是否存在、是否被 CE 加载" +
                    "（新装/升级后需要一次 /ce reload）。" +
                    "在定义可用之前迁移不可执行；本方法不会改动世界",
            )
        }
        return Availability.Ready
    }

    /**
     * 迁移一格：需要**具体旧家具实体** + **持久归属来源**。
     *
     * 归属由本方法**自己**从 [store] 取（见 [ClaimStore]），调用方无法凭实体 id/uuid
     * 现填一条来冒充"已登记所属"。
     *
     * 必须在拥有该格区域的线程上调用；线程不对直接失败且世界不变。
     *
     * @param store 持久归属来源（A12 提供）；该格没有记录则拒绝迁移
     */
    fun apply(world: World, x: Int, y: Int, z: Int, entity: Entity, store: ClaimStore): Result {
        val logger = MuCreatePlugin.plugin.logger
        val where = "${world.name}($x,$y,$z)"
        val loc = Location(world, x.toDouble(), y.toDouble(), z.toDouble())
        if (!RegionDispatcher.ownsCurrentThread(loc)) {
            return Result.Failed("不在该格所属区域线程（Folia 下不能跨区写世界）")
        }
        val block = world.getBlockAt(x, y, z)
        if (SailCarrier.probe(block) != null) return Result.AlreadyConverted

        // ── 1. 持久归属必须先存在（唯一的授权来源）
        val claim = store.claimAt(world.name, x, y, z)
            ?: return Result.Failed("该格没有本插件的持久归属记录，拒绝迁移（不能凭实体 id/uuid 自证）")

        // ── 2. CE 侧证据必须与持久归属逐字段一致
        val legacy = PacketFurnitureHost.readLegacy(entity)
            ?: return Result.Failed("CE 未认出该实体是家具（定义未注册，见 availability）")
        if (legacy.id != claim.furnitureId) {
            return Result.Failed("实体 CE id=${legacy.id} 与归属记录 ${claim.furnitureId} 不符")
        }
        val uuid = legacy.uuid
            ?: return Result.Failed("读不到家具 uuid()，无所有权凭据")
        if (uuid != claim.rootUuid) {
            return Result.Failed("实体 uuid=$uuid 与归属记录 ${claim.rootUuid} 不符")
        }

        // ── 3. 可行性 + 变体
        val furniture = runCatching { CraftEngineFurniture.getLoadedFurnitureByMetaEntity(entity) }.getOrNull()
            ?: return Result.Failed("CE 家具实例已失效")
        val variant = runCatching { furniture.currentVariant().name() }.getOrNull()
            ?: return Result.Failed("读不到旧家具变体名，无法确定法线（拒绝默认成地面）")
        val yaw = runCatching { furniture.location().yaw }.getOrNull()
            ?: return Result.Failed("读不到旧家具 yaw，无法确定法线（拒绝默认成地面）")
        val conversion = convert(legacy.id, variant, yaw)
            ?: return Result.Failed("旧家具 ${legacy.id} 变体 '$variant' 无法映射到六向法线（未知变体，保留原物）")
        val availability = availability(conversion.identity)
        if (availability is Availability.Unavailable) return Result.Failed(availability.reason)

        // ── 4. 完整预检（新方块 + 包视觉都可用），否则一个字都不改
        val precheck = precheck(world, x, y, z, conversion)
        if (precheck != null) return Result.Failed(precheck)

        // ── 5. 认领所有权
        val cell = PacketFurnitureHost.Cell.of(world, x, y, z)
        PacketFurnitureHost.adoptLegacy(
            entity = entity,
            cell = cell,
            furnitureId = legacy.id,
            variant = variant,
            pose = PacketFurnitureHost.Pose(yaw = yaw),
            ownerTag = OWNER_TAG,
        ) ?: return Result.Failed("认领失败：${PacketFurnitureHost.lastFailure ?: "未知原因"}")

        // ── 6. 放方块（旧家具仍完好）
        val placed = SailCarrier.place(world, x, y, z, conversion.identity, conversion.normal)
        if (placed !is SailCarrier.PlaceResult.Placed) {
            PacketFurnitureHost.release(cell, OWNER_TAG)
            return Result.Failed("放方块失败：$placed（旧家具原样保留）")
        }

        // ── 7. 删旧根；失败则回滚刚放的方块（回滚同样按**实际状态**验证）
        val destroyed = runCatching { furniture.destroy() }.isSuccess
        if (!destroyed) {
            val rollback = SailCarrier.remove(world, x, y, z, dropItem = false)
            PacketFurnitureHost.release(cell, OWNER_TAG)
            // 回滚也必须确认世界真的回到"没有新方块"的状态，不能只看返回值
            val leftover = SailCarrier.probe(world.getBlockAt(x, y, z))
            if (leftover != null) {
                logger.warning(
                    "[sail-migrate] $where 删除旧家具根失败且回滚未生效：该格仍是 " +
                        "create:${leftover.identity.ceId}(normal=${leftover.normal.ceValue})；" +
                        "回滚结果=$rollback。旧家具可能仍在，需人工核对该格",
                )
                return Result.Failed("删除旧家具根失败，回滚未生效（该格仍是新方块，旧家具可能仍在，需人工核对）")
            }
            logger.warning("[sail-migrate] $where 放上方块后删除旧家具根失败，已回滚方块；旧家具保留")
            return Result.Failed("删除旧家具根失败，已回滚（旧家具保留）")
        }

        // ── 8. 提交快照（视觉已由 SailCarrier.place 内部发布，不再重复 publish）
        val snapshot = Snapshot(
            world = world.name,
            x = x, y = y, z = z,
            legacyRootUuid = uuid,
            identity = conversion.identity,
            normal = conversion.normal,
            variant = conversion.variant,
            committed = true,
        )
        snapshots += snapshot
        logger.info("[sail-migrate] $where ${conversion.legacyCeId}($variant) → normal=${conversion.normal.ceValue}，旧根 $uuid 已删")
        return Result.Migrated(placed.state, snapshot)
    }

    /**
     * 预检：新方块与包视觉是否真的能落地。
     *
     * @return null = 通过；否则是给管理员看的失败原因（世界未被修改）
     */
    private fun precheck(world: World, x: Int, y: Int, z: Int, conversion: Conversion): String? {
        val block = world.getBlockAt(x, y, z)
        if (!runCatching { block.isReplaceable }.getOrDefault(false)) {
            return "目标格被 ${block.type} 占用，不覆盖"
        }
        if (!SailCarrier.declaresCarrier(conversion.identity)) {
            return "CE 未注册方块 create:${conversion.identity.ceId}（A5 待补 carriers.yml 条目）"
        }
        if (!SailCarrier.declaresNormalProperty(conversion.identity)) {
            return "create:${conversion.identity.ceId} 没有 `normal` 属性（yml 的 states.properties 漏了）"
        }
        // 包视觉姿态必须可算（SailPose 对六向全覆盖，这里主要防未来新增法线漏配）
        SailPose.of(conversion.normal)
        return null
    }
}
