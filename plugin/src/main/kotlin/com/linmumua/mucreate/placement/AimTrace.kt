package com.linmumua.mucreate.placement

import org.bukkit.FluidCollisionMode
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player

/**
 * 玩家准星指向：真实方块或已登记的家具格，取更近的那个。
 *
 * - 真实方块用 `rayTraceBlocks`（台阶 / 楼梯等非整格碰撞箱要精确）；
 * - **传动件正在改为 CE 托管的透明方块**（有真实碰撞箱），因此它们会直接由 `rayTraceBlocks`
 *   命中，不再依赖登记表；
 * - 仍然只存在于客户端的**非传动件家具**（椅子、装饰等）服务端那一格是空气，
 *   继续用 [VoxelRay] 逐格查登记表兜底。
 *
 * 两者命中**同一格**时取方块命中：方块命中带精确的命中面与命中点
 * （[Aim.hitX]/[Aim.hitY]/[Aim.hitZ]），齿轮放置助手要靠它判断"离哪个面最近"，
 * 体素射线只能给到"进入这一格的那一面"。仅当体素射线停在**更近的另一格**时才走家具分支，
 * 这样非传动件家具的行为与改动前完全一致。
 *
 * 只读登记表（内存哈希）与玩家所在区域的方块，必须在玩家所在 region 线程上调用。
 *
 * @author linmumua
 */
object AimTrace {

    /**
     * 命中结果。
     *
     * @param furniture 为 true 时 [x]/[y]/[z] 是家具格，[block] 为 null
     * @param hitY 命中点的 Y（CE 地面家具原点取它：台阶顶面是 y+0.5）；家具命中时为进入面的高度
     * @param hitX / hitZ 命中点的另外两个分量。方块命中是 `BlockHitResult.getHitPosition()` 的原值；
     *                    家具命中是射线进入该格的位置。取不到精确值时退化为格子中心
     */
    data class Aim(
        val x: Int, val y: Int, val z: Int,
        val face: BlockFace,
        val furniture: Boolean,
        val block: Block?,
        val hitY: Double = y + if (face == BlockFace.UP) 1.0 else 0.0,
        val hitX: Double = x + 0.5,
        val hitZ: Double = z + 0.5,
    )

    /**
     * @param isFurniture 该格是否有已登记的**非传动件**家具（传动件已是真实方块，命中由方块射线负责；
     *                    传 `registry.gearAt != null` 同样安全——同格时会优先取方块命中）
     */
    fun aim(player: Player, maxDistance: Double, isFurniture: (x: Int, y: Int, z: Int) -> Boolean): Aim? {
        val world = player.world
        val eye = player.eyeLocation
        val dir = eye.direction
        val blockHit = world.rayTraceBlocks(eye, dir, maxDistance, FluidCollisionMode.NEVER, true)
        val block = blockHit?.hitBlock
        val blockFace = blockHit?.hitBlockFace
        val blockDist = if (block != null && blockFace != null && blockFace != BlockFace.SELF) {
            blockHit.hitPosition.distance(eye.toVector())
        } else {
            Double.POSITIVE_INFINITY
        }

        // 家具射线只需走到方块命中点为止：更远的家具被方块挡住了
        val reach = minOf(maxDistance, blockDist)
        val furnitureHit = VoxelRay.trace(eye.x, eye.y, eye.z, dir.x, dir.y, dir.z, reach, isFurniture)

        // 同一格：方块命中信息更全（精确命中点），优先用它
        val blockCell = if (block != null && blockDist.isFinite()) block else null
        val sameCell = furnitureHit != null && blockCell != null &&
            furnitureHit.x == blockCell.x && furnitureHit.y == blockCell.y && furnitureHit.z == blockCell.z

        if (furnitureHit != null && !sameCell) {
            // 家具格没有方块可读，命中点用"射线进入该格的位置"换算
            val p = eye.toVector().add(dir.clone().multiply(furnitureHit.distance))
            return Aim(
                furnitureHit.x, furnitureHit.y, furnitureHit.z, furnitureHit.face, true, null,
                hitY = p.y, hitX = p.x, hitZ = p.z,
            )
        }
        if (block != null && blockFace != null && blockDist.isFinite()) {
            val p = blockHit.hitPosition
            return Aim(block.x, block.y, block.z, blockFace, false, block, hitY = p.y, hitX = p.x, hitZ = p.z)
        }
        return null
    }
}
