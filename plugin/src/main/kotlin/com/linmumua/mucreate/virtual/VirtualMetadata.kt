package com.linmumua.mucreate.virtual

import org.bukkit.entity.TextDisplay
import org.joml.Quaternionf
import org.joml.Vector3f

/**
 * Display 元数据的编码表：槽位 → (NMS 字段, 值)。
 *
 * ## 关键事实（本模块的地基）
 *
 * Display 的变换在协议上**不是一个对象**，而是 4 个彼此独立的字段：
 * ```
 * DATA_TRANSLATION_ID     : Vector3fc    （joml）
 * DATA_SCALE_ID           : Vector3fc
 * DATA_LEFT_ROTATION_ID   : Quaternionfc
 * DATA_RIGHT_ROTATION_ID  : Quaternionfc
 * ```
 * 已在 Purpur 26.3 的 `net.minecraft.world.entity.Display` 字段签名上核实。
 * 因此：
 * 1. **不需要**构造任何 NMS `Transformation` 对象 —— 序列化器认的值就是
 *    `org.joml.Vector3f` / `org.joml.Quaternionf`，而这两个是 paper-api 早已暴露的普通库类型
 *    （现有代码 `rotation/display/` 包里到处都在用）；
 * 2. 可以按分量**只发改动的字段**（配合 [VirtualTransformDiff]）。
 *
 * 下标一律通过 [NmsBridge.field] 从 `EntityDataAccessor` 现取，不写死数字：
 * 写死下标是跨版本最容易错的地方，而且错了会"静默写进别的字段"，极难反查。
 *
 * ## 值类型对照（类型写错会静默不显示，所以逐条列出）
 *
 * | Slot | 值类型 |
 * |---|---|
 * | TRANSLATION / SCALE | `Vector3f` |
 * | LEFT_ROTATION / RIGHT_ROTATION | `Quaternionf` |
 * | BILLBOARD | `Byte`（FIXED=0 VERTICAL=1 HORIZONTAL=2 CENTER=3） |
 * | BRIGHTNESS | `Int`（block<<16\|sky；-1 = 跟随世界光照） |
 * | VIEW_RANGE / SHADOW_RADIUS / SHADOW_STRENGTH / WIDTH / HEIGHT | `Float` |
 * | INTERP_DURATION / INTERP_START / TELEPORT_DURATION | `Int` |
 * | ITEM | NMS `ItemStack` |
 * | ITEM_TRANSFORM | `Byte`（`ItemDisplayContext` 的 id，与 Bukkit 枚举同序） |
 * | BLOCK | NMS `BlockState` |
 * | TEXT | NMS `Component` |
 * | TEXT_LINE_WIDTH / TEXT_BACKGROUND | `Int` |
 * | TEXT_OPACITY / TEXT_FLAGS | `Byte` |
 *
 * @author linmumua
 */
internal object VirtualMetadata {

    /** 原版 `Display.NO_BRIGHTNESS_OVERRIDE`：-1 = 跟随世界光照。 */
    const val NO_BRIGHTNESS = -1

    /** 原版 `Display.TextDisplay.INITIAL_BACKGROUND`：0x40000000 = 客户端默认背景。 */
    const val INITIAL_BACKGROUND = 0x40000000

    private const val FLAG_SHADOW = 1
    private const val FLAG_SEE_THROUGH = 2
    private const val FLAG_USE_DEFAULT_BACKGROUND = 4
    private const val FLAG_ALIGN_LEFT = 8
    private const val FLAG_ALIGN_RIGHT = 16

    /** 一个可独立下发的元数据槽位。 */
    enum class Slot(internal val holder: String, internal val field: String) {

        TRANSLATION(NmsBridge.CLASS_DISPLAY, "DATA_TRANSLATION_ID"),
        SCALE(NmsBridge.CLASS_DISPLAY, "DATA_SCALE_ID"),
        LEFT_ROTATION(NmsBridge.CLASS_DISPLAY, "DATA_LEFT_ROTATION_ID"),
        RIGHT_ROTATION(NmsBridge.CLASS_DISPLAY, "DATA_RIGHT_ROTATION_ID"),

