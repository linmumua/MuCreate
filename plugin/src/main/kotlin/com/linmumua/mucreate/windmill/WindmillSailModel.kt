package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.sail.SailNormal
import java.util.UUID
import org.joml.Vector3f

/**
 * 风车装配所需的**帆身份**、**重建签名**与**六态模型姿态**（纯逻辑，不依赖 Bukkit）。
 *
 * ## 为什么先有这一层
 *
 * 风车装配要回答三个问题，而三者此前散在渲染层里用字符串/坐标临时拼：
 *
 * 1. **这一格是哪一片帆**（身份来源）。同一个位置可能是
 *    A4 的新帆载体（CE 方块）、迁移期的旧 CE 家具帆、或者玩家直接摆的羊毛。
 *    三者能被拆掉的方式完全不同，混成一句"这格有帆"就没法做装配事务；
 * 2. **这一格的身份变了没有**。帆数没变但换了一色（`white_sail` → `red_sail`）、
 *    或换了法线（朝上改朝南），旧实现只看"帆格集"就会认为无事发生，
 *    转起来的副本仍是旧外观 —— 玩家看到的是"我换了颜色但风车还是白的"；
 * 3. **模型该摆在哪**。六态载体的碰撞薄板恒在 `-normal` 一侧
 *    （[SailGeometry.plateBox]），模型若按格心居中摆就**必然差半格**。
 *
 * ## 身份的三个来源与不可混淆的所有权
 *
 * | 来源 | 谁拆得动 | 风车装配时怎么处理 |
 * | --- | --- | --- |
 * | [WindmillSailOrigin.CARRIER] | A4 `SailCarrier.remove` | 可无掉落移除，失败可回滚重放 |
 * | [WindmillSailOrigin.LEGACY_FURNITURE] | 只有 CE 家具自己的破坏链路 | **不动世界**，只藏视觉实体 |
 * | [WindmillSailOrigin.VANILLA_BLOCK] | 玩家 / 原版 | 可无掉落移除，回滚时原样放回 |
 *
 * 旧 CE 家具这一行是本轮明确要求的边界：**不按 `create:*` 物品、不按"附近有家具"猜归属**。
 * 只有从该区块家具索引里读到的、带精确 [WindmillSailIdentity.furnitureId] 的那一件
 * 才算"我们认得的旧帆"，且它永不进入"无掉落移除"分支 —— 风车装配对它是**只藏不拆**。
 *
 * ## 不在这里做的事
 *
 * - 不提供运动碰撞：旋转中的展示实体没有碰撞箱，本层不伪造"可站人的旋转结构"；
 * - 不把结构扩成任意方块 contraption：只有帆 / 帆框 / 已支持羊毛会成为帆格。
 *
 * @author linmumua
 */
enum class WindmillSailOrigin {

    /** A4 帆域的六态透明载体（CE 方块 `create:<color>_sail` / `create:sail_frame`）。 */
    CARRIER,

    /** 迁移期旧 CE 家具帆：服务端那一格是空气，帆挂在家具元素实体上。 */
    LEGACY_FURNITURE,

    /** 原版方块（`#minecraft:wool` 成员）。 */
    VANILLA_BLOCK,
}

/**
 * 一格帆的**身份**（装配 / 重建签名 / 拆卸恢复共用的唯一词汇）。
 *
 * @property pos 格坐标
 * @property origin 身份来源，决定装配时能不能动世界
 * @property modelId 颜色 / 模型身份（`white_sail`、`sail_frame`、`minecraft:white_wool`）
 * @property normal 模型法线；旧家具与羊毛拿不到六态法线时为 `null`
 * @property furnitureId 旧 CE 家具的精确 UUID（所有权凭证）；其它来源为 `null`
 */
data class WindmillSailIdentity(
    val pos: WindmillStructure.Pos,
    val origin: WindmillSailOrigin,
    val modelId: String,
    val normal: SailNormal? = null,
    val furnitureId: UUID? = null,
) {

    /** 装配时是否可以"无掉落移除 / 原样重放"这一格。旧 CE 家具**不可以**。 */
    val worldMutable: Boolean get() = origin != WindmillSailOrigin.LEGACY_FURNITURE

    /** 紧凑编码：`x,y,z,origin,modelId,normal,furnitureId`。 */
    fun encode(): String = buildString {
        append(pos.x).append(',').append(pos.y).append(',').append(pos.z)
        append(',').append(origin.name)
        append(',').append(modelId)
        append(',').append(normal?.ceValue ?: "-")
        append(',').append(furnitureId?.toString() ?: "-")
    }

    companion object {

        /**
         * [encode] 的逆运算。
         *
         * 解析失败返回 `null` 而不是回退默认值：一格坏数据被静默当成"白色朝上"
         * 会让拆卸恢复到错误的方块上，比明确丢弃这一行更难查。
         */
        fun decode(text: String): WindmillSailIdentity? {
            val p = text.split(',')
            if (p.size != 7) return null
            val x = p[0].toIntOrNull() ?: return null
            val y = p[1].toIntOrNull() ?: return null
            val z = p[2].toIntOrNull() ?: return null
            val origin = runCatching { WindmillSailOrigin.valueOf(p[3]) }.getOrNull() ?: return null
            val normal = if (p[5] == "-") null else SailNormal.fromCeValue(p[5]) ?: return null
            val furnitureId = if (p[6] == "-") null else runCatching { UUID.fromString(p[6]) }.getOrNull()
            return WindmillSailIdentity(
                pos = WindmillStructure.Pos(x, y, z),
                origin = origin,
                modelId = p[4],
                normal = normal,
                furnitureId = furnitureId,
            )
        }
    }
}

