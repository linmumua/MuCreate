package com.linmumua.mucreate.resource

import org.bukkit.plugin.Plugin
import java.io.File
import java.lang.reflect.Proxy
import java.util.logging.Logger

/**
 * 测试用假插件：只提供 `dataFolder`（迁移清单/进度文件都写在这里）。
 *
 * 用 `Proxy` 而不是 mock 框架：本项目的测试一律不引第三方 mock 库。
 *
 * @author linmumua
 */
class FakePlugin(root: File) {

    val plugin: Plugin

    val logger: Logger = Logger.getLogger("SailMigrationGateTest")

    init {
        val dataFolder = File(root, "plugins/MuCreate").also { it.mkdirs() }
        plugin = Proxy.newProxyInstance(
            Plugin::class.java.classLoader,
            arrayOf(Plugin::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getDataFolder" -> dataFolder
                "getName" -> "MuCreate"
                "toString" -> "FakePlugin"
                "hashCode" -> 1
                "equals" -> false
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Double.TYPE -> 0.0
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as Plugin
    }
}
