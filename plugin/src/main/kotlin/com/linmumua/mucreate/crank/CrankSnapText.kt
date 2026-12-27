package com.linmumua.mucreate.crank

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.message.MuText

/**
 * 曲柄吸附的全部玩家可见文案。
 *
 * ## 加载已经统一到 [MuText]
 *
 * 本类此前自带一份 SnakeYAML 加载器 + `by lazy` 一次性缓存，改文案必须重启服务器。
 * 现在取值全部委托给 [MuText]（章节 `crank`）：
 * 1. `plugins/MuCreate/messages/crank.yml`（服主可改，只写想改的键）；
 * 2. jar 内 `messages/crank.yml`；
 * 3. [DEFAULTS]（资源缺失时的最后兜底，保证不会把 key 直接甩给玩家）。
 *
 * `/mucreate reload` 之后立刻生效 —— 本类不再持有任何缓存。
 *
 * 保留 [DEFAULTS] 而不是删掉：它是"jar 资源被裁剪 / 单测环境读不到文件"时的唯一保证，
 * 且与 `messages/crank.yml` 逐字对应，改动时两份要一起改。
 *
 * @author linmumua
 */
internal object CrankSnapText {

    /** 兜底文案：与 `messages/crank.yml` 保持逐字一致，避免两份口径分叉。 */
    private val DEFAULTS: Map<String, String> = mapOf(
        "snap.success" to
            "§a手摇曲柄已对接到§e{host}§a的轴端§7（轴向 §f{axis}§7，已接入传动网；右键曲柄即可摇动）",
        "reject.occupied" to
            "§c§e{host}§c这一侧的轴端已被占用§7（换另一侧，或先拆掉那里的东西）",
        "reject.place-failed" to
            "§c放置失败：CraftEngine 未能放出手摇曲柄§7（确认资源包已 /ce reload all；物品未消耗）",
        "reject.already-mounted" to
            "§c这个§e{host}§c上已经装了一个手摇曲柄§7（一个转动件只能装一个）",
        "reject.host-is-crank" to
            "§c手摇曲柄不能再吸附到另一个曲柄上§7（曲柄本身不是可安装的转动件）",
        "reject.axis-mismatch" to
            "§c轴向不一致：曲柄要沿§e{axis}§c轴安装，而这个§e{host}§c的自转轴是§e{hostAxis}§c；" +
            "请对准它的§e{faces}§c放置",
        "reject.model-unavailable" to
            "§c吸附失败：曲柄模型不可用§7（请检查 模型 是否已加载；物品未消耗）",
    )

    /**
     * 取一条文案并替换占位符。
     *
     * 占位符统一用 `{name}`，避免 `String.format` 的 `%` 与 § 颜色码混在一起时出现转义问题。
     */
    fun get(key: String, vararg placeholders: Pair<String, String>): String =
        MuText.lineOr("crank.$key", DEFAULTS[key] ?: key, *placeholders)

    /** 传动件中文名（提示文案专用；与其它类里的 cnName 同口径）。 */
    fun displayName(type: GearType): String = when (type) {
        GearType.SMALL -> "小齿轮"
        GearType.LARGE -> "大齿轮"
        GearType.SHAFT -> "传动杆"
        GearType.GEARBOX -> "齿轮箱"
        GearType.CRANK -> "手摇曲柄"
        else -> com.linmumua.mucreate.gear.DrivetrainText.displayName(type)
    }

    /** 轴向名：直接给玩家看 X/Y/Z，与 Create 的轴向表述一致。 */
    fun axisName(axis: GearAxis): String = axis.name
}
