package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.sail.SailCarrier
import com.linmumua.mucreate.sail.SailDisplay
import com.linmumua.mucreate.sail.SailIdentity
import com.linmumua.mucreate.sail.SailPose
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.inventory.ItemStack
import org.joml.Quaternionf
import org.joml.Vector3f

/**
 * 一格帆的**身份解析**与**展示物品解析**（风车专用，只读世界，不写世界）。
 *
 * ## 三个来源的判定顺序（顺序本身就是正确性）
 *
 * 1. **A4 六态载体**（[SailCarrier.probe]）：CE 方块，服务端那格是真实方块。
 *    它先用 `Material.IRON_TRAPDOOR` 早退，再判形状、最后才问 CE 要 id ——
 *    因此对绝大多数普通方块只是一次枚举比较，不会把全服方块都问一遍 CE；
 * 2. **原版方块**（`#minecraft:wool` 成员）：`WindmillStructure.isSailId` 已经按
 *    精确颜色集合判定，不用后缀模糊匹配，`light_blue_wool` 不会被判成 `blue_wool`；
 * 3. **旧 CE 家具帆**：服务端那一格是**空气**，只能在**该格所在区块**的家具索引里查。
 *
 * 顺序不能颠倒：新载体是真实方块，若先查家具索引，会把"迁移后那一格"错认成旧家具，
 * 装配时就会以为"这格不可动"，永远拆不下来。
 *
 * ## 旧家具的归属必须是精确的
 *
 * 旧家具这一支必须带 [WindmillFurniture.Cell.furnitureId]（CE 家具的 `uuid()`）。
 * 没有 UUID 的命中一律**不认**：宁可这一片不渲染，也不做"按 `create:*` 物品 /
 * 按附近位置"猜归属的删除或隐藏 —— 那会打到别的插件或玩家自己的家具。
 *
 * ## 线程
 *
 * 所有方法都会读方块 / 区块实体，**必须在拥有该格区块的区域线程上调用**（Folia 硬约束）。
 *
 * @author linmumua
 */
object WindmillSailResolver {

    /** 解析结果：身份 + 展示物品。 */
    data class Resolved(
        val identity: WindmillSailIdentity,
        val item: ItemStack?,
    )

    /**
     * 解析一格帆。
     *
     * @param index 该格所在区块的家具索引（旧家具分支需要）；没有索引时传 `null`
     * @return 不是帆 / 读不到时返回 `null`
     */
    fun resolve(world: World, pos: WindmillStructure.Pos, index: WindmillFurniture.Index?): Resolved? {
        val block = runCatching { world.getBlockAt(pos.x, pos.y, pos.z) }.getOrNull()
        if (block == null) return null

        // 1) A4 六态载体（CE 方块）
        val carrier = runCatching { SailCarrier.probe(block) }.getOrNull()
        if (carrier != null) {
            val identity = WindmillSailIdentity(
                pos = pos,
                origin = WindmillSailOrigin.CARRIER,
                modelId = carrier.identity.ceId,
                normal = carrier.normal,
            )
            return Resolved(identity, itemOf(identity, world))
        }

        // 2) 原版方块（羊毛）
        val blockId = block.type.key.key
        if (WindmillStructure.isSailId(blockId)) {
            val identity = WindmillSailIdentity(
                pos = pos,
                origin = WindmillSailOrigin.VANILLA_BLOCK,
                modelId = blockId,
                normal = null,
            )
            return Resolved(identity, itemOf(identity, world))
        }

        // 3) 旧 CE 家具帆（服务端那格是空气）
        val cell = index?.get(pos) ?: return null
        if (!WindmillStructure.isSailId(cell.ceId)) return null
        // **不把现场 uuid / id 当作归属凭证**：归属只由 A12 的 ClaimStore（持久记录）给出，
        // 见 `SailMigration.apply(world,x,y,z,entity,store)` —— 它自己从 ClaimStore 取 claim，
        // 调用方无从伪造。所以这里既不"按 uuid 认领"，也不因为读不到 uuid 就否认它是帆
        // （那会让旧世界的风车少数帆、转速偏低）。uuid 只作为**诊断与迁移输入**记下来。
        val identity = WindmillSailIdentity(
            pos = pos,
            origin = WindmillSailOrigin.LEGACY_FURNITURE,
            modelId = cell.ceId,
            // 旧家具没有六态 `normal`：它的朝向来自 variant + yaw（元素配置），
            // 所以这里故意留 null，不拿 variant 反推一个"看起来像"的法线。
            normal = null,
            furnitureId = cell.furnitureId,
        )
        return Resolved(identity, itemOf(identity, world))
    }

