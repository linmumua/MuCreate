package com.linmumua.mucreate.virtual

import com.comphenix.protocol.ProtocolLibrary
import com.comphenix.protocol.events.PacketContainer
import org.bukkit.Location
import org.bukkit.entity.Player

/**
 * 发包层：把 [VirtualDisplay] 的当前状态翻译成 4 类客户端包。
 *
 * ## 为什么四类包**全部**走「反射造 NMS 包 + `PacketContainer.fromPacket`」
 *
 * 早先 `SPAWN_ENTITY` 走的是 ProtocolLib 的字段修饰器（`packet.integers.write(0, …)`、
 * `entityTypeModifier`、`packet.doubles`、`packet.bytes`）。那条路依赖 ProtocolLib
 * **按版本注册的字段结构表**：服务端版本一变（本工程实测 ProtocolLib 5.4.0 对 Purpur 26.3），
 * 表就和真实字段布局错位，`spawn` 直接抛异常 → `VirtualEntityHub.isAvailable()` 变 `false`
 * → 所有展示实体静默回退真实实体。症状是"再也看不到发包实体"，而日志只说一句构造失败。
 *
 * `DESTROY` / `TELEPORT` 原本就是反射路线（它们字段类型是 fastutil `IntList` 与
 * `PositionMoveRotation` record，ProtocolLib 没有对应修饰器），现在 `SPAWN_ENTITY` 与
 * `ENTITY_METADATA` 也统一成同一口径：
 * - 用 NMS 的**公开构造器**造包 → 不猜下标、不猜类型；
 * - `PacketContainer.fromPacket(handle)` 只包一层外壳，**一个字段都不写**；
 * - 构造器签名对不上就在初始化阶段明确报错（见 [NmsBridge.describeConstructors]），
 *   不会等到"玩家看不见东西"才发现。
 *
 * 所有方法返回 `null` 表示"这个包没造出来"，[VirtualEntityHub] 据此回退真实实体
 * 或退化成「重发」路线，绝不让异常冒到业务代码里。
 *
 * @author linmumua
 */
internal object VirtualTransport {

    /**
     * 最近一次包构造失败的具体原因（诊断用；构造成功后清空）。
     *
     * 为什么要留这个字段：失败现在只剩"返回 null"这一个对外表现，而
     * `/mucreate virtualtest` 必须能说出**是哪一步、为什么**，否则每次都要靠猜。
     */
    @Volatile
    var lastFailure: String? = null
        private set

    /** 发送是否退化到了 NMS 直发（ProtocolLib 通道不可用时的退路，诊断用）。 */
    @Volatile
    var rawChannelOnly: Boolean = false

    /**
     * 构造一个包并把失败归因写进 [lastFailure]。
     *
     * @param kind 生产者（按固定枚举计 [VirtualDiagnostics.incBuild]，有界，不按实体/结构分表）
     */
    private inline fun <T> build(kind: VirtualDiagnostics.PacketKind, step: String, block: () -> T?): T? {
        val result = runCatching(block)
        val value = result.getOrNull()
        lastFailure = if (value == null) {
            val cause = result.exceptionOrNull()
                ?.let { it.javaClass.simpleName + ": " + (it.message ?: "") }
                ?: NmsBridge.lastError
                ?: "锚点缺失"
            "$step 构造失败：$cause"
        } else {
            null
        }
        if (value != null) VirtualDiagnostics.incBuild(kind)
        return value
    }

    /**
     * `SPAWN_ENTITY`。
     *
     * 角度直接传**度**：这个版本的 `ClientboundAddEntityPacket` 构造器内部会用
     * `Mth.packDegrees` 把度数压成 1/256 圈的 byte，不需要我们提前换算。
     * `yHeadRot` 传 yaw：Display 家族没有独立的头部朝向，原版对非生物实体也是这么取的。
     */
    fun spawn(display: VirtualDisplay): Any? = build(VirtualDiagnostics.PacketKind.SPAWN, "SPAWN_ENTITY") {
        val loc = display.location
        val type = NmsBridge.nmsEntityType(display.kind.entityType) ?: return@build null
        // movement 不能为 null：构造器不检查，序列化时会 NPE
        val movement = NmsBridge.vec3Zero() ?: return@build null
        NmsBridge.newAddEntityPacket(
            id = display.id,
            uuid = display.uniqueId,
            x = loc.x, y = loc.y, z = loc.z,
            xRot = loc.pitch, yRot = loc.yaw, yHeadRot = loc.yaw,
            type = type,
            // display 家族没有生成期的额外数据字段
            data = 0,
            movement = movement,
        )
    }

