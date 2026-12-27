package com.linmumua.mucreate.preserve

import com.linmumua.mucreate.resource.CeYaml
import org.bukkit.plugin.Plugin
import java.util.logging.Logger

/**
 * 保留家具的**配置解析层**：把 CE 家具 YAML 读成「变体 → 元素 + 命中框」的数据模型。
 *
 * ## 为什么保留家具还要读 CE 配置
 *
 * 保留家具（座椅、工具箱、邮箱、桌布）的视觉不由插件硬编码 —— 它们的模型、`translation`、
 * `scale`、`billboard`、命中框尺寸全部写在 CE 的家具配置里，而且**逐件不同**：
 *
 * | 家族 | 元素 translation | 命中框 |
 * |---|---|---|
 * | 座椅 | `0,0.5,0` | `shulker`（旧配置 `scale: 0.98`，A5 兼容层已改 `1.0`） |
 * | 工具箱 | `0,0.5,0.0312` | `shulker`，`scale: 1.0` |
 * | 邮箱 | `0.0312,0.5,0` | `shulker`，`scale: 1.0` |
 * | 桌布 | `0,1.125,0` | 只有 `interaction`（**无 AABB**） |
 *
 * 如果代码里写死「模型中心、无偏移」，工具箱与邮箱会偏 1/32 格、桌布会下沉一整格 ——
 * 这种偏差在实机上只表现为"看着有点歪"，没有日志几乎无法定位。所以**一律从配置读**。
 *
 * ## 保留原始键，不做「单模型假设」
 *
 * [Element.raw] / [Hitbox.raw] 保留该条的**完整原始映射**。这样：
 * - 现在的 67 件只有 `item_display` + `translation` 也好，
 * - 以后某件配上 `scale`、`rotation`、`brightness` 或第二个元素也好，
 *
 * 解析层都不会因为"代码只认识一种形态"而丢字段。解析出的强类型字段是**便捷视图**，
 * 不是事实来源；事实来源永远是 [Element.raw] / [Hitbox.raw]。
 *
 * ## 只认这四个家族，不冒充覆盖全部家具
 *
 * [Family] 只包含**本轮真正迁移**的六类（16 色 × 座椅/工具箱/邮箱 + 19 个桌布
 * + 14 个窗户 + 3 个栅栏 = 84 件）。
 * [familyOf] 对其它家具一律返回 `null` —— 剩余家具（唱片机、留声机、阀件、装饰件等）
 * 仍然保留 CE 家具形态，**本轮不迁移、也不宣称已经迁移**。
 *
 * ## YAML 走 SnakeYAML
 *
 * 复用 `resource/CeYaml`（本仓运行期 YAML 的唯一入口，已开重复键拒绝 / alias 上限 /
 * `SafeConstructor`）。这里不引第二套读法，避免"同一份配置两种解析"。
 *
 * @author linmumua
 */
object PreserveCatalog {

    /** 命名空间（与 `SailCarrier` / `BlockPlacement` 同口径）。 */
    const val NS: String = "create"

    /** 本轮迁移的六类保留家具。 */
    enum class Family(val suffix: String) {

        /** 座椅：碰撞由 CE 载体方块提供整格 1×1×1。 */
        SEAT("seat"),

        /** 工具箱：同上。 */
        TOOLBOX("toolbox"),

        /** 邮箱：同上。 */
        POSTBOX("postbox"),

        /** 桌布：**零碰撞**，点击靠持久位置 + 射线，不生成任何方块/实体。 */
        TABLE_CLOTH("table_cloth"),

        /** 窗户（14 件木质/铁质窗）：零碰撞，同 [TABLE_CLOTH] 的处理方式。 */
        WINDOW("window"),

        /** 栅栏装饰（`andesite`/`brass`/`copper_bars`）：零碰撞。**不含 `copycat_bars`**。 */
        BARS("bars"),
        ;

        /**
         * 是否零碰撞。
         *
         * 这些家具在原配置里就只有 `interaction`（无 AABB），保持零碰撞是**原样保留**，
         * 而不是"省略碰撞"；反过来给它塞一个整格方块就是偷换（用户明确禁止）。
         */
        val zeroCollision: Boolean
            get() = this == TABLE_CLOTH || this == WINDOW || this == BARS
    }

