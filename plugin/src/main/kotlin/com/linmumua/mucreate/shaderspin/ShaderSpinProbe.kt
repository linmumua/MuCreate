package com.linmumua.mucreate.shaderspin

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.virtual.RotationVirtualSupport
import com.linmumua.mucreate.virtual.VirtualDisplay
import com.linmumua.mucreate.virtual.VirtualDiagnostics
import com.linmumua.mucreate.virtual.VirtualEntityHub
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import java.util.UUID

/**
 * 客户端着色器自转的**独立测试件**：不碰生产齿轮、不碰旋转链、不碰现有 shader。
 *
 * ## 它验证什么
 *
 * 假设：如果一个齿轮的顶点能在客户端按时间自己转，那么"转"这件事就**不需要服务端每 tick 发包**。
 * 这个测试件把该假设做成可观测的三件事：
 * 1. 齿轮看得见在转（客户端实机，主代理无法代验，只能标"未实机"）；
 * 2. spawn 之后 `VirtualDiagnostics` 的元数据/传送增量**保持 0**（服务端可验，见 [status]）；
 * 3. 老的自转 ticker（`SpinLayerTicker` 等）全程未被创建（本类不引用任何调度器）。
 *
 * 第 2 条的口径必须说清楚：[VirtualDiagnostics] 是**全插件**计数器，其它虚拟实体/HUD
 * 发包同样会让它涨，因此"增量非 0"不能归罪于本测试件，"增量为 0"也不能单独证明
 * 画面真的在转。它只是背景指标；本类能局部证明的只有第 3 条（没有 ticker，见离线测试）。
 *
 * ## 标记是怎么隔离的（只影响测试资源）
 *
 * - 测试模型 `create:block/mucreate_shaderspin_probe` 是生产 `create:block/cogwheel` 几何的副本，
 *   唯一差别是每个面都带 `tintindex: 0`；
 * - 它的 item model 定义用 `minecraft:constant` tint 给出**标记色**（纯洋红，不透明）；
 * - 该 tint 会作为顶点 `Color` 进入 `item.vsh`，着色器只在颜色精确等于标记色时旋转顶点。
 *   普通物品（没有这个 tint）永远走原版分支。
 *
 * ## 这个着色器默认不生效
 *
 * `item.vsh` 是全服所有物品共用的核心着色器，与 ArcMenu 等资源包同名互斥，
 * 因此它**不随 CE 资源包释放**：必须显式 `/mucreate shaderspin install`
 * （见 [ShaderSpinInstall]），`/mucreate shaderspin uninstall` 完整回退。
 *
 * ## 为什么不给这个测试加 ticker
 *
 * 时间来自客户端 `GameTime`（Globals UBO，含 partialTick）。服务端只在
 * spawn / 显式改转速 / 清理 / 可见性变化时动一次 metadata，**没有任何周期性更新**。
 * 这正是要证明的收益：发包数与转速无关。
 *
 * @author linmumua
 */
internal object ShaderSpinProbe {

    /**
     * 本会话的测试齿轮，**每位玩家至多一个**，且总数有硬上限。
     *
     * 为什么不是「每次 spawn 都往后追加」：那样反复执行 `/mucreate shaderspin` 会无限累积
     * 虚拟实体，而 [stop] 又要一次性清掉全服的，谁都说不清哪个是自己的。
     * 改成按玩家覆盖 + 上限淘汰：总数被玩家数限住，且即使玩家退出事件漏了也不会无限涨。
     */
    private val probes = java.util.Collections.synchronizedMap(LinkedHashMap<UUID, VirtualDisplay>())

    /** 同时存在的测试齿轮上限（超出时淘汰最早创建的那个）。 */
    private const val MAX_PROBES = 8

    /**
     * 计数器基线：`status()` 用差值证明"转起来之后没再发过包"。
     *
     * 刻意**不**在 spawn 时取：发包由 [com.linmumua.mucreate.virtual.VirtualEntityHub] 在
     * 玩家区域线程上异步完成，spawn 前拍一张会把这个首次下发也算进增量里。
     * 因此基线改为「上一次 info 时的快照」，指标变成**两次 info 之间的增量**——
     * 这才是"转起来之后还发不发包"的无歧义问法。
     */
    @Volatile
    private var baseline: VirtualDiagnostics.Snapshot? = null

