package com.linmumua.mucreate.preserve

import com.linmumua.mucreate.virtual.PacketFurnitureHost
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f

/**
 * 保留家具的**纯几何层**：命中框→碰撞盒、元素→展示变换、实体坐标偏移、射线相交。
 *
 * ## 为什么单独一层
 *
 * 这些都是纯函数，却最容易写错，且错了只能在实机上表现为"看着有点歪"或"点不到"。
 * 抽出来以后可以在没有服务端的单测里逐条钉死（见 `PreserveGeometryTest`）。
 *
 * ## 三个量必须分清楚（混用会直接把模型甩出格子）
 *
 * | 配置字段 | 含义 | 去处 |
 * |---|---|---|
 * | 元素 `position` | **展示实体自身**在格内的偏移 | 加在实体坐标上，**不进 Transformation** |
 * | 元素 `translation` | **模型**相对实体原点的平移 | 进 `Transformation.translation` |
 * | `scale` / `rotation` | 模型逐轴缩放 / 逐轴角度 | 进 `Transformation.scale` / `leftRotation` |
 *
 * ## 元素的 `position` 与命中框的 `position` 是两套口径，别互相套用
 *
 * - **元素** `position`：实测为 `0,0,0.5`（墙面，把实体推到贴墙那面）、`0,-0.5,0`（天花板，压到下半格），
 *   按三轴都相对**实体原点（底的格中心）** 解释即可 —— 见 [entityOffsetOf]。
 * - **命中框** `position`：X/Z 是水平中心，**Y 是盒的底边高度**（CE 的
 *   `AABB.makeBoundingBox` 字节码为 `minY = pos.y`，家具原点在格底中心）——
 *   见 [boxOf]。**不能**因为元素 position 的写法就顺手给命中框 Y 也加 0.5，
 *   那会把本批 67 件的碰撞盒整体抬高半格。
 *   同一元素的 `translation` 多为 `0,0,0`，而地面家具只写 `translation: 0,0.5,0`、不写 `position`
 *   —— 两者从不互相顶替。
 *
 * ## 朝向（yaw）
 *
 * 保留家具的物品规则是 `rotation: four`（四分之一圈），所以摆放时会按玩家朝向转 90°。
 * yaw 与元素自带的 `rotation` 是**两件事**：前者是"整体转到哪一面"，后者是"模型自身怎么摆"。
 * 顺序为 `Ry(-yaw) · 元素旋转`：yaw 取负是因为本项目 yaw 是**俯视顺时针**（南 0 → 西 90），
 * 而 JOML 的 `rotationY` 是右手系逆时针（与 `SailPose.rotation` 同一口径）。
 *
 * `position` 也必须跟着 yaw 转，否则转到 90° 时贴墙偏移会留在原方向上。
 *
 * @author linmumua
 */
object PreserveGeometry {

    /** 展示实体原点相对格最小角的位置（方块中心）。 */
    const val BLOCK_CENTER: Double = 0.5

    /**
     * 命中框 → 相对格最小角的盒；无几何信息的命中框返回 `null`。
     *
     * **换算口径（CE 字节码实测，不要改）**：CE 用原版
     * `AABB.makeBoundingBox(origin + position, width, height)`，其中
     * ```
     * minX = pos.x - w/2   maxX = pos.x + w/2
     * minY = pos.y         maxY = pos.y + h     ← Y 是底边，不是中心
     * ```
     * 家具原点在**格的底中心**，所以相对格最小角：X/Z 加 [BLOCK_CENTER]，
     * **Y 直接取 `position.y`**。给 Y 加 0.5 会让本批 67 件全部抬高半格。
     *
     * 注意返回值只描述**这一条命中框自己的范围**：桌布给的是点击范围，不是碰撞；
     * 谁把它当碰撞用由调用方决定（[collisionOf] 才是碰撞口径）。
     */
    fun boxOf(hitbox: PreserveCatalog.Hitbox): PacketFurnitureHost.Box? {
        val cx = BLOCK_CENTER + hitbox.position.x
        val cz = BLOCK_CENTER + hitbox.position.z
        return when (hitbox.type.lowercase()) {
            "interaction" -> {
                val width = hitbox.width ?: return null
                val height = hitbox.height ?: return null
                val half = width / 2.0
                PacketFurnitureHost.Box(
                    minX = cx - half,
                    minY = hitbox.position.y,
                    minZ = cz - half,
                    maxX = cx + half,
                    maxY = hitbox.position.y + height,
                    maxZ = cz + half,
                )
            }
            "shulker" -> {
                val size = hitbox.scale ?: 1.0
                if (size <= 0.0) return null
                val half = size / 2.0
                PacketFurnitureHost.Box(
                    minX = cx - half,
                    minY = hitbox.position.y,
                    minZ = cz - half,
                    maxX = cx + half,
                    maxY = hitbox.position.y + size,
                    maxZ = cz + half,
                )
            }
            else -> null
        }
    }

