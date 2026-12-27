package com.linmumua.mucreate.hover

import com.linmumua.mucreate.gear.DrivetrainText
import com.linmumua.mucreate.gear.GaugeDial
import com.linmumua.mucreate.gear.GearType
import kotlin.math.abs

/**
 * 悬停面板的内容模型与提供者接口。
 *
 * 拆成接口是为了让「数据从哪来」和「怎么画」解耦：
 * 服务端用 [BlockLoreProvider] 从 CE 方块数据读，客户端 Mod 实现时仍复用同一份 [LoreContent]。
 *
 * @author linmumua
 */
data class LoreContent(
    /** 标题行文字（不含齿轮图标），如「动力学状态」。图标与「：」由 [HoverText.compose] 拼。 */
    val title: String,
    /** 正文行（每条都是完整的 MiniMessage 行，按显示顺序）。 */
    val lines: List<String>,
    /** 标题行尾部的暗灰小注（通常是部件中文名）；空/空白则不显示。 */
    val caption: String? = null,
    /** 图标物品 id（如 `minecraft:golden_helmet` 表示护目镜），空则无图标。 */
    val iconItem: String? = null,
    /** 是否是「需要目标但没有目标」的替代块（仅用于语义标记/测试）。 */
    val placeholder: Boolean = false,
) {
    /** 内容是否为空（空则面板应隐藏，而不是画一个空框）。 */
    val isEmpty: Boolean get() = title.isBlank() && lines.none { it.isNotBlank() }

    /**
     * 估算面板像素尺寸（客户端渲染用）。
     *
     * 不追求精确排版——真实排版由渲染侧决定，这里只给布局求解一个可用尺寸。
     */
    fun estimateSize(lineHeight: Float = 18f, charWidth: Float = 9f, padding: Float = 12f): Pair<Float, Float> {
        val widest = (listOf(title) + lines)
            .maxOfOrNull { line -> line.length * charWidth } ?: 0f
        val rows = (if (title.isBlank()) 0 else 1) + lines.count { it.isNotBlank() }
        return (widest + padding * 2) to (rows * lineHeight + padding * 2)
    }
}

/** 内容提供者：给定世界坐标，返回该处的 lore；没有则返回 null。 */
fun interface LoreProvider {
    fun lookup(world: String, x: Int, y: Int, z: Int): LoreContent?
}

/**
 * 基于 CE 方块 id 的默认实现（Create「工程师护目镜」口径）。
 *
 * 面板只显示「该方块真正具有的参数」，并按部件类别给出不同字段：
 *
 * - **无参数件**（[GearType.byId] 为 null，如安山机壳、装饰家具）→ 不弹面板（返回 null）；
 * - **动力源**（`capacitySU > 0`）→ 显示「应力容量 X SU」；
 * - **机器 / 负载**（`demandSU > 0`）→ 显示「应力影响 X SU」（X = 系数 × |RPM|，需有求解转速）；
 * - **纯传动件**（轴、齿轮等，两者皆 0）→ 只显示转速；
 * - **仪表**（速度表 / 应力表）→ 转速 + 所在网络的需求应力；
 * - 有求解转速时始终追加转速行（含正 / 反转）。
 *
 * 特殊：**需要目标但没有目标**的件（如机械手 [GearType.DEPLOYER]）——当它没有任何可显示参数
 * （没有求解转速 / 没有应力数据）时，给一块「没有目标」的替代说明（橙色标题 + 多行灰色说明），
 * 而不是像纯装饰件那样直接不弹。其它类型不会套用这段说明，而是按实际参数生成。
 *
 * > 限制：插件的传动数据层目前**没有建模**「目标」状态，因此这里用「没有求解数据」作为
 * > 「没有被分配目标 / 未接入动力」的近似判据。将来接入真实目标状态后替换即可。
 *
 * 数据源做成可注入的 lambda，便于单测；无参构造 `BlockLoreProvider()` 默认走 TrackerRegistry。
 *
 * @author linmumua
 */
