package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.placement.FurniturePlacementPlan
import net.momirealms.craftengine.bukkit.api.CraftEngineFurniture
import net.momirealms.craftengine.bukkit.entity.furniture.element.ItemDisplayFurnitureElement
import net.momirealms.craftengine.bukkit.entity.furniture.element.ItemDisplayFurnitureElementConfig
import net.momirealms.craftengine.core.entity.furniture.Furniture
import org.bukkit.Location
import org.bukkit.World
import org.joml.Quaternionf
import java.util.concurrent.ConcurrentHashMap

/**
 * 「这一格上放着哪件 CE 家具」的查询层（风车收集专用），
 * 以及帆的**静态元素姿态**（variant 的 position / rotation / translation）读取。
 *
 * ## 为什么风车必须查家具
 *
 * Create 的帆（`sail_frame` / 16 色 `<color>_sail`）在本插件里是 **CE 家具**，
 * 不是 CE 方块：服务端那一格仍是**空气**，帆只是挂在格心的一堆展示实体。
 * 所以 [WindmillStructureCollector.ceIdOf] 永远读不到它 —— 只按方块判断的话，
 * 一台摆满帆的风车会被数成 0 片帆，转速恒为 1 RPM，而且**不报任何错**。
 *
 * ## 为什么按区块整块建索引，而不是一格一问
 *
 * CE 没有「按坐标查家具」的 API（26.8.2 的 `CraftEngineFurniture` 只有
 * `byId` / `place` / `rayTrace` / `getLoadedFurnitureByMetaEntity`）。
 * 逐格退化成「附近实体扫描」的话，一次结构收集是几千格 × 一次实体查询。
 * 反过来，**一个区块只枚举一次实体**（`Chunk.entities`），把每件家具反推成
 * 占用格，后面每格只是一次 map 查询 —— 与 `LogisticsListener.cellOf` 同一反推口径。
 *
 * ## 帆的 variant 元素变换（本轮新增）
 *
 * 同一个帆 id 有 ground / wall / ceiling 三个变体，每个变体的 `item_display` 元素带
 * 自己的 `position` / `rotation` / `translation`。旋转副本必须把这份"静态基姿态"
 * 完整烘进去，否则 wall / ceiling 帆的朝向和偏移都不对。
 *
 * 取值优先级：
 * 1. **CE 运行期 API**（首选）：`Furniture.currentVariant().elementConfigs()` 返回的
 *    [ItemDisplayFurnitureElementConfig] 上，`position / translation / rotation` 是 public 字段，
 *    `getPos(furniture)` 直接给出 CE 自己算好的元素实体世界坐标（含 yaw / pitch）。
 *    这是 CE 渲染静态家具时用的同一份数据，不存在"我们重算一遍"的误差。
 * 2. **运行期元素实例**：`Furniture.elements()` 里的 [ItemDisplayFurnitureElement]（同一份数据的另一种入口）。
 * 3. **按变体名回退**：[WindmillRenderPlan.SAIL_VARIANT_DEFAULTS]，只用于 CE 实现类
 *    缺失 / 结构变化 / 读异常时。真实配置由 `WindmillVariantPoseTest` 逐项锁死。
 *
 * 为什么不解析 `generated.yml`：它是 `tools/gen_ce_config.py` 的生成产物，部署路径随
 * CE 资源包同步方式变化；运行期 API 读到的就是同一份配置解析后的结果，优先用它更稳。
 * 硬编码表是最后兜底，不是主路径。
 *
 * ## 线程
 *
 * [indexChunk] 会读区块实体，**必须在拥有该区块的区域线程上调用**
 * （Folia 硬约束，见 [WindmillStructureCollector]）。调用方（收集器的每一波）
 * 已经保证了这一点。[visualAt] 只读并发 map，任意线程可调。
 *
 * @author linmumua
 */
object WindmillFurniture {

    /** 家具反推出来的占用格 → 该格的家具记录。 */
    typealias Index = Map<WindmillStructure.Pos, Cell>

    /**
     * 一格上的 CE 家具记录。
     *
     * @property ceId CE id（不含命名空间，如 `white_sail`）
     * @property furnitureId 家具的精确 UUID（`Furniture.uuid()`）；读不到时为 `null`
     * @property variant ground / wall / ceiling
     * @property yaw 家具朝向（度）
     */
    data class Cell(
        val ceId: String,
        val furnitureId: java.util.UUID?,
        val variant: String,
        val yaw: Float,
    )

