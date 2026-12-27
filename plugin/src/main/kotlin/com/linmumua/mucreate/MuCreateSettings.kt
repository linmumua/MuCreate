package com.linmumua.mucreate

import com.linmumua.mucreate.gear.GearType
import org.bukkit.plugin.Plugin
import org.yaml.snakeyaml.Yaml
import java.io.File

/**
 * `config.yml` 的读取（SnakeYAML，与项目里语言文件同口径）。
 *
 * ## 转动渲染有两种方式（`rotation-mode`）
 *
 * - `modifier`（**默认**，与原版 Create 6.0 同架构）：插件每 tick 用全局时钟算角度，
 *   由展示实体层按 `ratio × clock.angleAt(t) + phase` 驱动。同网天然同相位；
 *   变速只换时钟斜率（承前角续走），不会跳 0°。
 *   这是"齿对得上、方向正确"的正确架构，也是当前默认。
 * - `clip`（保留回退，已停用）：仅为兼容旧配置保留键位，实际渲染同样走展示实体层。
 *
 * `rotation.pause-idle` 保留键位以兼容旧配置；展示实体层在无转速时本身即为静止。
 *
 * ## 老配置的兼容口径
 *
 * `config.yml` 只在**首次启动**释放，之后以磁盘那份为准，所以升级上来的服主手里一定还有旧键。
 * 对只服务于旧实现的键（`rotation.degrees-per-tick-at-1x` / `look-ahead-ticks` / `quantize-to-tick`）：
 * - **不报错、不中断加载**：解析器只读取它认识的键，其余一律忽略；
 * - **温和提示**：启动 / 热重载时用 info 级别打一条"某项已废弃、可以删掉"；
 * - **不改写文件**：废弃键留在原处不影响运行，由服主自己决定什么时候清理。
 *
 * 首次启动把 jar 内的默认文件释放到数据目录；之后只读磁盘上的那份，缺项按默认值。
 *
 * @author linmumua
 */
object MuCreateSettings {

    /**
     * 转动渲染方式（`rotation-mode`）。
     *
     * [MODIFIER] 是默认、也是正确架构：角度是全局时间的函数，不依赖 clip 播放器自己的时间轴；
     * [CLIP] 保留作为回退（模型 drive clip 缺失、或服主主动切回对照时用）。
     */
    enum class RotationMode {
        MODIFIER,
        CLIP;

        /** 配置 / 日志里的写法（小写）。 */
        val id: String get() = name.lowercase()
    }

    /**
     * 当前转动渲染方式，`rotation-mode`。
     *
     * 默认 [RotationMode.MODIFIER]：这是与 Create 6.0 一致的正确架构。
     * 只有显式写 `rotation-mode: clip` 才走 clip 回退。
     */
    @Volatile
    var rotationMode: RotationMode = RotationMode.MODIFIER
        private set

    /** 本次读取时配置文件里是否真的出现了 `rotation-mode` 键（用于 `/mucreate rotation` 显示来源）。 */
    @Volatile
    var rotationModeFromFile: Boolean = false
        private set


    /**
     * 传动件允许的最高转速（RPM），`max-rotation-speed`。
     *
     * 语义对齐 Create 的 `CKinetics.maxRotationSpeed`：转速绝对值**超过**它的传动件会被拆掉
     * （见 [com.linmumua.mucreate.gear.GearNetwork] 的超速判定与
     * OverSpeedDemolition 的执行链）。
     *
     * 它同时是 clip 播放倍率上限的来源（见 [com.linmumua.mucreate.gear.GearKinematics.MAX_SPEED]）：
     * 倍率 = RPM / 30，所以调高它时渲染上限会按同一个值计算，不会出现"允许 512 RPM、
     * 画面却永远只到 256"。注意已下发的速度要等下一轮重算才会按新上限重新换算。
     *
     * 下限 [GearType.MIN_MAX_RPM]（64）与官方同口径，理由见
     * [GearType.MAX_RPM] 的 KDoc。
     */
    @Volatile
    var maxRotationSpeed: Double = GearType.MAX_RPM
        private set

