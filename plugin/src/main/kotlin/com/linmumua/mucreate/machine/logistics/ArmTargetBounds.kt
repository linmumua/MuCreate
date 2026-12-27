package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.resource.CeYaml
import java.io.File

/**
 * 机械臂取放点的**真实模型包围盒**：CE 目标 id → 模型路径 → 真实世界 AABB。
 *
 * ## 为什么要这一层
 *
 * 取放点选框必须贴合目标模型的**真实外形**：置物台只有 13/16 高、溜槽是从半空开始的
 * 桶状、漏斗有斜面和越界元素。任何「未知就按整格」的实现都会让框明显大于实物，
 * 而「固定 13/16」则会把溜槽这类不到底的模型框错。所以这里一律走真实模型，
 * 算不出来就明确返回 [Result.Unknown]（可观测），**绝不伪造满格**。
 *
 * ## 解析链（每一段都有真实配置证据）
 *
 * ```
 * 世界格 → CE id（调用方给出）
 *   ├─ furniture 目标：configuration/furniture 下的 yml
 *   │    variants.<变体>.elements[type=item_display] → item + translation/scale
 *   └─ 该 item/block id → configuration/items 或 configuration/blocks 下的 yml
 *        model.path: create:block/depot/block
 *          → resourcepack/assets/create/models/block/depot/block.json
 *            → ModelBounds.resolve（父链合并、八角旋转、像素 AABB）
 *              → ModelBounds.toWorldDisplayNone / toWorldBlock（真实世界 AABB）
 * ```
 *
 * 实测样例：`create:depot` → `items/logistics_items.yml` 的 `model.path: create:block/depot/block`；
 * `create:chute` → `create:block/chute/block`；`create:andesite_funnel` → `create:block/funnel/item`
 * （furniture 元素 `translation: 0.0,0.8125,-0.3156`）。
 *
 * ## 资源来源：已释放目录优先，jar 兜底
 *
 * 服主可能改过 `plugins/CraftEngine/resources/create/` 下的模型（[com.linmumua.mucreate.resource.CraftEngineResources]
 * 的升级口径就是「用户改过不覆盖」），所以**必须先读已释放目录**，读不到才回落到 jar 默认，
 * 否则用户定制会被无声忽略。目录枚举（[Source.list]）只对磁盘来源可用 —— jar 内的资源
 * 无法低成本枚举，这一点在 [diskSource] 里写清楚，不假装能列。
 *
 * ## 缓存
 *
 * 索引与模型都只解析一次并缓存；[of] 内部**没有每 tick 磁盘 I/O**。
 * reload 时调用 [clearCache] 即可，缓存只保存「解析成功的有效模型」，
 * 失败结果同样缓存，避免每 tick 反复读一个坏文件。
 *
 * @author linmumua
 */
object ArmTargetBounds {

    /**
     * 资源来源。相对路径以 CE 包根为基准，例如
     * `configuration/items/logistics_items.yml`、`resourcepack/assets/create/models/block/depot/block.json`。
     */
    interface Source {
        /** 读一份文本；不存在返回 `null`。 */
        fun read(relativePath: String): String?

        /**
         * 列出某目录下的**文件名**（不含目录）。默认空表。
         *
         * 只有需要建索引的来源才必须实现；jar 内的资源无法低成本枚举，
         * 所以 [diskSource] 只从磁盘枚举。
         */
        fun list(relativeDir: String): List<String> = emptyList()
    }

    /** 目标实际怎么被渲染 —— 决定要不要套 NONE context 的居中与 Y 轴翻转。 */
    enum class Render {
        /**
         * CE furniture 的 `item_display`（`display_transform: none`）。
         *
         * 本包 depot/chute/funnel/belt **全部**是这条：它们在 `blocks/carriers.yml` 里是
         * 透明载体方块，视觉由 furniture 的 item_display 提供（`generated.yml` 里 235 处
         * `display_transform: none`）。
         */
        FURNITURE_DISPLAY,

        /** 真方块模型（CE block 或原版方块）：像素直接 /16，无居中、无翻转。 */
        BLOCK_MODEL,
    }

