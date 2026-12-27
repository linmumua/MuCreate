package com.linmumua.mucreate.virtual

import net.kyori.adventure.text.Component
import org.bukkit.block.data.BlockData
import org.bukkit.entity.EntityType
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Optional
import java.util.UUID

/**
 * 通往 NMS 的**唯一**反射入口。
 *
 * 为什么是反射而不是直接调用：本工程只编译 `paper-api`，classpath 上没有 mojang 映射的
 * NMS 类，直接写 `net.minecraft.*` 编译不过。所以全部 NMS 访问集中在这一个类里，
 * 一旦 Paper/Purpur 换映射，只需要改这里。
 *
 * 为什么不去硬编码元数据下标：Display 的元数据下标（`DATA_TRANSLATION_ID` 等）
 * 是**跨版本漂移**最厉害的东西，靠"1.21 是 11、1.21.4 变 12"这种记忆写死，
 * 换个小版本就会把变换写进 `viewRange` 里，症状是"实体看得见但形状完全不对"，
 * 极难反查。这里的做法是：按**字段名**从 `EntityDataAccessor` 上现取 `id()` 与 `serializer()`，
 * 下标和序列化器**同源**，不可能出现"下标对、序列化器错"的错配。
 *
 * 失败即降级：任何一环解析不到，[available] 就是 `false`，[failureReason] 说明原因，
 * 调用方回退真实实体。绝不在运行期抛给业务代码。
 *
 * ## 发包一律用「NMS 构造器 + PacketContainer.fromPacket」
 *
 * 本类里没有任何一处**按字段下标**写包。原因：ProtocolLib 的字段结构表是**按版本**注册的，
 * 服务端版本一变（本工程实测：ProtocolLib 5.4.0 对 Purpur 26.3）就可能与真实字段布局错位，
 * 表现为"包 new 得出来、写字段时抛异常或写错位"，最后整条虚拟实体链路静默降级。
 * 因此 `SPAWN_ENTITY` / `ENTITY_METADATA` / `ENTITY_TELEPORT` / `DESTROY` 全部改成
 * 拿 NMS 的**公开构造器**造包：签名对不上就在 [available] 阶段明确报错，对得上就一定正确。
 *
 * @author linmumua
 */
internal object NmsBridge {

    /** `net.minecraft.world.entity.Display` 及其三个子类（元数据字段按此分组）。 */
    const val CLASS_DISPLAY = "net.minecraft.world.entity.Display"
    const val CLASS_ITEM_DISPLAY = "net.minecraft.world.entity.Display\$ItemDisplay"
    const val CLASS_BLOCK_DISPLAY = "net.minecraft.world.entity.Display\$BlockDisplay"
    const val CLASS_TEXT_DISPLAY = "net.minecraft.world.entity.Display\$TextDisplay"

    private const val CLASS_DATA_ACCESSOR = "net.minecraft.network.syncher.EntityDataAccessor"
    private const val CLASS_VEC3 = "net.minecraft.world.phys.Vec3"
    private const val CLASS_POSITION_MOVE_ROTATION = "net.minecraft.world.entity.PositionMoveRotation"
    private const val CLASS_BRIGHTNESS = "net.minecraft.util.Brightness"
    private const val CLASS_REMOVE_ENTITIES = "net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket"
    private const val CLASS_TELEPORT_ENTITY = "net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket"
    private const val CLASS_ADD_ENTITY = "net.minecraft.network.protocol.game.ClientboundAddEntityPacket"
    private const val CLASS_SET_ENTITY_DATA = "net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket"
    private const val CLASS_DATA_VALUE = "net.minecraft.network.syncher.SynchedEntityData\$DataValue"
    private const val CLASS_DATA_SERIALIZER = "net.minecraft.network.syncher.EntityDataSerializer"
    private const val CLASS_ENTITY_TYPE = "net.minecraft.world.entity.EntityType"
    private const val CLASS_PAPER_ADVENTURE = "io.papermc.paper.adventure.PaperAdventure"
    private const val CLASS_CRAFT_BLOCK_DATA = "org.bukkit.craftbukkit.block.data.CraftBlockData"
    private const val CLASS_CRAFT_ENTITY_TYPE = "org.bukkit.craftbukkit.entity.CraftEntityType"
    private const val CLASS_CRAFT_PLAYER = "org.bukkit.craftbukkit.entity.CraftPlayer"
    private const val CLASS_SERVER_PLAYER = "net.minecraft.server.level.ServerPlayer"
    private const val CLASS_PACKET = "net.minecraft.network.protocol.Packet"