    /** 曲柄最后一次右键后满速保持的时长（毫秒），`crank-hold-seconds`。 */
    @Volatile
    var crankHoldMillis: Long = DEFAULT_HOLD_MILLIS
        private set

    /** 保持段之后减速到 0 的时长（毫秒），`crank-decel-seconds`。 */
    @Volatile
    var crankDecelMillis: Long = DEFAULT_DECEL_MILLIS
        private set

    /** 停手到完全停转的总时长（毫秒）= 保持 + 减速；摇曲柄回显"停手约 N 秒后停转"用。 */
    val crankActiveMillis: Long get() = crankHoldMillis + crankDecelMillis

    // ---------------------------------------------------------------- 转动渲染参数（rotation 段）

    /**
     * 转速为 0 的传动件是否暂停姿态，`rotation.pause-idle`。
     *
     * 保留键位以兼容旧配置。现在所有可视几何都由展示实体层驱动，无转速时本身即为静止，
     * 该开关不再改变渲染行为，仅被解析、供 `/mucreate rotation` 展示与旧配置兼容。
     */
    @Volatile
    var pauseIdle: Boolean = true
        private set

    /**
     * 本次读取时 `rotation` 段里**真正出现**的键名（不含前缀）。
     *
     * 用途只有一个：`/mucreate rotation` 要能告诉服主"这个值是配置文件里写的，还是退回的默认值"，
     * 否则他改了没生效时无从判断是键名写错了还是值被拒了。
     */
    @Volatile
    var rotationKeysFromFile: Set<String> = emptySet()
        private set

    /**
     * 本次 [apply] 产生的**告警**（某个键非法 / 越界而被退回默认值）。
     *
     * [load] 会逐条打到日志（warning）；单测直接断言它，确保"非法值回落到默认"这件事有可观察的证据，
     * 而不是悄悄改掉服主写的数字。
     */
    @Volatile
    var warnings: List<String> = emptyList()
        private set

    /**
     * 本次 [apply] 产生的**提示**（某项已废弃 / 未识别，已忽略）。
     *
     * 与 [warnings] 分开的理由：废弃键是版本演进的正常结果，不是服主写错了。
     * 这里一律用 info 级别输出，语气是"可以删掉"，不是"你写错了"。
     */
    @Volatile
    var notices: List<String> = emptyList()
        private set

    /** 悬停面板配置（`hover:` 段，见 [com.linmumua.mucreate.hud.HudSettings]）。 */
    @Volatile
    var hud: com.linmumua.mucreate.hud.HudSettings = com.linmumua.mucreate.hud.HudSettings.DEFAULT
        private set

    /** 悬停面板配置段键名。 */
    const val KEY_HOVER = "hover"

    private const val FILE = "config.yml"

    /** `rotation` 段的键名前缀（配置文件里写作 `rotation:` 下的子键）。 */
    private const val SECTION = "rotation"

    private const val DEFAULT_HOLD_MILLIS = 250L
    private const val DEFAULT_DECEL_MILLIS = 2_000L

    /** 顶层开关：转动方式二选一（`modifier` 默认 / `clip` 回退）。 */
    const val KEY_ROTATION_MODE = "rotation-mode"

    /** `rotation` 段内**唯一**仍然生效的键。 */
    const val KEY_PAUSE_IDLE = "pause-idle"

    /**
     * 已废弃的 `rotation` 段键 → 废弃原因（启动时打 info，不报错）。
     *
     * 这三个键都只服务于旧版 modifier 的可调采样口径；现在的 modifier 实现把
     * 每 tick 基准转角固定为 9°、前视固定为 1.0 tick（见 `RotationDrive.DEGREES_PER_TICK_AT_1X`
     * 与 `TrackerRegistry.SPIN_LOOK_AHEAD_TICKS`），不再开放配置。留着它们不会改变任何行为，
     * 所以解析器对它们的态度是"看见就说明一句，然后彻底忽略"。
     */
    private val DEPRECATED_ROTATION_KEYS: Map<String, String> = linkedMapOf(
        "degrees-per-tick-at-1x" to
            "modifier 的每 tick 基准转角已固定为 9°（30 RPM × 50ms），不再提供配置项",
        "look-ahead-ticks" to
            "修饰器前视量已固定为 1.0 tick（等于 drive clip 的 50ms 回调间隔），不再提供配置项",
        "quantize-to-tick" to
            "RotationDrive.nowTicks 始终按整数 MC tick 量化，不再提供配置项",
    )

