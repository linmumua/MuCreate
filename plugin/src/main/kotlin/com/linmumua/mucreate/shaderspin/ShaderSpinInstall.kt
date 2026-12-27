package com.linmumua.mucreate.shaderspin

import com.linmumua.mucreate.resource.CraftEngineResources
import org.bukkit.plugin.Plugin
import java.io.File
import java.util.logging.Logger

/**
 * 实验着色器 `item.vsh` 的**显式安装开关**。
 *
 * ## 为什么默认不释放
 *
 * `assets/minecraft/shaders/core/item.vsh` 是全服**所有物品**共用的核心着色器。
 * 它不是本插件的私有资源：
 * - ArcMenu 等资源包也提供同名文件（带自己的 `#include <arcmenu:...>` 与菜单/悬停逻辑）；
 * - 客户端只会加载**优先级最高的那一份**，谁赢由资源包顺序决定，不报错、不提示。
 *
 * 所以「随 CE 资源包一起释放」= 在用户不知情的情况下把别人的核心着色器顶掉，
 * 且下一次 `/ce reload all` 全服立刻生效。这不可接受：
 * **实验能力必须显式开启，且可完整回退。**
 *
 * ## 三种状态
 *
 * | 状态 | 磁盘 | 开关 | 客户端行为 |
 * | --- | --- | --- | --- |
 * | 未安装（默认） | 无该文件 | 关 | 用原版 / 其它资源包的 item.vsh，齿轮静止 |
 * | 已安装 | 本插件的 item.vsh | 开 | 测试齿轮自转 |
 * | 已回退 | 无该文件 | 关 | 同「未安装」 |
 *
 * ## 冲突处理：拒绝而不是覆盖
 *
 * `install` 只在目标**不存在**（或已是我们这份内容）时才落盘。
 * 目标已存在且内容不同 → 备份到 `plugins/MuCreate/shaderspin/backup/item.vsh`、
 * 保持原文件不动、明确报冲突。绝不静默覆盖别的资源包或服主自改的文件。
 *
 * @author linmumua
 */
object ShaderSpinInstall {

    /** 开关文件（相对插件数据目录）。存在 = 允许释放 / 已安装。 */
    private const val FLAG = "shaderspin/installed.flag"

    /** 冲突时的备份位置（相对插件数据目录，**不在** CE 扫描目录里）。 */
    private const val BACKUP = "shaderspin/backup/item.vsh"

    /** jar 内该文件的完整资源路径。 */
    private const val JAR_RESOURCE = "craftengine/create/${ShaderSpinShader.BUNDLE_REL}"

    /** 该 CE 包内路径是否受本开关管辖。纯逻辑，单测直接调用。 */
    fun isGated(rel: String): Boolean = rel == ShaderSpinShader.BUNDLE_REL

    /**
     * 本次释放是否允许写这个文件。纯逻辑，单测直接调用。
     *
     * @param enabled [isEnabled] 的结果（显式安装过才为 true）
     */
    fun mayRelease(rel: String, enabled: Boolean): Boolean = !isGated(rel) || enabled

    /** 开关状态：只有显式 install 过才为 true。 */
    fun isEnabled(plugin: Plugin): Boolean = File(plugin.dataFolder, FLAG).isFile

    private fun setEnabled(plugin: Plugin, on: Boolean) {
        val flag = File(plugin.dataFolder, FLAG)
        if (on) {
            flag.parentFile?.mkdirs()
            flag.writeText("installed\n", Charsets.UTF_8)
        } else if (flag.isFile) {
            flag.delete()
        }
    }

    /** 目标文件（CE 资源包里的 item.vsh）。 */
    private fun targetFile(plugin: Plugin): File =
        File(CraftEngineResources.targetDir(plugin), ShaderSpinShader.BUNDLE_REL)