    /**
     * 要算包围盒的目标。
     *
     * @param ceId CE 完整 id（含命名空间），如 `create:depot`
     * @param x/y/z 世界方块整数坐标
     * @param yawDegrees 放置朝向，本项目口径：南 0 / 西 90 / 北 180 / 东 270（俯视顺时针）
     * @param variant CE furniture 变体名；`null` = 取 `ground`，再退首个含 item_display 的变体
     * @param chestDouble 该格是否为双箱的一半（从 `ChestBlock.TYPE` 读）。只在 `minecraft:chest` /
     *        `minecraft:trapped_chest` 上有意义；`true` 会返回 [Reason.DOUBLE_CHEST] 而不是
     *        拿单箱几何硬套。读不到就保持 `false`，此时按单箱闭合几何处理
     *        （见 [ChestGeometry.CLOSED_POLICY_NOTE]）
     */
    data class Target(
        val ceId: String,
        val x: Int,
        val y: Int,
        val z: Int,
        val yawDegrees: Float = 0f,
        val variant: String? = null,
        val render: Render = Render.FURNITURE_DISPLAY,
        val chestDouble: Boolean = false,
    )

    /** 算不出真实包围盒的原因。**每一种都可观测**，调用方应原样打日志。 */
    enum class Reason {
        /** 没有安装 [Source]，完全无法读资源。 */
        SOURCE_UNAVAILABLE,

        /** CE 配置里找不到这个 id 的 `model.path`。 */
        NO_MODEL_PATH,

        /** 路径解析到了但文件不存在（含原版 `minecraft:` 模型本包未收录）。 */
        MODEL_MISSING,

        /** 文件读到了但解析失败 / 超体积 / 超深度 / 父链成环。 */
        MODEL_UNREADABLE,

        /** 父链合并后没有任何 elements。 */
        NO_ELEMENTS,

        /** 原版箱子这类**实体渲染**，不是 JSON 立方体，不能当 cube。 */
        SPECIAL_RENDERER,

        /** 父链成环。 */
        CYCLE,

        /** 父链超深度。 */
        DEPTH,

        /** 文本或元素数超上限。 */
        TOO_LARGE,

        /** 家具元素是随视角转向的公告板（非 `fixed`），世界包围盒不唯一。 */
        VIEW_DEPENDENT,

        /** `item_model` 在 `display_context=none` 下只匹配到手持图标，没有世界几何。 */
        HANDHELD_ONLY,

        /** `item_model` 类型不认识（只支持 `minecraft:model` 与 `minecraft:select`）。 */
        UNSUPPORTED_MODEL_TYPE,

        /** 模型真实存在 `display.none` 且非 identity：组合顺序无证据，不猜。 */
        UNVERIFIED_DISPLAY_TRANSFORM,

        /** 双箱的一半：渲染 cuboid 与单箱不同，而 `Target` 拿不到 `ChestBlock.TYPE`。 */
        DOUBLE_CHEST,
    }

    /** [of] 的结果。 */
    sealed interface Result {
        /**
         * @param world 绝对世界坐标 AABB，可直接画框/做相交
         * @param pixels 模型像素空间原始 AABB（**未夹 0..16**，越界如实反映）
         * @param modelPath 实际解析到的模型路径，便于调用方核对/打日志
         */
        data class Known(val world: ModelBounds.Box, val pixels: ModelBounds.Box, val modelPath: String) : Result

        data class Unknown(val reason: Reason, val detail: String) : Result
    }

    // ---------------------------------------------------------------- 常量

    /** CE 包内配置目录。 */
    private const val ITEMS_DIR = "configuration/items"
    private const val BLOCKS_DIR = "configuration/blocks"
    private const val FURNITURE_DIR = "configuration/furniture"

    /** 资源包模型根（相对 CE 包根）。 */
    private const val MODELS_ROOT = "resourcepack/assets"

    /** 家具元素默认取这个变体。 */
    private const val DEFAULT_VARIANT = "ground"

    /**
     * 目标 display_context：CE 家具的 `item_display` 一律 `display_transform: none`
     * （`generated.yml` 里 235 处全为 none），所以世界几何取 `display_context=none` 那一支。
     */
    private const val DISPLAY_CONTEXT_NONE = "none"