    /** 旧版 `crank-active-seconds` 的出厂值：等于它说明服主没改过，按新默认处理。 */
    private const val LEGACY_DEFAULT_SECONDS = 3.0

    /**
     * 一份完整的配置快照（不可变）。
     *
     * 存在的意义有两个：热重载要能"先全部解析成功、再整体替换"（见 [reloadFromRoot]），
     * 以及新旧两份对比出"哪几项变了"（见 [diff]）。
     *
     * ## 各项参数的生效时机（热重载后）
     *
     * | 参数 | 生效时机 | 依据 |
     * | --- | --- | --- |
     * | [rotationMode] | 仅记录/展示（渲染统一走展示实体层） | 见 `MuCreatePlugin.reapplyRotationSettings` |
     * | [pauseIdle] | 仅记录/展示（保留键位兼容旧配置） | 展示实体层无转速时本身即静止 |
     * | [maxRotationSpeed] | 下次重算（超速判定与已下发倍率同一轮） | 判定挂在 `recomputeGearNetwork`；`GearKinematics.MAX_SPEED` 的**计算**每次读取配置 |
     * | [crankHoldMillis] / [crankDecelMillis] | 下次**摇曲柄** | `CrankWindow.crank()` 摇动那一刻就快照 |
     */
    data class Snapshot(
        val rotationMode: RotationMode,
        val maxRotationSpeed: Double,
        val crankHoldMillis: Long,
        val crankDecelMillis: Long,
        val pauseIdle: Boolean,
        val rotationModeFromFile: Boolean,
        val rotationKeysFromFile: Set<String>,
        val warnings: List<String>,
        val notices: List<String> = emptyList(),
    )

    /**
     * 一次热重载的结果。
     *
     * @property ok 是否成功读到并应用了新配置；false 表示**一个字段都没改**（[before] 等于 [after]）
     * @property error 失败原因（中文，可直接发给执行者）；成功时为 null
     * @property before 重载前的生效值
     * @property after 重载后的生效值；失败时与 [before] 是同一份内容
     * @property changes 逐项差异（`旧 → 新`）；没有变化时为空
     * @property warnings 本次解析里"某个键非法、回落默认值"的告警（不是失败，用 warning 打）
     * @property notices 本次解析里"某项已废弃、已忽略"的提示（不是失败，用 info 打）
     */
    class ReloadOutcome(
        val ok: Boolean,
        val error: String?,
        val before: Snapshot,
        val after: Snapshot,
        val changes: List<String> = emptyList(),
        val warnings: List<String> = emptyList(),
        val notices: List<String> = emptyList(),
    )

    /**
     * 读取 `config.yml`（插件启用时调用，热重载也走这一条路径 —— 见 [reload]）。
     *
     * 启动那一刻的"旧值"就是各字段的出厂值，所以读失败时的结果与"按默认值启动"完全一致，
     * 区别只是日志里多一条明确的原因。
     */
    fun load(plugin: Plugin) {
        reload(plugin)
    }

