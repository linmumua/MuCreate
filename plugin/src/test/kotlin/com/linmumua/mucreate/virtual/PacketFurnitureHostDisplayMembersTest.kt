package com.linmumua.mucreate.virtual

import org.bukkit.Location
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `PacketFurnitureHost` 的**非空真实成员**回归测试。
 *
 * 前面的 [PacketFurnitureHostDetachTest] 只能覆盖「记录里没有成员」的情形，
 * 因为成员的加入必须经过 production 的 [PacketFurnitureHost.addDisplay]，
 * 而它要求 `display.isValid` —— 也就是「该实体确实登记在 [VirtualEntityHub] 里」。
 * 本文件把这条链路真正跑通，从而锁住 P4-B1 的核心不变式：
 * **摘视觉（detachDisplays）后身份仍在；真正拆除（release）才删身份。**
 *
 * ## 如何在不启动服务端的前提下走到真实登记
 *
 * `VirtualEntityHub.attach` 的结构是：
 * ```
 * if (!available) return null          // ← 唯一的初始化门闩
 * synchronized(lock) { 分配 id; displays[id] = display; dirty[id] = ... }   // ← 真实登记
 * for (player in Bukkit.getOnlinePlayers()) { ... }                        // ← 之后才碰 Bukkit
 * ```
 * 所以测试夹具只做**一件事**：把 `available` 这个门闩临时置真（反射，`finally` 恢复原值），
 * 然后调用**真实的** `attach`。登记发生在 Bukkit 调用之前，因此：
 * - 登记结果是真的（`isRegistered`/`isValid` 由 Hub 自己的表算出，不是伪造的）；
 * - 之后的 `Bukkit.getOnlinePlayers()` 在离线环境下会抛异常，被 `runCatching` 吞掉，
 *   不影响已经完成的登记；
 * - **从不**反射写 Hub/Host 的成员表（`displays`/`byCell` 等），**从不**伪造 `isValid`。
 *
 * 清理走真实 `display.remove()` → `VirtualEntityHub.detach`：它在摘除登记后，
 * 因为没有任何玩家被下发过（`shown` 为空）而**提前返回**，不会触碰 Bukkit。
 *
 * ## 明确不启动的东西
 *
 * 不创建 Bukkit 服务端、不调用 `VirtualEntityHub.init`（那会 probe + registerEvents + startTasks）、
 * 不加载 NMS/ProtocolLib、不启动任何 scheduler、不发任何包。
 *
 * ## 反射范围（供 cross-review 复核）
 *
 * 仅 `VirtualEntityHub` 的私有字段 `available`（`java.lang.reflect.Field`，`isAccessible = true`），
 * 读写各一次：`open()` 置 true，`close()` 恢复进入测试前的原值。除此之外无任何反射。
 */
class PacketFurnitureHostDisplayMembersTest {

    // ── 夹具：唯一的反射门闩 ────────────────────────────────────────────

    /**
     * `VirtualEntityHub.available` 的最小开关。
     *
     * 只碰这一个布尔字段；不碰 `displays`/`dirty`/`shown`/`ids` 等成员表。
     */
    private class HubGate {

        private val field = VirtualEntityHub::class.java
            .getDeclaredField("available")
            .apply { isAccessible = true }

        /**
         * 进入测试前的原值：**构造时立刻快照**。
         *
         * 必须 eager，不能 `by lazy`：`@BeforeTest` 会先 [open] 把门闩置真，
         * 若此时才第一次求值，读到的就是 `true`，`close()` 于是"恢复"成 `true`，
         * 门闩永久泄漏、污染后续所有用例。属性初始化在构造期执行，早于 [open]。
         *
         * 声明顺序也重要：`field` 必须先于本行初始化。
         */
        private val original: Boolean = field.getBoolean(VirtualEntityHub)

        /** 置真。可重复调用，恢复目标始终是构造时快照的原值。 */
        fun open() {
            field.setBoolean(VirtualEntityHub, true)
        }

