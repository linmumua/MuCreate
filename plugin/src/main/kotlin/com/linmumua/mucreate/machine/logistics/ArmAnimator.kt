package com.linmumua.mucreate.machine.logistics

import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.virtual.DisplayLook
import com.linmumua.mucreate.virtual.LogisticsVirtualSupport
import com.linmumua.mucreate.virtual.PacketFrameCommitter
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualEntityHub
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import java.util.concurrent.ConcurrentHashMap

/**
 * 机械臂动画：五个 ItemDisplay（底座 / 下臂 / 上臂 / 末端爪 / 底座齿轮）按 [ArmPoseMath] 的关节角
 * 在**机械臂所在区域线程**逐帧更新，客户端插值补间。
 *
 * ## 为什么拆成五个实体
 *
 * 客户端只能对整个实体做变换，拆不开一个模型里的骨骼。原版 `ArmRenderer` 也是五个 partial 各自
 * 叠变换（见 [ArmPoseMath.jointChain]），所以这里一个部件一个实体：
 * `base_part` / `lower_body_part` / `upper_body_part` / `claw_base_part` / `cog_part`
 * （由 `tools/gen_arm_parts.py` 从原版 partial 模型转换）。
 *
 * 原版那块 16×6×16 的底座铜板不在这五个 partial 里（它是方块模型 `block.json` 的 `Base`），
 * 由 CE 家具元素自己画（物品 `create:mechanical_arm_plate`，见 `furniture/generated.yml`），
 * 插件侧不重复渲染。
 *
 * ## 变换怎么写
 *
 * [ArmPoseMath.partTransforms] 给出每个部件的 `(R, T)`：`point = R · (model/16 - 0.5) + T`。
 * ItemDisplay 的渲染式是 `entityPos + translation + leftRotation · scale · (model/16 - 0.5)`，
 * 所以 `leftRotation = R`、`translation = T`、`scale = 1` 就是逐字对应。实体本身放在
 * **方块中心**（模型像素 8 = 实体位置），不额外加 yaw/pitch，这样 T 的坐标系与方块坐标系一致。
 *
 * ## 插值与更新节奏
 *
 * - 每 [STEP_TICKS] tick 在区域线程提交一帧目标姿态，`interpolationDuration` 同为 [STEP_TICKS]，
 *   客户端连续补间；手臂移动本身只有 0.3°/tick/rpm 量级，2 tick 一段足够顺；
 * - 提交前比对实体当前值，**没变就不提交**（重设 transformation 会让客户端从当前姿态重新补间，
 *   原地抖动）；
 * - 插值窗口由 [PacketFrameCommitter] 的 `forceInterpolationRestart` 重开：
 *   `interpolationDelay` 恒为 `0`，而它的 setter 有「值没变就不发包」的去重，
 *   所以**不能再靠「把 0 再写一次」当重开**（那是个空操作，画面会退化成台阶）。
 * - 停转（rpm = 0）或没有目标：姿态收回到 [ArmPoseMath.REST]，收回完成即停止更新
 *   （实体留在原地，不再发包）。
 *
 * ## 生命周期
 *
 * - 机械臂被拆 / 区块卸载：`remove` / `removeChunk` 移除实体，并
 *   [PacketFrameCommitter.release] 精确回收该结构的代数/序号水位；
 * - 可见性：虚拟实体「全局可见 + viewRange 裁剪」，与置物台展示同一口径；
 * - 全部实体操作都在拥有该格的区域线程上，不跨区。
 *
 * ## 虚拟展示实体（发包，不带真实实体）
 *
 * 五个部件都走 [com.linmumua.mucreate.virtual.VirtualDisplay]：服务端**不生成实体**，
 * 只把生成/元数据包发给附近玩家。每台臂 5 个实体是物流里最重的一处，去掉实体槽后
 * 「摆很多台」才不会把实体表和 tick 拖垮，而且 `/kill @e[type=item_display]` 对它无效。
 *
 * 发包量上有一条硬约束：**静止时零发包**。它由两道闸门共同保证 ——
 * 1. [update] 的静止快路径：`rpm == 0` 且姿态已是 [ArmPoseMath.REST] 时直接返回；
 * 2. [step] 里「逐件与实体当前值比对，只把变了的部件放进本帧」，
 *    加上 [VirtualDisplay] 内部按分量做的差异检测（只对真正变化的分量标脏）。
 * 停转的机械臂因此一个包都不发，与迁移前一致。
 *
 * ## 整组提交（不是逐件写）
 *
 * 五个部件是**一个刚体组**：逐件写一旦跨 tick 或被 flush 截住，客户端就会看到
 * 「臂身还在旧位、爪子已到新位」的半帧。所以 [step] 先把整组姿态算成不可变快照，
 * 再用 [PacketFrameCommitter] 作为**一帧**提交：成员预检、写入、脏槽位标记、
 * 插值窗口重开全在同一把锁内，要么全写要么全不写；提交失败时明确失败、不假成功。
 *
 * 可见性口径：虚拟实体设成「全局可见 + viewRange = [VIEW_RADIUS]/64」，
 * 由 [com.linmumua.mucreate.virtual.VirtualEntityHub] 按玩家所属区域线程下发/销毁，
 * 正好等价于原来逐玩家 `showEntity` 的 32 格距离裁剪。
 *
 * 发包后端（ProtocolLib/NMS）不可用时 [spawnVirtual] 返回 `null`，**明确失败**：
 * 不生成真实展示实体兜底，也不提交整帧。
 *
 * @author linmumua
 */
