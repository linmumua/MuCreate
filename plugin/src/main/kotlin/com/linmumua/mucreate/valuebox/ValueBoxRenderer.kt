package com.linmumua.mucreate.valuebox

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.machine.logistics.BPos
import com.linmumua.mucreate.machine.logistics.LogisticsStore
import com.linmumua.mucreate.valuebox.ValueBoxMath.Machine
import com.linmumua.mucreate.virtual.ValueBoxTextHandle
import com.linmumua.mucreate.virtual.ValueBoxTextLook
import com.linmumua.mucreate.virtual.ValueBoxVirtualSupport
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Color
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.Player
import org.bukkit.entity.TextDisplay
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 数值框显示：准星落在槽矩形内时，用 2 个只对该玩家可见的文本展示实体（一个空心边框 + 中间数值）画出 Create 的 ValueBox。
 *
 * 尺寸按原版：整个槽是 6×6 像素（6/16 格，Create 16px/格的纹理口径）。边框用一个 5×5 空心白的位图字形
 * （`create:valuebox` 字体的 `\uE200`）缩放到 6/16 格；数值居中，按框缩放。
 * 只在射线命中的那一面画（[ValueBoxMath.sideActive] 判定的有效侧面），不透明，不会从别的面透出来。
 *
 * ## 机械臂：同一套四角贴图，但**只有四角**
 *
 * 机械臂（`create:mechanical_arm`）的「分配方法」框在 Create 里是
 * `ArmBlockEntity$SelectionModeValueBox`（`CenteredSideValueBoxTransform`，只贴**水平四面**），
 * 本渲染器把同一张四角字形按 [ValueBoxMath.armCornerCenter] 画上去 —— 位置、尺寸、朝向口径与马达完全一致，
 * 但**不画数值**（[CornerTarget.label] 恒为 null）：机械臂没有转速可读，用户要求「只四角不要文字」。
 *
 * 这条链与机械臂选点时的**有色预选框**（`ArmPointFeature` 的 TAKE 淡蓝 / DEPOSIT 淡黄框，
 * 画在取放点那一格）是两条互不相干的链：那边是物流交互的可视化，这边只是「准星指着机器」的角标。
 *
 * 实现：优先用**发包虚拟实体**（[ValueBoxVirtualSupport]，服务端不生成实体、`/kill` 打不到、
 * 不占实体追踪表），ProtocolLib/NMS 不可用时自动回退到真实 `text_display`。两条路径的外观参数
 * 共用同一份 [ValueBoxTextLook]，不会漂移。文本组件（含 `create:valuebox` 位图字体与 `\uE200` 码位）
 * 两条路径完全相同。
 *
 * 驱动：由 [com.linmumua.mucreate.hover.HoverTicker] 每 tick 在玩家区域线程调用 [tick]，不另开任务。
 * 性能：无目标且上一 tick 也无目标 → 只做一次射线，不发包；目标与数值都没变 → 不碰实体。
 *
 * @author linmumua
 */
class ValueBoxRenderer {

    /** 某玩家当前对准的槽。 */
    data class Target(
        val world: String, val x: Int, val y: Int, val z: Int,
        val machine: Machine,
        val facing: Triple<Int, Int, Int>,
        val side: Triple<Int, Int, Int>,
    )

    /**
     * 只画四角的目标（机械臂的「分配方法」框）。
     *
     * [label] 恒为 null —— 机械臂只四角、不要文字。留成属性（而不是在 [spawnCorner] 里写死"不建数值"）
     * 是为了让「不画文字」这条要求只有一个出口，能被单测钉住。
     *
     * 必须是 `data class`：[tick] 的静止快路径靠相等判断「还是同一台、同一面」，
     * 不相等就会每 tick 重建实体（残影 + 发包量暴涨）。
     */
    data class CornerTarget(
        val world: String, val x: Int, val y: Int, val z: Int,
        val side: Triple<Int, Int, Int>,
    ) {
        /** 机械臂没有数值可读：框里只有四角。 */
        val label: String? get() = null
    }