    /**
     * **已核实的实体渲染方块 → 真实几何**（目前只有单箱闭合态）。
     *
     * 与 [SPECIAL_RENDERERS] 的区别：这些 id 确实不是 JSON 立方体，但它们的 cuboid 已经从
     * 官方客户端字节码里核实出来（见 [ChestGeometry]），所以能给出真实几何而不是 Unknown。
     */
    private val VERIFIED_ENTITY_RENDERERS: Map<String, (Target) -> ModelBounds.Box> = mapOf(
        "minecraft:chest" to { t -> ChestGeometry.closedSingleWorld(t.x, t.y, t.z, t.yawDegrees.toDouble()) },
        "minecraft:trapped_chest" to { t -> ChestGeometry.closedSingleWorld(t.x, t.y, t.z, t.yawDegrees.toDouble()) },
    )

    /**
     * **原版实体渲染**方块：它们的视觉不是 JSON 立方体，不能当 cube 处理。
     *
     * 逐条都有明确来由，不是启发式猜测：
     * - `chest` / `trapped_chest` / `ender_chest` → `ChestRenderer`（方块实体渲染器，
     *   模型由 `EntityModelSet` 的 chest 模型提供，**不在** `models/block` 里）；
     * - `shulker_box` → `ShulkerBoxRenderer`；
     * - `banner` → `BannerRenderer`。
     *
     * 桶（`barrel`）**不在此列**：它是普通 JSON 方块模型
     * （`barrel.json` → `cube_bottom_top` → `cube` → 整格 elements，已核实），
     * 只是本包没收录原版模型，会走 [Reason.MODEL_MISSING] —— 那是「没资源」，
     * 不是「不支持这种渲染方式」，两者不能混为一谈。
     */
    private val SPECIAL_RENDERERS: Set<String> = setOf(
        "minecraft:chest",
        "minecraft:trapped_chest",
        "minecraft:ender_chest",
        "minecraft:shulker_box",
        "minecraft:banner",
        "minecraft:white_banner",
        "minecraft:wall_banner",
    )

    // ---------------------------------------------------------------- 状态

    @Volatile
    private var source: Source? = null

    private val modelCache = java.util.concurrent.ConcurrentHashMap<String, ModelBounds.Resolution>()

    /** CE id → `model` 节点（可能为 `minecraft:select`，需按 display_context 求值）。 */
    private val modelPathIndex = java.util.concurrent.ConcurrentHashMap<String, Any?>()

    /** CE furniture id → 变体 → 元素姿态。 */
    private val furnitureIndex = java.util.concurrent.ConcurrentHashMap<String, Map<String, FurniturePose>>()

    private val indexLock = Any()

    @Volatile
    private var indexBuilt = false

    /** 索引是按哪个来源建的：来源换了必须重建，否则会把上一个来源的路径当成现在的。 */
    @Volatile
    private var indexSource: Source? = null

    // ---------------------------------------------------------------- 对外

    /** 安装资源来源（reload 时替换）。传 `null` 表示卸载并清空缓存。 */
    fun install(next: Source?) {
        synchronized(indexLock) {
            source = next
            indexBuilt = false
            indexSource = null
            modelPathIndex.clear()
            furnitureIndex.clear()
        }
        modelCache.clear()
    }

    /** 清空全部缓存（reload 时调一次）。缓存只存解析结果，不持有世界对象。 */
    fun clearCache() {
        synchronized(indexLock) {
            indexBuilt = false
            indexSource = null
            modelPathIndex.clear()
            furnitureIndex.clear()
        }
        modelCache.clear()
    }

    /** 用已安装的来源计算；未安装返回 [Reason.SOURCE_UNAVAILABLE]。 */
    fun of(target: Target): Result {
        val installed = source ?: return Result.Unknown(Reason.SOURCE_UNAVAILABLE, "未安装 ArmTargetBounds.Source")
        return of(target, installed)
    }

    /**
     * 用插件自己的资源装好来源，接线只需一行。
     *
     * @param releasedDir CE 已释放目录（由调用方从
     *        `CraftEngineResources.targetDir(plugin)` 取，见 `resource` 包）。
     *        **刻意不在这里直接引用那个对象**：本类只做几何/解析，不反向依赖资源释放模块，
     *        否则单测和模块边界都会被拖进一整套释放逻辑。
     * @param jarFallback jar 兜底读法，通常传 `{ p -> plugin.getResource("craftengine/create/$p")... }`
     *
     * **reload 钩子由调用方挂**（本对象不自己注册监听器，避免和别人的 reload 顺序打架）：
     * 重载时再调一次本方法，或调 [clearCache] 后重装即可。
     *
     * @return 安装好的来源，便于调用方复用
     */
    fun installFor(releasedDir: File, jarFallback: ((String) -> String?)? = null): Source {
        val src = diskSource(releasedDir, jarFallback)
        install(src)
        return src
    }

