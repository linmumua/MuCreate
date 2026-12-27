package com.linmumua.mucreate.command

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.MuCreateSettings
import com.linmumua.mucreate.listener.RegionDispatcher
import com.linmumua.mucreate.model.AnimationAnchor
import com.linmumua.mucreate.model.RotationDrive
import org.bukkit.entity.Player
import taboolib.common.platform.ProxyPlayer
import taboolib.common.platform.ProxyCommandSender
import taboolib.common.platform.command.CommandBody
import taboolib.common.platform.command.CommandHeader
import taboolib.common.platform.command.mainCommand
import taboolib.common.platform.command.subCommand
import taboolib.common.platform.command.suggest
import taboolib.expansion.createHelper

/**
 * 仅供第 1 阶段验证：起锚点、停锚点、改转速、看清单。
 *
 * 一律在玩家当前坐标生效，避免「模型不知道跑哪去了」。
 * TabooLib 会扫描 `@CommandHeader` 注解自动注册，无需手动 register。
 *
 * @author linmumua
 */
@CommandHeader(name = "mucreate", aliases = ["muc"], permission = "mucreate.use")
object TestCommand {

    private const val DEFAULT_MODEL = "create_cogwheel"
    private const val DEFAULT_CLIP = "spin"

    /** 当前使用的模型与 clip，由 /mucreate model|clip 改写。 */
    private var currentModel: String = DEFAULT_MODEL
    private var currentClip: String = DEFAULT_CLIP

    private fun log(msg: String) = MuCreatePlugin.plugin.logger.info("[cmd] $msg")

    /**
     * 取发送者对应的 Bukkit 玩家；控制台返回 null。
     *
     * 用 `castSafely` 而不是 `as?`：TabooLib 的命令发送者是平台代理对象，
     * `as? Player` 对游戏内玩家也可能失败（实测：截图里误报「需要在游戏内执行」）。
     * 外层再包一层 runCatching，防止某些平台实现对控制台抛 ClassCastException。
     */
    private fun playerOrNull(sender: ProxyCommandSender): Player? =
        runCatching { sender.castSafely<Player>() }.getOrNull()

    @CommandBody(permission = "mucreate.use")
    val main = mainCommand {
        createHelper()
    }

    /** /mucreate at <x> <y> <z> [模型ID] [clip] —— 控制台/玩家都可用，按绝对坐标起锚点。 */
    @CommandBody(permission = "mucreate.use")
    val at = subCommand {
        dynamic("x") {
            dynamic("y") {
                dynamic("z") {
                    // 只保留这一条执行路径：坐标必填，模型/clip 用 `here` 命令切换，
                    // 避免 5 层 dynamic 嵌套（实测在 Folia 上可能匹配不到执行块且不报错）。
                    execute<ProxyCommandSender> { sender, ctx3, _ ->
                        placeAt(sender, ctx3["x"], ctx3["y"], ctx3["z"], DEFAULT_MODEL, DEFAULT_CLIP)
                    }
                }
            }
        }
    }

    /** /mucreate model <模型ID> [clip] —— 指定模型/动画后再用 at 起锚点。 */
    @CommandBody(permission = "mucreate.use")
    val model = subCommand {
        dynamic("modelId") {
            execute<ProxyCommandSender> { sender, _, argument ->
                currentModel = argument
                sender.sendMessage("§a模型已设为 §f$argument§a，clip 仍为 §f$currentClip")
            }
        }
    }

    /** /mucreate clip <clip 名> */
    @CommandBody(permission = "mucreate.use")
    val clip = subCommand {
        dynamic("clipName") {
            execute<ProxyCommandSender> { sender, _, argument ->
                currentClip = argument
                sender.sendMessage("§aclip 已设为 §f$argument")
            }
        }
    }