    /** Netty 的 `ChannelFutureListener`：`Connection#send(Packet, listener, flush)` 的中参。 */
    private const val CLASS_CHANNEL_FUTURE_LISTENER = "io.netty.channel.ChannelFutureListener"


    /**
     * 服务器实现的类加载器。
     *
     * 不能用 `NmsBridge::class.java.classLoader`：插件类加载器里**看不到** NMS
     * （插件是子加载器，NMS 在父级/服务端加载器里；多数情况下一路委托能拿到，
     * 但 Purpur 的 paperclip 类加载器并不总能向上穿透），用服务端主类的加载器最稳。
     */
    private val loader: ClassLoader by lazy {
        runCatching { org.bukkit.Bukkit.getServer().javaClass.classLoader }.getOrNull()
            ?: NmsBridge::class.java.classLoader
    }

    // ── 初始化结果 ──────────────────────────────────────────────────────

    private class Anchors(
        val accessorId: Method,
        val accessorSerializer: Method,
        val vec3Ctor: Constructor<*>,
        val vec3Zero: Any,
        val positionCtor: Constructor<*>,
        val brightnessCtor: Constructor<*>,
        val brightnessPack: Method,
        val removeEntitiesCtor: Constructor<*>,
        val teleportCtor: Constructor<*>,
        val addEntityCtor: Constructor<*>,
        val setEntityDataCtor: Constructor<*>,
        val dataValueCtor: Constructor<*>,
        val bukkitToMinecraft: Method,
        val craftPlayerGetHandle: Method,
        val serverPlayerConnection: Field,
        val sendPacket: Method,
        val paperAdventureAsVanilla: Method,
        val craftBlockDataGetState: Method,
        /**
         * 批量发送用的**可选**锚点（解析不到就是 `null`，**不影响** [available]）。
         *
         * 三者的关系来自实装字节码（`server-26.3.jar`，
         * `net.minecraft.network.Connection`）：
         * ```
         * send(Packet)                              → send(p, null) → send(p, listener, true)
         * send(Packet, ChannelFutureListener, flush) → doSendPacket(..., flush)
         * doSendPacket(..., true)  → channel.writeAndFlush(...)
         * doSendPacket(..., false) → channel.write(...)      ← 不 flush
         * flushChannel()           → channel.flush()
         * ```
         * 也就是说：`send(p, null, false)` 可以**排队不 flush**，最后用一次
         * `flushChannel()` 统一提交。这是"同玩家按帧批量发送"唯一的实装依据；
         * 拿不到它就是 `null`，调用方退回逐包 `send`（每包自带 flush），
         * 绝不靠猜字段名硬凑。
         */
        val packetListenerConnection: Field?,
        val sendPacketWithFlush: Method?,
        val flushChannel: Method?,
    )

    /**
     * 锚点解析结果。
     *
     * 保留**异常本体**而不是只留一句"失败"：构造器签名对不上时，异常信息里带着
     * 我们期望的参数列表与这个版本**实际**的参数列表，这正是排查跨版本漂移要的东西。
     */
    private val resolution: Result<Anchors> by lazy { runCatching { resolveAnchors() } }

    private val anchors: Anchors? by lazy { resolution.getOrNull() }