    /**
     * 重新从磁盘读取 `config.yml`（`/mucreate config reload`）。
     *
     * ## 为什么需要热重载
     *
     * 本对象原先只在 `onEnable` 里读一次，而 `config.yml` 只会在**首次启动**时释放；
     * 于是服主调 `rotation:` 的观感参数时，改一次就得重启一次服务器。
     *
     * ## 失败时的口径（重要）
     *
     * 文件读不出来 / YAML 语法错 / 顶层不是键值对 → **一个字段都不改**，只回一条错误。
     * 半套参数被替换比"没生效"更糟：服主看到某几项变了、某几项没变，
     * 就再也分不清生效的是哪一份配置。
     *
     * 单个键写错了（越界 / 非数字 / 布尔读不懂）**不算失败**：那一项回落到默认值并记一条告警，
     * 与启动时的口径一致（见 [parse]）。这一层差异是刻意的 —— 一个键写错不该让整份配置白改。
     *
     * 已废弃的键（见 [DEPRECATED_ROTATION_KEYS]）既不失败也不告警，只在 [ReloadOutcome.notices]
     * 里留一条 info 级提示。
     *
     * ## 「解析成功」不等于「已经应用」
     *
     * 这里只负责把新值写进内存。哪些参数下一 tick 就会被读到、哪些需要重新应用
     * （重算传动网），由调用方按 [requiresRecompute] 走现有的重算入口 —— 本方法刻意不碰运行时驱动，
     * 也不碰世界。
     *
     * @return 本次重载的结果（改动对比 / 告警 / 废弃提示 / 失败原因），调用方据此决定要不要让参数重新生效
     */
    fun reload(plugin: Plugin): ReloadOutcome {
        val file = File(plugin.dataFolder, FILE)
        if (!file.isFile) {
            runCatching {
                plugin.dataFolder.mkdirs()
                plugin.getResource(FILE)?.use { input -> file.outputStream().use { input.copyTo(it) } }
            }.onFailure { plugin.logger.warning("释放 $FILE 失败：${it.message}") }
        }
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrElse { e ->
            val now = current()
            val reason = "读取 $FILE 失败（${e.message ?: e.javaClass.simpleName}），继续沿用旧值"
            plugin.logger.warning("[config] $reason")
            return ReloadOutcome(ok = false, error = reason, before = now, after = now)
        }
        val outcome = reloadFromText(text)
        if (!outcome.ok) {
            plugin.logger.warning("[config] ${outcome.error}")
            return outcome
        }
        outcome.warnings.forEach { plugin.logger.warning("[config] $it") }
        outcome.notices.forEach { plugin.logger.info("[config] $it") }
        // 文件维护（迁移旧键 / 补缺失的 rotation 段）只在解析成功后做：
        // 解析失败时连一个注释都不该动，否则服主会以为自己刚写的文件被改坏了。
        // 这里再解析一次：维护逻辑要的是「文件里到底有没有那个键」，而公开入口只有
        // reloadFromText（测试与命令共用它，避免出现第二套解析规则）。文件只有几 KB、
        // 每条命令一次，代价可以忽略。
        runCatching { rootOf(text) }.getOrNull()?.let { root ->
            migrateFile(file, root, plugin)
            ensureRotationSection(file, root, plugin)
        }
        plugin.logger.info(summary())
        return outcome
    }

    /**
     * 文本 → 重载结果（热重载的完整纯逻辑：解析 + 整体替换 + 差异对比，不碰文件系统与插件 API）。
     *
     * 单测覆盖"改了就变 / 写坏了就一个字段都不改"这两条，命令与 [load] 走的都是它。
     */
    fun reloadFromText(text: String): ReloadOutcome {
        val before = current()
        val root = runCatching { rootOf(text) }.getOrElse { e ->
            return ReloadOutcome(
                ok = false,
                error = "解析 $FILE 失败（${e.message ?: e.javaClass.simpleName}），继续沿用旧值",
                before = before,
                after = before,
            )
        }
        return reloadFromRoot(root)
    }

    /**
     * 解析已成功的根映射 → 重载结果。
     *
     * 顺序是刻意的：**先把整份配置解析成临时 [Snapshot]**，全部读完才 [applySnapshot] 整体替换。
     * 于是任何一步读崩都发生在替换之前，绝不会出现"前三个键是新值、后两个键还是旧值"的混合状态。
     */
    fun reloadFromRoot(root: Map<*, *>): ReloadOutcome {
        val before = current()
        val after = parse(root)
        applySnapshot(after)
        // hover 段（悬停面板 shader / entity）单独解析：不进 Snapshot，避免牵动 rotation 的差异对比
        val hudWarn = ArrayList<String>()
        hud = com.linmumua.mucreate.hud.HudSettings.parse(root[KEY_HOVER] as? Map<*, *>, hudWarn)
        return ReloadOutcome(
            ok = true,
            error = null,
            before = before,
            after = after,
            changes = diff(before, after),
            warnings = after.warnings + hudWarn,
            notices = after.notices,
        )
    }

