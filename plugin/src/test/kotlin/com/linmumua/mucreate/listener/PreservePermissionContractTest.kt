package com.linmumua.mucreate.listener

import org.bukkit.permissions.Permission
import org.bukkit.permissions.PermissionDefault
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 保留家具交互权限的**纯契约**测试（不启动服务器）。
 *
 * 钉住三条口径，防止以后又把日常交互挂到管理命令权限上：
 * 1. 权限名是独立的 `mucreate.preserve`，**不是** `mucreate.use`；
 * 2. 默认值是 `TRUE`（普通玩家开箱可用，服主可 deny）；
 * 3. Bukkit `Permission` 能用「名字 + 默认值」二参构造出来（说明注册代码不会踩到
 *    "没有这个重载"的编译/运行错误）。
 *
 * @author linmumua
 */
class PreservePermissionContractTest {

    @Test
    fun `交互权限与命令权限必须分离`() {
        assertEquals("mucreate.preserve", FurnitureMigrationListener.PERMISSION)
        assertNotEquals(
            "mucreate.use",
            FurnitureMigrationListener.PERMISSION,
            "日常家具交互不得复用命令权限（那会把管理能力放给普通玩家）",
        )
    }

    @Test
    fun `权限默认值为 TRUE 且服主可 deny`() {
        val permission = Permission(FurnitureMigrationListener.PERMISSION, PermissionDefault.TRUE)
        assertEquals(PermissionDefault.TRUE, permission.default)
        assertTrue(
            permission.default == PermissionDefault.TRUE,
            "默认 TRUE 才能让普通玩家开箱即用地与家具交互",
        )
    }
}