    /** 首个致命原因（`null` = 一切就绪）。 */
    private val failureReasonCache: String? by lazy {
        if (anchors == null) {
            return@lazy "NMS 锚点解析失败：" + reason(resolution.exceptionOrNull())
        }
        // 用真实字段验证一次「accessor → 下标 + 序列化器」链路，
        // 免得 available 说 true、真正发包时才发现取不到字段
        val probe = runCatching { resolveField(CLASS_DISPLAY, "DATA_VIEW_RANGE_ID") }
        if (probe.isFailure) {
            return@lazy "元数据字段探测失败：" + reason(probe.exceptionOrNull())
        }
        null
    }

    private val fieldCache = HashMap<String, Optional<MetaField>>()
    private val fieldLock = Any()

    /** `EntityType` 映射缓存（失败结果同样缓存，避免每次 spawn 都反射抛异常）。 */
    private val entityTypeCache = HashMap<EntityType, Optional<Any>>()
    private val entityTypeLock = Any()

    /**
     * 最近一次 NMS 调用失败的原因（诊断用）。
     *
     * 存在的理由：包构造函数都"失败返回 null"而不是抛异常，但
     * `/mucreate virtualtest` 需要说出**具体哪一步、为什么**，
     * 只报一句"锚点缺失"会让人重新回到猜的状态。
     */
    @Volatile
    var lastError: String? = null
        private set

    /** 执行一段 NMS 调用，成功/失败都记下原因。 */
    private inline fun <T> attempt(block: () -> T?): T? {
        val result = runCatching(block)
        val error = result.exceptionOrNull()
        lastError = error?.let { it.javaClass.simpleName + ": " + (it.message ?: "") }
        return result.getOrNull()
    }

    /**
     * 一个元数据槽位的描述：**协议下标** + **NMS 序列化器实例**。
     *
     * [serializer] 是 NMS 的 `EntityDataSerializer` 本体，不是 ProtocolLib 的包装：
     * `SynchedEntityData.DataValue` 的构造器要的就是它，直接用原对象就永远不会有
     * "包装口径对不上这个版本"的问题。
     */
    class MetaField(val index: Int, val serializer: Any) {
        override fun toString(): String = "MetaField(index=$index, serializer=${serializer.javaClass.simpleName})"
    }

    val available: Boolean get() = failureReasonCache == null

    val failureReason: String? get() = failureReasonCache

    /**
     * 逐个检查 Display 元数据字段能否解析，返回「解析不到」的那些 `类名#字段名`。
     *
     * 只给 `/mucreate virtualtest` 的诊断用：字段改名时，这一段能直接指出是哪个字段，
     * 而不是让人从"实体不显示"开始猜。
     */
    fun missingFields(fields: List<Pair<String, String>>): List<String> =
        fields.filter { (holder, name) -> field(holder, name) == null }
            .map { (holder, name) -> "${holder.substringAfterLast('.')}#$name" }

    // ── 元数据字段 ──────────────────────────────────────────────────────

    /**
     * 解析 `holder` 类上名为 [fieldName] 的 `EntityDataAccessor` 字段。
     *
     * 下标与序列化器都来自同一个 accessor 实例，所以两者必然配套。
     * 结果按 `类名#字段名` 缓存；失败结果同样缓存（避免每帧反射抛异常拖慢 tick）。
     */
    fun field(holder: String, fieldName: String): MetaField? {
        if (!available) return null
        val key = "$holder#$fieldName"
        synchronized(fieldLock) {
            fieldCache[key]?.let { return if (it.isPresent) it.get() else null }
            val resolved = runCatching { resolveField(holder, fieldName) }.getOrNull()
            fieldCache[key] = Optional.ofNullable(resolved)
            return resolved
        }
    }

    private fun resolveField(holder: String, fieldName: String): MetaField {
        val a = anchors ?: error("NMS 锚点未就绪")
        val cls = Class.forName(holder, false, loader)
        val field = cls.getDeclaredField(fieldName).apply { isAccessible = true }
        val accessor = field.get(null) ?: error("$holder.$fieldName 为 null")
        val index = a.accessorId.invoke(accessor) as Int
        val serializer = a.accessorSerializer.invoke(accessor)
            ?: error("$holder.$fieldName 的 serializer 为 null")
        return MetaField(index, serializer)
    }