    /** `ClientboundSetEntityDataPacket`：只带本次要改的槽位。 */
    fun metadata(entityId: Int, values: List<Any>): Any? {
        if (values.isEmpty()) return null
        return build(VirtualDiagnostics.PacketKind.METADATA, "ENTITY_METADATA") {
            NmsBridge.newSetEntityDataPacket(entityId, values)
        }
    }

    /**
     * 绝对位置/朝向传送。
     *
     * `PositionMoveRotation(position, deltaMovement, yRot, xRot)` +
     * 空 relatives 集合 = 全部字段按绝对值解释。
     */
    fun teleportAbsolute(display: VirtualDisplay): Any? =
        build(VirtualDiagnostics.PacketKind.TELEPORT, "ENTITY_TELEPORT") {
        val loc = display.location
        val change = NmsBridge.positionMoveRotation(loc.x, loc.y, loc.z, loc.yaw, loc.pitch)
            ?: return@build null
        val relatives = NmsBridge.emptyRelativeSet()
        NmsBridge.newTeleportEntityPacket(display.id, change, relatives, true)
    }

    fun destroy(entityId: Int): Any? =
        build(VirtualDiagnostics.PacketKind.DESTROY, "DESTROY_ENTITIES") {
            NmsBridge.newRemoveEntitiesPacket(entityId)
        }

    /**
     * 交给 ProtocolLib 包一层（诊断/体检用）。
     *
     * 失败只说明"ProtocolLib 的包类型表认不出这个包"，**不代表包本身有问题** ——
     * 发送还有 [NmsBridge.sendRaw] 这条退路。
     */
    fun wrap(packet: Any): PacketContainer? =
        runCatching { PacketContainer.fromPacket(packet) }.getOrNull()

