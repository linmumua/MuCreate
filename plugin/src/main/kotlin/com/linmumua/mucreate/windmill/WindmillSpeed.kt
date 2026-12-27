package com.linmumua.mucreate.windmill

/**
 * 风车转速映射（纯函数，不依赖 Bukkit）。
 *
 * ## 口径来源（Create 6.0.10 反编译，逐项核对而非估）
 *
 * `WindmillBearingBlockEntity#getGeneratedSpeed()`：
 *
 * ```java
 * int sails = getSailBlocks() / AllConfigs.server().kinetics.windmillSailsPerRPM.get();
 * return (float) Mth.clamp(sails, 1, 16) * getAngleSpeedDirection();
 * ```
 *
 * 两处易错点：
 *
 * 1. **整数除法**：`getSailBlocks() / 8` 是 int / int，先把余数扔掉再 clamp。
 *    所以 8~15 片帆都是 1 RPM，不是 1.0~1.875 的连续值。
 *    写成浮点除法会让 9 片帆算出 1.125 RPM 这种原版根本不存在的转速。
 * 2. **clamp 的下限是 1 不是 0**：`Mth.clamp(sails, 1, 16)`。真实世界里帆数为 0
 *    时装配就被 `minimumWindmillSails`（默认 8）拦下了（`BearingContraption` 构造时
 *    `throw AssemblyException.notEnoughSails`），所以下限 1 在正常运行中不会走到；
 *    但本函数按原版公式**照实实现**，不额外加"没帆就不转"的判断 ——
 *    那是装配门槛的职责（[isAssembled]），混进转速映射会让两个概念互相污染。
 *
 * ## 为什么帆数只数 `WINDMILL_SAILS` tag
 *
 * Create 的 `BearingContraption` 在收集结构时，对每个**首次进入**的方块判
 * `AllTags.AllBlockTags.WINDMILL_SAILS.matches(state)`，命中就 `++sailBlocks`。
 * 结构里的其它方块（木架、传动杆…）照常被搬运，但**不计入帆数**。
 *
 * 已核 6.0.10 的 `data/create/tags/block/windmill_sails.json` 成员：
 * `sail_frame`、16 色 `<color>_sail`、以及 `#minecraft:wool`（羊毛也算帆面）。
 *
 * @author linmumua
 */
object WindmillSpeed {

    /** 每 1 RPM 需要的帆数（Create `CKinetics.windmillSailsPerRPM` 默认值，可配 1..N）。 */
    const val SAILS_PER_RPM: Int = 8

    /** 装配门槛（Create `CKinetics.minimumWindmillSails` 默认值）。低于它就是装配失败，不是慢转。 */
    const val MINIMUM_SAILS: Int = 8

    /** 转速下限（RPM）。 */
    const val MIN_RPM: Int = 1

    /** 转速上限（RPM）。Create 里风车最快就是 16 RPM。 */
    const val MAX_RPM: Int = 16

    /**
     * 帆数 → 转速（RPM，正数；转向由轴承的方向开关单独给符号）。
     *
     * @param sails 结构里 `WINDMILL_SAILS` 成员的数量
     */
    fun rpmOf(sails: Int): Int = (sails / SAILS_PER_RPM).coerceIn(MIN_RPM, MAX_RPM)

    /**
     * 是否达到装配门槛。
     *
     * 与原版一致：不够帆时轴承**不装配**（不产生任何转速），而不是"以 1 RPM 转"。
     * 这与 [rpmOf] 的下限 1 不矛盾：前者是"装不装得上"，后者是"装上之后多快"。
     */
    fun isAssembled(sails: Int): Boolean = sails >= MINIMUM_SAILS
}