    /**
     * YAML 文本 → 根映射。
     *
     * 空文件视为"全部用默认值"（与旧行为一致）；顶层不是键值对（例如整份写成一个列表）
     * 视为解析失败并抛出 —— 那种文件不可能读出任何参数，静默按默认值跑只会让服主
     * 以为自己的配置生效了。
     */
    fun rootOf(text: String): Map<*, *> {
        val raw = Yaml().load<Any?>(text) ?: return emptyMap<Any, Any>()
        return raw as? Map<*, *>
            ?: throw IllegalArgumentException("顶层必须是键值对，现在是 ${raw.javaClass.simpleName}")
    }

    /** 当前生效值的单行摘要（日志与"重载失败时仍在用什么"的提示）。 */
    fun summary(): String =
        "[config] 转动渲染=${rotationMode.id}（" +
            (if (rotationMode == RotationMode.MODIFIER) {
                "全局时钟 × 转速 + 展示实体层"
            } else {
                "旧版 clip 回退（实际渲染同样走展示实体层）"
            }) + "），" +
            "max-rotation-speed=$maxRotationSpeed，" +
            "crank-hold-seconds=${crankHoldMillis / 1000.0}，crank-decel-seconds=${crankDecelMillis / 1000.0}，" +
            "rotation.$KEY_PAUSE_IDLE=$pauseIdle"

    /** 解析已读入的 YAML 根（单测直接调）。 */
    fun apply(root: Map<*, *>) {
        applySnapshot(parse(root))
    }

    /**
     * 把根映射解析成一份临时快照（**不做任何赋值**，单测直接调）。
     *
     * 缺项一律取出厂值（等同于硬编码时代的行为，所以老配置不改也能跑）；
     * 非法值 / 越界值也取出厂值，但**记一条告警**由 [reload] 打到日志 ——
     * 与其把非法值钳到边界（服主会以为配置生效了却看到另一个数），
     * 不如明确地说"这个值用不了、本次按默认值跑"。
     *
     * **未识别的键一律忽略**，不抛异常：老配置里的三个已废弃 `rotation.*` 键正是靠这一条
     * 才能被安静跳过（提示见 [noticesOf]）。`rotation-mode` 现在是正式配置项，由 [rotationModeOf] 解析。
     */
    fun parse(root: Map<*, *>): Snapshot {
        val section = root[SECTION] as? Map<*, *> ?: emptyMap<Any, Any>()
        val seen = HashSet<String>()
        val warn = ArrayList<String>()
        val (hold, decel) = crankTiming(root)
        return Snapshot(
            rotationMode = rotationModeOf(root[KEY_ROTATION_MODE], warn),
            maxRotationSpeed = maxRotationSpeedOf(root["max-rotation-speed"]),
            crankHoldMillis = hold,
            crankDecelMillis = decel,
            pauseIdle = boolIn(section, KEY_PAUSE_IDLE, true, seen, warn),
            rotationModeFromFile = root.containsKey(KEY_ROTATION_MODE),
            // 在键都读完之后才取这两份（其中 rotationKeysFromFile 是"文件里真的写了哪些键"，
            // 命令要靠它区分"配置文件写的"与"退回默认值的"）
            rotationKeysFromFile = seen.toSet(),
            warnings = warn.toList(),
            notices = noticesOf(root, section),
        )
    }

    /**
     * 解析 `rotation-mode`：缺省 → [RotationMode.MODIFIER]；只接受 `modifier` / `clip`（不区分大小写）。
     * 其它值回落默认并记告警 —— 不把拼写错误静默当成"另一个能跑的模式"。
     */
    fun rotationModeOf(raw: Any?, warn: MutableList<String>): RotationMode {
        if (raw == null) return RotationMode.MODIFIER
        return when (raw.toString().trim().lowercase()) {
            "modifier" -> RotationMode.MODIFIER
            "clip" -> RotationMode.CLIP
            else -> {
                warn += "$KEY_ROTATION_MODE = '$raw' 无效（要求 modifier / clip），本次按默认值 modifier 运行"
                RotationMode.MODIFIER
            }
        }
    }