    /** 一次射线检测的结果：命中的方块、命中面、命中点（方块本地坐标）与视线方向。 */
    private class Aim(
        val world: String,
        val x: Int, val y: Int, val z: Int,
        val side: Triple<Int, Int, Int>,
        val local: DoubleArray,
        val dir: DoubleArray,
    )

    /**
     * 一个玩家当前显示的一套框。
     *
     * 数值框与机械臂**共用这一份记录**：两类目标都从这里回收（[clear] 是唯一出口），
     * 所以「从马达挪到机械臂」「从机械臂挪到马达」两个方向都不会留下上一台的残影。
     */
    private class Shown(
        /** 可调值机器（四角 + 数值）；机械臂角标为 null。 */
        val value: Target?,
        /** 机械臂角标（只有四角）；可调值机器为 null。 */
        val arm: CornerTarget?,
        var stored: Int,
        val box: ValueBoxTextHandle,
        /** 数值框才有；机械臂恒为 null（[CornerTarget.label]）。 */
        val label: ValueBoxTextHandle?,
    )

    private val shown = ConcurrentHashMap<UUID, Shown>()

    /** 玩家当前对准的槽（右键打开 ArcMenu 调值面板时读取）。 */
    private val aimed = ConcurrentHashMap<UUID, Target>()

    fun aimedSlot(player: Player): Target? = aimed[player.uniqueId]

    fun tick(player: Player) {
        // 每 tick 只做一次射线：数值框与机械臂角标共用（两者目标类型互斥，机械臂不是传动件）
        val look = aim(player)
        val target = look?.let { trace(it) }
        if (target != null) {
            aimed[player.uniqueId] = target
            val value = ValueBoxStore.get(target.world, target.x, target.y, target.z)
            val prev = shown[player.uniqueId]
            if (prev != null && prev.value == target) {
                if (prev.stored != value) {
                    prev.stored = value
                    prev.label?.let { l -> runCatching { l.setText(labelText(value)) } }
                }
                return
            }
            // 上一套框可能是机械臂的角标：两个方向都要先回收，否则会留下残影
            if (prev != null) clear(player)
            spawnValue(player, target, value)?.let { shown[player.uniqueId] = it }
            return
        }
        // 机械臂的角标不参与调值：不写 aimed（否则右键会被 [ValueBoxFeature] 当成可调值机器）
        aimed.remove(player.uniqueId)
        val corner = look?.let { armCorner(it) }
        if (corner == null) {
            if (shown[player.uniqueId] != null) clear(player)
            return
        }
        val prev = shown[player.uniqueId]
        if (prev != null && prev.arm == corner) return
        if (prev != null) clear(player)
        spawnCorner(player, corner)?.let { shown[player.uniqueId] = it }
    }

    /** 每个玩家每 tick 只做一次方块射线（数值框与机械臂角标共用同一份命中结果）。 */
    private fun aim(player: Player): Aim? {
        val eye = player.eyeLocation
        val hit = player.world.rayTraceBlocks(eye, eye.direction, REACH, FluidCollisionMode.NEVER, true) ?: return null
        val block = hit.hitBlock ?: return null
        val face = hit.hitBlockFace ?: return null
        val side = Triple(face.modX, face.modY, face.modZ)
        if (side == Triple(0, 0, 0)) return null
        val p = hit.hitPosition
        val dir = eye.direction
        return Aim(
            world = player.world.name,
            x = block.x, y = block.y, z = block.z,
            side = side,
            local = doubleArrayOf(p.x - block.x, p.y - block.y, p.z - block.z),
            dir = doubleArrayOf(dir.x, dir.y, dir.z),
        )
    }