        BILLBOARD(NmsBridge.CLASS_DISPLAY, "DATA_BILLBOARD_RENDER_CONSTRAINTS_ID"),
        BRIGHTNESS(NmsBridge.CLASS_DISPLAY, "DATA_BRIGHTNESS_OVERRIDE_ID"),
        VIEW_RANGE(NmsBridge.CLASS_DISPLAY, "DATA_VIEW_RANGE_ID"),
        SHADOW_RADIUS(NmsBridge.CLASS_DISPLAY, "DATA_SHADOW_RADIUS_ID"),
        SHADOW_STRENGTH(NmsBridge.CLASS_DISPLAY, "DATA_SHADOW_STRENGTH_ID"),
        WIDTH(NmsBridge.CLASS_DISPLAY, "DATA_WIDTH_ID"),
        HEIGHT(NmsBridge.CLASS_DISPLAY, "DATA_HEIGHT_ID"),

        INTERP_DURATION(NmsBridge.CLASS_DISPLAY, "DATA_TRANSFORMATION_INTERPOLATION_DURATION_ID"),
        INTERP_START(NmsBridge.CLASS_DISPLAY, "DATA_TRANSFORMATION_INTERPOLATION_START_DELTA_TICKS_ID"),

        /**
         * 位置/朝向插值时长（Bukkit 的 `Display#setTeleportDuration`）。
         *
         * 字段名与直觉相反：NMS 侧叫 `DATA_POS_ROT_INTERPOLATION_DURATION_ID`
         * （位置 PAC + 朝向 ROT 的插值时长），它对应的才是 Bukkit 的 teleportDuration。
         */
        TELEPORT_DURATION(NmsBridge.CLASS_DISPLAY, "DATA_POS_ROT_INTERPOLATION_DURATION_ID"),

        ITEM(NmsBridge.CLASS_ITEM_DISPLAY, "DATA_ITEM_STACK_ID"),
        ITEM_TRANSFORM(NmsBridge.CLASS_ITEM_DISPLAY, "DATA_ITEM_DISPLAY_ID"),

        BLOCK(NmsBridge.CLASS_BLOCK_DISPLAY, "DATA_BLOCK_STATE_ID"),

        TEXT(NmsBridge.CLASS_TEXT_DISPLAY, "DATA_TEXT_ID"),
        TEXT_LINE_WIDTH(NmsBridge.CLASS_TEXT_DISPLAY, "DATA_LINE_WIDTH_ID"),
        TEXT_BACKGROUND(NmsBridge.CLASS_TEXT_DISPLAY, "DATA_BACKGROUND_COLOR_ID"),
        TEXT_OPACITY(NmsBridge.CLASS_TEXT_DISPLAY, "DATA_TEXT_OPACITY_ID"),
        TEXT_FLAGS(NmsBridge.CLASS_TEXT_DISPLAY, "DATA_STYLE_FLAGS_ID"),
    }

    /** 三种类型共有：变换 + 公告板 + 亮度 + 可见距离 + 插值。 */
    private val BASE_SLOTS: Set<Slot> = linkedSetOf(
        Slot.TRANSLATION, Slot.SCALE, Slot.LEFT_ROTATION, Slot.RIGHT_ROTATION,
        Slot.BILLBOARD, Slot.BRIGHTNESS, Slot.VIEW_RANGE,
        Slot.INTERP_DURATION, Slot.INTERP_START, Slot.TELEPORT_DURATION,
    )

    /**
     * 生成新实体时要一次性发全的槽位。
     *
     * 为什么不发「全表」：`DATA_ITEM_STACK_ID` 对 `block_display` 是**不存在的字段**，
     * 往文本实体发物品槽位只会拿到 `null` 字段而整包放弃。所以按类型筛。
     */
    fun fullSlots(kind: VirtualDisplayKind): Set<Slot> = when (kind) {
        VirtualDisplayKind.ITEM -> BASE_SLOTS + Slot.ITEM + Slot.ITEM_TRANSFORM
        VirtualDisplayKind.BLOCK -> BASE_SLOTS + Slot.BLOCK
        VirtualDisplayKind.TEXT -> BASE_SLOTS + Slot.TEXT + Slot.TEXT_LINE_WIDTH +
            Slot.TEXT_BACKGROUND + Slot.TEXT_OPACITY + Slot.TEXT_FLAGS
    }

    /**
     * 最近一次 [encode] 失败的具体槽位与原因（诊断用；成功后清空）。
     *
     * 为什么要细到槽位：`encode` 对调用方只有"成功/返回 null"两种结果，而失败原因可能是
     * **字段解析不到**，也可能是**某个值转换不出来**（例如物品 → NMS ItemStack 走了
     * ProtocolLib 的转换器）。这两种原因的修法完全不同，不区分就只能靠猜。
     */
    @Volatile
    var lastFailure: String? = null
        private set