        /**
         * 把门闩显式设成指定值 —— **只改同一个 `available` 字段**，不碰其它成员表。
         *
         * 只给「门闩恢复语义」那条用例用：它需要在同一个测试体内先后构造
         * "入口为 false" 与 "入口为 true" 两个场景，而 `@BeforeTest` 已经 `open()` 过，
         * 无法假定当前值是 false。用本方法显式摆好入口状态，再由新构造的 [HubGate]
         * 快照该状态，才能真正验证 `close()` 恢复的是"快照值"而不是某个常量。
         */
        fun setOpenForFixture(value: Boolean) {
            field.setBoolean(VirtualEntityHub, value)
        }

        /**
         * 恢复构造时快照的原值（幂等）。
         *
         * **不吞异常**：恢复失败必须冒出来 —— 静默失败正是"污染后续用例"的成因。
         * 调用方（`@AfterTest`）用 `try/finally` 保证 Host 仍被清理。
         */
        fun close() {
            field.setBoolean(VirtualEntityHub, original)
        }

        /** 供用例断言「门闩现在是否打开」。 */
        fun isOpen(): Boolean = field.getBoolean(VirtualEntityHub)
    }

    private lateinit var gate: HubGate

    /** 本测试创建过的全部句柄，用于 `finally` 式清理。 */
    private val created = ArrayList<VirtualDisplay>()

    private val worldId: UUID = UUID.fromString("00000000-0000-0000-0000-00000000beef")
    private val owner = "preserve"

    companion object {

        /**
         * `PacketFurnitureHost.export()` 的**全部**导出键（与 production 逐字对应）。
         *
         * 之所以钉住整个集合而不是抽查几个：卸载保身份的判据就是"导出的这条记录一字不差"，
         * 少一个键（例如漏了 `baseY` 或 `hitbox`）在实机上就是重启后位置/碰撞漂移。
         */
        private val EXPECTED_EXPORT_KEYS: Set<String> = linkedSetOf(
            "world", "x", "y", "z",
            "id", "variant", "yaw", "pitch", "baseY",
            "collision", "hitbox", "interaction",
            "visual", "rootKind", "rootUuid", "owner",
        )
    }

    private fun cell(x: Int = 10, y: Int = 64, z: Int = -3) = PacketFurnitureHost.Cell(worldId, x, y, z)

    @BeforeTest
    fun setUp() {
        PacketFurnitureHost.clear()
        // 构造即快照原值；open 在其后，因此快照不会被污染
        gate = HubGate()
        gate.open()
    }

    @AfterTest
    fun tearDown() {
        try {
            // ① 先摘掉所有真实登记的实体（走真实 detach，不触碰 Bukkit）
            for (display in created) runCatching { display.remove() }
            created.clear()
            // ② 恢复门闩原值。构造失败时 gate 未初始化，此处不得再抛新异常去覆盖原错。
            if (::gate.isInitialized) gate.close()
        } finally {
            // ③ 无论如何都清 Host 全局状态，避免用例间串味
            PacketFurnitureHost.clear()
        }
    }

    // ── 构造与登记（真实路径） ──────────────────────────────────────────

    /**
     * 用 production 的 `internal` 构造器造一个真实 [VirtualDisplay]。
     *
     * `Location(null, …)` 只是数据对象，不需要服务端；`VirtualDisplay` 的 init 只做
     * `clone()`，不碰 Bukkit。
     */
    private fun newDisplay(tag: String): VirtualDisplay =
        VirtualDisplay(
            kind = VirtualDisplayKind.ITEM,
            uniqueId = UUID.nameUUIDFromBytes("test-$tag".toByteArray()),
            initialLocation = Location(null, 0.5, 64.5, 0.5),
        ).also { it.label = tag }

    /**
     * 走**真实的** [VirtualEntityHub.attach] 登记。
     *
     * `attach` 的结构是「登记（synchronized）→ 之后才 `Bukkit.getOnlinePlayers()`」，
     * 因此离线时只可能在那一步失败，而登记已经完成。这里只对**那一步的确切来源**放行，
     * 其余异常一律原样抛出（fail loud）：不允许把缺依赖、类初始化故障、版本不匹配
     * 之类的真实问题当成"离线噪声"吞掉。
     */
    private fun register(display: VirtualDisplay) {
        created += display
        try {
            VirtualEntityHub.attach(display)
        } catch (t: Throwable) {
            if (!isOfflineServerAccess(t)) throw t
        }
    }