    // ── 值转换（Bukkit → NMS） ─────────────────────────────────────────

    /**
     * 物品 → NMS ItemStack。
     *
     * 走 ProtocolLib 的 `BukkitConverters`，不写 CraftBukkit 类名：
     * CraftBukkit 的包名在版本间改过一次（`v1_20_R1` → 裸包名），转换器则由 ProtocolLib 自己适配。
     */
    fun nmsItemStack(stack: ItemStack): Any? = runCatching {
        com.comphenix.protocol.wrappers.BukkitConverters.getItemStackConverter().getGeneric(stack)
    }.getOrNull()

    /** 方块数据 → NMS BlockState（ProtocolLib 没有 Bukkit BlockData 的转换器，只能走 CraftBukkit）。 */
    fun nmsBlockState(data: BlockData): Any? = runCatching {
        val a = anchors ?: return@runCatching null
        a.craftBlockDataGetState.invoke(data) ?: return@runCatching null
    }.getOrNull()

    /**
     * Adventure 文本 → NMS Component。
     *
     * 用 Paper 自己的 `PaperAdventure.asVanilla`：它直接把 Adventure 树映射成原版 Component，
     * 不经 JSON（JSON 往返会丢原版侧不认识的样式，且多一次序列化开销）。
     */
    fun nmsComponent(component: Component): Any? = runCatching {
        val a = anchors ?: return@runCatching null
        a.paperAdventureAsVanilla.invoke(null, component)
    }.getOrNull()

    /** 亮度 → 打包后的 int（`block << 16 | sky`，与原版 `Brightness#pack` 同口径）。 */
    fun packedBrightness(block: Int, sky: Int): Int? = runCatching {
        val a = anchors ?: return@runCatching null
        val brightness = a.brightnessCtor.newInstance(block, sky)
        a.brightnessPack.invoke(brightness) as Int
    }.getOrNull()

    /** NMS `Vec3.ZERO`（SPAWN_ENTITY 的速度字段需要它，不能留 null）。 */
    fun vec3Zero(): Any? = anchors?.vec3Zero

    /** 构造 `PositionMoveRotation(position, Vec3.ZERO, yRot, xRot)`。 */
    fun positionMoveRotation(x: Double, y: Double, z: Double, yaw: Float, pitch: Float): Any? = attempt {
        val a = anchors ?: return@attempt null
        val pos = a.vec3Ctor.newInstance(x, y, z)
        a.positionCtor.newInstance(pos, a.vec3Zero, yaw, pitch)
    }

    /** 空 `Set<Relative>`：ENTITY_TELEPORT 的 relatives 字段（空 = 全部按绝对值处理）。 */
    fun emptyRelativeSet(): Any = java.util.Collections.emptySet<Any>()

    // ── 包构造（用 NMS 构造器，避开 ProtocolLib 的字段下标猜测） ─────────

    /**
     * Bukkit `EntityType` → NMS `EntityType<?>`。
     *
     * 走 CraftBukkit 的 `CraftEntityType.bukkitToMinecraft`，而不是自己拼
     * `Identifier` 再查 `BuiltInRegistries.ENTITY_TYPE`：
     * - 这个版本的 `ResourceLocation` 已经改名成 `net.minecraft.resources.Identifier`，
     *   自己拼标识符就要跟着这个改名走；
     * - CraftBukkit 的映射表是服务端自己维护的，`ITEM_DISPLAY → minecraft:item_display`
     *   这种对应关系不可能写错。
     *
     * 结果按 Bukkit 枚举缓存：`spawn` 是每帧可能被调用的热路径。
     */
    fun nmsEntityType(type: EntityType): Any? {
        val a = anchors ?: return null
        synchronized(entityTypeLock) {
            entityTypeCache[type]?.let { return if (it.isPresent) it.get() else null }
            val resolved = runCatching { a.bukkitToMinecraft.invoke(null, type) }
            lastError = if (resolved.isSuccess) {
                null
            } else {
                "$type 无法映射成 NMS EntityType：" + reason(resolved.exceptionOrNull())
            }
            val value = resolved.getOrNull()
            entityTypeCache[type] = Optional.ofNullable(value)
            return value
        }
    }