    private fun trace(a: Aim): Target? {
        val reg = MuCreatePlugin.registry
        val placed = reg.gearAt(a.world, a.x, a.y, a.z) ?: return null
        val machine = when (placed.type) {
            GearType.CREATIVE_MOTOR -> Machine.CREATIVE_MOTOR
            GearType.ROTATION_SPEED_CONTROLLER -> Machine.SPEED_CONTROLLER
            else -> return null
        }
        var foot: Triple<Int, Int, Int>? = null
        val facing = when (machine) {
            Machine.CREATIVE_MOTOR -> {
                val anchor = reg.hostAnchorAt(a.world, a.x, a.y, a.z) ?: return null
                // 马达 FACING = 出轴方向 = clip 安装面的反方向（地面放置 clip=spin → 出轴朝上）；
                // 旧代码用 shaftDirOfClip（安装面方向）当 FACING，整套 sideActive 判定反了一个轴向。
                val f = GearType.shaftDirOf(placed.type, anchor.clip) ?: return null
                // 竖放外壳用的是横放模型转上来的，脚座（黑色横纹那面）落在某个水平面上 → 该面无槽
                foot = ValueBoxMath.casingFootOf(f, anchor.casingYaw)
                f
            }
            Machine.SPEED_CONTROLLER -> if (placed.axis == GearAxis.X) Triple(1, 0, 0) else Triple(0, 0, 1)
        }
        // 整面容错：准星落在有槽的面内就算对准（压在框上更算），见 ValueBoxMath.slotHit 的说明。
        // 视线方向用来挡掉「眼睛在方块内部、命中的其实是出射面」的反法线命中；foot 一起传进去，
        // 让「这个面到底有没有槽」只由 ValueBoxMath 一处判定（出轴面 / 脚座面 / 调速器上下两面）。
        ValueBoxMath.slotHit(machine, facing, a.side, a.local, a.dir, foot) ?: return null
        return Target(a.world, a.x, a.y, a.z, machine, facing, a.side)
    }

    /**
     * 机械臂的「分配方法」框：与数值框同一张四角字形、同一套显示参数，但**只四角、不画数值**。
     *
     * 面的合法性只由 [ValueBoxMath.armCornerCenter] 判（原版 `SelectionModeValueBox` 只贴水平四面，
     * 上下两面没有框），视线判据与数值框共用 [ValueBoxMath.facesViewer]。
     */
    private fun armCorner(a: Aim): CornerTarget? {
        if (ValueBoxMath.armCornerCenter(a.side) == null) return null
        if (!ValueBoxMath.facesViewer(a.side, a.dir)) return null
        if (!LogisticsStore.arms.containsKey(BPos(a.world, a.x, a.y, a.z))) return null
        return CornerTarget(a.world, a.x, a.y, a.z, a.side)
    }

    private fun spawnValue(player: Player, t: Target, value: Int): Shown? {
        val c = ValueBoxMath.slotCenter(t.machine, t.facing, t.side) ?: return null
        // 槽中心在 Create 模型里凹进面内（马达 3.5px），本项目方块是整格碰撞 → 贴到外表面上画，否则被方块挡住
        val axis = ValueBoxMath.axisOf(t.side)
        c[axis] = 0.5 + 0.5 * (if (axis == 0) t.side.first else if (axis == 1) t.side.second else t.side.third)
        // 用户实测调整：沿法线内收 2px、沿马达 FACING 上移 3px（控制器不动）
        if (t.machine == Machine.CREATIVE_MOTOR) {
            val off = ValueBoxDisplayMath.displayOffset(t.facing, t.side)
            for (i in 0..2) c[i] += off[i]
        }
        val world = player.world
        // 整个槽 6×6 = 6/16 格：6×6 四角括号字形缩放到 BOX_BLOCKS；数值居中、略靠外避免与边框同面闪烁
        val box = display(player, at(world, t.x, t.y, t.z, c, t.side, 0.0, 0.0, LIFT), cornerText(), BOX_SCALE, BOX_CENTER)
            ?: return null
        val label = display(
            player, at(world, t.x, t.y, t.z, c, t.side, 0.0, 0.0, LIFT + LABEL_LIFT),
            labelText(value), LABEL_SCALE, LABEL_CENTER,
        ) ?: run {
            box.remove()
            return null
        }
        return Shown(value = t, arm = null, stored = value, box = box, label = label)
    }