    /** 整体替换内存里的生效值（唯一一处赋值入口，保证"要么全换、要么不换"）。 */
    private fun applySnapshot(s: Snapshot) {
        rotationMode = s.rotationMode
        maxRotationSpeed = s.maxRotationSpeed
        crankHoldMillis = s.crankHoldMillis
        crankDecelMillis = s.crankDecelMillis
        pauseIdle = s.pauseIdle
        rotationModeFromFile = s.rotationModeFromFile
        rotationKeysFromFile = s.rotationKeysFromFile
        warnings = s.warnings
        notices = s.notices
    }

    /** 当前生效值拍成一份快照（差异对比的基准）。 */
    fun current(): Snapshot = Snapshot(
        rotationMode = rotationMode,
        maxRotationSpeed = maxRotationSpeed,
        crankHoldMillis = crankHoldMillis,
        crankDecelMillis = crankDecelMillis,
        pauseIdle = pauseIdle,
        rotationModeFromFile = rotationModeFromFile,
        rotationKeysFromFile = rotationKeysFromFile,
        warnings = warnings,
        notices = notices,
    )

    /**
     * 两份快照的差异，每项一行中文（`旧 → 新`）。
     *
     * 键名一律用配置文件里的原文（含 `rotation.` 前缀），这样服主能直接对着 config.yml 找；
     * 单位还原成文件里的单位（曲柄在文件里写秒、内存里存毫秒），避免"我明明写 0.5，怎么显示 500"。
     */
    fun diff(before: Snapshot, after: Snapshot): List<String> = buildList {
        if (before.rotationMode != after.rotationMode) {
            add("$KEY_ROTATION_MODE: ${before.rotationMode.id} → ${after.rotationMode.id}")
        }
        if (before.maxRotationSpeed != after.maxRotationSpeed) {
            add("max-rotation-speed: ${before.maxRotationSpeed} → ${after.maxRotationSpeed}")
        }
        if (before.crankHoldMillis != after.crankHoldMillis) {
            add("crank-hold-seconds: ${before.crankHoldMillis / 1000.0} → ${after.crankHoldMillis / 1000.0}")
        }
        if (before.crankDecelMillis != after.crankDecelMillis) {
            add("crank-decel-seconds: ${before.crankDecelMillis / 1000.0} → ${after.crankDecelMillis / 1000.0}")
        }
        if (before.pauseIdle != after.pauseIdle) {
            add("$SECTION.$KEY_PAUSE_IDLE: ${before.pauseIdle} → ${after.pauseIdle}")
        }
    }

    /**
     * 这组改动是否需要**立刻重新应用**到正在运行的锚点上。
     *
     * `rotation-mode` / `rotation.pause-idle` 变化时走一次重算（见 `MuCreatePlugin.reapplyRotationSettings`）；
     * 其余参数按"下一次触发"生效。
     */
    fun requiresRecompute(before: Snapshot, after: Snapshot): Boolean =
        before.rotationMode != after.rotationMode || before.pauseIdle != after.pauseIdle

    /**
     * 收集"已废弃 / 未识别"的键，每条一句中文提示。
     *
     * 为什么单独做成纯函数：它是老配置兼容的唯一证据点，单测可以直接钉住
     * "旧文件能加载、且提示里点名了具体的键"。
     *
     * @param root 顶层映射
     * @param section `rotation` 段（缺失时为空映射）
     * @return 提示列表；没有旧键 / 没有多余键时为空
     */
    private fun noticesOf(root: Map<*, *>, section: Map<*, *>): List<String> {
        val out = ArrayList<String>()
        for ((key, reason) in DEPRECATED_ROTATION_KEYS) {
            if (section.containsKey(key)) {
                out += "$SECTION.$key 已废弃：$reason。本项已忽略，可以从 $FILE 里删掉这一行"
            }
        }
        val known = DEPRECATED_ROTATION_KEYS.keys + KEY_PAUSE_IDLE
        for (rawKey in section.keys) {
            val key = rawKey?.toString() ?: continue
            if (key !in known) {
                out += "$SECTION.$key 不是已知配置项，已忽略（当前 $SECTION 段只支持：$KEY_PAUSE_IDLE）"
            }
        }
        return out
    }