    /**
     * `new ClientboundAddEntityPacket(id, uuid, x, y, z, xRot, yRot, type, data, movement, yHeadRot)`。
     *
     * 签名取自 Purpur 26.3 的**实际**构造器（不是网上抄的）：
     * `(int, UUID, double, double, double, float, float, EntityType<?>, int, Vec3, double)`。
     * 注意两处易错点：
     * - 角度的单位是**度**，包内由 `Mth.packDegrees` 自己压成 1/256 圈的 byte，所以这里传原始度数；
     * - `yHeadRot` 在这个版本是 `double`（原版是 `getLastSentYHeadRot(): float` 再 `f2d`）。
     *
     * `movement` 不能传 `null`：构造器不检查，但序列化时会 NPE。用 `Vec3.ZERO`。
     */
    fun newAddEntityPacket(
        id: Int,
        uuid: UUID,
        x: Double, y: Double, z: Double,
        xRot: Float, yRot: Float, yHeadRot: Float,
        type: Any, data: Int, movement: Any,
    ): Any? = attempt {
        val a = anchors ?: return@attempt null
        a.addEntityCtor.newInstance(id, uuid, x, y, z, xRot, yRot, type, data, movement, yHeadRot.toDouble())
    }

    /** `new SynchedEntityData.DataValue(id, serializer, value)`。 */
    fun newDataValue(index: Int, serializer: Any, value: Any): Any? = attempt {
        val a = anchors ?: return@attempt null
        a.dataValueCtor.newInstance(index, serializer, value)
    }

    /** `new ClientboundSetEntityDataPacket(id, List<DataValue>)`。 */
    fun newSetEntityDataPacket(id: Int, values: List<Any>): Any? = attempt {
        val a = anchors ?: return@attempt null
        a.setEntityDataCtor.newInstance(id, ArrayList(values))
    }

    /** `new ClientboundRemoveEntitiesPacket(int[])`。 */
    fun newRemoveEntitiesPacket(id: Int): Any? = attempt {
        val a = anchors ?: return@attempt null
        a.removeEntitiesCtor.newInstance(intArrayOf(id))
    }

    /** `new ClientboundTeleportEntityPacket(id, PositionMoveRotation, Set, onGround)`。 */
    fun newTeleportEntityPacket(id: Int, change: Any, relatives: Any, onGround: Boolean): Any? = attempt {
        val a = anchors ?: return@attempt null
        a.teleportCtor.newInstance(id, change, relatives, onGround)
    }

    // ── 发送（不经 ProtocolLib 的退路） ─────────────────────────────────

    /**
     * 直接把 NMS 包交给玩家的连接：`ServerPlayer.connection.send(packet)`。
     *
     * 存在的理由：本工程原本只靠 ProtocolLib 的 `sendServerPacket`，而 ProtocolLib 的
     * **字段表**与当前服务端版本不匹配时整条链路会降级。包已经用构造器造好了，
     * 就只差"送出去"这一步 —— 这一步原版自己就能做，没必要被 ProtocolLib 拖死。
     *
     * 线程要求与 ProtocolLib 通道一致：必须在**该玩家的区域线程**调用（调用方
     * [com.linmumua.mucreate.virtual.VirtualEntityHub] 已经保证）。
     */
    fun sendRaw(player: Player, packet: Any): Boolean = runCatching {
        val a = anchors ?: return@runCatching false
        val handle = a.craftPlayerGetHandle.invoke(player) ?: return@runCatching false
        val connection = a.serverPlayerConnection.get(handle) ?: return@runCatching false
        a.sendPacket.invoke(connection, packet)
        true
    }.getOrDefault(false)