class BlockLoreProvider(
    private val nameOf: (id: String) -> String? = { null },
    /** 某坐标的带符号转速（RPM）。默认从 TrackerRegistry 读实际求解结果；null 表示无求解记录（不显示转速行）。 */
    private val rpmOf: (world: String, x: Int, y: Int, z: Int) -> Double? = ::defaultRpmOf,
    /** 某坐标所在网络的需求应力（su），仅仪表使用；null 表示无数据（不显示应力行）。 */
    private val stressOf: (world: String, x: Int, y: Int, z: Int) -> Double? = { _, _, _, _ -> null },
) : LoreProvider {

    /** 记录哪些坐标放了哪种 CE 方块（由放置逻辑写入）。 */
    // 用并发容器：写入在放置所在的 region 线程，读取在右键所在的 region 线程，
    // 两者并不保证同一条线程；普通 HashMap 在并发读写时会损坏。
    private val placed = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun register(world: String, x: Int, y: Int, z: Int, ceBlockId: String) {
        placed[key(world, x, y, z)] = ceBlockId
    }

    fun unregister(world: String, x: Int, y: Int, z: Int) {
        placed.remove(key(world, x, y, z))
    }

    /** 查某个坐标登记过的完整 CE 方块 id（`命名空间:id`）；没登记过返回 null。 */
    fun idAt(world: String, x: Int, y: Int, z: Int): String? = placed[key(world, x, y, z)]

    override fun lookup(world: String, x: Int, y: Int, z: Int): LoreContent? {
        val id = placed[key(world, x, y, z)] ?: return null
        // 非传动件（机壳、装饰家具）没有任何动力参数：不弹面板
        val type = GearType.byId(id.substringAfter(':')) ?: return null
        val rpm = rpmOf(world, x, y, z)
        val name = nameOf(id) ?: DrivetrainText.displayName(type)
        val lines = ArrayList<String>(3)
        // 转速行：只有求解过（有记录）才显示，不把"没数据"冒充成 0 RPM
        if (rpm != null) lines += HoverText.rpmLine(rpm)
        // 应力 / 容量行按类别
        when {
            GaugeDial.isGauge(type) ->
                stressOf(world, x, y, z)?.let { lines += HoverText.stressLine(it) }
            type.capacitySU > 0.0 -> {
                val cap = if (type.capacityPerRpm) type.capacitySU * type.baseRpm else type.capacitySU
                lines += HoverText.capacityLine(cap)
            }
            type.demandSU > 0.0 && rpm != null ->
                lines += HoverText.consumeLine(type.demandSU * abs(rpm))
        }
        if (lines.isEmpty()) {
            // 需要目标但没有目标：给替代说明块（而不是像装饰件那样不弹）
            if (type in TARGET_REQUIRING) {
                return LoreContent(
                    title = HoverText.get("header.title"),
                    lines = HoverText.placeholderLines(name),
                    caption = name,
                    iconItem = GOGGLES_ICON,
                    placeholder = true,
                )
            }
            // 真正无参数可显示（如无求解转速的纯传动件）：不弹面板
            return null
        }
        return LoreContent(
            title = HoverText.get("header.title"),
            lines = lines,
            caption = name,
            iconItem = GOGGLES_ICON,
        )
    }

    private fun key(world: String, x: Int, y: Int, z: Int) = "$world:$x:$y:$z"

    companion object {
        /** 面板图标物品（旧代码里代表护目镜的图标）；TextDisplay 渲染不用，保留给客户端 Mod 复用。 */
        const val GOGGLES_ICON = "minecraft:golden_helmet"

        /**
         * 「需要目标」的部件集合：这些件在没有任何可显示参数时，弹「没有目标」替代说明。
         *
         * 目前只有机械手 [GearType.DEPLOYER]（需要目标方块 / 实体才能工作）。
         * 将来接入机械臂（Create 的 mechanical_arm）等类型时在此追加即可。
         */
        val TARGET_REQUIRING: Set<GearType> = setOf(GearType.DEPLOYER)
    }
}

/**
 * 默认转速来源：读该坐标宿主锚点最近一次下发的播放倍率，换算成带符号 RPM。
 *
 * 换算口径：`appliedMultiplier = RPM / GearKinematics.SPIN_CLIP_RPM`（基准 30 RPM = 倍率 1），
 * 故 `RPM = 倍率 × 30`。倍率由 `TrackerRegistry.recomputeGearNetwork` 每轮写入，停转 / 过载 /
 * 无源时为 `0`，直接换算得 0 RPM。符号取自倍率的符号（已含 clip 朝向补偿），
 * 仅表示相对模型基准的转向，不代表世界坐标轴方向；面板据此显示「正转 / 反转」。
 *
 * 该坐标没有锚点或从未求解过（新放置、刚启动）时返回 null，面板不显示转速行；
 * 单测里插件实例不存在时同样返回 null。
 *
 * @return 带符号转速（RPM）；无数据时 null
 */
private fun defaultRpmOf(world: String, x: Int, y: Int, z: Int): Double? {
    val registry = runCatching { com.linmumua.mucreate.MuCreatePlugin.registry }.getOrNull() ?: return null
    val anchor = registry.hostAnchorAt(world, x, y, z) ?: return null
    val multiplier = registry.appliedMultiplierOf(anchor) ?: return null
    return multiplier.toDouble() * com.linmumua.mucreate.gear.GearKinematics.SPIN_CLIP_RPM
}