    /**
     * 显式安装：把 jar 内这份 item.vsh 落到 CE 资源包目录，并打开开关。
     *
     * 目标已存在且内容不同 → **拒绝覆盖**，只备份 + 报冲突。
     */
    fun install(plugin: Plugin, logger: Logger): List<String> {
        val out = ArrayList<String>(6)
        val bytes = runCatching { plugin.getResource(JAR_RESOURCE)?.use { it.readBytes() } }.getOrNull()
        if (bytes == null) {
            out += "§cjar 内缺少实验着色器 $JAR_RESOURCE（构建未打包？）"
            return out
        }
        val target = targetFile(plugin)
        if (target.isFile) {
            val existing = runCatching { target.readBytes() }.getOrNull()
            when {
                existing != null && existing.contentEquals(bytes) -> {
                    setEnabled(plugin, true)
                    out += "§a实验着色器已就位（内容与 jar 一致）：§f${target.path}"
                    out += "§7开关已打开；如客户端还没生效，执行 §f/ce reload all"
                    return out
                }

                existing == null -> {
                    out += "§c目标文件存在但读不出来：§f${target.path}§c（权限/占位目录？），未做任何改动"
                    return out
                }

                else -> {
                    val backup = File(plugin.dataFolder, BACKUP)
                    val saved = runCatching {
                        backup.parentFile?.mkdirs()
                        backup.writeBytes(existing)
                        true
                    }.getOrDefault(false)
                    out += "§c目标位置已有一份**不同的** item.vsh，拒绝覆盖：§f${target.path}"
                    out += if (saved) {
                        "§7现有内容已备份到 §f${backup.path}§7（可随时手工还原）"
                    } else {
                        "§7备份失败（写不进 ${backup.path}），原文件保持原样"
                    }
                    out += "§e这份文件可能来自 ArcMenu / 其它资源包 / 服主自改；" +
                        "覆盖它会静默改变**全服所有物品**的渲染，必须由你决定。"
                    out += "§7确认要用实验版替换：先手工移走该文件，再执行 §f/mucreate shaderspin install"
                    logger.warning("[spin] 拒绝覆盖已有的 ${target.path}（已备份=${saved}）")
                    return out
                }
            }
        }
        val written = runCatching {
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
            true
        }.getOrDefault(false)
        if (!written) {
            out += "§c写入失败：§f${target.path}§c（检查目录权限），开关未打开"
            return out
        }
        setEnabled(plugin, true)
        out += "§a已安装实验着色器：§f${target.path}"
        out += "§e执行 §f/ce reload all§e 让客户端加载；之后 §f/mucreate shaderspin§e 放一个测试齿轮"
        logger.info("[spin] 已安装实验 item.vsh → ${target.path}")
        return out
    }

    /**
     * 回退：删掉本插件安装的那份 item.vsh 并关掉开关。
     *
     * 只删「内容与 jar 一致」的文件 —— 内容不同说明不是我们装的（或已被改过），
     * 这时只关开关、不动文件，避免删掉别人的东西。
     */
    fun uninstall(plugin: Plugin, logger: Logger): List<String> {
        val out = ArrayList<String>(5)
        val target = targetFile(plugin)
        val enabled = isEnabled(plugin)
        if (!target.isFile) {
            setEnabled(plugin, false)
            out += if (enabled) "§a已关闭实验着色器开关（磁盘上没有该文件，无需删除）" else "§7实验着色器本来就没安装"
            return out
        }
        val bytes = runCatching { plugin.getResource(JAR_RESOURCE)?.use { it.readBytes() } }.getOrNull()
        val existing = runCatching { target.readBytes() }.getOrNull()
        val ours = bytes != null && existing != null && existing.contentEquals(bytes)
        if (!ours) {
            setEnabled(plugin, false)
            out += "§c磁盘上的 item.vsh 与 jar 里的实验版不一致（可能是别的资源包或你手改的），**不删除**：§f${target.path}"
            out += "§7开关已关闭，本插件不再释放/改写它；要还原请自行处理该文件"
            logger.warning("[spin] 回退时发现 ${target.path} 与 jar 内容不同，保留文件只关开关")
            return out
        }
        val deleted = runCatching { target.delete() }.getOrDefault(false)
        setEnabled(plugin, false)
        if (!deleted) {
            out += "§c删除失败：§f${target.path}§c，开关已关闭（下次启动不会再释放它）"
            return out
        }
        out += "§a已移除实验着色器并关闭开关：§f${target.path}"
        out += "§e执行 §f/ce reload all§e 让客户端回到原版 item.vsh（齿轮会静止但仍可见）"
        logger.info("[spin] 已移除实验 item.vsh → ${target.path}")
        return out
    }
}