    /**
     * 是否具备"**排队不 flush、末尾统一 flush**"的能力（批量发送的前提）。
     *
     * `true` 的条件是三条实装锚点全部解析成功。`false` 时调用方必须退回逐包
     * [sendRaw]（每包自带 flush），不能假设有批量能力。
     */
    fun canControlFlush(): Boolean {
        val a = anchors ?: return false
        return a.packetListenerConnection != null && a.sendPacketWithFlush != null && a.flushChannel != null
    }

    /**
     * 直发一个包，可指定是否立刻 flush。
     *
     * 实装依据（`server-26.3` 字节码，见 [Anchors.packetListenerConnection]）：
     * - `flush = true`  → `Connection#doSendPacket` 走 `channel.writeAndFlush`
     * - `flush = false` → `Connection#doSendPacket` 走 `channel.write`（只排队）
     *
     * 调用方在 `flush = false` 之后**必须**再发一个 `flush = true` 的包或调 [flushChannel]，
     * 否则玩家永远收不到。
     *
     * @return `false` = 这条通道不可用（锚点缺失 / 反射失败），调用方须退回 [sendRaw]
     */
    fun sendRaw(player: Player, packet: Any, flush: Boolean): Boolean = runCatching {
        val a = anchors ?: return@runCatching false
        val method = a.sendPacketWithFlush ?: return@runCatching false
        val connectionField = a.packetListenerConnection ?: return@runCatching false
        val handle = a.craftPlayerGetHandle.invoke(player) ?: return@runCatching false
        val listener = a.serverPlayerConnection.get(handle) ?: return@runCatching false
        val connection = connectionField.get(listener) ?: return@runCatching false
        // 中参是 ChannelFutureListener：传 null 表示"不要完成回调"，与 `Connection#send(Packet)` 内部一致
        method.invoke(connection, packet, null, flush)
        true
    }.getOrDefault(false)

    /**
     * 把已排队的包真正 flush 出去（`Connection#flushChannel`）。
     *
     * @return `false` = 该通道不可用，调用方须退回逐包 flush
     */
    fun flushChannel(player: Player): Boolean = runCatching {
        val a = anchors ?: return@runCatching false
        val method = a.flushChannel ?: return@runCatching false
        val connectionField = a.packetListenerConnection ?: return@runCatching false
        val handle = a.craftPlayerGetHandle.invoke(player) ?: return@runCatching false
        val listener = a.serverPlayerConnection.get(handle) ?: return@runCatching false
        val connection = connectionField.get(listener) ?: return@runCatching false
        method.invoke(connection)
        true
    }.getOrDefault(false)

    /** 供诊断用：`ClientboundAddEntityPacket` 在这个版本上的**实际**构造器参数列表。 */
    fun describeConstructors(): List<String> = listOf(
        CLASS_ADD_ENTITY, CLASS_SET_ENTITY_DATA, CLASS_TELEPORT_ENTITY, CLASS_REMOVE_ENTITIES,
    ).map { name ->
        val text = runCatching {
            val cls = Class.forName(name, false, loader)
            ctorSignatures(cls)
        }.getOrElse { "解析失败：" + reason(it) }
        name.substringAfterLast('.') + " → " + text
    }

    // ── 初始化 ────────────────────────────────────────────────────────

