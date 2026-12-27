package com.linmumua.mucreate.gear

import com.linmumua.mucreate.message.MuText

/**
 * 传动件的玩家可见文案（部件名 + 放置提示）。
 *
 * ## 加载已经统一到 [MuText]
 *
 * 本类此前自带一份 SnakeYAML 加载器 + `by lazy` 一次性缓存，改文案必须重启服务器。
 * 现在取值全部委托给 [MuText]（章节 `drivetrain`）：
 * 1. `plugins/MuCreate/messages/drivetrain.yml`（服主可改，只写想改的键）；
 * 2. jar 内 `messages/drivetrain.yml`；
 * 3. [DEFAULTS]（资源缺失 / 单测环境下的兜底）。
 *
 * `/mucreate reload` 之后立刻生效 —— 本类不再持有任何缓存。
 *
 * 这里的文案仍是 `§` 颜色码（历史口径，服主已有的覆盖文件都长这样）：
 * 渲染侧 [MuText.componentOf] 会按内容自动选 legacy 反序列化器，不会被新实现改坏。
 *
 * @author linmumua
 */
object DrivetrainText {

    /** 兜底文案：与 `messages/drivetrain.yml` 逐字一致。 */
    private val DEFAULTS: Map<String, String> = mapOf(
        "name.cogwheel" to "小齿轮",
        "name.large_cogwheel" to "大齿轮",
        "name.shaft" to "传动杆",
        "name.gearbox" to "齿轮箱",
        "name.hand_crank" to "手摇曲柄",
        "name.encased_chain_drive" to "链式传动箱",
        "name.adjustable_chain_gearshift" to "可调链式变速箱",
        "name.clutch" to "离合器",
        "name.gearshift" to "反转齿轮箱",
        "name.flywheel" to "飞轮",
        "name.crushing_wheel" to "粉碎轮",
        "name.mechanical_press" to "动力辊压机",
        "name.water_wheel" to "水车",
        "name.large_water_wheel" to "大型水车",
        "name.creative_motor" to "创造马达",
        "name.encased_fan" to "鼓风机",
        "name.mechanical_drill" to "动力钻头",
        "name.mechanical_saw" to "动力锯",
        "name.mechanical_mixer" to "动力搅拌器",
        "name.millstone" to "石磨",
        "name.sequenced_gearshift" to "可编程齿轮箱",
        "name.rotation_speed_controller" to "转速控制器",
        "name.speedometer" to "速度表",
        "name.stressometer" to "应力表",
        "name.gantry_shaft" to "起重机轴",
        "name.metal_girder_encased_shaft" to "钢梁包轴",
        "name.mechanical_pump" to "动力泵",
        "name.mechanical_piston" to "动力活塞",
        "name.sticky_mechanical_piston" to "粘性动力活塞",
        "name.rope_pulley" to "绳索滑轮",
        "name.hose_pulley" to "软管滑轮",
        "name.elevator_pulley" to "电梯滑轮",
        "name.turntable" to "转盘",
        "name.mechanical_bearing" to "动力轴承",
        "name.clockwork_bearing" to "发条轴承",
        "name.windmill_bearing" to "风车轴承",
        "name.deployer" to "机械手",
        "name.mechanical_crafter" to "动力合成器",
        "name.weighted_ejector" to "弹射置物台",
        "name.mechanical_roller" to "动力压路机",
        "place.success" to "§a已放置{name}§7（当前 §f{rpm} RPM§7，已接入传动网）",
        "place.success-passive" to "§a已放置{name}§7（已接入传动网）",
        "place.extend-success" to "§a已沿轴向延伸{name}§7（当前 §f{rpm} RPM§7，已接入传动网）",
        "place.status-powered" to "§a已接入传动网§7，当前 §f{rpm} RPM",
        "place.status-idle" to "§a已放置{name}§7（已接入传动网，当前 §f0 RPM§7，无动力源）",
        "crank.cranking" to "§6手摇曲柄§7：摇动中，当前 §f{rpm} RPM§7（停手约 {seconds} 秒后停转）",
        "crank.not-registered" to "§7这个位置没有登记曲柄（模型可能还没加载）",
        "place.occupied" to "§c这里已经有东西了，不能放置",
        "place.no-variant" to "§c{id} 没有可用的摆放方式",
        "place.ce-failed" to "§c放置失败：CraftEngine 未找到家具 §e{id}§c（确认资源包已 /ce reload all）",
        "place.cross-region" to "§7目标格不在当前区域，换个位置再试",
        "place.rejected" to "§c这里不能放置",
        "info.shaft-only" to "§7传动杆只做同轴传递，不参与啮合换算",
    )

    /** 取一条文案并替换 `{name}` 形式的占位符。 */
    fun get(key: String, vararg placeholders: Pair<String, String>): String =
        MuText.lineOr("drivetrain.$key", DEFAULTS[key] ?: key, *placeholders)

    /** 部件中文名。 */
    fun displayName(type: GearType): String = get("name.${type.id}")

    /**
     * 放置成功提示：报**当前实际转速**（重算后的结果），而不是基准转速。
     *
     * 没有动力源时是 0 RPM —— 玩家放下一个孤零零的齿轮，提示要如实说明它不会转，
     * 否则会以为是插件坏了。
     *
     * @param rpm 放置并整网重算后该处的实际转速；null 表示还没重算（按基准转速显示）
     */
    fun placed(type: GearType, extend: Boolean = false, rpm: Double? = null): String {
        val name = displayName(type)
        // 还没有求解记录（rpm == null）时不编数字：旧实现在这里回落到基准转速，
        // 会让一个没接动力的齿轮提示"32 RPM"，与它实际停着自相矛盾
        if (rpm == null) return get("place.success-passive", "name" to name)
        if (rpm <= 0.0) return get("place.status-idle", "name" to name)
        val actual = rpm
        val key = if (extend) "place.extend-success" else "place.success"
        return get(key, "name" to name, "rpm" to format(actual))
    }

    /**
     * 摇曲柄的回显：报摇动后的**实际**转速与配置的有效期，不再写死"64 RPM / 3 秒"。
     *
     * @param rpm 摇动并重算后该处转速；null 时按曲柄基准转速 × 摇动倍率估一个（不应出现）
     * @param activeMillis 摇一下的供能时长（config.yml 的 crank-active-seconds）
     */
    fun cranking(rpm: Double, activeMillis: Long): String =
        get("crank.cranking", "rpm" to format(rpm), "seconds" to format(activeMillis / 1000.0))

    /** 转速显示：整数不带小数点，其它保留一位（与诊断输出同口径）。 */
    fun format(rpm: Double): String = if (kotlin.math.abs(rpm - rpm.toInt()) < 0.05) {
        rpm.toInt().toString()
    } else {
        String.format(java.util.Locale.ROOT, "%.1f", rpm)
    }
}
