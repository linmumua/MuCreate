package com.linmumua.mucreate.listener

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.sail.SailDisplay
import com.linmumua.mucreate.sail.SailRegistry
import com.linmumua.mucreate.virtual.PacketFurnitureHost
import com.linmumua.mucreate.virtual.VirtualEntityHub
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.event.world.WorldUnloadEvent

/**
 * 世界 / 区块生命周期上的**公共**清理与恢复：把「家具托管记录」「帆视觉」「帆登记」
 * 跟虚拟实体一起处理，避免世界重载或区块重载后留下幽灵。
 *
 * 为什么必须补这一层：[VirtualEntityHub] 自己的 `SyncListener` 只摘虚拟实体，
 * 它不知道 [PacketFurnitureHost] 里还有一张「格 → 家具记录」表，也不知道帆模块
 * 有 [SailDisplay] / [SailRegistry] 两份缓存。
 *
 * ## 世界卸载
 *
 * `World` 对象作废，同名世界重载会拿到**另一个**实例：家具记录里的 `Cell` 用 `world.uid`，
 * 同名世界 uid 相同，于是旧记录会「命中」新世界却指向已失效的成员 → 视觉永不出现且无人回收。
 * ## 世界卸载的唯一正确口径：**摘视觉、保身份**
 *
 * 运行期卸载只能摘掉"视觉成员"，**绝不能删身份来源**：
 *
 * | 对象 | 身份存在哪 | 卸载时该做什么 |
 * |---|---|---|
 * | 零碰撞家具（桌布/窗/栅栏） | **只在** Host 记录里（世界里无方块无实体） | `detachDisplays(cell, 该记录 ownerTag)` —— 只清成员 |
 * | 有载体方块的家具 | 载体方块 + Host 记录 | 同上（记录保留） |
 * | 帆 | 世界里的 CE 方块 + `SailRegistry` 缓存 | `clearWorld` 摘视觉，**缓存保留** |
 * | 虚拟实体 | 纯客户端 | `VirtualEntityHub.releaseWorld`（这里只是兜底） |
 *
 * 反例（曾经的缺陷）：用 `PacketFurnitureHost.releaseWorld(world)` 世界卸载 → 整个世界的记录被删
 * → 之后 `FurnitureHostStore.save()` 把"没有记录"落盘 → **桌布/窗/栅栏永久丢失**（它们没有方块可重建）。
 * 同理清空 `SailRegistry` 会让 `restoreChunk` 找不到待复建格，帆视觉永久不出现。
 *
 * 停用时（`onDisable`）另当别论：那里是 `save-before-clear`，先落盘再清内存，属于正常关服路径。
 *
 * ## 区块卸载 / 加载（帆）
 *
 * 帆的**权威记录是世界里的 CE 方块**（id + `normal`），本插件只缓存。
 * - 卸载：只摘该区块的展示实体、**保留身份**（[SailDisplay.retractChunk] 刻意不删 [SailRegistry] 缓存）；
 * - 加载：按真实 CE id + `normal` 重新确认并复建（[SailDisplay.restoreChunk] 不信任缓存）。
 *
 * 区块事件本身就在该区块所属区域线程上派发，因此两个方法都能直接执行（它们内部还会再校验一次线程）。
 *
 * **刻意不在区块卸载时摘家具托管记录**：传送带 / 风车 / 帆的区块级重建由各自模块负责
 * （`BeltItems.onChunkUnload`、风车触发层、[SailDisplay] 区块生命周期），在这里抢着摘会让它们
 * 在区块重载后拿不到记录、视觉永久缺失。
 *
 * @author linmumua
 */
class VirtualCleanupListener : Listener {