    /**
     * 登记的**碰撞**盒（写进 `PacketFurnitureHost` 的那一份）。
     *
     * 三条口径，逐条都有明确来由：
     *
     * 1. **桌布零碰撞** → 恒 `emptyList()`。配置里它本来就只有 `interaction`（无 AABB），
     *    保持零碰撞是原样保留；给它塞整格方块碰撞属于用户明确禁止的"偷换"。
     * 2. **座椅/工具箱/邮箱** → `emptyList()`。A5 已把它们做成 CE 载体方块
     *    （`blocks/carriers.yml`，透明真实状态 = 原生整格 1×1×1 碰撞）。
     *    方块已经提供碰撞，插件再登记一层 Box 就是**两层来源**。
     * 3. **无载体的未知家族** → 按命中框推导。当前 67 件走不到这条。
     */
    fun collisionOf(family: PreserveCatalog.Family?, variant: PreserveCatalog.Variant): List<PacketFurnitureHost.Box> {
        if (family == null) return variant.hitboxes.mapNotNull { boxOf(it) }
        if (family.zeroCollision) return emptyList()
        // 座椅类：CE 载体方块独占碰撞，插件不叠加
        return emptyList()
    }

    /**
     * 点击/射线用的**目标盒**（相对格最小角）。
     *
     * 与碰撞分开：桌布零碰撞但**必须能点**，点击盒取自它的 `interaction` 命中框。
     */
    fun clickBoxOf(variant: PreserveCatalog.Variant): PacketFurnitureHost.Box? =
        variant.hitboxes.firstOrNull { it.type.equals("interaction", ignoreCase = true) }?.let { boxOf(it) }
            ?: variant.hitboxes.firstOrNull()?.let { boxOf(it) }

    // ── 实体坐标 ─────────────────────────────────────────────────────

    /**
     * 展示实体在格内的偏移 = 元素的 `position`，按 yaw 旋转。
     *
     * `position` 是"实体在哪"，会随整体朝向转；不转的话把家具转到 90° 后，
     * 贴墙偏移还留在原方向，模型会离墙浮空。
     */
    fun entityOffsetOf(element: PreserveCatalog.Element, yawDegrees: Float): Vector3f {
        val base = Vector3f(
            element.position.x.toFloat(),
            element.position.y.toFloat(),
            element.position.z.toFloat(),
        )
        if (yawDegrees == 0f) return base
        return base.rotateY(Math.toRadians(-yawDegrees.toDouble()).toFloat())
    }

    /** 展示实体的世界坐标：格最小角 + 方块中心 + 元素 position（已按 yaw 旋转）。 */
    fun entityLocation(
        world: org.bukkit.World,
        x: Int, y: Int, z: Int,
        element: PreserveCatalog.Element,
        yawDegrees: Float,
    ): org.bukkit.Location {
        val offset = entityOffsetOf(element, yawDegrees)
        return org.bukkit.Location(
            world,
            x + BLOCK_CENTER + offset.x,
            y + BLOCK_CENTER + offset.y,
            z + BLOCK_CENTER + offset.z,
        )
    }

    /** 无元素上下文时的实体坐标（格中心）。 */
    fun centerLocation(world: org.bukkit.World, x: Int, y: Int, z: Int): org.bukkit.Location =
        org.bukkit.Location(world, x + BLOCK_CENTER, y + BLOCK_CENTER, z + BLOCK_CENTER)

    // ── 变换 ────────────────────────────────────────────────────────

    /**
     * 元素 + 朝向 → `Transformation`。
     *
     * `leftRotation = Ry(-yaw) · 元素旋转`；`translation` / `scale` 原样取自配置。
     * 旋转作用在实体原点周围，所以 `translation` 不随 yaw 改（模型的平移是在
     * 已旋转的局部坐标系里生效的，这一点与 `SailPose` 的解方程口径一致）。
     */
    fun transformationOf(element: PreserveCatalog.Element, yawDegrees: Float = 0f): Transformation =
        Transformation(
            Vector3f(
                element.translation.x.toFloat(),
                element.translation.y.toFloat(),
                element.translation.z.toFloat(),
            ),
            leftRotationOf(element, yawDegrees),
            Vector3f(element.scale.x.toFloat(), element.scale.y.toFloat(), element.scale.z.toFloat()),
            Quaternionf(),
        )