    /** 用显式来源计算（单测/临时诊断用，不读写全局状态）。 */
    fun of(target: Target, src: Source): Result {
        val id = target.ceId.trim()
        if (id.isEmpty()) return Result.Unknown(Reason.NO_MODEL_PATH, "ceId 为空")

        // 先判实体渲染：这类方块**根本没有** JSON 立方体模型，先去查 model.path 只会
        // 得到一个误导性的「没有配置」，掩盖真正原因（箱子不能当 cube）。
        if (id in SPECIAL_RENDERERS) {
            // 已经用官方客户端字节码核实过 cuboid 的那几个（目前是单箱），给真实几何；
            // 其余仍然 Unknown —— 有证据的支持、没证据的如实说不支持。
            val verified = VERIFIED_ENTITY_RENDERERS[id]
            if (verified != null) {
                ChestGeometry.unsupportedReason(target.chestDouble)?.let { why ->
                    return Result.Unknown(Reason.DOUBLE_CHEST, "目标 $id：$why")
                }
                val world = verified(target)
                return Result.Known(
                    world = world,
                    pixels = ChestGeometry.CLOSED_SINGLE_PIXELS,
                    modelPath = "$id#ChestModel.createSingleBodyLayer（${ChestGeometry.CLOSED_POLICY_NOTE}）",
                )
            }
            return Result.Unknown(
                Reason.SPECIAL_RENDERER,
                "$id 是实体渲染（方块实体渲染器），视觉不是 JSON 立方体，且本模块尚未核出它的 cuboid，" +
                    "不能当 cube 处理",
            )
        }

        val render = target.render
        val pose = if (render == Render.FURNITURE_DISPLAY) furniturePose(id, target.variant, src) else null

        // 家具：模型来自元素的 item；方块：模型来自 blocks/items 表
        val modelNode: Any? = when (render) {
            Render.FURNITURE_DISPLAY -> {
                val itemId = pose?.item ?: id
                itemModelOf(itemId, src) ?: itemModelOf(id, src)
            }
            Render.BLOCK_MODEL -> itemModelOf(id, src)
        }

        // item_model 可能不是单个模型：CE 用 `minecraft:select property=minecraft:display_context`
        // 按上下文分流（本包 28 处，如 kinetic.yml 的 create:andesite_ladder）。
        // item_display 渲染的是 `none` 那一支；`fallback` 是背包/手持图标，**不是世界几何**。
        val selection = evaluateDisplayContext(modelNode, DISPLAY_CONTEXT_NONE)
        val chosenPath: String? = when (selection) {
            is Selection.Model -> selection.path
            is Selection.HandheldOnly -> return Result.Unknown(
                Reason.HANDHELD_ONLY,
                "目标 $id 的 item_model 在 display_context=$DISPLAY_CONTEXT_NONE 下只匹配到手持图标" +
                    "（${selection.path}），没有世界几何，不能当方块模型画框",
            )
            is Selection.Unsupported -> return Result.Unknown(
                Reason.UNSUPPORTED_MODEL_TYPE,
                "目标 $id 的 item_model 类型 ${selection.type} 暂不支持求值（只支持 minecraft:model 与 minecraft:select）",
            )
            Selection.Absent -> vanillaConventionalModel(id, src)
        }
        val modelId = chosenPath ?: return Result.Unknown(
            Reason.NO_MODEL_PATH,
            "目标 $id 在 CE 配置里找不到可用模型（render=$render，已查 $ITEMS_DIR 与 $BLOCKS_DIR，" +
                "display_context=$DISPLAY_CONTEXT_NONE）",
        )

        val resolution = resolveModel(modelId, src)
        val model = when (resolution) {
            is ModelBounds.Resolution.Ok -> resolution.model
            is ModelBounds.Resolution.Failed -> return Result.Unknown(
                mapFailure(resolution.failure),
                "目标 $id 的模型 $modelId 解析失败：${resolution.detail}",
            )
        }
        val pixels = ModelBounds.boxOf(model)
            ?: return Result.Unknown(Reason.NO_ELEMENTS, "目标 $id 的模型 $modelId 合并父链后没有可用元素")

        // display_context=none 的实际 display 变换：本包真实模型都没有 `none` 键
        // （depot/chute 的 display 为空，funnel/item 只有 gui/ground/fixed/head/三/第一人称），
        // 所以按 identity 处理。真出现非 identity 的 none 时不猜组合顺序，明确报未知。
        val noneTransform = ModelBounds.displayOf(model, DISPLAY_CONTEXT_NONE)
        if (noneTransform != null && !ModelBounds.isIdentity(noneTransform)) {
            return Result.Unknown(
                Reason.UNVERIFIED_DISPLAY_TRANSFORM,
                "目标 $id 的模型 $modelId 带有非 identity 的 display.$DISPLAY_CONTEXT_NONE" +
                    "（rotation=${noneTransform.rotation} translation=${noneTransform.translation}" +
                    " scale=${noneTransform.scale}），组合顺序无字节码证据，不猜",
            )
        }

        val yaw = target.yawDegrees.toDouble()
        val world = when (render) {
            Render.FURNITURE_DISPLAY -> {
                // 非 fixed 公告板会让模型随视角转向，世界空间 AABB 就不再良定义。
                // 本包 366 处 item_display **全部**是 fixed，所以正常不会走到这里；
                // 真遇到就明确报未知，不拿一个「会随镜头变的框」冒充结果。
                val billboard = pose?.billboard
                if (billboard != null && !billboard.equals("fixed", ignoreCase = true)) {
                    return Result.Unknown(
                        Reason.VIEW_DEPENDENT,
                        "$id 的家具元素 billboard=$billboard（非 fixed），世界包围盒随视角变化，无法给出确定框",
                    )
                }
                ModelBounds.toWorldDisplayNone(
                    px = pixels,
                    origin = ModelBounds.displayOrigin(
                        target.x, target.y, target.z,
                        pose?.position ?: ModelBounds.Vec3(0.0, 0.0, 0.0),
                        yaw,
                    ),
                    translation = pose?.translation ?: ModelBounds.Vec3(0.0, 0.0, 0.0),
                    yawDegrees = yaw,
                    scale = pose?.scale ?: 1.0,
                    elementRotation = pose?.rotation ?: ModelBounds.Vec3(0.0, 0.0, 0.0),
                )
            }
            Render.BLOCK_MODEL -> ModelBounds.toWorldBlock(
                px = pixels,
                origin = ModelBounds.Vec3(target.x.toDouble(), target.y.toDouble(), target.z.toDouble()),
                yawDegrees = yaw,
            )
        }
        return Result.Known(world, pixels, modelId)
    }

