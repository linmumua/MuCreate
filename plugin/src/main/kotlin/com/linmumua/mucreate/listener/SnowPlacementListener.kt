package com.linmumua.mucreate.listener

import com.linmumua.mucreate.MuCreatePlugin
import com.linmumua.mucreate.placement.SurfaceOffset
import net.momirealms.craftengine.bukkit.api.event.FurnitureAttemptPlaceEvent
import org.bukkit.Location
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import taboolib.library.reflex.Reflex.Companion.getProperty
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.floor

/**
 * 修正 CraftEngine 家具在雪层顶面的落地高度。
 *
 * 为什么需要单独监听 CE 事件：CE 的 `FurnitureItemBehavior.place` 把家具实体放在
 * `UseOnContext.getClickedLocation()`（真实命中表面点）。点 1~7 层雪的顶面时，
 * 这个点是 `snowY + layers × 0.125`，家具本体被抬到雪面上方；而原版放方块会替换雪、
 * 落在雪格 `snowY`。两者不一致，表现为家具抬高、与相邻家具重叠。
 *
 * 本监听把 CE 的落点改回雪格底面 `snowY`，与 [SurfaceOffset.placementTarget] 的
 * 锚点/预览口径保持一致。8 层雪是完整方块，不处理。
 *
 * 只处理 `create:*` 命名空间的家具，避免影响其它插件/模组的家具。
 *
 * 反射说明（字节码已核对）：
 * - `event.location()` 返回的是 `Location.clone()`，改它不会影响后续 `place`；
 * - 事件构造时把**同一个** `Location` 局部变量先传给事件、再传给
 *   `BukkitFurnitureManager.place`，因此必须拿到事件私有字段 `location` 的原对象再改 Y；
 * - 用 TabooLib Reflex 读私有字段（`remap = false`，该类是 Bukkit API 事件，字段名不混淆）。
 *
 * 失败策略：反射失败只 warning 一次并跳过修正，绝不影响 CE 正常放置。
 *
 * @author linmumua
 */
class SnowPlacementListener : Listener {

    /** 反射异常只提示一次，避免每个家具刷一条相同的警告。 */
    private val reflectedWarning = AtomicBoolean(false)

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onAttemptPlace(event: FurnitureAttemptPlaceEvent) {
        // 只接管本插件的 create:* 家具；其它命名空间原样放行
        if (event.furniture().id().namespace() != "create") return

        val location = try {
            event.getProperty<Location>("location", remap = false)
        } catch (t: Throwable) {
            warnReflectionFailure(t)
            return
        }
        if (location == null) {
            warnReflectionFailure(null)
            return
        }

        val world = location.world ?: return

        // 取命中点所在方块：用 y - 1e-4 避免正好落在方块顶面时取到上方那格。
        // 1~7 层雪的高度都 < 1，所以 floor(y - ε) 一定落在雪格本身。
        val blockX = floor(location.x).toInt()
        val blockY = floor(location.y - 1.0e-4).toInt()
        val blockZ = floor(location.z).toInt()
        val block = world.getBlockAt(blockX, blockY, blockZ)

        val layers = SurfaceOffset.snowLayersAt(block) ?: return

        // 只有「命中点正好在雪面高度」才说明点的是顶面；点侧面时 Y 不在这个高度，自然跳过。
        val targetY = SurfaceOffset.snowSnapY(location.y, block.y, layers) ?: return

        // 直接修改事件持有的原 Location；CE 随后用同一个对象调用 place()
        location.y = targetY
    }

    /** 反射失败只记录一次；带上异常信息，避免静默吞掉导致问题无法定位。 */
    private fun warnReflectionFailure(cause: Throwable?) {
        if (!reflectedWarning.compareAndSet(false, true)) return
        runCatching {
            MuCreatePlugin.plugin.logger.warning(
                "[snow] 无法通过反射读取 FurnitureAttemptPlaceEvent.location，" +
                    "雪层家具高度修正已跳过（家具仍会正常放置）：" +
                    (cause?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "字段为 null")
            )
        }
    }
}