    /**
     * 判定异常是否**精确**来自「离线环境没有 Bukkit 服务端」。
     *
     * 判据只有一条：`NullPointerException` 且**首个栈帧**是
     * `org.bukkit.Bukkit#getOnlinePlayers`。
     *
     * 为什么必须这么窄：
     * - 放行 `ExceptionInInitializerError` / `NoClassDefFoundError` 会把「缺依赖 / 类初始化故障」
     *   当成离线正常现象，真正的登记失败就被掩盖了；
     * - 靠 message/栈文本里出现 "Bukkit"/"Server" 也不是精确证据（随便一个 NPE 都可能带这两个词）；
     * - 只有「抛出点就是 attach 尾段那一行」才能证明「登记已完成、失败发生在之后的发包准备」。
     *
     * 若某个服务端版本让 `getOnlinePlayers()` 从别的类/方法抛出（例如委托到实现类），
     * 本判据**不会**放行，测试会 fail loud —— 这是刻意的：宁可报错，也不泛化吞异常。
     */
    private fun isOfflineServerAccess(t: Throwable): Boolean {
        if (t !is NullPointerException) return false
        val frame = t.stackTrace.firstOrNull() ?: return false
        return frame.className == "org.bukkit.Bukkit" && frame.methodName == "getOnlinePlayers"
    }

    /** 登记后断言 isValid —— 若不成立说明真实登记没成功，必须 fail loud 而不是降级断言。 */
    private fun assertRegistered(display: VirtualDisplay) {
        assertTrue(
            display.id != VirtualDisplay.UNASSIGNED,
            "真实 attach 必须分配过客户端实体 ID（说明确实走进了登记的 synchronized 块）",
        )
        assertTrue(
            display.isValid,
            "真实 attach 后 isValid 必须为真（Hub 登记失败则本测试的前提不成立）",
        )
        assertTrue(
            VirtualEntityHub.isRegistered(display),
            "Hub 必须真的持有该实体",
        )
    }

    /** 建一条 PLUGIN_PACKET 记录。 */
    private fun seed(cell: PacketFurnitureHost.Cell, id: String = "sail_white") {
        PacketFurnitureHost.register(
            cell = cell,
            furnitureId = id,
            variant = "wall",
            pose = PacketFurnitureHost.Pose(yaw = 90f, pitch = 12.5f, baseY = 64.25),
            collision = listOf(PacketFurnitureHost.Box(0.0, 0.0, 0.0, 1.0, 1.0, 0.0625)),
            interaction = PacketFurnitureHost.Interaction(
                hitbox = PacketFurnitureHost.Box(0.1, 0.1, 0.0, 0.9, 0.9, 0.0625),
                key = "preserve.open",
            ),
            visualSource = PacketFurnitureHost.VisualSource.PLUGIN_PACKET,
            ownerTag = owner,
        )
    }

    /** 挂满两个真实成员，返回它们（detach 前必须非空且 ≥2）。 */
    private fun seedWithTwoMembers(cell: PacketFurnitureHost.Cell): Pair<VirtualDisplay, VirtualDisplay> {
        seed(cell)
        val a = newDisplay("a-${cell.x}")
        val b = newDisplay("b-${cell.x}")
        register(a)
        register(b)
        assertRegistered(a)
        assertRegistered(b)
        assertTrue(PacketFurnitureHost.addDisplay(cell, a), "第一个成员必须通过 production addDisplay 加入")
        assertTrue(PacketFurnitureHost.addDisplay(cell, b), "第二个成员必须通过 production addDisplay 加入")
        val record = assertNotNull(PacketFurnitureHost.lookup(cell))
        assertEquals(2, record.displays.size, "detach 前成员必须真实非空且 ≥2")
        assertSame(a, record.displays[0])
        assertSame(b, record.displays[1])
        return a to b
    }

    // ── 门闩自身：证明 isValid 不是凭空为真 ─────────────────────────────