/**
 * 一套正在渲染的风车的**重建签名**。
 *
 * ## 为什么不能只比"帆格集"
 *
 * 玩家把一片白帆换成红帆、或把 `normal=up` 改成 `normal=south`，格集完全不变。
 * 只比格集 ⇒ 判定 IDLE ⇒ 转起来的副本还是旧颜色 / 旧朝向，而且**永远不刷新**。
 *
 * 所以签名包含四类信息：
 * 1. **轴向** `axis`（轴换了＝整套摆位算错，必须重建）；
 * 2. **颜色 / 模型** `modelId`（换色要换展示物品）；
 * 3. **法线** `normal`（六态载体的模型姿态由它决定）；
 * 4. **代际** `generation`（每次重建 +1，旧代帧由 [com.linmumua.mucreate.virtual.PacketFrameCommitter] 拒绝）。
 *
 * 重建时**保持当前相位**：新一套从旧角度继续转，绝不回到 0°（否则加一片帆时整圈帆会瞬移回原点）。
 */
data class WindmillRenderSignature(
    val axis: GearAxis,
    val generation: Int,
    val cells: List<WindmillSailIdentity>,
) {

    /** 结构里帆的数量（= 参与渲染的格数）。 */
    val size: Int get() = cells.size

    /**
     * 稳定的比较指纹。
     *
     * 格顺序由 [cells] 的排序保证（见 [of]），因此同样的结构必然得到同样的串；
     * 直接比较 `data class` 也等价，但指纹便于日志里一眼看出"哪里变了"。
     */
    fun fingerprint(): String = buildString {
        append(axis.name).append('#').append(generation).append('#')
        for (c in cells) {
            append(c.pos.x).append(',').append(c.pos.y).append(',').append(c.pos.z).append(':')
            append(c.origin.name).append(':')
            append(c.modelId).append(':')
            append(c.normal?.ceValue ?: "-").append(';')
        }
    }

    /**
     * 按格坐标排序构造签名（顺序必须确定，否则同一结构会算出两个不同指纹）。
     */
    companion object {
        fun of(axis: GearAxis, generation: Int, cells: Collection<WindmillSailIdentity>): WindmillRenderSignature =
            WindmillRenderSignature(
                axis = axis,
                generation = generation,
                cells = cells.sortedWith(compareBy({ it.pos.x }, { it.pos.y }, { it.pos.z })),
            )
    }
}

/**
 * 六态载体的**基姿态**：把 A4 已交付的静态姿态（[com.linmumua.mucreate.sail.SailDisplay.poseFor]
 * → [com.linmumua.mucreate.rotation.display.CasingPose]）**精确**转成风车需要的
 * [WindmillRenderPlan.VariantPose]。
 *
 * ## 为什么不再自己推一套几何
 *
 * 上一版这里是从「模型帆布像素位置 + 薄板 AABB」反推 `translation`。方向是对的，
 * 但它依赖两个**没有取证**的假设：模型的 `display.fixed` 变换（含 `-90°X` 与 0.5 缩放）
 * 以及帆布元素在模型里的确切像素位置。任何一条不成立，算出来的就不是"差半格"而是
 * "差几格"，而且在服务端完全看不出来。
 *
 * 现在帆的六态姿态由 A4 的 `SailDisplay.poseFor` 给出（它复用本项目**已在生产里跑通**的
 * CE 客户端链 `CasingPose`，并已按六向取值）。本类只做一次**等价换算**：
 *
 * ```
 * 静态：world = poseLocation + t_v + R_v·p
 * 旋转：world = E + translation + leftRotation·p ，E = 格心 + offset
 * ⇒ 令 offset = poseLocation − 格心、translation = t_v、leftRotation = R_v
 * ```
 *
 * θ=0 时两者**逐位相同** —— 这就是"转起来的副本与静态那份重合"的可检验形式，
 * 也是"不许差半格"的正确表达：不是去凑一个绝对位置，而是与权威姿态完全一致。
 *
 * @author linmumua
 */
object WindmillSailPose {

    /**
     * [com.linmumua.mucreate.rotation.display.CasingPose] → [WindmillRenderPlan.VariantPose]。
     *
     * @param cell 该帆的格坐标（用来算"实体相对格心的偏移"）
     */
    fun of(cell: WindmillStructure.Pos, pose: com.linmumua.mucreate.rotation.display.CasingPose): WindmillRenderPlan.VariantPose =
        WindmillRenderPlan.VariantPose(
            variant = "carrier:${pose.variant}@${pose.yaw}",
            // 展示实体位置 = 静态那份的元素实体位置（相对格心）
            offset = WindmillRigidBody.Vec3(
                pose.x - (cell.x + 0.5),
                pose.y - (cell.y + 0.5),
                pose.z - (cell.z + 0.5),
            ),
            rotation = pose.rotationQuaternion(),
            translation = Vector3f(pose.tx, pose.ty, pose.tz),
        )
}