    /** 一格帆的静态视觉：ceId + 已经折算好的 variant 基姿态。 */
    data class SailVisual(
        val ceId: String,
        val pose: WindmillRenderPlan.VariantPose,
    )

    /**
     * 最近一次 [indexChunk] 看到的帆视觉，键是 `world|x,y,z`。
     *
     * 为什么走这张表而不是改 [WindmillSailRender.track] 的入参：`track` 的调用方
     * `WindmillFeature` 不归本代理改（另一个代理可能正在动），而 `indexChunk` 与
     * `track` 之间本来就有"每区块建索引 → 汇总物品"的既有链路，这里只是把
     * 同一次读取里已经拿到的 variant 信息多记一份。写入发生在区块线程、读取发生在
     * 轴承区域线程，两者由 `WindmillFeature` 的 `AtomicInteger` 汇合点串行化。
     */
    private val visuals = ConcurrentHashMap<String, SailVisual>()

    private fun visualKey(world: String, pos: WindmillStructure.Pos): String =
        "$world|${pos.x},${pos.y},${pos.z}"

    /**
     * 建一个区块的家具索引。区块未加载 / 读不到实体时返回空表（**不抛异常**）。
     *
     * 只收 `create` 命名空间的家具：其它命名空间的家具不参与风车结构判定，
     * 混进来只会让"这一格有东西"的判据变糊。
     */
    fun indexChunk(world: World, cx: Int, cz: Int): Index {
        if (!world.isChunkLoaded(cx, cz)) return emptyMap()
        val chunk = runCatching { world.getChunkAt(cx, cz) }.getOrNull() ?: return emptyMap()
        val entities = runCatching { chunk.entities }.getOrNull() ?: return emptyMap()
        val out = HashMap<WindmillStructure.Pos, Cell>()
        for (e in entities) {
            // 只有家具的「主实体」（item_display）能反查到家具实例，其它命中都返回 null
            val furniture = runCatching { CraftEngineFurniture.getLoadedFurnitureByMetaEntity(e) }.getOrNull()
                ?: continue
            val key = runCatching { furniture.id() }.getOrNull() ?: continue
            if (key.namespace() != "create") continue
            val loc = runCatching { furniture.location() }.getOrNull() ?: continue
            val variant = runCatching { furniture.currentVariant().name() }.getOrNull()
                ?: FurniturePlacementPlan.GROUND
            // 与 FurniturePlaceListener / AnchorListener 同一口径：由变体 + 原点 + yaw 反推格子
            val cell = FurniturePlacementPlan.placedFrom(variant, loc.x, loc.y, loc.z, loc.yaw)
            val pos = WindmillStructure.Pos(cell.cellX, cell.cellY, cell.cellZ)
            // 家具 UUID 是「这一格属于哪一件家具」的唯一凭证：拆卸/排除其它家具都要靠它，
            // 不能靠 `create:*` 物品名或"附近有家具"猜。
            val uuid = runCatching { furniture.uuid() }.getOrNull()
            out[pos] = Cell(ceId = key.value(), furnitureId = uuid, variant = variant, yaw = loc.yaw)
            if (WindmillStructure.isSailId(key.value())) {
                // 帆的 variant 信息与索引同一次读取拿到；读失败只影响这一片的外观兜底
                runCatching { readSailVisual(furniture, key.value(), variant, loc, pos) }
                    .getOrNull()
                    ?.let { visuals[visualKey(world.name, pos)] = it }
            }
        }
        return out
    }

    /**
     * 该格上的家具 id；没有家具返回 null。
     *
     * 只用于「已知区块已经建过索引」的场景（收集器的每一波）。
     * 不要拿它当全服查询用 —— 那需要先建索引。
     */
    fun idAt(index: Index, pos: WindmillStructure.Pos): String? = index[pos]?.ceId

    /** 该格帆的静态视觉；没索引过 / 不是帆返回 null。任意线程可调。 */
    fun visualAt(world: World, pos: WindmillStructure.Pos): SailVisual? =
        visuals[visualKey(world.name, pos)]

    /** 清空帆视觉缓存（插件停用 / reload）。 */
    fun clearVisuals() {
        visuals.clear()
    }

    // ---------------------------------------------------------------- variant 读取