    /**
     * 机械臂角标：**只生成四角这一个**显示实体（[CornerTarget.label] 恒为 null → 没有数值实体）。
     *
     * 位置取 [ValueBoxMath.armCornerCenter]（原版 voxel(8, 3, 15.5) 绕 Y 转到命中面），
     * 法线方向贴到外表面 + [LIFT]，与数值框同一套防 z-fighting 口径；不做马达那套
     * [ValueBoxDisplayMath.displayOffset] 实测补偿（机械臂底座铜板就是整格面，没有内凹）。
     */
    private fun spawnCorner(player: Player, t: CornerTarget): Shown? {
        val c = ValueBoxMath.armCornerCenter(t.side) ?: return null
        val box = display(
            player, at(player.world, t.x, t.y, t.z, c, t.side, 0.0, 0.0, LIFT),
            cornerText(), BOX_SCALE, BOX_CENTER,
        ) ?: return null
        // 机械臂没有数值文字（[CornerTarget.label] 恒 null）。这里读 target 的 label 而不是写死「不建数值」，
        // 让「只四角不要文字」这条要求只有一个出口，改坏了会直接被单测抓住。
        val label = t.label?.let { text ->
            display(
                player, at(player.world, t.x, t.y, t.z, c, t.side, 0.0, 0.0, LIFT + LABEL_LIFT),
                Component.text(text), LABEL_SCALE, LABEL_CENTER,
            ) ?: run {
                box.remove()
                return null
            }
        }
        return Shown(value = null, arm = t, stored = 0, box = box, label = label)
    }

    /** 面内偏移 (du, dv) + 沿法线外移 [lift] 后的世界坐标（FIXED 朝向该面法线 [n]）。 */
    private fun at(
        world: World, bx: Int, by: Int, bz: Int,
        c: DoubleArray, n: Triple<Int, Int, Int>,
        du: Double, dv: Double, lift: Double,
    ): Location {
        val (u, v) = ValueBoxMath.planeAxes(n)
        val x = bx + c[0] + n.first * lift + u[0] * du + v[0] * dv
        val y = by + c[1] + n.second * lift + u[1] * du + v[1] * dv
        val z = bz + c[2] + n.third * lift + u[2] * du + v[2] * dv
        return Location(world, x, y, z).also { applyFacing(it, n) }
    }

    /**
     * 建一个只对 [player] 可见的文本展示实体：优先发包虚拟实体，不可用时回退真实实体。
     *
     * 外观参数逐项照抄迁移前的 `world.spawn` consumer —— 原本没显式赋值的项（alignment /
     * lineWidth / viewRange / interpolation* / teleportDuration）按 Bukkit 默认值写出来，
     * 让两条路径的取值一眼对得上。
     *
     * 线程：调用方（[tick]）已经在玩家区域线程上，真实实体路径的 `world.spawn` 依赖这一点；
     * 虚拟路径的 setter 只是内存写，发包由 [com.linmumua.mucreate.virtual.VirtualEntityHub]
     * 派发到玩家区域线程。
     */
    private fun display(
        player: Player,
        loc: Location,
        text: Component,
        scale: Float,
        center: Pair<Double, Double>,
    ): ValueBoxTextHandle? = ValueBoxVirtualSupport.spawnText(
        world = loc.world,
        location = loc,
        text = text,
        look = ValueBoxTextLook(
            billboard = Display.Billboard.FIXED,
            seeThrough = false,
            shadowed = false,
            backgroundColor = TRANSPARENT,
            alignment = TextDisplay.TextAlignment.CENTER,
            lineWidth = 200,
            viewRange = 1.0f,
            brightness = Display.Brightness(15, 15),
            interpolationDuration = 0,
            interpolationDelay = 0,
            teleportDuration = 0,
            // 把字形墨迹中心（按客户端 TextDisplay 排版算出，见 ValueBoxDisplayMath.inkCenter）平移回实体原点
            transformation = Transformation(
                Vector3f((-center.first).toFloat(), (-center.second).toFloat(), 0f), Quaternionf(),
                Vector3f(scale, scale, scale), Quaternionf(),
            ),
        ),
        viewer = player,
        onRealFailure = { MuCreatePlugin.plugin.logger.warning("[valuebox] 生成显示实体失败: ${it.message}") },
    )