    /** 已释放目录优先、jar 兜底的磁盘来源。 */
    fun diskSource(releasedDir: File, jar: ((String) -> String?)? = null): Source = object : Source {
        override fun read(relativePath: String): String? {
            val file = File(releasedDir, relativePath)
            if (file.isFile) {
                // 已释放目录 = 服主可改的定制，优先；读失败才回落到 jar
                val text = runCatching { file.readText() }.getOrNull()
                if (text != null) return text
            }
            return jar?.invoke(relativePath)
        }

        /**
         * 只从磁盘枚举：jar 内的资源无法低成本列出，这里**不假装能列**。
         * 正常流程下 [com.linmumua.mucreate.resource.CraftEngineResources] 一定已经把
         * 整包释放到磁盘，所以枚举不会落空。
         */
        override fun list(relativeDir: String): List<String> {
            val dir = File(releasedDir, relativeDir)
            if (!dir.isDirectory) return emptyList()
            return dir.listFiles()
                ?.filter { it.isFile }
                ?.map { it.name }
                ?.sorted()
                ?: emptyList()
        }
    }

    /** 内存来源（单测用）：`files` 的键是相对 CE 包根的路径。 */
    fun memorySource(files: Map<String, String>): Source = object : Source {
        override fun read(relativePath: String): String? = files[relativePath]

        override fun list(relativeDir: String): List<String> {
            val prefix = relativeDir.trimEnd('/') + "/"
            return files.keys
                .filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix) }
                .filter { !it.contains('/') }
                .sorted()
        }
    }

    // ---------------------------------------------------------------- 索引

    private class FurniturePose(
        val item: String?,
        val translation: ModelBounds.Vec3,
        val scale: Double,
        val position: ModelBounds.Vec3,
        val rotation: ModelBounds.Vec3,
        val billboard: String?,
    )

    private fun ensureIndex(src: Source) {
        if (indexBuilt && indexSource === src) return
        synchronized(indexLock) {
            if (indexBuilt && indexSource === src) return
            val paths = HashMap<String, Any?>()
            val furniture = HashMap<String, Map<String, FurniturePose>>()
            for (dir in listOf(ITEMS_DIR, BLOCKS_DIR)) {
                for (name in src.list(dir)) {
                    if (!name.endsWith(".yml") && !name.endsWith(".yaml")) continue
                    val text = src.read("$dir/$name") ?: continue
                    val map = CeYaml.loadMap(text) ?: continue
                    collectModelPaths(entriesOf(map, if (dir == ITEMS_DIR) "items" else "blocks"), paths)
                }
            }
            for (name in src.list(FURNITURE_DIR)) {
                if (!name.endsWith(".yml") && !name.endsWith(".yaml")) continue
                val text = src.read("$FURNITURE_DIR/$name") ?: continue
                val map = CeYaml.loadMap(text) ?: continue
                collectFurniture(entriesOf(map, "furniture"), furniture)
            }
            modelPathIndex.clear()
            furnitureIndex.clear()
            modelPathIndex.putAll(paths)
            furnitureIndex.putAll(furniture)
            // 来源换了，**模型缓存也必须一起清**：同一个模型 id 在不同来源下内容可能不同
            // （服主改过已释放目录、或单测给了覆盖样本），不清就会把上一个来源的几何当成现在的。
            modelCache.clear()
            indexSource = src
            indexBuilt = true
        }
    }

    /**
     * 取出配置的**条目表**，解掉顶层包装。
     *
     * CE 的配置文件都带一层包装键（实测：`items/logistics_items.yml` 第 8 行 `items:`、
     * `furniture/generated.yml` 第 19 行 `furniture:`、`blocks/generated.yml` 第 12 行 `blocks:`）。
     * 直接遍历根键会把包装名当成 id，**一个条目都索引不到**，而且不报错 ——
     * 表现为「所有目标都 NO_MODEL_PATH」，最难查。
     *
     * 兼容两种情况：有包装键就取它；没有包装（单测/精简配置）就直接用根映射。
     */
    private fun entriesOf(root: Map<String, Any?>, wrapper: String): Map<String, Any?> {
        val wrapped = root[wrapper]
        if (wrapped is Map<*, *>) {
            val out = LinkedHashMap<String, Any?>(wrapped.size)
            for ((key, value) in wrapped) {
                val name = key?.toString() ?: continue
                out[name] = value
            }
            return out
        }
        return root
    }

    private fun collectModelPaths(root: Map<String, Any?>, out: MutableMap<String, Any?>) {
        for ((key, value) in root) {
            val entry = value as? Map<*, *> ?: continue
            // 存**整个 model 节点**而不是只存 path：它可能是 minecraft:select，需要按
            // display_context 求值后才能得到真正的模型路径。
            val model = entry["model"] ?: continue
            // 先写的不覆盖：items 与 blocks 里同名 id 极少，真撞了保留先读到的（文件按名排序，稳定）
            out.putIfAbsent(key, model)
        }
    }

    private fun collectFurniture(root: Map<String, Any?>, out: MutableMap<String, Map<String, FurniturePose>>) {
        for ((key, value) in root) {
            val entry = value as? Map<*, *> ?: continue
            val variants = entry["variants"] as? Map<*, *> ?: continue
            val byVariant = LinkedHashMap<String, FurniturePose>()
            for ((variantKey, variantValue) in variants) {
                val variantName = variantKey?.toString() ?: continue
                val variant = variantValue as? Map<*, *> ?: continue
                val elements = variant["elements"] as? List<*> ?: continue
                val element = elements.asSequence()
                    .mapNotNull { it as? Map<*, *> }
                    .firstOrNull { it["type"]?.toString()?.equals("item_display", ignoreCase = true) == true }
                    ?: continue
                val scale = scalarOf(element["scale"]) ?: 1.0
                byVariant[variantName] = FurniturePose(
                    item = element["item"]?.toString(),
                    translation = vec3Of(element["translation"]) ?: ModelBounds.Vec3(0.0, 0.0, 0.0),
                    scale = scale,
                    position = vec3Of(element["position"]) ?: ModelBounds.Vec3(0.0, 0.0, 0.0),
                    rotation = vec3Of(element["rotation"]) ?: ModelBounds.Vec3(0.0, 0.0, 0.0),
                    billboard = element["billboard"]?.toString(),
                )
            }
            if (byVariant.isNotEmpty()) out.putIfAbsent(key, byVariant)
        }
    }

    private fun itemModelOf(ceId: String, src: Source): Any? {
        ensureIndex(src)
        return modelPathIndex[ceId]
    }

    /** 按 `display_context` 求值 item_model 的结果。 */
    private sealed interface Selection {
        /** 命中的模型路径（世界几何）。 */
        data class Model(val path: String) : Selection

        /** 只命中手持图标（`fallback`），**没有世界几何**。 */
        data class HandheldOnly(val path: String) : Selection

        /** 不认识的 item_model 类型（如 `minecraft:composite`），不猜。 */
        data class Unsupported(val type: String) : Selection

        /** 没有配置任何 item_model。 */
        data object Absent : Selection
    }

    /**
     * 按 `display_context` 求值一个 item_model 节点。
     *
     * ## 为什么必须按上下文求值
     *
     * CE 的 `item_model` 在本包有 **28 处**写成
     * ```yaml
     * model:
     *   type: minecraft:select
     *   property: minecraft:display_context
     *   cases:
     *     - when: none
     *       model: {type: minecraft:model, path: create:block/andesite_ladder}
     *   fallback: {type: minecraft:model, path: create:item/andesite_ladder}
     * ```
     * （`configuration/items/kinetic.yml` 等）。家具的 `item_display` 元素走
     * `display_transform: none`，所以世界里的几何是 **`when: none` 那一支**；
     * `fallback` 是背包/手持图标，把它当世界几何会画出完全不同的形状。
     *
     * 所以：`none` 分支命中 → 用它的模型；只有 fallback → [Selection.HandheldOnly]，
     * 由调用方报未知；**绝不拿 fallback 冒充世界几何**。
     *
     * @param node `model` 节点的原始结构（Map / 也可能是字符串路径）
     * @param context 目标 display_context，本项目取 `none`
     */
    private fun evaluateDisplayContext(node: Any?, context: String): Selection {
        if (node == null) return Selection.Absent
        // 少数配置直接写字符串路径
        if (node is String) return if (node.isBlank()) Selection.Absent else Selection.Model(node)
        val map = node as? Map<*, *> ?: return Selection.Absent
        val type = map["type"]?.toString()?.lowercase()
        val directPath = map["path"]?.toString()?.takeIf { it.isNotBlank() }
        if (type == null || type == "minecraft:model") {
            return if (directPath != null) Selection.Model(directPath) else Selection.Absent
        }
        if (type != "minecraft:select") return Selection.Unsupported(type)

        val cases = map["cases"] as? List<*> ?: emptyList<Any?>()
        for (case in cases) {
            val entry = case as? Map<*, *> ?: continue
            if (!whenMatches(entry["when"], context)) continue
            val chosen = evaluateDisplayContext(entry["model"], context)
            // 命中的分支如果自身又缺路径，继续看后面的 case，不要静默取 fallback
            if (chosen !is Selection.Absent) return chosen
        }
        val fallback = evaluateDisplayContext(map["fallback"], context)
        return when (fallback) {
            is Selection.Model -> Selection.HandheldOnly(fallback.path)
            is Selection.HandheldOnly -> fallback
            is Selection.Unsupported -> fallback
            Selection.Absent -> Selection.Absent
        }
    }

    /** `when` 可能是单个字符串，也可能是字符串列表。 */
    private fun whenMatches(raw: Any?, context: String): Boolean = when (raw) {
        null -> false
        is String -> raw.equals(context, ignoreCase = true)
        is List<*> -> raw.any { it?.toString()?.equals(context, ignoreCase = true) == true }
        else -> raw.toString().equals(context, ignoreCase = true)
    }

    private fun furniturePose(ceId: String, variant: String?, src: Source): FurniturePose? {
        ensureIndex(src)
        val byVariant = furnitureIndex[ceId] ?: return null
        variant?.let { return byVariant[it] }
        return byVariant[DEFAULT_VARIANT] ?: byVariant.values.first()
    }

    // ---------------------------------------------------------------- 模型

    private fun resolveModel(modelId: String, src: Source): ModelBounds.Resolution {
        // 先过索引：它负责在来源变化时把模型缓存一起清掉（见 ensureIndex）
        ensureIndex(src)
        modelCache[modelId]?.let { return it }
        val resolution = ModelBounds.resolve(modelId) { id -> src.read(modelFileOf(id)) }
        modelCache[modelId] = resolution
        return resolution
    }

    /** 模型 id → 资源包内相对路径。裸 id（`block/block`）按 `minecraft` 命名空间。 */
    private fun modelFileOf(id: String): String {
        val namespace = if (id.contains(':')) id.substringBefore(':') else "minecraft"
        val path = if (id.contains(':')) id.substringAfter(':') else id
        return "$MODELS_ROOT/$namespace/models/$path.json"
    }

    /**
     * 原版方块的**约定路径**回退：`minecraft:barrel` → `minecraft:block/barrel`。
     *
     * 双重确认才采用，不是猜：
     * 1. 只对 `minecraft:` 命名空间生效（CE 包内的 id 一律走配置，不套约定）；
     * 2. 只有该模型文件**真的能读到**才返回，读不到就交给调用方报 `NO_MODEL_PATH`。
     *
     * 本包**没有**收录任何原版 `models/block`，所以当前这条分支对本包的桶/箱子都不成立：
     * 桶会落到 `NO_MODEL_PATH`（没有资源），箱子更早被 [SPECIAL_RENDERERS] 拦成
     * `SPECIAL_RENDERER`（渲染方式不同）。两者原因不同，不能混报成「已支持」。
     */
    private fun vanillaConventionalModel(id: String, src: Source): String? {
        if (!id.startsWith("minecraft:")) return null
        val name = id.removePrefix("minecraft:")
        if (name.isEmpty() || name.contains('/')) return null
        val candidate = "minecraft:block/$name"
        return if (src.read(modelFileOf(candidate)) != null) candidate else null
    }

    private fun mapFailure(failure: ModelBounds.Failure): Reason = when (failure) {
        ModelBounds.Failure.NOT_FOUND -> Reason.MODEL_MISSING
        ModelBounds.Failure.UNREADABLE -> Reason.MODEL_UNREADABLE
        ModelBounds.Failure.TOO_LARGE -> Reason.TOO_LARGE
        ModelBounds.Failure.DEPTH -> Reason.DEPTH
        ModelBounds.Failure.CYCLE -> Reason.CYCLE
        ModelBounds.Failure.NO_ELEMENTS -> Reason.NO_ELEMENTS
    }

    /**
     * 三元组解析，**两种写法都要认**。
     *
     * CE 的家具元素在 YAML 里写的是 `translation: 0.0,0.5,0.0`（真实配置，见
     * `configuration/furniture/generated.yml`），在 YAML 语义下这是一个**逗号分隔的字符串**，
     * 不是序列；而模型 JSON 里是 `[0, 0, 0]` 的序列。只认其中一种就会把真实的
     * 家具平移静默读成 0 —— 选框整体错位，而且不抛异常。
     */
    private fun vec3Of(raw: Any?): ModelBounds.Vec3? {
        val parts: List<Any?> = when (raw) {
            is List<*> -> raw
            is String -> raw.split(',')
            else -> return null
        }
        if (parts.size < 3) return null
        val x = numberOf(parts[0]) ?: return null
        val y = numberOf(parts[1]) ?: return null
        val z = numberOf(parts[2]) ?: return null
        return ModelBounds.Vec3(x, y, z)
    }

    /** 标量：数字，或 `1.0` / `1.0,1.0,1.0` 这类字符串（取第一个分量）。 */
    private fun scalarOf(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble()
        is String -> raw.substringBefore(',').trim().toDoubleOrNull()
        else -> null
    }

    private fun numberOf(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble()
        is String -> raw.trim().toDoubleOrNull()
        else -> null
    }
}