    /**
     * 读一个布尔键；除了 YAML 原生的 true/false，也接受字符串 `"true"` / `"false"`。
     *
     * 为什么不是只看 `as? Boolean`：SnakeYAML 只在值**不带引号**时才解析成布尔，
     * 服主手写 `pause-idle: "true"` 会拿到字符串，静默当成 false 是最难排查的那种错。
     */
    private fun boolIn(
        section: Map<*, *>,
        key: String,
        default: Boolean,
        seen: MutableSet<String>,
        warn: MutableList<String>,
    ): Boolean {
        val raw = section[key] ?: return default
        seen += key
        when {
            raw is Boolean -> return raw
            raw.toString().trim().lowercase() == "true" -> return true
            raw.toString().trim().lowercase() == "false" -> return false
        }
        warn += "$SECTION.$key = '$raw' 无效（要求 true / false），本次按默认值 $default 运行"
        return default
    }

    /**
     * 解析最高转速：缺项 / 非数字 / 非有限值取出厂值 [GearType.MAX_RPM]，
     * 其余按 [GearType.MIN_MAX_RPM] 卡下限（与 Create 的 `ConfigInt` min 同口径）。
     *
     * 为什么非法值不报错只回落：这是"能不能拆方块"的闸门，读不出数字时宁可回到官方默认 256，
     * 也不该把上限当成 0（那会让上线的服务器一放齿轮就全被拆光）。
     */
    fun maxRotationSpeedOf(raw: Any?): Double {
        val value = seconds(raw) ?: return GearType.MAX_RPM
        return value.coerceAtLeast(GearType.MIN_MAX_RPM)
    }

    /**
     * 曲柄时间参数（毫秒）：新键优先；只有旧键 `crank-active-seconds` 时兼容读取。
     *
     * 旧键语义是"摇一下满速多久"，对应新的保持段；但旧出厂值 3.0 是被替换掉的行为本身
     * （满速 3 秒后骤停），原样沿用会让升级后的服务器看不到平滑减速，所以 3.0 视为未改过、取新默认。
     * 减速段旧版没有，一律取默认。
     */
    fun crankTiming(root: Map<*, *>): Pair<Long, Long> {
        val legacy = seconds(root["crank-active-seconds"])
            ?.takeIf { it != LEGACY_DEFAULT_SECONDS }
        val hold = seconds(root["crank-hold-seconds"]) ?: legacy
        val decel = seconds(root["crank-decel-seconds"])
        return millis(hold, DEFAULT_HOLD_MILLIS) to millis(decel, DEFAULT_DECEL_MILLIS)
    }

    private fun seconds(raw: Any?): Double? =
        ((raw as? Number)?.toDouble() ?: raw?.toString()?.trim()?.toDoubleOrNull())?.takeIf { it.isFinite() }

    private fun millis(seconds: Double?, default: Long): Long =
        seconds?.let { (it.coerceIn(0.0, 3600.0) * 1000).toLong() } ?: default

    /**
     * 老服务器的 `config.yml` 里没有 `rotation` 段：文件只在**首次启动**释放，
     * 之后以磁盘上的为准，于是升级上来的服主能看到这段参数、却没法调（缺项按默认值跑，但看不见）。
     * 这里在缺失时把随包的这一段（连同注释）追加到文件末尾；已有该段则不动。
     *
     * 只追加不重写：服主改过的行必须原样保留。失败只打警告，内存里已按默认值读好。
     */
    private fun ensureRotationSection(file: File, root: Map<*, *>, plugin: Plugin) {
        if (root.containsKey(SECTION)) return
        runCatching {
            val text = file.readText(Charsets.UTF_8)
            val block = packagedRotationSection(plugin, text) ?: return
            file.writeText(text.trimEnd() + "\n\n" + block + "\n", Charsets.UTF_8)
            plugin.logger.info("[config] config.yml 缺少 $SECTION: 段，已把随包的默认段追加到末尾（改完执行 /mucreate config reload 生效）")
        }.onFailure { plugin.logger.warning("补充 $SECTION: 段失败（本次已按默认值运行）：${it.message}") }
    }