    /**
     * 在玩家朝向前方 2 格、眼睛高度处放一个**静止下发**的测试齿轮。
     *
     * 服务端只发一次 spawn（含一次 metadata）；之后的旋转全部由着色器完成。
     *
     * @return 逐行结果（命令原样发给玩家，因此带颜色码）
     */
    fun spawn(player: Player): List<String> {
        val out = ArrayList<String>(10)
        if (!VirtualEntityHub.isAvailable()) {
            out += "§c虚拟实体不可用 → 本次不创建：§f${VirtualEntityHub.unavailableReason ?: "未知"}"
            out += "§7（本插件已取消真实展示实体兜底：不可用时就是不显示，不会改用 world.spawn）"
            return out
        }

        val item = probeItem()
        if (item == null) {
            out += "§c拿不到测试物品（ItemStack 或 item_model 组件写入失败）"
            return out
        }

        val world = player.world
        val at = player.location.clone()
        val direction = at.direction.clone().setY(0.0)
        if (direction.lengthSquared() > 1.0e-6) direction.normalize()
        val target: Location = at.clone()
            .add(direction.multiply(2.0))
            .add(0.0, 1.4, 0.0)
        target.yaw = (at.yaw + 180f) % 360f
        target.pitch = 0f

        val display = RotationVirtualSupport.createChunkBoundItem(world, target, item, "shaderspin") {            label = "shaderspin"
            billboard = Display.Billboard.FIXED
            // FIXED 上下文：走模型自带的 display.fixed（转 90° + 0.5 缩放），
            // 于是齿轮平面正对玩家，绕模型 Y 轴的旋转看起来就是"在屏幕平面里转"。
            itemDisplayTransform = ItemDisplay.ItemDisplayTransform.FIXED
            viewRange = 1.0f
            // 只发一次变换：插值窗口不需要（姿态根本不变），转动由着色器负责
            interpolationDuration = 0
            interpolationDelay = 0
            teleportDuration = 0
            transformation = VirtualDisplay.IDENTITY
        }
        if (display == null) {
            out += "§c创建失败（createChunkBoundItem 返回 null，说明发包链路有问题）"
            return out
        }
        // 同一玩家只保留一个：先清掉他上一个测试齿轮，避免反复执行命令把虚拟实体堆起来
        probes.put(player.uniqueId, display)?.let { old -> runCatching { old.remove() } }
        // 硬上限：超出时淘汰最早的那个（玩家退出事件没覆盖到的路径也不会让台账无限增长）
        while (probes.size > MAX_PROBES) {
            val eldest = synchronized(probes) { probes.keys.firstOrNull() } ?: break
            probes.remove(eldest)?.let { old -> runCatching { old.remove() } }
        }

        out += "§a已创建测试齿轮：id=§f${display.id}§a 位置=§f" +
            "${target.blockX}, ${target.blockY}, ${target.blockZ}§a（世界 ${world.name}）"
        out += "§7物品模型：§fcreate:${ShaderSpinShader.ITEM_MODEL}§7（生产齿轮几何 + tintindex 标记）"
        out += "§7转速：§f${ShaderSpinShader.DEFAULT_RPM} RPM§7 = 一天 §f" +
            "${ShaderSpinShader.turnsPerDay(ShaderSpinShader.DEFAULT_RPM)} 圈§7（GameTime 驱动，整数圈→回绕无缝）"
        out += "§e请看前方 2 格、约 1.4 格高处：应出现一个**正在自转**的齿轮。"
        out += "§7判定要点："
        out += "§7  1) 它在转 = 客户端着色器自转成功（服务端没有再发包，见 §f/mucreate shaderspin info§7）；"
        out += "§7  2) 它不转但看得见 = 着色器 gate 没命中（资源包没重载 / 模型未换）；"
        out += "§7  3) 看不见 = 发包链路或资源包没生效；"
        out += "§7  4) `/kill @e[type=item_display,limit=1]` 对它无效（服务端没有实体）。"
        out += "§7清理：§f/mucreate shaderspin stop"
        return out
    }

    /**
     * 测试物品：原版纸 + 显式 `minecraft:item_model` 组件。
     *
     * 刻意**不**经过 CraftEngine 的物品配置：这样测试资源与生产 CE 资源完全隔离，
     * 客户端只需认得资源包里那份纯原版 item model 定义。
     */
    private fun probeItem(): ItemStack? = runCatching {
        val stack = ItemStack(Material.PAPER)
        stack.amount = 1
        val meta = stack.itemMeta ?: return@runCatching null
        meta.itemModel = NamespacedKey("create", ShaderSpinShader.ITEM_MODEL)
        stack.itemMeta = meta
        stack
    }.getOrNull()

    /** 清掉本会话建的全部测试齿轮（每人至多一个）。 */
    fun stop(): Int {
        var n = 0
        val snapshot = synchronized(probes) { probes.values.toList() }
        for (display in snapshot) {
            if (display.isValid) n++
            runCatching { display.remove() }
        }
        probes.clear()
        baseline = null
        return n
    }

    /**
     * 玩家退出时回收他自己的测试齿轮。
     *
     * 虚拟实体是按玩家下发的，玩家走了那份 fake entity 就没有意义；不回收的话
     * 反复上下线会把本会话的 map 越撑越大（实体本身也已不可见，属于纯泄漏）。
     */
    fun onQuit(player: Player): Int {
        val display = probes.remove(player.uniqueId) ?: return 0
        val n = if (display.isValid) 1 else 0
        runCatching { display.remove() }
        return n
    }

