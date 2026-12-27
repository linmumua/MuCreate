package com.linmumua.mucreate.virtual

import org.bukkit.entity.EntityType

/**
 * 虚拟展示实体的三种载荷。
 *
 * 每种对应的**元数据字段所在类**不同（`Display` 基类放变换/公告板/亮度，
 * 载荷字段各自在子类上），所以这里把子类类名一起带上：
 * [VirtualMetadata] 按「类名 + 字段名」取下标，不跨类瞎猜。
 *
 * @author linmumua
 */
enum class VirtualDisplayKind(
    /** 生成包里的实体类型。 */
    val entityType: EntityType,
    /** 载荷元数据字段所在的 NMS 类。 */
    internal val payloadClass: String,
) {

    /** `item_display`：物品/CE 模型，现有代码里最常用的一种。 */
    ITEM(EntityType.ITEM_DISPLAY, NmsBridge.CLASS_ITEM_DISPLAY),

    /** `block_display`：方块（放置预览的箭头、装饰外壳）。 */
    BLOCK(EntityType.BLOCK_DISPLAY, NmsBridge.CLASS_BLOCK_DISPLAY),

    /** `text_display`：悬停面板、数值框。 */
    TEXT(EntityType.TEXT_DISPLAY, NmsBridge.CLASS_TEXT_DISPLAY),
}