    /** 三元组：`translation` / `scale` / `rotation` / `position` 共用。 */
    data class Vec3(val x: Double, val y: Double, val z: Double) {
        companion object {
            val ZERO = Vec3(0.0, 0.0, 0.0)
            val ONE = Vec3(1.0, 1.0, 1.0)
        }
    }

    /**
     * 一个展示元素（当前配置里都是 `type: item_display`）。
     *
     * @param position **展示实体自身在格内的位置偏移**（相对方块中心，单位格）。
     *        实测用法：墙面变体 `0,0,0.5` 把实体推到贴墙那一面，天花板变体 `0,-0.5,0`
     *        把实体压到下半格。**它不进 `Transformation`**，而是加在实体坐标上 ——
     *        与 `translation`（模型相对实体原点的平移）是两个不同的量，混用会把模型甩出格子。
     * @param translation 模型相对实体原点的平移（**单位是格**，见 CE 的
     *        `(模型像素-8)/16 + translation` 口径；桌布的 `1.125` 就是这么来的）
     * @param scale 逐轴缩放；配置写单个数时三轴同值
     * @param rotation 元素旋转，**逐轴角度**（度），按 `x,y,z` 三个分量原样保存。
     *        实测取值形如 `0,90,0`、`-90,0,0`、`180,0,0`（见 `PreserveGeometry.rotationOf` 的口径说明）
     * @param raw 该元素的完整原始映射（**事实来源**，禁止用强类型字段反推它）
     */
    data class Element(
        val type: String,
        val item: String?,
        val displayTransform: String?,
        val billboard: String?,
        val position: Vec3,
        val translation: Vec3,
        val scale: Vec3,
        val rotation: Vec3?,
        val shadowRadius: Float?,
        val shadowStrength: Float?,
        val raw: Map<String, Any?>,
    )

    /**
     * 一个命中框。
     *
     * ## `position` 的三轴口径**不同**（CE 字节码实测，别按"中心"一刀切）
     *
     * 权威证据：CE 26.10 的 `InteractionFurnitureHitbox` 用
     * `AABB.makeBoundingBox(origin + position, width, height)` 构造盒，
     * 而该方法的字节码是
     * ```
     * minX = pos.x - width/2,  maxX = pos.x + width/2
     * minY = pos.y,            maxY = pos.y + height
     * minZ = pos.z - width/2,  maxZ = pos.z + width/2
     * ```
     * `ShulkerFurnitureHitboxConfig.createAABB` 同理（`y` 从 `0` 到 `scale`）。
     *
     * 而家具原点（`FurniturePlacement.origin`）是**底的格中心**：
     * 水平居中、Y 在格底。所以相对格最小角换算后是
     * - **X / Z 相对水平中心**（要 +0.5）
     * - **Y 相对格底面**（**不加 0.5**）
     *
     * 换句话说 `position.y` 就是盒的**底边高度**。之前把三轴都当"相对方块中心"写进文档是错的；
     * 若照着那个错文档给 Y 再 +0.5，本批 67 件的碰撞盒会整体抬高半格、全部变形。
     *
     * @param type `shulker`（真实碰撞箱实体）或 `interaction`（只有点击框）
     * @param position 命中框锚点：**X/Z 为水平中心、Y 为底面高度**（详见上）
     * @param width 水平边长（`interaction` 用）
     * @param height 高度（`interaction` 用）
     * @param scale 缩放（`shulker` 用；座椅原值 0.98，A5 兼容层已改 1.0）
     */
    data class Hitbox(
        val type: String,
        val position: Vec3,
        val width: Double?,
        val height: Double?,
        val direction: String?,
        val scale: Double?,
        val invisible: Boolean,
        val blocksBuilding: Boolean,
        val interactive: Boolean,
        val canUseItemOn: Boolean,
        val canBeHitByProjectile: Boolean,
        val raw: Map<String, Any?>,
    )

    /** 一个变体（当前 67 件全部只有 `ground`）。 */
    data class Variant(
        val name: String,
        val elements: List<Element>,
        val hitboxes: List<Hitbox>,
        val lootSpawnOffset: Vec3?,
    )