    @Test
    fun `未登记时 isValid 为假 登记后才为真`() {
        val cell = cell(1, 2, 3)
        seed(cell)
        val display = newDisplay("probe")
        created += display

        // 未经 attach：Hub 表里没有它 → isValid 假 → addDisplay 必须拒绝（不得假成功）
        assertFalse(display.isValid, "未登记的实体不得是 valid")
        assertFalse(
            PacketFurnitureHost.addDisplay(cell, display),
            "未登记实体不得被挂进记录（否则就是假成功）",
        )
        assertEquals(0, assertNotNull(PacketFurnitureHost.lookup(cell)).displays.size)

        // 走真实 attach 后同一实例变为有效
        register(display)
        assertRegistered(display)
        assertTrue(PacketFurnitureHost.addDisplay(cell, display), "登记后必须能挂上")
        assertEquals(1, assertNotNull(PacketFurnitureHost.lookup(cell)).displays.size)
    }

    @Test
    fun `门闩只影响能否新登记 已登记实体的 valid 来自 Hub 表`() {
        val cell = cell(4, 5, 6)
        seed(cell)
        val display = newDisplay("gate")
        register(display)
        assertRegistered(display)

        // 关闭门闩：已登记实体仍然是 valid —— 因为 isValid 只看 Hub 的 displays 表，
        // 不看门闩。这正说明测试里的 valid 不是靠门闩伪造出来的。
        gate.close()
        assertFalse(gate.isOpen(), "门闩应已恢复原值")
        assertTrue(
            VirtualEntityHub.isRegistered(display),
            "isRegistered 只看 Hub 的表，与门闩无关（这正是它不能伪造的原因）",
        )
        assertTrue(display.isValid)

        // 门闩关闭时新登记必须被真实拒绝（attach 的首守卫），进一步证明门闩就是那条路径
        val blocked = newDisplay("gate-blocked")
        created += blocked
        assertNull(
            VirtualEntityHub.attach(blocked),
            "门闩关闭时 attach 必须返回 null",
        )
        assertFalse(blocked.isValid, "未登记的实体不得是 valid")
    }

    // ── 门闩自身的恢复语义（独立于业务断言） ────────────────────────────

    /**
     * 门闩恢复必须**回到构造时的原值**，而不是"恢复成 true"。
     *
     * 这条用例专门锁 `by lazy` 那个缺陷：`@BeforeTest` 先 `open()` 再首次求值 `original`，
     * 会把恢复目标污染成 `true`，于是 `close()` 什么也没恢复，后续用例全部跑在
     * "门闩被打开"的污染状态下（表现为看似通过、实则前提已假）。
     *
     * 本用例自带独立的门闩实例，不依赖 `this.gate`，因此可在任意入口状态下自证。
     *
     * ## 为什么要先显式摆入口状态
     *
     * `@BeforeTest` 已经 `gate.open()`，所以用例执行时 `available` **本来就是 true**；
     * 若直接 `HubGate()` 再断言 "应为 false"，那条断言必假。因此这里先用
     * [HubGate.setOpenForFixture] 把入口显式摆成目标值，再新建门闩去快照它。
     *
     * ## 恢复义务
     *
     * 恢复依据是**外层 `gate` 构造时快照的真实入口值**（不是常量 false）；
     * 且放在 `finally` 里 —— 断言失败也必须恢复，否则污染后续用例。
     */
    @Test
    fun `门闩恢复回构造时原值 多次 open 也不污染`() {
        try {
            // ① 入口为 false 的场景：显式摆好 → 新门闩快照 false
            gate.setOpenForFixture(false)
            val probe = HubGate()
            assertFalse(probe.isOpen(), "显式置 false 后，新门闩应快照到 false")

            // 反复 open 后 close，必须回到快照值 false（这正是 by lazy 缺陷的反例）
            probe.open()
            probe.open()
            probe.open()
            assertTrue(probe.isOpen(), "open 后应为 true")
            probe.close()
            assertFalse(probe.isOpen(), "多次 open 后 close 必须回到快照值 false")

            // ② 入口为 true 的场景：显式摆好 → 新门闩快照 true
            gate.setOpenForFixture(true)
            val fromTrue = HubGate()
            assertTrue(fromTrue.isOpen(), "显式置 true 后，新门闩应快照到 true")
            fromTrue.close()
            assertTrue(fromTrue.isOpen(), "快照值为 true 时 close 必须恢复成 true（不得擅自改成 false）")
        } finally {
            // ③ 恢复真实入口值（外层 gate 构造时的快照），失败也必须执行
            gate.close()
        }
    }