    /**
     * 把 [slots] 编码成协议里的 `SynchedEntityData.DataValue` 列表。
     *
     * 返回的是**NMS 的 DataValue 句柄**（不是 ProtocolLib 的 `WrappedDataValue`）：
     * `DataValue` 在这个版本是 record，`(int id, EntityDataSerializer, T value)` 是公开构造器，
     * 直接用原版对象就不经过 ProtocolLib 的序列化器包装，也就没有"包装口径对不上版本"的风险。
     *
     * 任何一环失败（字段改名、值转换失败）就整包返回 `null` 而不是发半套：
     * 半套元数据会让实体以"贴地、没物品、不可见"的怪样子出现，比完全不发更难排查。
     */
    fun encode(display: VirtualDisplay, slots: Set<Slot>): List<Any>? {
        if (!NmsBridge.available) {
            lastFailure = "NMS 锚点不可用"
            return null
        }
        val out = ArrayList<Any>(slots.size)
        for (slot in slots) {
            val meta = NmsBridge.field(slot.holder, slot.field)
            if (meta == null) {
                lastFailure = "槽位 $slot 的字段 ${slot.holder.substringAfterLast('.')}#${slot.field} 解析不到"
                return null
            }
            val value = value(display, slot)
            if (value == null) {
                lastFailure = "槽位 $slot 的值转换失败（${slot.field}）"
                return null
            }
            val dataValue = NmsBridge.newDataValue(meta.index, meta.serializer, value)
            if (dataValue == null) {
                lastFailure = "槽位 $slot 的 DataValue 构造失败：" + (NmsBridge.lastError ?: "未知")
                return null
            }
            out += dataValue
        }
        lastFailure = null
        return out
    }

    // ── 值 ────────────────────────────────────────────────────────────

    private fun value(display: VirtualDisplay, slot: Slot): Any? = when (slot) {
        // 复制一份再发：Transformation 里的 Vector3f/Quaternionf 是可变对象，
        // 调用方可能复用同一个实例反复 set（现有代码就这么干），
        // 直接持有引用会让"上一帧的包"和"这一帧的包"指向同一份数据。
        Slot.TRANSLATION -> Vector3f(display.transformation.translation)
        Slot.SCALE -> Vector3f(display.transformation.scale)
        Slot.LEFT_ROTATION -> Quaternionf(display.transformation.leftRotation)
        Slot.RIGHT_ROTATION -> Quaternionf(display.transformation.rightRotation)

        Slot.BILLBOARD -> display.billboard.ordinal.toByte()

        Slot.BRIGHTNESS -> display.brightness?.let {
            NmsBridge.packedBrightness(it.blockLight, it.skyLight)
        } ?: NO_BRIGHTNESS

        Slot.VIEW_RANGE -> display.viewRange
        Slot.SHADOW_RADIUS -> display.shadowRadius
        Slot.SHADOW_STRENGTH -> display.shadowStrength
        Slot.WIDTH -> display.displayWidth
        Slot.HEIGHT -> display.displayHeight

        Slot.INTERP_DURATION -> display.interpolationDuration
        Slot.INTERP_START -> display.interpolationDelay
        Slot.TELEPORT_DURATION -> display.teleportDuration

        Slot.ITEM -> NmsBridge.nmsItemStack(display.itemStack)
        Slot.ITEM_TRANSFORM -> display.itemDisplayTransform.ordinal.toByte()

        Slot.BLOCK -> NmsBridge.nmsBlockState(display.block)

        Slot.TEXT -> NmsBridge.nmsComponent(display.text)
        Slot.TEXT_LINE_WIDTH -> display.lineWidth
        Slot.TEXT_BACKGROUND -> display.backgroundColor.asARGB()
        Slot.TEXT_OPACITY -> display.textOpacity
        Slot.TEXT_FLAGS -> textFlags(display)
    }

    /**
     * TextDisplay 样式标志位（原版 `Display.TextDisplay` 常量）：
     * 1=阴影 2=穿透可见 4=默认背景 8=左对齐 16=右对齐。
     */
    private fun textFlags(d: VirtualDisplay): Byte {
        var flags = 0
        if (d.shadowed) flags = flags or FLAG_SHADOW
        if (d.seeThrough) flags = flags or FLAG_SEE_THROUGH
        if (d.defaultBackground) flags = flags or FLAG_USE_DEFAULT_BACKGROUND
        when (d.alignment) {
            TextDisplay.TextAlignment.LEFT -> flags = flags or FLAG_ALIGN_LEFT
            TextDisplay.TextAlignment.RIGHT -> flags = flags or FLAG_ALIGN_RIGHT
            else -> Unit
        }
        return flags.toByte()
    }
}