    /** 一件家具的完整解析结果。 */
    data class Entry(
        val id: String,
        /** `settings.item`（拆卸掉落的身份物品）。 */
        val settingsItem: String?,
        val variants: Map<String, Variant>,
    ) {

        fun variant(name: String): Variant? = variants[name]

        /** 唯一变体（67 件都是它）。 */
        val ground: Variant? get() = variants["ground"]

        /** 只有一个变体时返回它，否则 `null`（多变体必须显式指定，不替调用方猜）。 */
        fun soleVariant(): Variant? = variants.values.singleOrNull()
    }

    /** 只读目录。 */
    class Catalog(private val entries: Map<String, Entry>) {

        val ids: Set<String> get() = entries.keys

        val size: Int get() = entries.size

        fun entry(id: String): Entry? = entries[id]

        fun contains(id: String): Boolean = entries.containsKey(id)

        /** 按家族分组的已解析 id（诊断用）。 */
        fun byFamily(): Map<Family, List<String>> =
            Family.entries.associateWith { family ->
                entries.keys.filter { PreserveCatalog.familyOf(it) == family }.sorted()
            }
    }

    /** 空目录：读不到资源时的降级结果（调用方据此拒绝放置，不伪造成功）。 */
    val EMPTY: Catalog = Catalog(emptyMap())

    @Volatile
    private var installed: Catalog = EMPTY

    /**
     * 当前生效的目录（由启用流程 [install] 绑定）。
     *
     * 为什么不要求每个调用点传目录：交互/拆除/点击是**事件驱动**的，调用方（监听器）
     * 手里没有目录对象；而"用哪份配置"是全局事实，不该由事件分发链逐层透传。
     * 未绑定（仍在 [EMPTY]）时所有入口一律拒绝，不会拿空目录当"没有这件家具所以随便放"。
     */
    val current: Catalog get() = installed

    /** 绑定启用期加载到的目录。 */
    fun install(catalog: Catalog) {
        installed = catalog
    }

    /** 停用/重载：解绑，避免用旧配置继续处理世界里的格子。 */
    fun uninstall() {
        installed = EMPTY
    }

    /** 本轮会迁移的家族（顺序即诊断输出顺序）。 */
    val families: List<Family> get() = Family.entries

    // ── 家族判定 ─────────────────────────────────────────────────────

    /**
     * 该 id 属于哪一类保留家具；其它家具返回 `null`。
     *
     * 两套判据，刻意不同：
     * - 座椅/工具箱/邮箱/桌布：按**后缀**（`create:light_blue_seat`、`create:andesite_table_cloth`）。
     *   这四类的后缀在真实配置里没有歧义，且数量会随颜色增减。
     * - 窗户/栅栏：按 [EXPLICIT_ZERO_COLLISION] **显式白名单**（17 件）。
     *   因为 `_bars` 后缀里混着 `copycat_bars`（复制外观工具，本轮排除），
     *   后缀匹配会把它误当装饰家具抢走。
     *
     * [EXCLUDED_IDS] 里的 id 无论后缀如何都返回 `null`。
     */
    fun familyOf(id: String): Family? {
        val bare = id.substringAfter(':')
        if (bare in EXCLUDED_IDS) return null
        // 两个零碰撞装饰家族走**显式 allowlist**，绝不按后缀匹配。
        // 反证（实测）：`*_bars` 现有 4 个，其中 `copycat_bars` 是复制方块外观的工具件，
        // 本轮明确排除；若按 `_bars` 后缀匹配就会把它当成装饰家具抢过来。
        EXPLICIT_ZERO_COLLISION[bare]?.let { return it }
        return Family.entries.firstOrNull {
            it != Family.WINDOW && it != Family.BARS &&
                (bare == it.suffix || bare.endsWith("_${it.suffix}"))
        }
    }

    /**
     * 零碰撞装饰的**显式白名单**（17 件）。
     *
     * 为什么不用后缀：`_window` 目前恰好只匹配这 14 件，但 `_bars` 里混着
     * `copycat_bars`（复制外观工具，本轮排除）。用后缀等于把"当前配置巧合"当成规则，
     * 以后任何人加一个机械 `*_bars` 都会被静默划进家具。
     */
    val EXPLICIT_ZERO_COLLISION: Map<String, Family> = buildMap {
        for (wood in listOf(
            "acacia", "bamboo", "birch", "cherry", "crimson", "dark_oak",
            "industrial_iron", "jungle", "mangrove", "oak", "ornate_iron",
            "spruce", "warped", "weathered_iron",
        )) {
            put("${wood}_window", Family.WINDOW)
        }
        for (metal in listOf("andesite", "brass", "copper")) {
            put("${metal}_bars", Family.BARS)
        }
    }

