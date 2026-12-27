package com.linmumua.mucreate.resource

import com.linmumua.mucreate.virtual.PacketFurnitureHost
import org.bukkit.plugin.Plugin
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.logging.Logger

/**
 * [PacketFurnitureHost] 记录的落盘与恢复。
 *
 * 为什么落盘放在这里而不是 `virtual/`：Host 自己只保证「导出的数据足以无损还原」，
 * 落盘位置、格式、升级与备份属于资源管理范围（Host 的 KDoc 里写明由本模块负责）。
 * 本类因此不持有任何世界对象，只做 `export()` ↔ YAML ↔ `restore()`。
 *
 * ## 所有权必须严格
 *
 * `restore()` 只按记录里的 `owner`（ownerTag）与 `rootUuid` 认领；恢复时若同一 UUID
 * 已被另一个 ownerTag 占用，Host 会拒绝改主（见 `PacketFurnitureHost.restore`）。
 * 因此这里**不做**任何「按物品名 / 附近位置」的猜测性认领 —— 那会把别的插件或玩家的
 * 家具算成本插件的。
 *
 * ## 展示实体不持久化
 *
 * 虚拟实体本身不可持久化，恢复后由各模块重建；这里只还原身份/格位/姿态/碰撞/交互。
 *
 * 运行期 YAML 只走 SnakeYAML（[CeYaml]）。
 *
 * @author linmumua
 */
object FurnitureHostStore {

    /** 落盘文件名（插件数据目录下）。 */
    const val FILE_NAME = "furniture-host.yml"

    private const val FORMAT = 1
    private const val KEY_FORMAT = "format"
    private const val KEY_RECORDS = "records"

    fun fileOf(plugin: Plugin): File = File(plugin.dataFolder, FILE_NAME)

    /**
     * 导出并落盘。
     *
     * @return 写入的条数；失败返回 `null` 并由调用方记日志（不静默）
     */
    fun save(plugin: Plugin, logger: Logger): Int? {
        val rows = PacketFurnitureHost.export()
        val root = LinkedHashMap<String, Any?>()
        root[KEY_FORMAT] = FORMAT
        root[KEY_RECORDS] = rows
        val file = fileOf(plugin)
        val tmp = File(file.parentFile, "$FILE_NAME.tmp")
        return runCatching {
            tmp.parentFile?.mkdirs()
            tmp.writeText(CeYaml.dump(root), Charsets.UTF_8)
            runCatching {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
                )
            }.onFailure {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            rows.size
        }.getOrElse { e ->
            logger.warning("[host] 家具托管记录写入失败 ${file.path}: ${e.message}")
            null
        }
    }

    /**
     * 读盘并恢复。
     *
     * 文件不存在（首次安装）返回 0；格式不认识或损坏时**不恢复任何记录**并告警，
     * 而不是拿半份数据去占格。
     *
     * @return 恢复成功的条数
     */
    fun restore(plugin: Plugin, logger: Logger): Int {
        val file = fileOf(plugin)
        if (!file.isFile) return 0
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (text == null) {
            logger.warning("[host] 家具托管记录读取失败：${file.path}")
            return 0
        }
        val root = CeYaml.loadMap(text)
        if (root == null) {
            logger.warning("[host] 家具托管记录无法解析（损坏？）：${file.path}；本次不恢复任何记录")
            return 0
        }
        val format = (root[KEY_FORMAT] as? Number)?.toInt()
        if (format != FORMAT) {
            logger.warning("[host] 家具托管记录格式为 $format（期望 $FORMAT），本次不恢复任何记录")
            return 0
        }
        val raw = root[KEY_RECORDS] as? List<*> ?: return 0
        val rows = raw.mapNotNull { it as? Map<*, *> }
        if (rows.size != raw.size) {
            logger.warning("[host] 家具托管记录里有 ${raw.size - rows.size} 条不是映射，已跳过")
        }
        val restored = PacketFurnitureHost.restore(rows)
        if (restored != rows.size) {
            logger.warning("[host] 家具托管记录只恢复了 $restored/${rows.size} 条（其余条目数据不合法，见 PacketFurnitureHost.lastFailure）")
        }
        return restored
    }
}