    /**
     * 状态：把"服务端到底发了多少包"摆出来 —— 但**必须按它真实的口径读**。
     *
     * ## 这些数字证明什么、不证明什么
     *
     * [VirtualDiagnostics] 是**全局**计数器：整个插件的虚拟实体（生产齿轮、HUD、悬停面板、
     * 别人的测试件）都算在里面。因此：
     * - 增量**非 0 不能**归罪于本测试件 —— 其它组件发包同样会让它涨；
     * - 增量**为 0 也**不能证明"这一个齿轮在画面上真的转了"（客户端渲染没有任何回执）。
     *
     * 它只是**背景指标**：在服务器空闲、只有这个测试件的情况下，两次 info 之间增量为 0，
     * 才与"自转不占服务端发包"这一主张相容。真正的画面证据只能人眼实机确认。
     *
     * 本测试件**局部**能证明的事只有一条，且已由离线测试钉死：本类不注册任何周期性调度
     * （见 `ShaderSpinTest.测试件不得注册任何周期性调度`）—— 没有 ticker，就没有"每 tick 发包"。
     */
    fun status(): List<String> {
        val now = VirtualDiagnostics.snapshot()
        val base = baseline
        val out = ArrayList<String>(9)
        out += "§7[spin] 存活测试齿轮 §f${probes.values.count { it.isValid }}§7（每位玩家至多 1 个）"
        out += "§7[spin] 虚拟实体：§f${VirtualEntityHub.statusLine()}"
        out += "§e[spin] 注意：下面的计数是**全插件**口径（其它虚拟实体/HUD 也会计入），不是本齿轮专属"
        if (base == null) {
            baseline = now
            out += "§e[spin] 已取计数基线。等几秒后再执行一次 §f/mucreate shaderspin info§e："
            out += "§e[spin] 在服务器空闲（没有其它虚拟实体在发包）时，两次之间的元数据/传送增量应为 0"
            return out
        }
        fun delta(kind: VirtualDiagnostics.PacketKind): Long = now.buildsOf(kind) - base.buildsOf(kind)
        val meta = delta(VirtualDiagnostics.PacketKind.METADATA)
        val teleport = delta(VirtualDiagnostics.PacketKind.TELEPORT)
        out += "§7[spin] 距上次 info 的建包增量：§fspawn=${delta(VirtualDiagnostics.PacketKind.SPAWN)}" +
            " 元数据=$meta 传送=$teleport 销毁=${delta(VirtualDiagnostics.PacketKind.DESTROY)}"
        out += "§7[spin] 发送增量 §f${now[VirtualDiagnostics.Counter.SEND] - base[VirtualDiagnostics.Counter.SEND]}" +
            "§7 扇出增量 §f${now.fanoutTotal - base.fanoutTotal}"
        out += if (meta == 0L && teleport == 0L) {
            "§a[spin] 本区间元数据/传送增量为 0：与「自转不占服务端发包」相容" +
                "（§7但这是全局口径，不能单独证明这个齿轮在转§a）"
        } else {
            "§e[spin] 本区间仍有元数据/传送发包：§7可能来自其它虚拟实体，也可能来自本测试件 —— " +
                "请在服务器空闲时重测；§e本测试件本身不含 ticker（已由离线测试钉死）"
        }
        out += "§7[spin] 画面是否真的在转，只能人眼确认（客户端渲染没有回执）"
        out += "§7[spin] 全部计数：§f${VirtualDiagnostics.line()}"
        // 本区间已报过，下一次 info 重新起算
        baseline = now
        return out
    }

    /** 显式改转速：只改磁盘上的着色器常量块，并提示重发资源包。 */
    fun setRpm(rpm: Double): List<String> {
        val plugin = MuCreatePlugin.plugin
        val written = ShaderSpinShader.apply(plugin.dataFolder.parentFile, rpm, plugin.logger)
        val turns = ShaderSpinShader.turnsPerDay(rpm)
        val out = ArrayList<String>(4)
        if (written) {
            out += "§a已把测试齿轮转速写成 §f$rpm RPM§a（一天 §f${ShaderSpinShader.floatText(turns)} 圈）"
            out += "§e执行 §f/ce reload all§e 重新下发资源包后，客户端才会用新转速"
        } else {
            out += "§7常量块内容已经是 §f$rpm RPM§7（一天 §f${ShaderSpinShader.floatText(turns)} 圈§7），无需重写"
        }
        if (turns % 1.0 != 0.0) {
            out += "§c注意：该转速一天 §f${ShaderSpinShader.floatText(turns)}§c 圈不是整数，" +
                "GameTime 每 24000 tick 回绕时相位会跳一次（要无缝请用 §f" +
                "${ShaderSpinShader.floatText(Math.round(turns) / ShaderSpinShader.TURNS_PER_DAY_PER_RPM)}§c RPM 这类一天整数圈的转速）"
        }
        out += "§7数学：角度 = 2π × (rpm × 20) × GameTime，GameTime 1.0 = 24000 tick = 1200 秒"
        return out
    }
}