    /** 本轮**明确排除**的 id（有相似后缀但不是装饰家具）。 */
    val EXCLUDED_IDS: Set<String> = setOf("copycat_bars")

    /**
     * 该 id 的 CE **载体方块** id；**零碰撞家族一律没有载体**，返回 `null`。
     *
     * 零碰撞 = 桌布、窗户、栅栏三类（共 19 + 17 = 36 件）：它们在真实配置里只有
     * `interaction` 命中框，世界里既没有方块也没有实体，身份来自托管层持久记录。
     *
     * 载体方块由 A5 的 `blocks/carriers.yml` 提供（`state.auto_state` = 透明真实状态、
     * `transparent: true`），因此**整格 1×1×1 碰撞由方块本身提供**，插件不得再叠加碰撞。
     */
    fun carrierBlockId(id: String): String? {
        val family = familyOf(id) ?: return null
        if (family.zeroCollision) return null
        return "$NS:${id.substringAfter(':')}"
    }

    // ── 解析 ────────────────────────────────────────────────────────

    /**
     * 从若干家具 YAML 文本解析（纯函数，单测直接喂字符串）。
     *
     * 同一 id 出现在多份文本里时**先出现的赢**，并把冲突记进 [conflicts]
     * —— 后置的重复定义通常意味着配置迁移没收敛，静默覆盖会让"哪份生效"说不清。
     *
     * @param furnitureTexts 每份文本的根下 `furniture:` 段
     */
    fun parse(furnitureTexts: List<String>): Catalog {
        val entries = LinkedHashMap<String, Entry>()
        val conflicts = ArrayList<String>()
        for (text in furnitureTexts) {
            val root = CeYaml.loadMap(text) ?: continue
            val section = root["furniture"] as? Map<*, *> ?: continue
            for ((rawKey, rawValue) in section) {
                val key = rawKey?.toString() ?: continue
                val body = rawValue as? Map<*, *> ?: continue
                val id = key.substringAfter(':').trim()
                if (id.isEmpty()) continue
                val entry = parseEntry(id, body) ?: continue
                if (entries.containsKey(id)) {
                    conflicts += id
                    continue
                }
                entries[id] = entry
            }
        }
        lastConflicts = conflicts
        return Catalog(entries)
    }

    /**
     * 从插件资源加载。
     *
     * 只要这两份：桌面/座椅类旧定义在 `legacy_carrier_compat.yml`（A5 的两阶段兼容层），
     * 桌布定义仍在 `generated.yml`。缺哪份只记日志并继续，不影响另一份。
     */
    fun load(plugin: Plugin, logger: Logger): Catalog {
        val texts = ArrayList<String>(2)
        for (path in SOURCE_FILES) {
            val text = readResource(plugin, path)
            if (text == null) {
                logger.warning("[preserve] 家具配置缺失：$path（该文件的保留家具将不会被认出）")
                continue
            }
            texts += text
        }
        if (texts.isEmpty()) {
            logger.warning("[preserve] 未能读到任何家具配置：保留家具放置/迁移一律拒绝（不伪造成功）")
            return EMPTY
        }
        val catalog = parse(texts)
        if (lastConflicts.isNotEmpty()) {
            logger.warning("[preserve] 以下家具 id 在多份配置里重复定义（保留先出现的那份）：$lastConflicts")
        }
        val covered = catalog.ids.count { familyOf(it) != null }
        if (covered == 0) {
            logger.warning("[preserve] 已加载家具配置里没有任何保留家具家族（seat/toolbox/postbox/table_cloth/window/bars）")
        }
        return catalog
    }

    /** 加载时读过的资源路径（诊断 / 契约测试用）。 */
    val SOURCE_FILES: List<String> = listOf(
        "craftengine/create/configuration/furniture/legacy_carrier_compat.yml",
        "craftengine/create/configuration/furniture/generated.yml",
    )