    /**
     * 该身份对应的展示物品；取不到返回 `null`（调用方据此判定这一片渲染不出来）。
     *
     * CE 帆统一走 [SailDisplay.displayItem]：它除了建 CE 物品，还会**显式补
     * `minecraft:item_model`**。少了这一步，展示实体拿到的是只有 `custom_data` 的物品，
     * 客户端会把它当普通纸片画出来 —— 表现是"帆变成一张白纸"，而且没有任何报错。
     *
     * 为什么不回退"载体方块物品"：载体是 `transparent: true` 的不可见方块，
     * 拿它当展示物品会画出一块空模型，看起来就像"帆缺了一片"。
     */
    fun itemOf(identity: WindmillSailIdentity, world: World): ItemStack? = when (identity.origin) {
        WindmillSailOrigin.CARRIER, WindmillSailOrigin.LEGACY_FURNITURE -> {
            val sailIdentity = SailIdentity.fromCeId(identity.modelId)
            // 身份不认识就不猜：宁可这一片不渲染，也不要画错色
            if (sailIdentity == null) null else SailDisplay.displayItem(sailIdentity)
        }
        WindmillSailOrigin.VANILLA_BLOCK -> {
            val mat = runCatching { Material.matchMaterial(identity.modelId) }.getOrNull()
            if (mat == null) null else vanillaItem(mat)
        }
    }

    /**
     * 该格帆的**基姿态**；拿不到权威姿态返回 `null`（调用方退回"格心 + 单位姿态"）。
     *
     * - **六态载体**：走 A4 的 [SailDisplay.poseFor]（返回 [SailPose.Pose]），再按
     *   `WindmillRenderPlan.VariantPose` 的口径等价换算成 `offset/rotation/translation`。
     *   这是唯一一处六态几何来源 —— 预览、静态显示、风车装配共用它，
     *   才不会再出现"预览摆正了、转起来差半格"。
     * - **旧 CE 家具**：走它自己的变体元素姿态（[WindmillFurniture.visualAt]）。
     * - **原版羊毛**：整格方块，展示实体放格心即可（不猜一个法线出来）。
     */
    fun poseOf(world: World, cell: WindmillStructure.Pos, identity: WindmillSailIdentity): WindmillRenderPlan.VariantPose? =
        when (identity.origin) {
            WindmillSailOrigin.CARRIER -> identity.normal?.let { normal ->
                // [SailDisplay.poseFor] 的实体位置恒为**格心**（见 [SailPose.entityLocation]），
                // 姿态全部在变换里，所以 VariantPose 的 offset 是零、rotation/translation 原样搬 ——
                // 这正是"θ=0 时旋转副本与静态那份逐位重合"的等价形式。
                runCatching { SailDisplay.poseFor(cell.x, cell.y, cell.z, normal) }
                    .getOrNull()
                    ?.let { pose ->
                        WindmillRenderPlan.VariantPose(
                            variant = "carrier:${normal.ceValue}",
                            offset = WindmillRigidBody.Vec3(0.0, 0.0, 0.0),
                            rotation = Quaternionf(pose.rotation),
                            translation = Vector3f(pose.translation),
                        )
                    }
            }
            WindmillSailOrigin.LEGACY_FURNITURE -> WindmillFurniture.visualAt(world, cell)?.pose
            WindmillSailOrigin.VANILLA_BLOCK -> null
        }

    private fun vanillaItem(material: Material): ItemStack? =
        if (material.isAir) null else runCatching { ItemStack(material) }.getOrNull()
}