    /** 左旋转 = `Ry(-yaw) · 元素 rotation`。 */
    fun leftRotationOf(element: PreserveCatalog.Element, yawDegrees: Float): Quaternionf {
        val yaw = Quaternionf().rotationY(Math.toRadians(-yawDegrees.toDouble()).toFloat())
        val own = rotationOf(element.rotation)
        return yaw.mul(own)
    }

    /**
     * 元素 `rotation` → 四元数。
     *
     * 配置里的三个分量是**逐轴角度**（度），实测取值 `0,90,0` / `-90,0,0` / `180,0,0`。
     * 这里按 `Rx(x) · Ry(y) · Rz(z)` 组合，且**不做符号取反**（与 yaw 不同：yaw 是项目口径的
     * 俯视顺时针，而这是模型自身的角度）。
     *
     * **仍未证实**：CE 内部对这三轴的组合顺序与符号没有源码证据。所以
     * [PreserveDisplay] 在真正遇到非空 `rotation` 时会明确告警一次，要求回 CE 源码核对；
     * 本批次 67 件**全部没有 `rotation`**，因此该分支当前不被任何真实配置走到。
     */
    fun rotationOf(rotation: PreserveCatalog.Vec3?): Quaternionf {
        if (rotation == null) return Quaternionf()
        val rx = Math.toRadians(rotation.x).toFloat()
        val ry = Math.toRadians(rotation.y).toFloat()
        val rz = Math.toRadians(rotation.z).toFloat()
        return Quaternionf().rotationX(rx)
            .mul(Quaternionf().rotationY(ry))
            .mul(Quaternionf().rotationZ(rz))
    }

    /**
     * 玩家 yaw → 四分之一圈朝向（`rotation: four`）。
     *
     * 保留家具的物品规则是 `rotation: four`：按朝向吸到 0/90/180/270。
     * 量化方式与原版一致：`round(yaw / 90) * 90 mod 360`。
     */
    fun quantizeYaw(yawDegrees: Float): Float {
        val snapped = Math.round(yawDegrees / 90.0f) * 90
        val wrapped = ((snapped % 360) + 360) % 360
        return wrapped.toFloat()
    }

    // ── 射线 ────────────────────────────────────────────────────────

    /**
     * 射线是否穿过某个格子的点击盒（slab 法）。
     *
     * @param originX/Y/Z 射线起点（世界坐标）
     * @param dirX/Y/Z 射线方向（**不必归一化**，内部处理）
     * @param cellX/Y/Z 待测格
     * @param box 相对格最小角的盒
     * @param maxDistance 最大命中**距离**（格）；返回的是距离，不是方向参数
     * @return 命中距离，未命中 `null`
     */
    fun rayHitsCell(
        originX: Double, originY: Double, originZ: Double,
        dirX: Double, dirY: Double, dirZ: Double,
        cellX: Int, cellY: Int, cellZ: Int,
        box: PacketFurnitureHost.Box,
        maxDistance: Double,
    ): Double? {
        // 归一化：返回值必须是真实距离，否则"遮挡比较"与"最大距离"都会失真
        val len = kotlin.math.sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ)
        if (len < 1.0e-9) return null
        val dirs = doubleArrayOf(dirX / len, dirY / len, dirZ / len)
        val origins = doubleArrayOf(originX, originY, originZ)
        val mins = doubleArrayOf(cellX + box.minX, cellY + box.minY, cellZ + box.minZ)
        val maxs = doubleArrayOf(cellX + box.maxX, cellY + box.maxY, cellZ + box.maxZ)
        var tMin = 0.0
        var tMax = maxDistance
        for (axis in 0..2) {
            val dir = dirs[axis]
            if (kotlin.math.abs(dir) < 1.0e-12) {
                // 射线与该轴平行：起点必须落在板内，否则永不相交
                if (origins[axis] < mins[axis] || origins[axis] > maxs[axis]) return null
                continue
            }
            var t1 = (mins[axis] - origins[axis]) / dir
            var t2 = (maxs[axis] - origins[axis]) / dir
            if (t1 > t2) {
                val swap = t1
                t1 = t2
                t2 = swap
            }
            if (t1 > tMin) tMin = t1
            if (t2 < tMax) tMax = t2
            if (tMin > tMax) return null
        }
        return tMin
    }
}