    /** 最近一次 [parse] 里重复定义的 id。 */
    @Volatile
    var lastConflicts: List<String> = emptyList()
        private set

    private fun readResource(plugin: Plugin, path: String): String? = runCatching {
        plugin.getResource(path)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
    }.getOrNull()

    private fun parseEntry(id: String, body: Map<*, *>): Entry? {
        val variantsRaw = body["variants"] as? Map<*, *> ?: return null
        val variants = LinkedHashMap<String, Variant>(variantsRaw.size)
        for ((rawVariantName, rawVariant) in variantsRaw) {
            val name = rawVariantName?.toString() ?: continue
            val vbody = rawVariant as? Map<*, *> ?: continue
            variants[name] = Variant(
                name = name,
                elements = (vbody["elements"] as? List<*>).orEmpty().mapNotNull { elementOf(it) },
                hitboxes = (vbody["hitboxes"] as? List<*>).orEmpty().mapNotNull { hitboxOf(it) },
                lootSpawnOffset = vec3Of(vbody["loot_spawn_offset"]),
            )
        }
        if (variants.isEmpty()) return null
        val settings = body["settings"] as? Map<*, *>
        return Entry(id = id, settingsItem = settings?.get("item")?.toString(), variants = variants)
    }

    private fun elementOf(raw: Any?): Element? {
        val map = raw as? Map<*, *> ?: return null
        val type = map["type"]?.toString() ?: return null
        return Element(
            type = type,
            item = map["item"]?.toString(),
            displayTransform = map["display_transform"]?.toString(),
            billboard = map["billboard"]?.toString(),
            position = vec3Of(map["position"]) ?: Vec3.ZERO,
            translation = vec3Of(map["translation"]) ?: Vec3.ZERO,
            scale = vec3Of(map["scale"]) ?: Vec3.ONE,
            rotation = vec3Of(map["rotation"]),
            shadowRadius = (map["shadow_radius"] as? Number)?.toFloat(),
            shadowStrength = (map["shadow_strength"] as? Number)?.toFloat(),
            raw = stringKeys(map),
        )
    }

    private fun hitboxOf(raw: Any?): Hitbox? {
        val map = raw as? Map<*, *> ?: return null
        val type = map["type"]?.toString() ?: return null
        return Hitbox(
            type = type,
            position = vec3Of(map["position"]) ?: Vec3.ZERO,
            width = (map["width"] as? Number)?.toDouble(),
            height = (map["height"] as? Number)?.toDouble(),
            direction = map["direction"]?.toString(),
            scale = (map["scale"] as? Number)?.toDouble(),
            invisible = map["invisible"] == true,
            blocksBuilding = map["blocks_building"] == true,
            interactive = map["interactive"] != false,
            canUseItemOn = map["can_use_item_on"] != false,
            canBeHitByProjectile = map["can_be_hit_by_projectile"] == true,
            raw = stringKeys(map),
        )
    }

    private fun stringKeys(map: Map<*, *>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(map.size)
        for ((k, v) in map) out[k?.toString() ?: continue] = v
        return out
    }

    /**
     * 解析 `0,0.5,0` 这类三元组。
     *
     * 也接受单个数（`scale: 0.98` 这种写法，三轴同值）与列表写法；
     * 解析不出来返回 `null` —— 由调用方决定"缺省"是什么，这里不塞默认值。
     */
    fun vec3Of(raw: Any?): Vec3? {
        when (raw) {
            null -> return null
            is Number -> {
                val v = raw.toDouble()
                return Vec3(v, v, v)
            }
            is List<*> -> {
                val nums = raw.map { (it as? Number)?.toDouble() ?: return null }
                return when (nums.size) {
                    1 -> Vec3(nums[0], nums[0], nums[0])
                    3 -> Vec3(nums[0], nums[1], nums[2])
                    else -> null
                }
            }
            else -> {
                val text = raw.toString().trim()
                if (text.isEmpty()) return null
                val parts = text.split(',').map { it.trim() }
                val nums = parts.map { it.toDoubleOrNull() ?: return null }
                return when (nums.size) {
                    1 -> Vec3(nums[0], nums[0], nums[0])
                    3 -> Vec3(nums[0], nums[1], nums[2])
                    else -> null
                }
            }
        }
    }
}
