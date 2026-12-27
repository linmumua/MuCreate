package com.linmumua.mucreate.valuebox

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 本轮「打开延迟」与「打开即关」两个修复点的纯函数单测：
 * - [decideRegistrationReuse]：每玩家菜单注册「注册一次、复用多次」，只有失效才重注册；
 * - [decideSessionClose]：用每会话唯一 token 区分「当前会话关闭」与「被顶替旧会话的迟到关闭」。
 *
 * 只引用同文件的顶层纯函数（不加载引用 ArcMenu 类型的 `ValueBoxFeature` 对象），与 ValueBoxOutcomeTest 同口径。
 */
class ValueBoxRegistrationTest {

    @Test
    fun `注册复用：已有且仍注册则复用，否则重注册`() {
        assertEquals(RegistrationReuse.REUSE, decideRegistrationReuse(existingPresent = true, existingRegistered = true))
        // 没有缓存 → 必须注册
        assertEquals(RegistrationReuse.REGISTER, decideRegistrationReuse(existingPresent = false, existingRegistered = false))
        // 有缓存但已失效（ArcMenu reload 后 isRegistered=false）→ 重注册
        assertEquals(RegistrationReuse.REGISTER, decideRegistrationReuse(existingPresent = true, existingRegistered = false))
        // 无缓存却声称已注册（不一致）→ 保守重注册
        assertEquals(RegistrationReuse.REGISTER, decideRegistrationReuse(existingPresent = false, existingRegistered = true))
    }

    @Test
    fun `会话关闭：token 一致才处理，不一致的旧会话迟到关闭被忽略`() {
        val current = UUID.randomUUID()
        val stale = UUID.randomUUID()
        // 当前会话尚未拿到 token → 保守按当前会话处理
        assertEquals(SessionCloseAction.HANDLE, decideSessionClose(currentToken = null, closingToken = current))
        // token 一致 → 是当前会话的关闭，正常处理
        assertEquals(SessionCloseAction.HANDLE, decideSessionClose(currentToken = current, closingToken = current))
        // token 不一致 → 旧会话迟到的关闭，必须忽略（否则会误关当前会话 = 打开即关）
        assertEquals(SessionCloseAction.IGNORE_STALE, decideSessionClose(currentToken = current, closingToken = stale))
    }
}