    fun clear(player: Player) {
        aimed.remove(player.uniqueId)
        val s = shown.remove(player.uniqueId) ?: return
        // 数值框有两条实体、机械臂只有一条；两者都从这里回收，不留残影
        listOfNotNull(s.box, s.label).forEach { e -> runCatching { e.remove() } }
    }

    fun clearAll() {
        Bukkit.getOnlinePlayers().forEach { clear(it) }
        shown.clear()
        aimed.clear()
    }

    companion object {
        private const val REACH = 6.0
        /** 浮出面外的距离，避免与方块面 z-fighting。 */
        private const val LIFT = 0.01
        /** 数值比边框再靠外一点，避免两片同面闪烁。 */
        private const val LABEL_LIFT = 0.001

        /** 数值字号：比 6/16 的框略小，居中放进框里。 */
        private val LABEL_SCALE = (0.42 * ValueBoxDisplayMath.SCALE_FACTOR).toFloat()

        /** 整个槽 6×6 纹理像素 = 6/16 格，再按用户实测 ×0.9；6×6 四角字形（height 6 / ascent 6）缩放到这个边长。 */
        private val BOX_SCALE = ValueBoxDisplayMath.scaledScaleForGlyph(ValueBoxDisplayMath.CORNER_PX)
        private val BOX_CENTER = ValueBoxDisplayMath.inkCenter(
            advancePx = ValueBoxDisplayMath.CORNER_PX + 1, inkWidthPx = ValueBoxDisplayMath.CORNER_PX,
            inkTopPx = 7.0 - ValueBoxDisplayMath.CORNER_ASCENT, inkHeightPx = ValueBoxDisplayMath.CORNER_PX,
            scale = BOX_SCALE,
        )

        /** 数值：默认字体数字 advance 6（含 1 像素字距）、墨迹 5 宽 7 高，顶在行内 y=0。按最长 "-256" 近似居中。 */
        private val LABEL_CENTER = ValueBoxDisplayMath.inkCenter(
            advancePx = 6.0, inkWidthPx = 5.0, inkTopPx = 0.0, inkHeightPx = 7.0, scale = LABEL_SCALE,
        )

        /** CE 资源包 `create:valuebox` 字体里 6×6 四角括号的固定码位（见 configuration/images/valuebox.yml）。 */
        const val CORNER_CHAR = "\uE200"
        private val FONT = Key.key("create", "valuebox")

        /** 全透明背景：数值框只画括号与数字，不要背景板。 */
        private val TRANSPARENT = Color.fromARGB(0, 0, 0, 0)

        private fun cornerText(): Component = Component.text(CORNER_CHAR).font(FONT)
        private fun labelText(v: Int): Component = Component.text(ValueBoxMath.format(v))

        /** 让 FIXED TextDisplay 的正面朝向面法线 [n]。 */
        private fun applyFacing(loc: Location, n: Triple<Int, Int, Int>) {
            when {
                n.second > 0 -> { loc.yaw = 0f; loc.pitch = -90f }
                n.second < 0 -> { loc.yaw = 0f; loc.pitch = 90f }
                else -> { loc.yaw = ValueBoxMath.yawFacing(n); loc.pitch = 0f }
            }
        }
    }
}