    // ── 异常收窄判据自身的纯 helper 用例 ──────────────────────────────

    /**
     * 只锁 [isOfflineServerAccess] 这个**纯判据**：接受「来自 `Bukkit.getOnlinePlayers` 的 NPE」，
     * 拒绝其它一切来源。
     *
     * ⚠️ 本用例**不等于**运行真实 Bukkit：它不加载服务端、不调用任何 Bukkit 方法，
     * 只是用人工构造的 `StackTraceElement` 喂判据。真实环境里那条 NPE 是否真的从这个
     * 栈帧抛出，只能在实机/集成测试中确认；本用例保证的是「判据不会被放宽成泛化吞异常」。
     */
    @Test
    fun `离线判据只接受 Bukkit getOnlinePlayers 首帧的 NPE`() {
        // ① 伪造同来源 NPE：首帧精确指向 org.bukkit.Bukkit#getOnlinePlayers → 接受
        val genuine = NullPointerException("no server").apply {
            stackTrace = arrayOf(
                StackTraceElement("org.bukkit.Bukkit", "getOnlinePlayers", "Bukkit.java", 128),
                StackTraceElement("com.linmumua.mucreate.virtual.VirtualEntityHub", "attach", "VirtualEntityHub.kt", 281),
            )
        }
        assertTrue(isOfflineServerAccess(genuine), "来自 Bukkit.getOnlinePlayers 的 NPE 必须被接受")

        // ② 同样的 NPE 但首帧不是那个方法 → 拒绝
        val otherNpe = NullPointerException("elsewhere").apply {
            stackTrace = arrayOf(
                StackTraceElement("com.linmumua.mucreate.virtual.VirtualEntityHub", "attach", "VirtualEntityHub.kt", 275),
            )
        }
        assertFalse(isOfflineServerAccess(otherNpe), "非 getOnlinePlayers 首帧的 NPE 必须被拒绝")

        // ③ 空栈帧 → 拒绝（不能因为拿不到证据就放行）
        assertFalse(
            isOfflineServerAccess(NullPointerException("no trace").apply { stackTrace = emptyArray() }),
            "没有栈帧的 NPE 必须被拒绝",
        )

        // ④ 类名对、方法名错 → 拒绝
        assertFalse(
            isOfflineServerAccess(
                NullPointerException("wrong method").apply {
                    stackTrace = arrayOf(StackTraceElement("org.bukkit.Bukkit", "getServer", "Bukkit.java", 100))
                },
            ),
            "Bukkit 的其它方法抛出的 NPE 不得被接受",
        )

        // ⑤ LinkageError / 初始化故障 / 不支持 / 非法状态一律拒绝（旧实现曾无条件放行前两类）
        assertFalse(isOfflineServerAccess(NoClassDefFoundError("org/bukkit/Bukkit")), "NoClassDefFoundError 必须被拒绝")
        assertFalse(
            isOfflineServerAccess(ExceptionInInitializerError(RuntimeException("init failed"))),
            "ExceptionInInitializerError 必须被拒绝",
        )
        assertFalse(isOfflineServerAccess(UnsupportedOperationException("no server")), "UnsupportedOperationException 必须被拒绝")
        assertFalse(isOfflineServerAccess(IllegalStateException("no server")), "IllegalStateException 必须被拒绝")
        assertFalse(isOfflineServerAccess(RuntimeException("no server")), "普通 RuntimeException 必须被拒绝")
    }

    // ── 核心：detachDisplays 摘视觉、保身份 ────────────────────────────