    /** /mucreate here —— 在玩家脚下起锚点（省去手动填坐标）。 */
    @CommandBody(permission = "mucreate.use")
    val here = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val player = playerOrNull(sender)
            if (player == null) {
                sender.sendMessage("§c该命令需要在游戏内执行；控制台请用 /mucreate at <x> <y> <z>")
                log("here：无法解析为玩家（type=${sender.javaClass.simpleName}）")
            } else {
                val loc = player.location
                placeAt(
                    sender, loc.blockX.toString(), (loc.blockY + 1).toString(),
                    loc.blockZ.toString(), currentModel, currentClip,
                )
            }
        }
    }

    /**
     * /mucreate virtualtest —— 虚拟展示实体（发包实体）的单点验证入口。
     *
     * 在玩家朝向前方 2 格、眼睛高度处发一个**静态** item_display，
     * 内容物优先用 `create:cogwheel`（CE 模型物品），拿不到就退回 `minecraft:stone`。
     * 期望现象：该位置出现一个**不会随时间变化、也砍不掉**的物品。
     *
     * 成功判据：`/execute as @s run data get entity @s` 看不到它（服务端没有实体），
     * 但客户端看得见 —— 这正是"发包实体"的定义。
     */
    @CommandBody(permission = "mucreate.use")
    val virtualtest = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val player = playerOrNull(sender)
            if (player == null) {
                sender.sendMessage("§c该命令需要在游戏内执行")
                return@execute
            }
            runVirtualTest(sender, player)
        }
        dynamic("action") {
            execute<ProxyCommandSender> { sender, _, action ->
                val player = playerOrNull(sender)
                when (action.lowercase()) {
                    "off", "stop", "clear" -> {
                        val count = com.linmumua.mucreate.virtual.VirtualDisplaySetup.clearAll()
                        sender.sendMessage("§a已销毁 $count 个虚拟展示实体")
                    }
                    "info" -> com.linmumua.mucreate.virtual.VirtualDisplaySetup.status().let {
                        sender.sendMessage(it)
                    }
                    else -> {
                        if (player == null) {
                            sender.sendMessage("§c该命令需要在游戏内执行")
                        } else {
                            runVirtualTest(sender, player)
                        }
                    }
                }
            }
        }
    }

    private fun runVirtualTest(sender: ProxyCommandSender, player: Player) {
        val virtual = com.linmumua.mucreate.virtual.VirtualEntityHub
        val result = com.linmumua.mucreate.virtual.VirtualDisplaySetup.spawnProbe(player)
        for (line in result) sender.sendMessage(line)
        // 降级时把"到底哪一层坏了"直接贴出来：构造器签名、最后一步失败原因、实际通道。
        // 这些信息只有在不可用时才有价值，可用时只会在状态行里出现一行。
        if (!virtual.isAvailable()) {
            for (line in virtual.diagnostics()) sender.sendMessage(line)
        }
    }

    private fun placeAt(
        sender: ProxyCommandSender,
        xs: String,
        ys: String,
        zs: String,
        modelId: String,
        clip: String,
    ) {
        val x = xs.toIntOrNull()
        val y = ys.toIntOrNull()
        val z = zs.toIntOrNull()
        if (x == null || y == null || z == null) {
            sender.sendMessage("§c坐标必须是整数（不要用 ~ 或占位符）")
            log("坐标非法: x=$xs y=$ys z=$zs")
            return
        }
        // 优先用玩家所在世界；控制台（非玩家）回退到 world / 第一个世界
        val world = playerOrNull(sender)?.world
            ?: com.linmumua.mucreate.MuCreatePlugin.plugin.server.worlds
                .firstOrNull { it.name == "world" }
            ?: com.linmumua.mucreate.MuCreatePlugin.plugin.server.worlds.firstOrNull()
        if (world == null) {
            sender.sendMessage("§c没有可用世界")
            log("没有可用世界")
            return
        }
        val anchor = AnimationAnchor(
            world = world.name, x = x, y = y, z = z, modelId = modelId, clip = clip,
        )
        log("收到 at $x $y $z（model=$modelId, clip=$clip, world=${world.name}）")
        val ok = com.linmumua.mucreate.MuCreatePlugin.registry.add(anchor)
        if (ok) {
            sender.sendMessage(
                "§a已建立锚点：§f${anchor.label}§a，tracker 总数 §f" +
                    "${com.linmumua.mucreate.MuCreatePlugin.registry.size()}"
            )
        } else {
            // 失败原因只有两种：模型名不对，或世界拿不到。绝不笼统地说「模型不存在」。
            sender.sendMessage("§c建立失败：世界不可用（看控制台）")
            log("at 建立失败: ${anchor.label}")
        }
    }

    /** /mucreate test [模型ID] [clip] —— 在玩家脚下起一个锚点。 */
    @CommandBody(permission = "mucreate.use")
    val test = subCommand {
        dynamic("model") {
            suggest { listOf(DEFAULT_MODEL) }
            execute<ProxyCommandSender> { sender, _, argument ->
                place(sender, argument, DEFAULT_CLIP)
            }
        }
        dynamic("clip") {
            suggest { listOf(DEFAULT_CLIP) }
            execute<ProxyCommandSender> { sender, _, argument ->
                place(sender, DEFAULT_MODEL, argument)
            }
        }
    }

    private fun place(sender: ProxyCommandSender, modelId: String, clip: String) {
        val player = playerOrNull(sender)
        if (player == null) {
            sender.sendMessage("§c该命令需要在游戏内执行（需要坐标），控制台请用 /mucreate at <x> <y> <z>")
            log("test：无法解析为玩家（type=${sender.javaClass.simpleName}）")
            return
        }
        val loc = player.location
        val anchor = AnimationAnchor(
            world = loc.world.name,
            x = loc.blockX,
            y = loc.blockY,
            z = loc.blockZ,
            modelId = modelId,
            clip = clip,
        )
        val ok = MuCreatePlugin.registry.add(anchor)
        if (ok) {
            sender.sendMessage(
                "§a已建立锚点：§f${anchor.label}§a，tracker 总数 §f${MuCreatePlugin.registry.size()}"
            )
        } else {
            sender.sendMessage("§c建立失败：世界不可用（看控制台）")
        }
    }

    /** /mucreate stop —— 清空全部锚点。 */
    @CommandBody(permission = "mucreate.use")
    val stop = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val all = MuCreatePlugin.registry.snapshot()
            all.forEach { MuCreatePlugin.registry.remove(it) }
            log("stop：移除 ${all.size} 个锚点")
            sender.sendMessage("§a已移除 §f${all.size}§a 个锚点")
        }
    }

    /** /mucreate list —— 看当前锚点。 */
    @CommandBody(permission = "mucreate.use")
    val list = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val all = MuCreatePlugin.registry.snapshot()
            log("list：锚点 ${all.size} 个，活动 tracker ${MuCreatePlugin.registry.size()} 个")
            if (all.isEmpty()) {
                sender.sendMessage("§7当前没有锚点")
            } else {
                sender.sendMessage(
                    "§e共 §f${all.size}§e 个锚点，活动 tracker §f${MuCreatePlugin.registry.size()}§e："
                )
                all.forEach { sender.sendMessage(" §7- §f${it.label}") }
            }
        }
    }

    /** /mucreate rate <倍率> —— 改锚点初值倍率。 */
    @CommandBody(permission = "mucreate.use")
    val rate = subCommand {
        dynamic("speed") {
            execute<ProxyCommandSender> { sender, _, argument ->
                val sp = argument.toDoubleOrNull()
                if (sp == null || sp <= 0) {
                    log("rate 非法参数: $argument")
                    sender.sendMessage("§c倍率需为正数，例如 /mucreate rate 2")
                } else {
                    val all = MuCreatePlugin.registry.snapshot()
                    all.forEach {
                        MuCreatePlugin.registry.remove(it)
                        MuCreatePlugin.registry.add(it.copy(rate = sp))
                    }
                    log("rate：${all.size} 个锚点倍率设为 $sp")
                    sender.sendMessage("§a已把 §f${all.size}§a 个锚点倍率设为 §f$sp")
                }
            }
        }
    }

    /** /mucreate diag —— 诊断：列出锚点与求解结果。 */
    @CommandBody(permission = "mucreate.use")
    /**
     * /mucreate sailmigrate —— 执行旧帆迁移（按**持久归属清单**逐格，分批派发到区域线程）。
     *
     * 只有清单里的条目会被迁移；没有清单时什么都不做并明确说明原因。
     * 每格失败都保留原物（[com.linmumua.mucreate.sail.SailMigration.apply] 内部事务性）。
     */
    val sailmigrate = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val plugin = MuCreatePlugin.plugin
            val claims = com.linmumua.mucreate.resource.SailClaims
                .load(plugin, plugin.logger)
            if (claims == 0) {
                sender.sendMessage(
                    "§c没有旧帆归属清单：不做任何迁移。请提供 ${com.linmumua.mucreate.resource.SailClaims.FILE_NAME}" +
                        "（世界+坐标+旧家具 id+根 UUID），兼容定义必须保留",
                )
                return@execute
            }
            val report = com.linmumua.mucreate.resource.SailMigrationGate.reconcile(
                worldLoaded = { name -> plugin.server.getWorld(name) != null },
            )
            sender.sendMessage(
                "§b开始迁移：清单 ${report.claims}，已完成 ${report.completed}，待执行 ${report.runnable}",
            )
            com.linmumua.mucreate.resource.SailMigrationRunner.run(plugin, plugin.logger) { run ->
                log("sailmigrate：${run.summary()}")
                sender.sendMessage("§a${run.summary()}")
                run.failures.take(10).forEach { sender.sendMessage("§c$it") }
                if (run.failures.size > 10) {
                    sender.sendMessage("§c其余 ${run.failures.size - 10} 条见控制台")
                }
            }
        }
    }

    /**
     * /mucreate carriermigrate —— 迁移保留家具（6 家族：座椅/工具箱/邮箱/桌布/窗/栅栏）旧存量。
     *
     * 只吃可信持久归属（托管记录 ∪ 管理员清单）；没有清单就什么都不做并说明原因。
     * 与帆**分开记账**：`CarrierMigrationProgress` 独立进度文件。
     */
    val carriermigrate = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val plugin = MuCreatePlugin.plugin
            val claims = com.linmumua.mucreate.resource.CarrierClaims.load(plugin, plugin.logger)
            com.linmumua.mucreate.resource.CarrierMigrationProgress.load(plugin, plugin.logger)
            if (claims == 0) {
                sender.sendMessage(
                    "§c没有保留家具的可信归属：不做任何迁移。请提供 " +
                        "${com.linmumua.mucreate.resource.CarrierClaims.FILE_NAME}" +
                        "（世界+坐标+旧家具 id+根 UUID），兼容层必须保留",
                )
                return@execute
            }
            val report = com.linmumua.mucreate.resource.CarrierMigrationProgress.reconcile(
                worldLoaded = { name -> plugin.server.getWorld(name) != null },
            )
            for (line in com.linmumua.mucreate.resource.CarrierMigrationProgress.statusLines(report)) log("carriermigrate：$line")
            sender.sendMessage(
                "§b开始保留家具迁移：清单 ${report.claims}，已完成 ${report.completed}，世界未加载 ${report.pendingUnloaded}",
            )
            com.linmumua.mucreate.resource.CarrierMigrationRunner.run(plugin, plugin.logger) { run ->
                log("carriermigrate：${run.summary()}")
                sender.sendMessage("§a${run.summary()}")
                run.failures.take(10).forEach { sender.sendMessage("§c$it") }
                if (run.failures.size > 10) sender.sendMessage("§c其余 ${run.failures.size - 10} 条见控制台")
            }
        }
    }

    val diag = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            val lines = MuCreatePlugin.registry.diagnose()
            log("diag：${lines.size} 个锚点")
            lines.forEach {
                log("diag: $it")
                sender.sendMessage("§7$it")
            }
            if (lines.isEmpty()) {
                sender.sendMessage("§7没有锚点，先用 /mucreate here 建一个")
            }
        }
    }

    /**
     * /mucreate rotation —— 打印当前生效的转动参数，并做一次 20 tick 的时间轴抖动自检。
     *
     * 为什么要这个命令：转动"卡"至少有三种完全不同的成因（clip 倍率不对 / 服务器真的在掉 tick /
     * 模型缺 clip），光看画面分不出来，改 config.yml 就只能靠猜。这里把两件事一次说清：
     * 1. 每个参数当前生效的值，以及它是配置文件里写的还是退回的默认值
     *    （来源由 [MuCreateSettings.rotationKeysFromFile] 标记，键名写错会立刻暴露）；
     * 2. 连续 20 tick 采样插件时间轴 —— 正常应当每 tick 恰好 +1.000；出现 2.000 说明服务器
     *    真的掉了一个 tick，转动会跟着顿一下，这不是配置问题。
     *
     * 输出同时写日志（[cmd] 前缀），便于用户原样贴回来。
     */
    @CommandBody(permission = "mucreate.use")
    val rotation = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            printRotationSettings(sender)
            val player = playerOrNull(sender)
            if (player == null) {
                sender.sendMessage("§7抖动自检需要在游戏内执行（要有一个区域线程来跑采样）")
                return@execute
            }
            sampleTickTimeline(sender, player)
        }
    }

    /**
     * `/mucreate rotation` 的参数清单，逐行输出并镜像到日志。
     *
     * `rotation-mode` 仅记录/展示（渲染统一走展示实体层）；`pause-idle` 是 `rotation:` 段的键，
     * 曲柄两项与最高转速在顶层。旧的三个 modifier 采样参数（每 tick 转角 / 前视量 / 时间轴量化）
     * 已固定为常量，不再打印（打印默认值等于暗示它们还能调）。
     */
    private fun printRotationSettings(sender: ProxyCommandSender) {
        fun src(key: String) = if (key in MuCreateSettings.rotationKeysFromFile) "§a配置文件" else "§e默认值"
        val mode = MuCreateSettings.rotationMode
        val modeSource = if (MuCreateSettings.rotationModeFromFile) "§a配置文件" else "§e默认值"
        val lines = buildList {
            add("转动参数（改 config.yml 后执行 /mucreate config reload 生效）")
            add("rotation-mode = ${mode.id}  来源 $modeSource")
            if (mode == MuCreateSettings.RotationMode.MODIFIER) {
                add("转动渲染 = modifier：全局时钟 × 转速 + 坐标奇偶静态相位（展示实体层驱动）")
                add("rotation.degrees-per-tick-at-1x = ${RotationDrive.DEGREES_PER_TICK_AT_1X}（固定，30 RPM × 50ms）")
                add("rotation.look-ahead-ticks = 1.0（固定）")
            } else {
                add("转动渲染 = clip（旧版回退，实际渲染同样走展示实体层）")
            }
            add("max-rotation-speed = ${MuCreateSettings.maxRotationSpeed}  超过它的传动件会被拆掉")
            add(
                "crank-hold-seconds = ${MuCreateSettings.crankHoldMillis / 1000.0}" +
                    "  # 摇动后满速保持时长（内存 ${MuCreateSettings.crankHoldMillis} ms）",
            )
            add(
                "crank-decel-seconds = ${MuCreateSettings.crankDecelMillis / 1000.0}" +
                    "  # 保持段之后减速到 0 的时长（内存 ${MuCreateSettings.crankDecelMillis} ms）",
            )
            add(
                "rotation.pause-idle = ${MuCreateSettings.pauseIdle}" +
                    "  来源 ${src(MuCreateSettings.KEY_PAUSE_IDLE)}" +
                    "  false = 静止件每 tick 仍发包",
            )
        }
        sender.sendMessage("§7[rotation] §f当前生效：")
        lines.forEach {
            sender.sendMessage("§7  $it")
            log("rotation: $it")
        }
    }

    /**
     * 连续 [TICK_SAMPLES] tick 采一次 [RotationDrive.nowTicks]，统计每 tick 的增量。
     *
     * 为什么要自调度而不是循环 sleep：Folia 上阻塞区域线程会连带卡住整块区域的实体与方块，
     * 而这条命令本身要跑满 20 tick；`runLater` 每 tick 回来一次，采样点落在真实 tick 边界上，
     * 量到的正是"驱动逻辑看到的时间轴"。
     */
    private fun sampleTickTimeline(sender: ProxyCommandSender, player: Player) {
        val plugin = MuCreatePlugin.plugin
        val samples = ArrayList<Double>(TICK_SAMPLES + 1)
        sender.sendMessage("§7[rotation] §f采样 $TICK_SAMPLES tick 的时间轴……")
        val task = object : Runnable {
            override fun run() {
                samples += RotationDrive.nowTicks()
                if (samples.size <= TICK_SAMPLES) {
                    RegionDispatcher.runLater(plugin, player, 1L, this)
                    return
                }
                reportTimeline(sender, samples)
            }
        }
        // 第一次立刻采（纯读 nanoTime，不碰世界，任何线程都安全），之后每 tick 一次
        task.run()
    }

    /** 统计并打印时间轴增量（[TICK_SAMPLES] 个差值）。 */
    private fun reportTimeline(sender: ProxyCommandSender, samples: List<Double>) {
        val deltas = samples.zipWithNext { a, b -> b - a }
        val min = deltas.min()
        val max = deltas.max()
        val avg = deltas.average()
        val off = deltas.count { kotlin.math.abs(it - 1.0) > 1.0e-6 }
        fun fmt(v: Double) = String.format(java.util.Locale.ROOT, "%.3f", v)
        val line = "时间轴增量（理想 1.000）：min=${fmt(min)} max=${fmt(max)} avg=${fmt(avg)} " +
            "抖动=${fmt(max - min)} 非 1.000 的 tick=$off/${deltas.size}"
        sender.sendMessage("§7[rotation] §f$line")
        log("rotation: $line")
        if (max > LAG_WARN_TICKS) {
            sender.sendMessage(
                "§c  有 tick 一次跳了 ${fmt(max)} → 服务器在那一下掉帧/卡顿了，" +
                    "转动会跟着顿一下。这不是参数问题，先看服务器负载。",
            )
        }
        when {
            off == 0 -> sender.sendMessage("§a  每 tick 都恰好 1.000：时间轴均匀，没有掉 tick。")
            else -> sender.sendMessage(
                "§e  有 $off 个 tick 不等于 1.000（幅度 ${fmt(max - min)}）：这些就是真实的掉 tick，" +
                    "幅度越大越容易看到顿挫。",
            )
        }
    }

    /** 判定"这一 tick 服务器明显掉帧"的阈值（tick 增量）。 */
    private const val LAG_WARN_TICKS = 1.5

    /** 时间轴自检的采样 tick 数。 */
    private const val TICK_SAMPLES = 20

    /**
     * /mucreate spin [转速] —— 直接让准星指向的齿轮按指定转速转起来。
     *
     * 为什么需要它：正常链路由「放置 → 登记锚点 → 传动求解 → 下发倍率」四步组成，
     * 任何一步出问题都表现为「齿轮不转」，很难判断是传动算出了 0 还是渲染链路问题。
     * 这条命令跳过求解，直接把驱动打给该锚点，用来隔离验证渲染链路本身是否通。
     */
    @CommandBody(permission = "mucreate.use")
    val spin = subCommand {
        dynamic("rpm") {
            execute<ProxyCommandSender> { sender, _, argument ->
                val rpm = argument.toDoubleOrNull() ?: 30.0
                val player = playerOrNull(sender)
                if (player == null) {
                    sender.sendMessage("§c该命令需要在游戏内执行（要看向一个齿轮）")
                    return@execute
                }
                val hit = player.rayTraceBlocks(12.0)
                val block = hit?.hitBlock
                if (block == null) {
                    sender.sendMessage("§c准星没有指向方块（12 格内）")
                    return@execute
                }
                log("spin：看向 ${block.x},${block.y},${block.z}，目标 $rpm RPM")
                val ok = MuCreatePlugin.registry.spinAt(
                    block.world.name, block.x, block.y, block.z, rpm,
                )
                if (ok) {
                    sender.sendMessage("§a已把该位置齿轮设为 §f${rpm} RPM§a（绕过传动网，仅测试渲染）")
                } else {
                    sender.sendMessage(
                        "§c这个位置没有锚点。先用准星看向齿轮右键放置，或 /mucreate here 手动建锚点"
                    )
                }
            }
        }
    }

    /**
     * /mucreate shaderspin [spawn|stop|info|rpm <转速>] —— 客户端着色器自转的独立测试入口。
     *
     * 为什么单独一条命令、且不复用 `/mucreate spin`：`spin` 走的是生产传动链（会建 ticker 发包），
     * 而这里要证的是**反过来的事**——转起来之后服务端一个包都不用发。两者混在一起就没法判读。
     *
     * 本命令**只动测试资源**：模型 `create:block/mucreate_shaderspin_probe`（生产齿轮几何副本）、
     * item model `create:mucreate_shaderspin_probe`、以及 `item.vsh` 的常量块（转速）。
     * 生产齿轮、旋转链、hover/text.vsh 一律不碰。
     */
    @CommandBody(permission = "mucreate.use")
    val shaderspin = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            spawnShaderSpin(sender)
        }
        dynamic("action") {
            execute<ProxyCommandSender> { sender, _, action ->
                when (action.lowercase()) {
                    "stop", "off", "clear" -> {
                        val n = com.linmumua.mucreate.shaderspin.ShaderSpinProbe.stop()
                        log("shaderspin stop：清理 $n 个测试齿轮")
                        sender.sendMessage("§a已清理 §f$n§a 个测试齿轮（生产齿轮不受影响）")
                    }
                    "info", "status" -> com.linmumua.mucreate.shaderspin.ShaderSpinProbe.status()
                        .forEach { sender.sendMessage(it) }
                    // 实验着色器是全服核心着色器，必须显式安装/回退，默认不随资源包释放
                    "install", "enable" -> {
                        log("shaderspin install")
                        com.linmumua.mucreate.shaderspin.ShaderSpinInstall.install(
                            com.linmumua.mucreate.MuCreatePlugin.plugin,
                            com.linmumua.mucreate.MuCreatePlugin.plugin.logger,
                        ).forEach { sender.sendMessage(it) }
                    }
                    "uninstall", "disable", "restore" -> {
                        log("shaderspin uninstall")
                        com.linmumua.mucreate.shaderspin.ShaderSpinInstall.uninstall(
                            com.linmumua.mucreate.MuCreatePlugin.plugin,
                            com.linmumua.mucreate.MuCreatePlugin.plugin.logger,
                        ).forEach { sender.sendMessage(it) }
                    }
                    "rpm" -> sender.sendMessage("§c用法：/mucreate shaderspin rpm <转速>，例如 /mucreate shaderspin rpm 16")
                    else -> spawnShaderSpin(sender)
                }
            }
            dynamic("value") {
                execute<ProxyCommandSender> { sender, ctx, value ->
                    // 嵌套 dynamic 时第三个参数是**最深层**（value）的值，第一层要从 ctx 取
                    val action = ctx["action"]
                    if (action.lowercase() != "rpm") {
                        sender.sendMessage("§c未知参数：§f$action§c，可用 spawn / stop / info / rpm")
                        return@execute
                    }
                    val rpm = value.toDoubleOrNull()
                    if (rpm == null || rpm <= 0.0 || rpm > 1200.0) {
                        sender.sendMessage("§c转速需为 0～1200 之间的正数，例如 /mucreate shaderspin rpm 16")
                        return@execute
                    }
                    log("shaderspin rpm $rpm")
                    com.linmumua.mucreate.shaderspin.ShaderSpinProbe.setRpm(rpm)
                        .forEach { sender.sendMessage(it) }
                }
            }
        }
    }

    /** 起一个测试齿轮（命令与逻辑分离，便于 `info` 之外的入口复用）。 */
    private fun spawnShaderSpin(sender: ProxyCommandSender) {
        val player = playerOrNull(sender)
        if (player == null) {
            sender.sendMessage("§c该命令需要在游戏内执行（要按玩家朝向定位）")
            return
        }
        val lines = com.linmumua.mucreate.shaderspin.ShaderSpinProbe.spawn(player)
        lines.forEach { sender.sendMessage(it) }
        log("shaderspin spawn：${player.name} ${player.location.blockX},${player.location.blockY},${player.location.blockZ}")
    }

    /** 只迁移八件有可信 Host UUID 凭据的机械，不进入其他旧传动件的迁移路径。 */
    @CommandBody(permission = "mucreate.admin")
    val machinemigrate = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            sender.sendMessage("§7开始核验并迁移已加载区块内的八件机械；缺少身份或姿态证据的实例保持原状……")
            com.linmumua.mucreate.placement.LegacyMigration.runMachines { r ->
                val msg = "八件机械迁移结果：放置 ${r.placed}，补账 ${r.fixed}，拒迁 ${r.blocked}，" +
                    "跳过 ${r.skipped}，未加载 ${r.unloaded}"
                log("machinemigrate：$msg")
                sender.sendMessage("§e$msg")
                if (r.blocked > 0) sender.sendMessage("§e拒迁原因见服务端日志，请勿删除旧家具兼容定义")
                if (r.unloaded > 0) sender.sendMessage("§e加载目标区块后可再次执行 /mucreate machinemigrate")
            }
        }
    }

    /**
     * /mucreate migrate —— 把已加载区块里的旧传动件 CE 家具转成 CE 方块（可重复执行）。
     *
     * 未加载区块里的锚点会被跳过，玩家走过去加载后再执行一次即可。
     */
    @CommandBody(permission = "mucreate.admin")
    val migrate = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            sender.sendMessage("§7开始迁移已加载区块里的传动件……")
            com.linmumua.mucreate.placement.LegacyMigration.run { r ->
                MuCreatePlugin.registry.snapshot().map { it.world }.distinct()
                    .forEach { MuCreatePlugin.registry.recomputeGearNetwork(it) }
                val msg = "迁移完成：放置方块 ${r.placed}，校正锚点 ${r.fixed}，被占用 ${r.blocked}，" +
                    "跳过 ${r.skipped}，未加载 ${r.unloaded}"
                log("migrate：$msg")
                sender.sendMessage("§a$msg")
                if (r.unloaded > 0) sender.sendMessage("§e有 ${r.unloaded} 个锚点所在区块未加载，加载后再执行一次")
            }
        }
    }

    /** /mucreate reload —— 重放 CE 资源 + 重建全部锚点驱动。 */
    @CommandBody(permission = "mucreate.use")
    val reload = subCommand {
        execute<ProxyCommandSender> { sender, _, _ ->
            // 先补齐 CE 资源（缺失才写，绝不覆盖用户改过的配置）
            val ce = com.linmumua.mucreate.resource.CraftEngineResources
                .release(MuCreatePlugin.plugin, MuCreatePlugin.plugin.logger)
            log("reload：CE 资源 ${ce.summary}")
            // 删项迁移勘察：清点「磁盘配置里还有、本版本已不声明」的 id，并合并各领域登记的
            // 权威变更清单。只读，不删服务器文件、不改世界数据。
            runCatching {
                val report = com.linmumua.mucreate.resource.CraftEngineResources
                    .inspectIdChanges(MuCreatePlugin.plugin, MuCreatePlugin.plugin.logger)
                if (!report.isEmpty) {
                    log("reload：删项迁移勘察\n${report.render()}")
                    sender.sendMessage("§eCE 删项迁移勘察：见控制台（含退役 id 与清单冲突）")
                }
            }.onFailure { log("reload：删项迁移勘察失败 ${it.message}") }
            // 旧帆迁移门禁：判据是**持久归属清单的完成覆盖**，不是扫描计数。
            // 没有清单 = 历史未知 → 恒为 COMPAT，兼容定义必须保留。
            runCatching {
                com.linmumua.mucreate.resource.SailClaims.load(MuCreatePlugin.plugin, MuCreatePlugin.plugin.logger)
                val report = com.linmumua.mucreate.resource.SailMigrationGate.reconcile(
                    worldLoaded = { name -> MuCreatePlugin.plugin.server.getWorld(name) != null },
                )
                val phase = com.linmumua.mucreate.resource.SailMigrationGate.phase(report)
                for (line in com.linmumua.mucreate.resource.SailMigrationGate.statusLines(report)) log("reload：$line")
                sender.sendMessage(
                    "§b旧帆迁移：§f阶段 $phase，清单 ${report.claims}，已完成 ${report.completed}，" +
                        "待执行 ${report.runnable}，世界未加载 ${report.pendingUnloaded}",
                )
                if (com.linmumua.mucreate.resource.SailMigrationGate.mustKeepCompatDefinition(report)) {
                    sender.sendMessage("§e兼容定义必须保留，不要移除 legacy_sail_compat.yml")
                    if (report.remaining == 0) {
                        sender.sendMessage(
                            "§e清单已全部完成，但清单未声明完整覆盖（缺少 complete: true）：" +
                                "未列入清单的存量仍需要兼容定义",
                        )
                    }
                } else {
                    sender.sendMessage("§a清单已全部完成且已声明完整覆盖：可以移除旧帆兼容定义")
                }
            }.onFailure { log("reload：旧帆迁移门禁失败 ${it.message}") }
            if (ce.conflicts.isNotEmpty()) {
                sender.sendMessage(
                    "§cCE 资源有 ${ce.conflicts.size} 个文件不能自动升级（已备份 + 候选，" +
                        "见 ${ce.upgradeDir?.path}），需人工核对",
                )
            }

            // 再重建全部锚点驱动（重算整网）
            val n = MuCreatePlugin.registry.respawnAll()
            log("reload：重建锚点驱动 $n 个")

            // 机械臂取放点框按**真实模型 JSON** 缩放。CE 资源刚被重放，模型文件可能新增/变更，
            // 而 ArmTargetBounds 的模型索引与解析结果、以及每玩家的几何缓存都是缓存过的 ——
            // 不刷新就会继续按旧模型画框。
            //
            // 走 ArmPointFeature.reloadBounds()（arm 组持有）：它重装模型来源并给所有在线会话
            // 打 stale 标记，由各玩家自己的区域线程在下次 refresh（≤2 tick）里重算。
            // 刻意**不**用 shutdown()+install()：install() 会对同一 Listener 对象重复
            // registerEvents，Bukkit 不去重 → 事件派发两遍（左键会删两次点）。
            val boundsOk = runCatching { com.linmumua.mucreate.machine.logistics.ArmPointFeature.reloadBounds() }
                .onFailure { log("reload：机械臂模型包围盒重装异常 ${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull()
            when (boundsOk) {
                true -> sender.sendMessage("§a机械臂取放点框：模型包围盒已重装（框在下次刷新时按新模型重算）")
                // false 也包含"取放点功能未启用（plugin 未注入）"这一种：不区分，只如实说不成功
                false -> {
                    log("reload：机械臂模型包围盒重装未成功（取放点功能可能未启用）")
                    sender.sendMessage("§c机械臂取放点框：模型包围盒重装未成功（详见控制台），仍用上一份解析结果")
                }
                null -> sender.sendMessage("§c机械臂取放点框：模型包围盒重装异常（详见控制台），仍用上一份解析结果")
            }

            // 重载 YAML 配方覆盖层（recipes/processing.yml）：此前这条命令完全不碰它，
            // 服主改完配方只能重启服务器才生效。这里加载并回报条数与错误数。
            val recipeError = runCatching {
                com.linmumua.mucreate.machine.recipe.RecipeConfig.load(MuCreatePlugin.plugin)
            }.exceptionOrNull()
            val recipes = com.linmumua.mucreate.machine.recipe.RecipeConfig.tables
            if (recipeError != null) {
                log("reload：配方加载失败 ${recipeError.message}")
                sender.sendMessage("§c配方加载失败：${recipeError.message}（仍使用上一份）")
            } else {
                sender.sendMessage(
                    "§a配方：§f粉碎 ${recipes.crushing.size} / 研磨 ${recipes.milling.size} / " +
                        "压制 ${recipes.pressing.size} / 搅拌 ${recipes.mixing.size}§a，" +
                        "错误 §f${recipes.errors.size}§a 条",
                )
                recipes.errors.forEach { sender.sendMessage("§e  - §7$it") }
                log(
                    "reload：配方加载完成 粉碎 ${recipes.crushing.size}、研磨 ${recipes.milling.size}、" +
                        "压制 ${recipes.pressing.size}、搅拌 ${recipes.mixing.size}，错误 ${recipes.errors.size}",
                )
            }

            sender.sendMessage("§aCE 资源：§f释放 ${ce.released} / 跳过 ${ce.skipped} / 失败 ${ce.failed}")
            sender.sendMessage("§a已重建 §f$n§a 个锚点驱动")
            if (ce.released > 0) {
                sender.sendMessage("§e有 ${ce.released} 个新文件落盘，执行 §f/ce reload all§e 才会生效")
            }
            // 这条命令**不读** config.yml（它管的是资源与驱动）。参数改了要用下面那条。
            sender.sendMessage("§7只改想让 config.yml 生效？用 §f/mucreate config reload")
        }
    }

    /**
     * /mucreate config reload —— 重新读取 `config.yml`，并让新参数在**不重启服务器**的情况下生效。
     *
     * 为什么必须有一条独立命令：本插件原先只在 `onEnable` 里读一次配置，`/mucreate reload`
     * 只重放 CE 资源 + 重建 tracker，完全不碰 `config.yml`。而 `rotation:` 段那四个参数
     * 恰恰是"来回试几轮才定得下来"的观感旋钮 —— 每改一次都要重启服务器，等于没法调。
     *
     * 输出只发给执行者（[ProxyCommandSender.sendMessage]），**不广播**：
     * 这是管理操作，只有执行的人需要看到旧值 → 新值的对比。
     *
     * 权限沿用管理类命令的 `mucreate.admin`（与 [migrate] 同口径）：读配置会当场改变全服
     * 传动件的转速与暂停态，不属于普通玩家的 `mucreate.use`。
     */
    @CommandBody(permission = "mucreate.admin")
    val config = subCommand {
        /** `/mucreate config reload` —— 子命令的第二段写成 literal，避免与将来的 `config <键> <值>` 抢匹配。 */
        literal("reload") {
            execute<ProxyCommandSender> { sender, _, _ ->
                reloadConfig(sender)
            }
        }
    }

    /**
     * 热重载的实现：读配置 → 报告差异 → 把变化重新应用到正在运行的传动件上。
     *
     * 失败（文件读不出来 / YAML 语法错）时 `MuCreateSettings` 一个字段都不改，
     * 这里只把原因和"仍在使用什么"发回给执行者，避免他以为改生效了。
     */
    private fun reloadConfig(sender: ProxyCommandSender) {
        // 玩家可见文案（数据目录 messages 下的 YAML 章节文件）与 config.yml 是两套文件、彼此独立：
        // 放在最前面，即使 config.yml 写坏了，改过的文案也照样能读进来。
        // 只在**这一处**调用（`/mucreate reload` 管的是 CE 资源与锚点，不重复触发）。
        reloadMessages(sender)
        val outcome = MuCreateSettings.reload(MuCreatePlugin.plugin)
        if (!outcome.ok) {
            sender.sendMessage("§c${outcome.error}")
            // 报出仍在用的那一份，否则服主不知道该去看哪个速度
            sender.sendMessage("§7当前生效：${MuCreateSettings.summary().removePrefix("[config] ")}")
            log("config reload 失败：${outcome.error}")
            return
        }
        if (outcome.changes.isEmpty()) {
            sender.sendMessage("§a已重新读取 config.yml：§7没有任何参数变化")
        } else {
            sender.sendMessage("§a已重新读取 config.yml，共 §f${outcome.changes.size}§a 项变化：")
            // 旧值 → 新值，键名用配置文件里的原文，服主能直接对着文件改
            outcome.changes.forEach { sender.sendMessage("§7  $it") }
        }
        // 单个键非法（越界 / 非数字）不算失败：那一项回落默认值，这里把告警带给执行者
        outcome.warnings.forEach { sender.sendMessage("§e该键写错了，本次按默认值运行：§7$it") }

        // hover.shader.* 写进 CE 的 text.vsh 常量块；客户端需重下资源包才生效
        MuCreatePlugin.refreshHudShader()
        val applied = MuCreatePlugin.reapplyRotationSettings(outcome.before, outcome.after)
        sender.sendMessage("§7$applied")
        log("config reload 成功：${outcome.changes.size} 项变化，告警 ${outcome.warnings.size} 条；$applied")
    }

    /**
     * 重载数据目录 messages 下的玩家可见文案（YAML 章节文件）并把结果回给执行者。
     *
     * 与 [MuCreateSettings.reload] 同口径，**不吞异常也不伪成功**：
     * - 抛异常 → 写日志 + 明确告诉执行者"仍在使用上一份文案"（不是"已重载"）；
     * - 单份文件解析失败不算整体失败（那一份回落内置值），按告警逐条列出并进日志。
     *
     * 语义上与 `/mucreate reload` 分开：那条命令重放 CE 资源、重建锚点驱动，不碰文案，
     * 所以这里只在 `config reload` 一处调用，避免两条命令各触发一次。
     */
    private fun reloadMessages(sender: ProxyCommandSender) {
        val stats = runCatching { MuCreatePlugin.reloadMessages() }
            .onFailure { log("config reload：消息层重载异常 ${it.javaClass.simpleName}: ${it.message}") }
            .getOrNull()
        if (stats == null) {
            sender.sendMessage("§c消息层重载失败（详见控制台），仍在使用上一份文案")
            return
        }
        sender.sendMessage("§a消息层：§f${stats.summary()}")
        stats.problems.forEach { sender.sendMessage("§e  - §7$it") }
        log("config reload：${stats.summary()}")
        stats.problems.forEach { log("config reload：消息层问题 $it") }
    }

    /**
     * /mucreate debug held —— 打印主手物品的识别结果与准星命中（排查"没有预览 / 放了不转"用）。
     *
     * 同时写进日志（[cmd] 前缀），用户实测时把这一行发回来就能判断卡在哪一步。
     */
    @CommandBody(permission = "mucreate.use")
    val debug = subCommand {
        literal("held") {
            execute<ProxyCommandSender> { sender, _, _ ->
                val player = playerOrNull(sender) ?: run {
                    sender.sendMessage("§c需要在游戏内执行")
                    return@execute
                }
                val item = player.inventory.itemInMainHand
                val apiKey = runCatching {
                    net.momirealms.craftengine.bukkit.api.CraftEngineItems.getCustomItemId(item)?.toString()
                }.getOrElse { "异常 ${it.javaClass.simpleName}" }
                val ceId = com.linmumua.mucreate.gear.CeItemId.of(item)
                val isFurniture = ceId != null && runCatching {
                    net.momirealms.craftengine.bukkit.api.CraftEngineFurniture.byId(
                        net.momirealms.craftengine.core.util.Key.of("create", ceId),
                    ) != null
                }.getOrDefault(false)
                val type = ceId?.let { com.linmumua.mucreate.gear.GearType.byId(it) }
                val aim = com.linmumua.mucreate.placement.AimTrace.aim(player, 8.0) { x, y, z ->
                    MuCreatePlugin.isFurnitureCell(player.world.name, x, y, z)
                }
                val aimText = aim?.let {
                    "${if (it.furniture) "家具格" else "方块 ${it.block?.type}"} ${it.x},${it.y},${it.z} 面 ${it.face} hitY=${"%.3f".format(it.hitY)}" +
                        (if (it.furniture) " 登记=${MuCreatePlugin.loreProvider.idAt(player.world.name, it.x, it.y, it.z)}" else "")
                } ?: "无"
                val lines = listOf(
                    "物品 ${item.type} x${item.amount}",
                    "CE API id=$apiKey",
                    "识别 ceId=${ceId ?: "null"} 家具=$isFurniture 传动件=${type ?: "否"}",
                    "准星 $aimText",
                    "预览中=${com.linmumua.mucreate.preview.PlacementPreview.hasPreview(player.uniqueId)}",
                )
                lines.forEach { sender.sendMessage("§7[held] §f$it") }
                log("debug held ${player.name}: " + lines.joinToString(" | "))
            }
        }
    }
}