    /**
     * 取出随包 `config.yml` 里的 `rotation:` 段（含它上方的整块注释）。
     *
     * 先用 [plugin] 读随包资源（走插件自己的 classloader，不会被别的 jar 里同名的 config.yml 抢走），
     * 再交给纯函数 [rotationSectionOf] 切段。
     *
     * @return 取不到时为 null（那就什么都不追加）
     */
    private fun packagedRotationSection(plugin: Plugin, diskText: String): String? {
        val packaged = plugin.getResource(FILE)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: return null
        return rotationSectionOf(packaged)?.takeIf { it !in diskText }
    }

    /**
     * 从一段配置文本里切出 `rotation:` 段（单测直接调）。
     *
     * 依赖一个约定：**`rotation:` 是随包配置的最后一段**（`RotationSettingsTest` 钉住了这一条）。
     * 约定被打破的后果只是"切多了/切不到"，不会写坏文件 —— 切不到时返回 null。
     */
    fun rotationSectionOf(text: String): String? {
        val lines = text.lines()
        val head = lines.indexOfFirst { it.startsWith("$SECTION:") }
        if (head < 0) return null
        var start = head
        while (start > 0 && lines[start - 1].trimStart().startsWith("#")) start--
        return lines.subList(start, lines.size).joinToString("\n").trimEnd()
    }

    /**
     * 把磁盘上的旧键改写成新键（只改那一行和它的注释，其余内容原样保留）。
     * 失败只打警告：内存里已按兼容规则读好，不影响运行。
     */
    private fun migrateFile(file: File, root: Map<*, *>, plugin: Plugin) {
        if (!root.containsKey("crank-active-seconds")) return
        runCatching {
            val text = file.readText(Charsets.UTF_8)
            val migrated = migrateText(text, crankHoldMillis, crankDecelMillis) ?: return
            file.writeText(migrated, Charsets.UTF_8)
            plugin.logger.info("[config] 已把 crank-active-seconds 迁移为 crank-hold-seconds / crank-decel-seconds")
        }.onFailure { plugin.logger.warning("迁移 $FILE 的曲柄配置失败（本次已按兼容规则读取）：${it.message}") }
    }

    /**
     * 文本级迁移（单测直接调）：删掉 `crank-active-seconds` 行及紧邻其上的注释，
     * 在原位置写入新键（已有新键的不重复写）。
     *
     * @return 没有旧键时为 null
     */
    fun migrateText(text: String, holdMillis: Long, decelMillis: Long): String? {
        val lines = text.lines().toMutableList()
        val index = lines.indexOfFirst { it.trimStart().startsWith("crank-active-seconds:") }
        if (index < 0) return null
        var start = index
        while (start > 0 && lines[start - 1].trimStart().startsWith("#")) start--
        val hasHold = lines.any { it.trimStart().startsWith("crank-hold-seconds:") }
        val hasDecel = lines.any { it.trimStart().startsWith("crank-decel-seconds:") }
        val block = ArrayList<String>()
        if (!hasHold) {
            block += "# 手摇曲柄最后一次右键后满速保持多少秒（覆盖两次右键之间的间隔，持续右键时转速不变）"
            block += "crank-hold-seconds: ${holdMillis / 1000.0}"
        }
        if (!hasDecel) {
            block += "# 保持段结束后多少秒内平滑减速到 0（同网所有部件同步减速）"
            block += "crank-decel-seconds: ${decelMillis / 1000.0}"
        }
        for (i in index downTo start) lines.removeAt(i)
        lines.addAll(start, block)
        return lines.joinToString("\n")
    }
}