    /**
     * 玩家退出：回收他自己的 `shaderspin` 测试齿轮。
     *
     * 测试齿轮是**按玩家下发**的 fake entity，玩家走了就没有意义；不回收会让
     * `ShaderSpinProbe` 的台账随着上下线一直涨（实体本身也已不可见，属纯泄漏）。
     * 只动本测试件自己的句柄，生产齿轮 / HUD 不受影响。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerQuit(event: org.bukkit.event.player.PlayerQuitEvent) {
        runCatching { com.linmumua.mucreate.shaderspin.ShaderSpinProbe.onQuit(event.player) }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onWorldUnload(event: WorldUnloadEvent) {
        if (event.isCancelled) return
        val world = event.world
        val logger = runCatching { MuCreatePlugin.plugin.logger }.getOrNull()
        // 家具托管记录：**只摘发包成员，保留身份**。
        //
        // 【为什么不能用 releaseWorld】零碰撞家具（桌布/窗/栅栏）在世界里**没有方块也没有实体**，
        // 它们的身份**唯一存在**于 Host 记录里。releaseWorld 会把整个世界的记录删掉，
        // 于是世界卸载后再 `FurnitureHostStore.save()` 就永久写丢了这些家具 ——
        // 表现为"世界重载后桌布/窗/栅栏全部消失且再也回不来"。
        //
        // 正确做法：逐格 `detachDisplays(cell, 记录自己的 ownerTag)` —— 它只清 `Record.displays`，
        // 身份、姿态、碰撞、交互、所有权表全部保留；拿到的成员由我们 `remove()` 收掉。
        // 只遍历**内存台账**（`records()`），不扫描世界方块；只处理本世界的格；
        // 用记录自己的 ownerTag 作 expectOwnerTag，因此**不会误动别的模块的身份**。
        runCatching {
            // 1) 全量：按台账逐格摘成员（覆盖**所有** owner，只清 displays、不删记录）
            for (record in PacketFurnitureHost.records()) {
                if (record.cell.worldId != world.uid) continue
                PacketFurnitureHost.detachDisplays(record.cell, record.ownerTag)
                    .forEach { display -> runCatching { display.remove() } }
            }
            // 2) 兜底：清 preserve 侧 live 里**已无 Host 记录**的孤儿句柄
            //    （上面只遍历台账，漏掉"live 有句柄但台账已无记录"的情形）。
            //    remove() 幂等，与第 1 步重复的句柄不会出错。
            com.linmumua.mucreate.preserve.PreserveDisplay.retractWorldVisuals(world)
        }.onFailure { logger?.warning("[virtual] 世界卸载摘家具视觉失败 ${world.name}: ${it.message}") }
        runCatching { SailDisplay.clearWorld(world) }
            .onFailure { logger?.warning("[virtual] 世界卸载清理帆视觉失败 ${world.name}: ${it.message}") }
        // 帆登记（[SailRegistry]）：**保留，不清**。
        //
        // 它是「哪些格是帆」的缓存，而 [SailDisplay.restoreChunk] 正是靠它枚举待复建格。
        // 世界卸载时清掉 → 世界重载后 restoreChunk 找不到任何格 → 帆视觉永久不出现
        // （世界里的 CE 方块本身还在，但没有任何代码会去重新 probe）。
        // 与家具托管身份同一类缺陷：**运行期卸载只能摘视觉，不能删身份来源**。
        // 条目很小（每格一条状态），世界卸载是低频事件，保留的成本远低于丢视觉。
        // 虚拟实体本身由 VirtualEntityHub 自己的 SyncListener 摘；这里兜一次，避免顺序差异留下孤儿
        runCatching { VirtualEntityHub.releaseWorld(world) }
            .onFailure { logger?.warning("[virtual] 世界卸载清理虚拟实体失败 ${world.name}: ${it.message}") }
    }

    /**
     * 区块卸载：摘掉该区块的静态帆显示，保留身份（CE 方块与登记缓存都不动）。
     *
     * 不做家具记录清理，理由见类注释。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkUnload(event: ChunkUnloadEvent) {
        val chunk = event.chunk
        runCatching { SailDisplay.retractChunk(chunk.world, chunk.x, chunk.z) }
            .onFailure {
                runCatching { MuCreatePlugin.plugin.logger }.getOrNull()
                    ?.warning("[sail] 区块卸载摘帆视觉失败 ${chunk.world.name}(${chunk.x},${chunk.z}): ${it.message}")
            }
        // 保留家具：摘纯包视觉，**保留 Host 记录与身份**（桌布靠记录做持久位置）
        runCatching { com.linmumua.mucreate.preserve.PreserveDisplay.retractChunk(chunk.world, chunk.x, chunk.z) }
            .onFailure {
                runCatching { MuCreatePlugin.plugin.logger }.getOrNull()
                    ?.warning("[preserve] 区块卸载摘视觉失败 ${chunk.world.name}(${chunk.x},${chunk.z}): ${it.message}")
            }
        // 五台机械件的基座视觉：**只摘发包成员、保留 Host 记录与朝向账本**。
        // 身份不在视觉里（它在 PDC / logistics.yml），所以区块重载时能按 id + 朝向复建。
        runCatching { com.linmumua.mucreate.machine.MachineBaseDisplay.detachChunk(chunk.world, chunk.x, chunk.z) }
            .onFailure {
                runCatching { MuCreatePlugin.plugin.logger }.getOrNull()
                    ?.warning("[machine] 区块卸载摘基座视觉失败 ${chunk.world.name}(${chunk.x},${chunk.z}): ${it.message}")
            }
    }

    /**
     * 区块加载：按真实 CE id + `normal` 复建该区块的静态帆。
     *
     * 只恢复**已登记**过的格（[SailRegistry] 缓存），不扫世界找方块：
     * 扫描会与「只认确切记录 + UUID」的所有权口径冲突，也会在每次区块加载时把整区块读一遍。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onChunkLoad(event: ChunkLoadEvent) {
        val chunk = event.chunk
        runCatching { SailDisplay.restoreChunk(chunk.world, chunk.x, chunk.z) }
            .onFailure {
                runCatching { MuCreatePlugin.plugin.logger }.getOrNull()
                    ?.warning("[sail] 区块加载复建帆视觉失败 ${chunk.world.name}(${chunk.x},${chunk.z}): ${it.message}")
            }
        // 保留家具：从 Host 记录里逐格复核世界事实后复建（桌布"重启后位置还在"的唯一实现）。
        // 不扫世界、不按 create:* 猜归属。
        runCatching {
            com.linmumua.mucreate.preserve.PreserveDisplay.restoreChunk(
                chunk.world, chunk.x, chunk.z,
                com.linmumua.mucreate.preserve.PreserveCatalog.current,
            )
        }.onFailure {
            runCatching { MuCreatePlugin.plugin.logger }.getOrNull()
                ?.warning("[preserve] 区块加载复建失败 ${chunk.world.name}(${chunk.x},${chunk.z}): ${it.message}")
        }
        // 五台机械件的基座视觉：按「原生 CE 方块 id + 可信持久朝向」复建。
        // 读不到身份/朝向时**只跳过、不删记录**（身份账本归各业务模块，这里无权清理）。
        runCatching { com.linmumua.mucreate.machine.MachineBaseDisplay.restoreChunk(chunk.world, chunk.x, chunk.z) }
            .onFailure {
                runCatching { MuCreatePlugin.plugin.logger }.getOrNull()
                    ?.warning("[machine] 区块加载复建基座视觉失败 ${chunk.world.name}(${chunk.x},${chunk.z}): ${it.message}")
            }
    }
}