object ArmAnimator {

    /** 每次更新的间隔（tick）。与 `interpolationDuration` 相同，客户端正好补满。 */
    const val STEP_TICKS = 2L

    /** 动画可见半径（格），与 `LogisticsWorld.VIEW_RADIUS` 同口径。 */
    const val VIEW_RADIUS = 32.0

    /** 五个部件对应的 CE 物品 id（`create:<id>`），见 `items/components.yml`。 */
    const val BASE_ITEM = "mechanical_arm_base_layer"
    const val LOWER_ITEM = "mechanical_arm_lower_layer"
    const val UPPER_ITEM = "mechanical_arm_upper_layer"
    const val CLAW_ITEM = "mechanical_arm_claw_layer"
    const val COG_ITEM = "mechanical_arm_cog_layer"

    /** 一台机械臂的动画状态。 */
    private class ArmVisual(val key: BPos) {
        /**
         * 五个部件各一个展示实体。
         *
         * 存的是 [VirtualDisplay] 本体而不是 `DisplayHandle`：整组帧提交
         * （[PacketFrameCommitter.Frame.pose]）要按**实体身份**写值，
         * `DisplayHandle` 没有暴露内部实体（见交接报告里的 A1 需求）。
         */
        val displays = HashMap<ArmPoseMath.Part, VirtualDisplay>()

        /**
         * 结构代数：**视觉重建一次就 +1**。
         *
         * 只有重建（部件实体被销毁/失效后重新生成）才会变。帧里的代数低于 hub 记录值的
         * 会被整帧拒绝，因此「重建后的新结构不会被上一代残留的调用改回旧姿态」。
         */
        var generation = 0

        var lastPose: ArmPoseMath.ArmPose? = null
        var lastCogAngle: Double = Double.NaN
        /** 上一趟的目标姿态（原版 `previousTarget`，用于两段式插值）。 */
        var previous: ArmPoseMath.ArmPose = ArmPoseMath.REST
        var stopped = false
        var busy = false
    }

    /** 结构身份：同一台臂在同一次装配内稳定，帧的代数/序号水位都挂在它上面。 */
    private fun structureId(pos: BPos): String = "arm@${pos.world}:${pos.x},${pos.y},${pos.z}"

    private val visuals = ConcurrentHashMap<BPos, ArmVisual>()

    @Volatile
    private var owner: Plugin? = null