    /**
     * 发包。两条通道，按顺序尝试：
     *
     * 1. `PacketContainer.fromPacket` + `ProtocolLibrary.sendServerPacket`（正常路径）；
     * 2. `ServerPlayer.connection.send(packet)`（ProtocolLib 字段表/包类型表与当前版本
     *    对不上时的退路；包已经是造好的 NMS 对象，送出去这一步原版自己就能做）。
     *
     * 两条都失败才返回 `false`，调用方据此认为"这次没发出去"。
     */
    fun send(player: Player, packet: Any): Boolean {
        if (!rawChannelOnly && wrapAndSend(player, packet)) {
            VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND)
            return true
        }
        if (NmsBridge.sendRaw(player, packet)) {
            rawChannelOnly = true
            VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND)
            return true
        }
        VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND_FAIL)
        return false
    }

    /**
     * **按玩家批量发送**：把同一个玩家本帧要收的包一次排完，最后只 flush 一次。
     *
     * ## 为什么这是真实收益（有实装证据，不是估算）
     *
     * 逐包 `send` 每次都会走到 `Connection#send(packet, null, true)` →
     * `channel.writeAndFlush(...)`：**每包一次 flush** = 每包一次用户态/内核态切换。
     * 而 `Connection#send(packet, null, false)` 只 `channel.write(...)`（排队），
     * 末尾再用 `flushChannel()` 提交一次。同一玩家一帧发 N 包时，flush 次数从 N 降到 1。
     *
     * 在 `server-26.3.jar` 的 `net.minecraft.network.Connection` 上核实：
     * ```
     * send(Packet)                              → send(p, null) → send(p, listener, true)
     * doSendPacket(..., true)  → channel.writeAndFlush(...)
     * doSendPacket(..., false) → channel.write(...)
     * flushChannel()           → channel.flush()
     * ```
     *
     * ## 顺序与隔离不会被这里改变
     *
     * 调用方传进来的 `packets` 顺序就是发送顺序（spawn → 完整 metadata → 变换 → destroy
     * 由调用方保证），本方法**只**决定 flush 时机，不重排、不跨玩家合并、不跨世界合并。
     *
     * ## 能力不可用时
     *
     * 没有批量 flush 能力（[NmsBridge.canControlFlush] 为 `false`）→ 逐包 [send]，
     * 行为与优化前逐字相同。**不会**因为没有证据就假装批量。
     *
     * @return 成功发出的包数（可能小于 `packets.size`，失败即停，保持前缀顺序）
     */
    fun sendBatch(player: Player, packets: List<Any>): Int {
        if (packets.isEmpty()) return 0
        VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND_BATCH)
        if (!rawChannelOnly) {
            // 正常通道：逐包走 ProtocolLib（它自己的 sendServerPacket 每包自带 flush，无法合并）。
            // 一旦某一包在这条通道上失败，余下的整体改走 NMS 批量（不回头发已成功的前缀）。
            for (index in packets.indices) {
                if (wrapAndSend(player, packets[index])) {
                    VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND)
                    continue
                }
                rawChannelOnly = true
                return index + rawBatch(player, packets.subList(index, packets.size))
            }
            return packets.size
        }
        return rawBatch(player, packets)
    }

    /**
     * NMS 直发的批量路径：前 n-1 包 `flush = false`，最后一包 `flush = true`。
     *
     * 为什么用"末包 flush=true"而不是"全部 false + 单独 flushChannel()"：两者都只需一次 flush，
     * 但前者少一次反射调用，且**天然**不会出现"忘了 flush"（末包本身就是 flush）。
     */
    private fun rawBatch(player: Player, packets: List<Any>): Int {
        if (packets.isEmpty()) return 0
        if (!NmsBridge.canControlFlush()) {
            // 没有 flush 控制能力：保守逐包，行为与优化前相同
            var sent = 0
            for (packet in packets) {
                if (!NmsBridge.sendRaw(player, packet)) {
                    VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND_FAIL)
                    return sent
                }
                VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND)
                sent++
            }
            return sent
        }
        var sent = 0
        for (index in packets.indices) {
            val last = index == packets.lastIndex
            val ok = NmsBridge.sendRaw(player, packets[index], flush = last)
            if (!ok) {
                // 锚点在运行期失效。此时**已经排队但未 flush 的前缀包必须补一次 flush**，
                // 否则它们会一直躺在 channel 的 outbound 队列里，直到下一次有 flush 的包出现
                // （可能永远不来，那就是"玩家收不到"的悬案）。
                if (sent > 0) {
                    NmsBridge.flushChannel(player)
                    VirtualDiagnostics.inc(VirtualDiagnostics.Counter.FLUSH)
                }
                VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND_FAIL)
                return sent
            }
            VirtualDiagnostics.inc(VirtualDiagnostics.Counter.SEND)
            if (last) VirtualDiagnostics.inc(VirtualDiagnostics.Counter.FLUSH)
            sent++
        }
        return sent
    }

    private fun wrapAndSend(player: Player, packet: Any): Boolean = runCatching {
        val container = PacketContainer.fromPacket(packet)
        ProtocolLibrary.getProtocolManager().sendServerPacket(player, container, false)
    }.isSuccess

    /**
     * 可见距离（格）。
     *
     * 原版 Display 的 `view_range` 是"以 64 格为基准的倍率"，现有代码也是这么用的
     * （例如 `ArmAnimator` 传 `VIEW_RADIUS / 64.0`），所以这里同口径换算。
     */
    const val VIEW_RANGE_UNIT = 64.0

    fun rangeOf(display: VirtualDisplay): Double =
        (VIEW_RANGE_UNIT * display.viewRange).coerceAtLeast(1.0)

    /** 世界不同则直接给 {@code Double.MAX_VALUE}（永远不会落在任何距离内）。 */
    fun distanceSq(display: VirtualDisplay, location: Location): Double {
        val at = display.location
        if (at.world !== location.world) return Double.MAX_VALUE
        return VirtualRange.distanceSqFrom(
            at.x, at.y, at.z,
            location.x, location.y, location.z,
        )
    }

    /**
     * 「未下发 → 是否该下发」的判定（**进入距离**，无迟滞）。
     *
     * 真正的收敛判定（含退出余量迟滞）在 [VirtualRange.shouldSend]，
     * [VirtualEntityHub.reconcile] / `reconcileOne` 用的是那一版；
     * 本方法保留给"只看一次"的调用方与迁移期的旧用法，语义是"进入范围"。
     */
    fun withinRange(display: VirtualDisplay, location: Location): Boolean =
        VirtualRange.shouldSend(false, distanceSq(display, location), rangeOf(display))
}