    @Test
    fun `detachDisplays 返回同一组真实句柄 并清空成员但保留身份`() {
        val cell = cell(10, 64, -3)
        val (a, b) = seedWithTwoMembers(cell)
        val rootUuid = UUID.fromString("11111111-2222-3333-4444-555555555555")
        assertTrue(PacketFurnitureHost.observeRealRoot(cell, rootUuid, owner))
        val before = assertNotNull(PacketFurnitureHost.lookup(cell))

        // detach 之前的整条导出记录（export 不含 displays，所以前后必须逐键相同）
        val beforeExport = assertNotNull(
            PacketFurnitureHost.export().singleOrNull { it["x"] == cell.x && it["y"] == cell.y && it["z"] == cell.z },
            "detach 前 export 必须包含该格",
        )

        val detached = PacketFurnitureHost.detachDisplays(cell, owner)

        // ① 返回的正是那两个真实句柄（同一实例，不是重建）
        assertEquals(2, detached.size, "必须返回全部真实成员")
        assertSame(a, detached[0], "返回的必须是原句柄实例")
        assertSame(b, detached[1])

        // ② 成员被清空
        val after = assertNotNull(PacketFurnitureHost.lookup(cell))
        assertTrue(after.displays.isEmpty(), "detach 后成员必须清空")
        assertSame(before, after, "必须是同一条记录对象，不能重建")

        // ③ 身份与全部持久字段完全保留
        assertEquals("sail_white", after.furnitureId)
        assertEquals("wall", after.variant)
        assertEquals(90f, after.pose.yaw)
        assertEquals(12.5f, after.pose.pitch)
        assertEquals(64.25, after.pose.baseY)
        assertEquals(1, after.collision.size)
        assertEquals(0.0625, after.collision[0].maxZ)
        assertEquals("preserve.open", after.interaction.key)
        assertNotNull(after.interaction.hitbox)
        assertEquals(PacketFurnitureHost.VisualSource.PLUGIN_PACKET, after.visualSource)
        assertEquals(owner, after.ownerTag)

        // ④ 真实根认领不动
        assertEquals(PacketFurnitureHost.RootKind.REAL_ENTITY, after.rootKind)
        assertEquals(rootUuid, after.rootUuid)
        assertTrue(PacketFurnitureHost.owns(rootUuid), "detach 不得解除 UUID 认领")
        assertEquals(cell, PacketFurnitureHost.cellOfRoot(rootUuid))
        assertEquals(owner, PacketFurnitureHost.ownerOfRoot(rootUuid))

        // ⑤ export 整条记录逐键不变（锁住全部 16 个键，而不是抽查 6 个）
        val afterExport = assertNotNull(
            PacketFurnitureHost.export().singleOrNull { it["x"] == cell.x && it["y"] == cell.y && it["z"] == cell.z },
            "detach 后 export 必须仍包含该格（否则重启后身份丢失）",
        )
        assertEquals(EXPECTED_EXPORT_KEYS, afterExport.keys, "导出键集合必须与契约一致")
        assertEquals(beforeExport, afterExport, "detach 前后整条导出记录必须逐键完全相同")
        // 逐键再点一次名，失败时能直接看出是哪个字段漂了
        for (key in EXPECTED_EXPORT_KEYS) {
            assertEquals(beforeExport[key], afterExport[key], "导出字段 $key 在 detach 后发生了变化")
        }
    }

    @Test
    fun `第二次 detachDisplays 幂等返回空`() {
        val cell = cell(11, 64, -3)
        seedWithTwoMembers(cell)

        val first = PacketFurnitureHost.detachDisplays(cell, owner)
        val second = PacketFurnitureHost.detachDisplays(cell, owner)

        assertEquals(2, first.size)
        assertTrue(second.isEmpty(), "成员已摘空，第二次必须返回空")
        assertNotNull(PacketFurnitureHost.lookup(cell), "幂等调用不得删除记录")
    }

