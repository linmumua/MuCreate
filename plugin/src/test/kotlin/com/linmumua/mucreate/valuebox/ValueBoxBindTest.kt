package com.linmumua.mucreate.valuebox

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `ValueBoxFeature.ensureApi` 的绑定决策纯函数 [decideApiBind]。
 *
 * 重点钉住「ArcMenu reload / 重启换了新的服务实例后必须重绑」这条关键逻辑：
 * 旧实现 `api?.let { return it }` 永久缓存，换实例后不会重新 registerApplication，
 * 调值彻底失效。本测试保证：
 * - 实例不一致 → REBIND（先解绑旧句柄再重绑）；
 * - 实例一致且有句柄 → REUSE（不重复注册）；
 * - 实例一致但句柄丢失 → REGISTER（补注册）。
 */
class ValueBoxBindTest {

    private val a = Any()
    private val b = Any()

    @Test
    fun `没有 owner 时返回 NO_OWNER`() {
        assertEquals(ApiBindAction.NO_OWNER, decideApiBind(false, null, null, false))
        // 就算服务/缓存都在，没有 owner 也不能绑定
        assertEquals(ApiBindAction.NO_OWNER, decideApiBind(false, a, a, true))
    }

    @Test
    fun `服务未注册时返回 NO_SERVICE`() {
        assertEquals(ApiBindAction.NO_SERVICE, decideApiBind(true, null, null, false))
        assertEquals(ApiBindAction.NO_SERVICE, decideApiBind(true, null, a, true))
    }

    @Test
    fun `无缓存实例且服务已注册时首次注册`() {
        assertEquals(ApiBindAction.REGISTER, decideApiBind(true, a, null, false))
    }

    @Test
    fun `服务实例与缓存一致且有句柄时复用`() {
        assertEquals(ApiBindAction.REUSE, decideApiBind(true, a, a, true))
    }

    @Test
    fun `服务实例与缓存一致但句柄缺失时补注册`() {
        assertEquals(ApiBindAction.REGISTER, decideApiBind(true, a, a, false))
    }

    @Test
    fun `服务实例更换时必须重绑`() {
        // ArcMenu reload / 重启换了新实现：即使旧句柄还在，也必须 REBIND 而不是复用旧实例
        assertEquals(ApiBindAction.REBIND, decideApiBind(true, b, a, true))
        assertEquals(ApiBindAction.REBIND, decideApiBind(true, b, a, false))
    }

    @Test
    fun `已有会话时不再重复 openApplication`() {
        // 修复「点一下跳出很多面板」：同一玩家已有会话 → 拒绝再次打开；没有才允许
        assertEquals(false, shouldOpenApplication(true))
        assertEquals(true, shouldOpenApplication(false))
    }

    @Test
    fun `非 MOUSE 指针模式才需要临时切到 MOUSE`() {
        // 触控模式不锁相机、不画光标 → 面板随视角漂、无指针；需要临时切到 MOUSE。
        assertEquals(PointerModeSwitch.FORCE_MOUSE, decidePointerModeSwitch("TOUCH"))
        assertEquals(PointerModeSwitch.FORCE_MOUSE, decidePointerModeSwitch("VISION"))
        // 已是 MOUSE 不能平白再写一次偏好
        assertEquals(PointerModeSwitch.NONE, decidePointerModeSwitch("MOUSE"))
        assertEquals(PointerModeSwitch.NONE, decidePointerModeSwitch("mouse"))
        // 拿不到模式时保守不动
        assertEquals(PointerModeSwitch.NONE, decidePointerModeSwitch(null))
    }

    @Test
    fun `重复打开决策：打开宽限期内一律忽略、残留才清后重开`() {
        val id = "mucreate:valuebox"
        // 无会话 → 正常打开
        assertEquals(DuplicateOpenAction.OPEN, decideDuplicateOpen(false, null, id, 0L, 0L, 1500L))
        // 同一次右键触发两次：第二次仍在宽限期内（active 还没登记）→ 忽略，绝不叠面板
        assertEquals(DuplicateOpenAction.IGNORE, decideDuplicateOpen(true, null, id, 1000L, 1200L, 1500L))
        // 已是本应用 active → 忽略
        assertEquals(DuplicateOpenAction.IGNORE, decideDuplicateOpen(true, id, id, 0L, 99_999L, 1500L))
        // 过了宽限期且 ArcMenu 已无本应用（active=null）→ 视为守卫残留，清后重开
        assertEquals(DuplicateOpenAction.CLEAR_STALE_AND_OPEN, decideDuplicateOpen(true, null, id, 0L, 5000L, 1500L))
        // 过了宽限期但 active 是别的应用（!= 本应用）→ 同样按残留清掉
        assertEquals(DuplicateOpenAction.CLEAR_STALE_AND_OPEN, decideDuplicateOpen(true, "other:app", id, 0L, 5000L, 1500L))
    }

    @Test
    fun `重复打开不会永久卡住：丢失打开时间(since=0)也必须清后重开`() {
        val id = "mucreate:valuebox"
        // openPlayers 有残留但 openedAt 丢了（since=0）：必须立即 CLEAR_STALE_AND_OPEN，
        // 旧逻辑用 now 兜底当 since → now-since=0<grace → 永远 IGNORE（永久卡死）。这里钉住不再卡。
        assertEquals(DuplicateOpenAction.CLEAR_STALE_AND_OPEN, decideDuplicateOpen(true, null, id, 0L, 10L, 1500L))
        assertEquals(DuplicateOpenAction.CLEAR_STALE_AND_OPEN, decideDuplicateOpen(true, "other:app", id, 0L, 10L, 1500L))
        // 但仍处有效宽限期内（since 有效且未超时）→ 忽略，避免同一次右键第二次事件叠面板
        assertEquals(DuplicateOpenAction.IGNORE, decideDuplicateOpen(true, null, id, 900L, 1000L, 1500L))
    }
}