    /**
     * 读一件帆家具的静态元素姿态。
     *
     * 三级取值（前两级都是 CE 运行期 API，同一份数据）：
     * 1. `Furniture.currentVariant().elementConfigs()` 里的
     *    [ItemDisplayFurnitureElementConfig]：`position / translation / rotation` 是 public 字段，
     *    `getPos(furniture)` 直接给出 CE 算好的元素实体世界坐标；
     * 2. 退化到 `Furniture.elements()` 里的 [ItemDisplayFurnitureElement]（运行期实例）；
     * 3. 都拿不到（CE 实现包改名 / 类缺失 / 读异常）→ [fallbackElement] 的变体默认表。
     *
     * 这两级都是 CE 的实现类（不是稳定 API），所以整体包在 `runCatching` 里；
     * 任何字段改名 / 类缺失都会静默走下一级，不影响帆继续转。
     */
    private fun readSailVisual(
        furniture: Furniture,
        ceId: String,
        variant: String,
        loc: Location,
        cell: WindmillStructure.Pos,
    ): SailVisual {
        var transform: WindmillRenderPlan.ElementTransform? = null
        var entityPosition: WindmillRigidBody.Vec3? = null

        // 1) 变体配置（首选：不依赖运行期 element 是否已创建）
        runCatching {
            val config = furniture.currentVariant().elementConfigs()
                .filterIsInstance<ItemDisplayFurnitureElementConfig>()
                .firstOrNull() ?: return@runCatching
            val worldPos = config.getPos(furniture)
            transform = WindmillRenderPlan.ElementTransform(
                variant = variant,
                position = WindmillRigidBody.Vec3(
                    config.position.x.toDouble(),
                    config.position.y.toDouble(),
                    config.position.z.toDouble(),
                ),
                translation = WindmillRigidBody.Vec3(
                    config.translation.x.toDouble(),
                    config.translation.y.toDouble(),
                    config.translation.z.toDouble(),
                ),
                rotation = Quaternionf(config.rotation),
                yawDegrees = worldPos.yRot,
                pitchDegrees = worldPos.xRot,
            )
            entityPosition = WindmillRigidBody.Vec3(worldPos.x, worldPos.y, worldPos.z)
        }

        // 2) 运行期元素实例（CE 万一没有把 config 挂在 variant 上时的退路）
        if (transform == null) {
            runCatching {
                val element = furniture.elements()
                    .filterIsInstance<ItemDisplayFurnitureElement>()
                    .firstOrNull() ?: return@runCatching
                val config = element.config
                val worldPos = element.position
                transform = WindmillRenderPlan.ElementTransform(
                    variant = variant,
                    position = WindmillRigidBody.Vec3(
                        config.position.x.toDouble(),
                        config.position.y.toDouble(),
                        config.position.z.toDouble(),
                    ),
                    translation = WindmillRigidBody.Vec3(
                        config.translation.x.toDouble(),
                        config.translation.y.toDouble(),
                        config.translation.z.toDouble(),
                    ),
                    rotation = Quaternionf(config.rotation),
                    yawDegrees = worldPos.yRot,
                    pitchDegrees = worldPos.xRot,
                )
                entityPosition = WindmillRigidBody.Vec3(worldPos.x, worldPos.y, worldPos.z)
            }
        }

        val element = transform ?: fallbackElement(variant, loc.yaw)
        // 兜底路径也从家具实体的真实位置推（不是从格心猜），这样雪层/台阶上的 yOffset 不会丢
        val entity = entityPosition
            ?: (WindmillRigidBody.Vec3(loc.x, loc.y, loc.z) + WindmillRenderPlan.relativeElementPosition(loc.yaw, element.position))
        return SailVisual(ceId, WindmillRenderPlan.basePose(cell, element, entity))
    }

    /**
     * 兜底：按变体名查默认表；yaw 从家具实例的位置拿。
     *
     * 为什么允许硬编码：帆只有 ground / wall / ceiling 三行元素变换，16 色帆完全一致，
     * 且它们由本项目的 `tools/gen_ce_config.py` 生成、不会随玩家配置漂移。
     * 将来 CE 把 `ItemDisplayFurnitureElementConfig` 提升为稳定 API（或 `FurnitureVariant`
     * 直接暴露 item_display 的 position/rotation/translation）后，可以删掉
     * [WindmillRenderPlan.SAIL_VARIANT_DEFAULTS] 与这条兜底，只保留第一级读取。
     */
    private fun fallbackElement(variant: String, yaw: Float): WindmillRenderPlan.ElementTransform =
        WindmillRenderPlan.defaultElementTransform(variant, yaw)
}