    @Test
    fun `归属不符时非空成员集合零改动`() {
        val cell = cell(12, 64, -3)
        seedWithTwoMembers(cell)

        val detached = PacketFurnitureHost.detachDisplays(cell, "someone-else")

        assertTrue(detached.isEmpty(), "归属不符必须返回空")
        val record = assertNotNull(PacketFurnitureHost.lookup(cell))
        assertEquals(2, record.displays.size, "归属不符时成员集合必须原样保留")
        assertEquals(owner, record.ownerTag, "归属不得被改写")
        assertTrue(
            PacketFurnitureHost.lastFailure?.contains("拒绝") == true,
            "必须留下拒绝原因：${PacketFurnitureHost.lastFailure}",
        )
    }

    // ── 对照：真正拆除才删身份 ────────────────────────────────────────

    @Test
    fun `重新挂新成员后 release 删记录并解除根认领`() {
        val cell = cell(20, 70, -3)
        seedWithTwoMembers(cell)
        val rootUuid = UUID.fromString("99999999-8888-7777-6666-555555555555")
        assertTrue(PacketFurnitureHost.observeRealRoot(cell, rootUuid, owner))

        // 卸载：摘视觉，身份留下
        val detached = PacketFurnitureHost.detachDisplays(cell, owner)
        assertEquals(2, detached.size)
        for (display in detached) runCatching { display.remove() }
        assertNotNull(PacketFurnitureHost.lookup(cell), "卸载后记录必须仍在")

        // 重载：按原身份挂上**新的**真实成员
        val c = newDisplay("c-${cell.x}")
        val d = newDisplay("d-${cell.x}")
        register(c)
        register(d)
        assertRegistered(c)
        assertRegistered(d)
        assertTrue(PacketFurnitureHost.addDisplay(cell, c))
        assertTrue(PacketFurnitureHost.addDisplay(cell, d))
        assertEquals(2, assertNotNull(PacketFurnitureHost.lookup(cell)).displays.size)

        // 真正拆除：删记录 + 解除根认领
        val released = PacketFurnitureHost.release(cell, owner)

        assertEquals(2, released.size, "拆除必须交还当前成员")
        assertSame(c, released[0])
        assertSame(d, released[1])
        assertNull(PacketFurnitureHost.lookup(cell), "release 必须删除记录")
        assertFalse(PacketFurnitureHost.owns(rootUuid), "release 必须解除 UUID 认领")
        assertNull(PacketFurnitureHost.cellOfRoot(rootUuid))
        assertNull(PacketFurnitureHost.ownerOfRoot(rootUuid))
        assertTrue(
            PacketFurnitureHost.export().none { it["id"] == "sail_white" },
            "拆除后 export 不得再包含该格",
        )
    }

    @Test
    fun `removeDisplay 非空分支只摘一个 另一个仍在`() {
        val cell = cell(30, 80, -3)
        val (a, b) = seedWithTwoMembers(cell)

        assertTrue(PacketFurnitureHost.removeDisplay(cell, a), "已挂上的成员必须能摘掉")
        val record = assertNotNull(PacketFurnitureHost.lookup(cell))
        assertEquals(1, record.displays.size, "只应摘掉一个")
        assertSame(b, record.displays[0], "剩下的必须是另一个句柄")

        // 重复摘同一个必须返回 false 且不改动
        assertFalse(PacketFurnitureHost.removeDisplay(cell, a), "重复摘同一句柄必须返回 false")
        assertEquals(1, assertNotNull(PacketFurnitureHost.lookup(cell)).displays.size)
    }

    @Test
    fun `CE 视觉来源的格位拒绝挂插件成员`() {
        val cell = cell(40, 90, -3)
        PacketFurnitureHost.register(
            cell = cell,
            furnitureId = "belt",
            variant = null,
            pose = PacketFurnitureHost.Pose(yaw = 0f),
            visualSource = PacketFurnitureHost.VisualSource.CRAFTENGINE,
            ownerTag = "logistics",
        )
        val display = newDisplay("ce-cell")
        register(display)
        assertRegistered(display)

        assertFalse(
            PacketFurnitureHost.addDisplay(cell, display),
            "CE 已发包的格位不得再挂插件视觉（否则两层模型互相闪）",
        )
        assertEquals(0, assertNotNull(PacketFurnitureHost.lookup(cell)).displays.size)
    }
}