    private fun resolveAnchors(): Anchors {
        val accessorClass = Class.forName(CLASS_DATA_ACCESSOR, false, loader)
        val accessorId = accessorClass.getMethod("id")
        val accessorSerializer = accessorClass.getMethod("serializer")

        val vec3Class = Class.forName(CLASS_VEC3, false, loader)
        val vec3Ctor = vec3Class.getConstructor(Double::class.javaPrimitiveType, Double::class.javaPrimitiveType, Double::class.javaPrimitiveType)
        val vec3Zero = vec3Class.getField("ZERO").get(null) ?: error("Vec3.ZERO 为 null")

        val positionClass = Class.forName(CLASS_POSITION_MOVE_ROTATION, false, loader)
        val positionCtor = findCtor(
            positionClass,
            vec3Class, vec3Class, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
        )

        val brightnessClass = Class.forName(CLASS_BRIGHTNESS, false, loader)
        val brightnessCtor = findCtor(brightnessClass, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        val brightnessPack = brightnessClass.getMethod("pack")

        val removeClass = Class.forName(CLASS_REMOVE_ENTITIES, false, loader)
        val removeEntitiesCtor = findCtor(removeClass, IntArray::class.java)

        val teleportClass = Class.forName(CLASS_TELEPORT_ENTITY, false, loader)
        val teleportCtor = findCtor(
            teleportClass,
            Int::class.javaPrimitiveType, positionClass, Set::class.java, Boolean::class.javaPrimitiveType,
        )

        // SPAWN_ENTITY：构造器签名以本版本实际为准（见 newAddEntityPacket 的注释）
        val addEntityClass = Class.forName(CLASS_ADD_ENTITY, false, loader)
        val entityTypeClass = Class.forName(CLASS_ENTITY_TYPE, false, loader)
        val addEntityCtor = findCtor(
            addEntityClass,
            Int::class.javaPrimitiveType, UUID::class.java,
            Double::class.javaPrimitiveType, Double::class.javaPrimitiveType, Double::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            entityTypeClass, Int::class.javaPrimitiveType, vec3Class, Double::class.javaPrimitiveType,
        )

        // ENTITY_METADATA：包是 record(id, List<DataValue>)，DataValue 也是 record
        val setEntityDataClass = Class.forName(CLASS_SET_ENTITY_DATA, false, loader)
        val setEntityDataCtor = findCtor(
            setEntityDataClass, Int::class.javaPrimitiveType, List::class.java,
        )
        val serializerClass = Class.forName(CLASS_DATA_SERIALIZER, false, loader)
        val dataValueClass = Class.forName(CLASS_DATA_VALUE, false, loader)
        val dataValueCtor = findCtor(
            dataValueClass, Int::class.javaPrimitiveType, serializerClass, Any::class.java,
        )

        val craftEntityType = Class.forName(CLASS_CRAFT_ENTITY_TYPE, false, loader)
        val bukkitToMinecraft = craftEntityType.getMethod("bukkitToMinecraft", EntityType::class.java)

        // 直发通道：CraftPlayer#getHandle() → ServerPlayer.connection.send(Packet)
        val serverPlayerClass = Class.forName(CLASS_SERVER_PLAYER, false, loader)
        val craftPlayerClass = Class.forName(CLASS_CRAFT_PLAYER, false, loader)
        val craftPlayerGetHandle = craftPlayerClass.methods.firstOrNull {
            it.name == "getHandle" && it.parameterCount == 0 &&
                serverPlayerClass.isAssignableFrom(it.returnType)
        } ?: error("${craftPlayerClass.simpleName} 上没有返回 ServerPlayer 的 getHandle()")
        val serverPlayerConnection = serverPlayerClass.getField("connection")
        val packetClass = Class.forName(CLASS_PACKET, false, loader)
        val sendPacket = serverPlayerConnection.type.getMethod("send", packetClass)

        val paperAdventure = Class.forName(CLASS_PAPER_ADVENTURE, false, loader)
        val paperAdventureAsVanilla = paperAdventure.getMethod("asVanilla", Component::class.java)

        val craftBlockData = Class.forName(CLASS_CRAFT_BLOCK_DATA, false, loader)
        val craftBlockDataGetState = craftBlockData.getMethod("getState")

        // 批量发送的**可选**锚点：整段 runCatching，任何一环解析不到都只是"没有批量 flush 能力"，
        // 绝不能让一个纯优化把整个发包后端降级成不可用。
        //
        // 层次（实装核实，server-26.3）：
        //   ServerPlayer.connection        : ServerGamePacketListenerImpl
        //   ↑ 其父类 ServerCommonPacketListenerImpl.connection : net.minecraft.network.Connection（protected final）
        //   Connection.send(Packet, ChannelFutureListener, boolean flush) / Connection.flushChannel()
        val packetListenerConnection = runCatching {
            findFieldInHierarchy(serverPlayerConnection.type, "connection")
        }.getOrNull()
        val sendPacketWithFlush = runCatching {
            val connectionClass = packetListenerConnection!!.type
            val listenerClass = Class.forName(CLASS_CHANNEL_FUTURE_LISTENER, false, loader)
            // 用 java.lang.Boolean.TYPE 而不是 Boolean::class.javaPrimitiveType：
            // 后者是平台可空类型，getMethod 的 vararg 在跨平台边界上会带来可空性歧义。
            connectionClass.getMethod("send", packetClass, listenerClass, java.lang.Boolean.TYPE)
        }.getOrNull()
        val flushChannel = runCatching {
            packetListenerConnection!!.type.getMethod("flushChannel")
        }.getOrNull()

        // Display 家族必须在（缺一个就说明映射口径不对，直接降级而不是半吊子上线）
        Class.forName(CLASS_DISPLAY, false, loader)
        Class.forName(CLASS_ITEM_DISPLAY, false, loader)
        Class.forName(CLASS_BLOCK_DISPLAY, false, loader)
        Class.forName(CLASS_TEXT_DISPLAY, false, loader)

        return Anchors(
            accessorId, accessorSerializer, vec3Ctor, vec3Zero, positionCtor,
            brightnessCtor, brightnessPack, removeEntitiesCtor, teleportCtor,
            addEntityCtor, setEntityDataCtor, dataValueCtor,
            bukkitToMinecraft, craftPlayerGetHandle, serverPlayerConnection, sendPacket,
            paperAdventureAsVanilla, craftBlockDataGetState,
            packetListenerConnection, sendPacketWithFlush, flushChannel,
        )
    }

    /**
     * 取构造器；找不到时，异常里直接带上**期望签名**与**这个版本实际的全部构造器**。
     *
     * 为什么值得这样写：跨版本漂移最常见的形态就是构造器多/少/换了一个参数，
     * 而 `NoSuchMethodException` 只会说"没找到"，不说这个版本有什么。
     * 那句"实际有：…"就是实机上唯一能拿到的证据（宁可让不可用原因长一点）。
     */
    private fun findCtor(cls: Class<*>, vararg types: Class<*>?): Constructor<*> =
        runCatching { cls.getConstructor(*types) }.getOrElse {
            error("${cls.simpleName} 没有构造器 (${signature(types.toList())})；实际有：${ctorSignatures(cls)}")
        }

    /**
     * 沿类层次找字段（含 `protected`/私有）。
     *
     * 为什么不用 `getField`：`connection` 在 `ServerCommonPacketListenerImpl` 里是
     * `protected final`，而调用方拿到的是子类 `ServerGamePacketListenerImpl`。
     * `getField` 只查 public，会直接找不到。
     */
    private fun findFieldInHierarchy(cls: Class<*>, name: String): Field {
        var cursor: Class<*>? = cls
        var guard = 0
        while (cursor != null && guard++ < 16) {
            val found = runCatching { cursor!!.getDeclaredField(name) }.getOrNull()
            if (found != null) {
                found.isAccessible = true
                return found
            }
            cursor = cursor.superclass
        }
        error("${cls.simpleName} 及其父类都没有字段 $name")
    }


    private fun signature(types: List<Class<*>?>): String =
        types.joinToString(", ") { it?.simpleName ?: "?" }

    private fun ctorSignatures(cls: Class<*>): String =
        cls.declaredConstructors.joinToString("；") { "(${signature(it.parameterTypes.toList())})" }

    /** 异常链压成一行，给"不可用原因"用。 */
    private fun reason(t: Throwable?): String {
        if (t == null) return "未知"
        val sb = StringBuilder()
        var cur: Throwable? = t
        var guard = 0
        while (cur != null && guard++ < 4) {
            if (sb.isNotEmpty()) sb.append(" ← ")
            sb.append(cur.javaClass.simpleName).append(": ").append(cur.message ?: "")
            cur = cur.cause
        }
        return if (sb.length > 700) sb.substring(0, 700) + "…" else sb.toString()
    }
}