    /**
     * 装配：注册区块卸载钩子。
     *
     * 单独注册一个监听器（而不是塞进 `LogisticsListener`）是为了让机械臂动画的清理
     * 与「传送带/置物台」的清理彼此独立——两处逻辑由不同模块负责，混在一个监听器里
     * 容易在改动传送带时误删手臂的清理分支。
     */
    fun install(plugin: Plugin) {
        owner = plugin
        runCatching {
            org.bukkit.Bukkit.getPluginManager().registerEvents(
                object : org.bukkit.event.Listener {
                    @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.MONITOR)
                    fun onChunkUnload(event: org.bukkit.event.world.ChunkUnloadEvent) {
                        runCatching { removeChunk(event.world.name, event.chunk.x, event.chunk.z) }
                    }
                },
                plugin,
            )
        }
    }

    // ---------------------------------------------------------------- 对外入口

    /**
     * 机械臂每轮 tick 调一次（已在拥有该格的区域线程上）。
     *
     * ## 返回值语义（调用方必须按它决定是否推进视觉水位）
     *
     * `true` = **调用方请求的「本帧姿态 + 齿轮角」现在确实生效了**，包含两种情形：
     * 1. 组帧提交成功（[PacketFrameCommitter.Result.ok]）；
     * 2. 本来就无需发包：已静止且姿态没变（静止保持），或整组逐件比对后没有成员变化。
     *
     * `false` = **本帧没有落地**：不拥有该区域 / 重入 / 缺件（CE 物品或发包后端不可用）/
     * 成员预检失败 / 代数或序号被拒。此时本地姿态水位**不推进**，下一次用同一姿态重试（幂等）。
     *
     * 注意「静止保持」必须算成功：若它返回 `false`，调用方会把它当失败每 tick 重试，
     * 虽然画面不会错，但视觉进度永远「未结算」，诊断噪声极大。
     *
     * @param pose 当前该显示的姿态（由调用方用 [ArmPoseMath.solve] + [ArmPoseMath.interpolate] 算好）
     * @param cogAngle 底座齿轮的自转角（度）；停转时传 `null` 表示不再更新齿轮
     * @return 见上面的返回值语义
     */
    fun update(
        plugin: Plugin,
        world: World,
        pos: BPos,
        pose: ArmPoseMath.ArmPose,
        cogAngle: Double?,
        rpm: Double,
    ): Boolean {
        if (!LogisticsWorld.owned(world, pos.x, pos.z)) return false
        val visual = visuals.getOrPut(pos) { ArmVisual(pos) }
        if (visual.busy) return false
        val resting = rpm == 0.0 && ArmPoseMath.isResting(pose)
        // 已经摆好、停转且没有新目标：不再重写 transformation（重设会让客户端反复重启补间）。
        // 虚拟实体的可见性由 [VirtualEntityHub] 按 viewRange 收敛，这里没有「补一次 showEntity」
        // 的活要干（真实实体降级路径已移除，`DisplayHandle.real` 恒为 null）。
        // 这是「保持成功」，必须返回 true。
        if (resting && visual.stopped && visual.displays.isNotEmpty()) return true
        visual.busy = true
        return try {
            step(plugin, world, pos, visual, pose, cogAngle, rpm)
        } finally {
            visual.busy = false
        }
    }

    /**
     * 机械臂被拆 / 目标清空：移除全部展示实体，并**精确回收该结构的帧水位**。
     *
     * 回收是必须的：同一坐标上重建的机械臂会复用同一个 `structureId`，
     * 若不回收，上一台的帧序号水位会让新结构的前几帧被判成「过期帧」而整帧拒绝
     * （表现是「拆了重放，手不动」）。
     */
    fun remove(pos: BPos) {
        visuals.remove(pos)?.let { visual ->
            visual.displays.values.forEach { runCatching { it.remove() } }
            visual.displays.clear()
        }
        warnedFrame.remove(structureId(pos))
        runCatching { PacketFrameCommitter.release(structureId(pos)) }
    }

    /** 区块卸载：移除该区块内的全部机械臂实体（不留残影）。 */
    fun removeChunk(world: String, chunkX: Int, chunkZ: Int) {
        visuals.keys.filter { it.world == world && it.chunkX == chunkX && it.chunkZ == chunkZ }
            .forEach { remove(it) }
    }

    /** 插件停用 / reload：清空全部。 */
    fun clear() {
        visuals.keys.toList().forEach { remove(it) }
        visuals.clear()
    }

    /** 当前有多少台机械臂在播动画（诊断用）。 */
    fun size(): Int = visuals.size

    // ---------------------------------------------------------------- 内部

    /**
     * 一帧：**先把整组姿态算成不可变快照，再一次提交**。
     *
     * ## 为什么不能逐件写
     *
     * 逐件 `display.transformation = ...` 只是给每个实体标脏，hub 每 tick 合并发包。
     * 一旦中间跨了 tick（或被 flush 截住），客户端会看到「臂身还在旧位、爪子已到新位」的半帧；
     * 而且 `interpolationDelay` 的 setter 有「值没变就不发包」的去重，
     * 逐件写无法强制重开插值窗口，画面退化成台阶。
     *
     * 所以这里：
     * 1. 先用 [ArmPoseMath.partTransforms] / [ArmPoseMath.cogTransform] 算出五件（含底座齿轮）的目标变换；
     * 2. **全部刚体成员都进同一帧**（未变的以「不改姿态」占位），让 hub 的完整预检覆盖整组 ——
     *    只放变了的成员时，一个没变的成员在预检后消失也会让整帧「成功」，调用方就会在
     *    「客户端停在半截」的情况下被告知已生效；
     * 3. 逐件与实体当前值比对，**只有真的变了的成员才会发出去**（占位成员不脏任何槽位，
     *    所以静止时依然零发包）；
     * 4. 提交失败时**不当作成功**：返回 `false`、不推进 `lastPose`，下个 tick 重新尝试，
     *    并只播报一次原因。
     */
    private fun step(
        plugin: Plugin,
        world: World,
        pos: BPos,
        visual: ArmVisual,
        pose: ArmPoseMath.ArmPose,
        cogAngle: Double?,
        rpm: Double,
    ): Boolean {
        if (!world.isChunkLoaded(pos.x shr 4, pos.z shr 4)) {
            remove(pos)
            return false
        }
        val center = Location(world, pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
        val parts = ArmPoseMath.partTransforms(pose)

        // ---- 1. 算整组目标快照（这一步不碰任何实体）
        val desired = LinkedHashMap<ArmPoseMath.Part, Transformation>(6)
        for (part in ArmPoseMath.Part.entries) {
            val math = if (part == ArmPoseMath.Part.COG) {
                // 齿轮角为 null = 本 tick 不更新齿轮（停转后由调用方停传），不参与本帧
                cogAngle?.let { ArmPoseMath.cogTransform(it) }
            } else {
                parts[part]
            } ?: continue
            desired[part] = transformationOf(ArmPoseMath.displayTransform(math))
        }
        if (desired.isEmpty()) return false

        // ---- 2. 保证五件都在（重建时 generation +1，旧代残留帧随后会被拒绝）
        var rebuilt = false
        for (part in desired.keys.toList()) {
            if (visual.displays[part]?.isValid == true) continue
            val spawned = spawnVirtual(plugin, world, center, part)
            if (spawned == null) {
                // 缺件：本帧不提交。宁可整只臂停在上一个姿态，也不提交「四条腿的桌子」。
                warnFrameFailure(plugin, pos, "部件 ${part.name} 的展示实体生成失败，本帧不提交")
                return false
            }
            visual.displays[part] = spawned
            rebuilt = true
        }
        if (rebuilt) visual.generation++

        // ---- 3. 整组入帧：**全部刚体成员都进同一帧**，未变的成员以「不改姿态」占位。
        //
        // 为什么不只放「变了的」：hub 的完整预检是逐 entry 做的，若只放变了的成员，
        // 一个**没变**的成员在预检之后、提交之前消失（拆除/区块卸载/别处 remove），
        // 这一帧依然会成功 —— 调用方拿到 true、推进视觉水位，客户端却停在半截。
        // 让全部成员都进帧，预检就覆盖整组：任一成员不满足 → 整帧零写入 + 返回 false。
        //
        // 代价是零：`pose = null` 不写值、`interpolationTicks = null` 不改时长、
        // `forceInterpolationRestart = false` 不标脏，于是不变成员一个槽位都不脏、
        // 一个包都不发（见 VirtualEntityHub.commitFrame 的应用段）。
        val frame = PacketFrameCommitter.frame(structureId(pos), visual.generation)
        var anyChanged = false
        for ((part, target) in desired) {
            val display = visual.displays[part] ?: return false
            if (sameTransformation(display.transformation, target)) {
                frame.pose(
                    display,
                    null as PacketFrameCommitter.PoseSnapshot?,
                    interpolationTicks = null,
                    forceInterpolationRestart = false,
                )
            } else {
                anyChanged = true
                frame.pose(display, target, STEP_TICKS.toInt(), forceInterpolationRestart = true)
            }
        }
        // 齿轮本 tick 不更新（cogAngle == null，调用方没要求转）时，只要它已经存在，
        // 就仍以**占位成员**进帧：让整组预检也覆盖它，避免「齿轮被别处摘掉、这一帧却报成功」。
        // 不强制创建：调用方没要求时缺齿轮不算整组失败（它只是附属件，缺了不会断肢）。
        if (ArmPoseMath.Part.COG !in desired) {
            val cogDisplay = visual.displays[ArmPoseMath.Part.COG]?.takeIf { it.isValid }
            if (cogDisplay != null) {
                frame.pose(
                    cogDisplay,
                    null as PacketFrameCommitter.PoseSnapshot?,
                    interpolationTicks = null,
                    forceInterpolationRestart = false,
                )
            }
        }
        // 整组都没变 = 静止保持：一帧都不提交（零发包），算「已生效」。
        if (!anyChanged) {
            visual.lastPose = pose
            visual.lastCogAngle = cogAngle ?: visual.lastCogAngle
            visual.stopped = rpm == 0.0
            return true
        }
        val result = frame.commit()
        if (!result.ok) {
            // 整帧零写入：姿态水位不推进，下一 tick 会重新算、重新提交。
            warnFrameFailure(plugin, pos, "整组帧提交失败：${result.failure}")
            return false
        }

        visual.lastPose = pose
        visual.lastCogAngle = cogAngle ?: visual.lastCogAngle
        visual.stopped = rpm == 0.0
        return true
    }

    /** 两个变换是否逐分量相同（用于「没变就不发包」的闸门）。 */
    private fun sameTransformation(a: Transformation, b: Transformation): Boolean =
        a.translation == b.translation &&
            a.leftRotation == b.leftRotation &&
            a.scale == b.scale &&
            a.rightRotation == b.rightRotation

    /** 本结构只播报一次失败原因，避免每 tick 刷屏把真正的问题淹掉。 */
    private val warnedFrame = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun warnFrameFailure(plugin: Plugin, pos: BPos, reason: String) {
        if (warnedFrame.add(structureId(pos))) {
            plugin.logger.warning("[arm] ${structureId(pos)} 视觉未提交：$reason")
        }
    }

    /**
     * 数学层的 [ArmPoseMath.PartTransform] → 实体层的 [Transformation]。
     *
     * 只做「字段搬家」：`R → leftRotation`、`T → translation`、`scale = 1`、
     * `rightRotation` 保持单位四元数。**不要再在这里补任何半格/翻转** ——
     * 那两处换算已经由 [ArmPoseMath.displayTransform] 按客户端真实链路算完了，
     * 在这里再补一次就是重复补偿（正是「整台臂偏一格、齿轮压进底座」的成因）。
     */
    private fun transformationOf(t: ArmPoseMath.PartTransform): Transformation = Transformation(
        Vector3f(t.tx.toFloat(), t.ty.toFloat(), t.tz.toFloat()),
        quaternionOf(t),
        Vector3f(1f, 1f, 1f),
        Quaternionf(),
    )

    /**
     * 行主序 3×3 → 四元数（不经过欧拉角，避免万向锁与符号跳变）。
     *
     * 用的是标准的「矩阵 → 四元数」分支（取对角最大项保证数值稳定），
     * 单测 `ArmAnimatorMathTest` 用已知角度钉住它。
     */
    internal fun quaternionOf(t: ArmPoseMath.PartTransform): Quaternionf {
        val m00 = t.m00; val m01 = t.m01; val m02 = t.m02
        val m10 = t.m10; val m11 = t.m11; val m12 = t.m12
        val m20 = t.m20; val m21 = t.m21; val m22 = t.m22
        val trace = m00 + m11 + m22
        var x: Double
        var y: Double
        var z: Double
        var w: Double
        if (trace > 0.0) {
            val s = Math.sqrt(trace + 1.0) * 2.0
            w = 0.25 * s
            x = (m21 - m12) / s
            y = (m02 - m20) / s
            z = (m10 - m01) / s
        } else if (m00 > m11 && m00 > m22) {
            val s = Math.sqrt(1.0 + m00 - m11 - m22) * 2.0
            w = (m21 - m12) / s
            x = 0.25 * s
            y = (m01 + m10) / s
            z = (m02 + m20) / s
        } else if (m11 > m22) {
            val s = Math.sqrt(1.0 + m11 - m00 - m22) * 2.0
            w = (m02 - m20) / s
            x = (m01 + m10) / s
            y = 0.25 * s
            z = (m12 + m21) / s
        } else {
            val s = Math.sqrt(1.0 + m22 - m00 - m11) * 2.0
            w = (m10 - m01) / s
            x = (m02 + m20) / s
            y = (m12 + m21) / s
            z = 0.25 * s
        }
        return Quaternionf(x.toFloat(), y.toFloat(), z.toFloat(), w.toFloat()).normalize()
    }

    /**
     * 生成一个部件实体（放在方块中心，1:1 比例），返回**虚拟实体本体**。
     *
     * ## 为什么不再经 `LogisticsVirtualSupport.spawn`
     *
     * 那条路径返回 `DisplayHandle`，而 `DisplayHandle` 把内部 `VirtualDisplay` 声明成
     * `private val`、没有暴露访问器；整组帧提交（[PacketFrameCommitter.Frame.pose]）必须按
     * 实体身份写值，拿不到本体就做不到「一帧」。
     *
     * 这里只复用同一份 [DisplayLook] 与同一套失败语义：
     * 后端不可用 → 返回 `null`（**不**生成真实实体兜底），调用方据此整帧不提交。
     * 视觉参数与旧路径逐项相同（`NONE` / `FIXED` / `viewRange` / 插值时长都取自
     * [STEP_TICKS]，实体位置仍是方块中心）。
     */
    private fun spawnVirtual(plugin: Plugin, world: World, center: Location, part: ArmPoseMath.Part): VirtualDisplay? {
        val item = itemFor(part)
        if (item == null) {
            warnMissing(plugin, part)
            return null
        }
        if (!VirtualEntityHub.requireAvailable("arm-display")) {
            plugin.logger.fine(
                "[arm] 发包后端不可用，${part.name} 部件不会显示：${VirtualEntityHub.unavailableReason ?: "未知"}",
            )
            return null
        }
        val look = DisplayLook(
            itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE,
            billboard = Display.Billboard.FIXED,
            // 0.5 = 32 格（[VIEW_RADIUS]），虚拟实体据此决定把实体发给谁
            viewRange = (VIEW_RADIUS / 64.0).toFloat(),
            interpolationDuration = STEP_TICKS.toInt(),
            interpolationDelay = 0,
            teleportDuration = 0,
            transformation = LogisticsVirtualSupport.identityTransformation(),
            // 虚拟：全局可见 + 32 格裁剪 = 原来「附近玩家 showEntity」的等价写法
            visibleToAll = true,
            // 真实实体降级路径已移除，本字段不再产生效果（仅为兼容签名保留）
            realVisibleByDefault = false,
        )
        return runCatching {
            VirtualDisplay.item(world, center, item) { look.applyToVirtual(this) }
        }.getOrNull()
    }

    /** 缺失的部件物品只警告一次（每次 spawn 都刷屏会把真正的问题淹掉）。 */
    private val warned = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun warnMissing(plugin: Plugin, part: ArmPoseMath.Part) {
        if (warned.add(part.name)) {
            plugin.logger.warning("[arm] 找不到 CE 物品 create:${itemId(part)}，${part.name} 部件不会显示")
        }
    }

    /** 部件 → CE 物品 id（不含命名空间）。 */
    private fun itemId(part: ArmPoseMath.Part): String = when (part) {
        ArmPoseMath.Part.BASE -> BASE_ITEM
        ArmPoseMath.Part.LOWER -> LOWER_ITEM
        ArmPoseMath.Part.UPPER -> UPPER_ITEM
        ArmPoseMath.Part.CLAW -> CLAW_ITEM
        ArmPoseMath.Part.COG -> COG_ITEM
    }

    /** 部件 → CE 物品（拿不到就返回 null，动画降级为不显示该部件）。 */
    internal fun itemFor(part: ArmPoseMath.Part): ItemStack? {
        return runCatching {
            net.momirealms.craftengine.bukkit.api.CraftEngineItems
                .byId(net.momirealms.craftengine.core.util.Key.of("create", itemId(part)))?.buildBukkitItem()
        }.getOrNull()
    }

    /** 齿轮自转角累加（纯函数，单测钉住）：停转不累加，反转取负。 */
    internal fun advanceCog(current: Double, rpm: Double, ticks: Int): Double {
        if (rpm == 0.0 || ticks <= 0) return current
        return current + ArmPoseMath.cogDegreesPerTick(rpm) * ticks
    }
}
