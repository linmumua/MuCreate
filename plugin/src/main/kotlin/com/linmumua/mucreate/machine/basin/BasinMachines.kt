package com.linmumua.mucreate.machine.basin

import com.linmumua.mucreate.gear.CeItemId
import com.linmumua.mucreate.machine.MachineBaseDisplay
import com.linmumua.mucreate.machine.MachineCarrier
import com.linmumua.mucreate.machine.MachinePose
import com.linmumua.mucreate.machine.MachineCarrier.machineIdOf
import com.linmumua.mucreate.machine.core.ProcessingKey
import com.linmumua.mucreate.machine.core.ProcessingProgressStore
import com.linmumua.mucreate.machine.heat.BlazeBurnerStore
import com.linmumua.mucreate.machine.heat.BlazeFuels
import com.linmumua.mucreate.machine.heat.BurnerChunkListener
import com.linmumua.mucreate.machine.heat.HeatLevel
import com.linmumua.mucreate.machine.processing.ProcessingDriver
import com.linmumua.mucreate.machine.processing.ProcessingSpeed
import net.momirealms.craftengine.bukkit.api.CraftEngineItems
import net.momirealms.craftengine.bukkit.api.event.CustomBlockBreakEvent
import net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent
import net.momirealms.craftengine.bukkit.api.event.CustomBlockPlaceEvent
import net.momirealms.craftengine.bukkit.api.event.FurnitureBreakEvent
import net.momirealms.craftengine.bukkit.api.event.FurnitureInteractEvent
import net.momirealms.craftengine.bukkit.api.event.FurniturePlaceEvent
import net.momirealms.craftengine.core.entity.player.InteractionHand
import net.momirealms.craftengine.core.util.Key
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin

/**
 * 工作盆 + 烈焰人燃烧室的世界侧接线：放置登记、右键存取 / 投燃料、拆除掉落、盆配方执行。
 *
 * ## 为什么自带 CE 家具监听
 * 盆和燃烧室都是 CE 家具（不是传动件），现有的 `FurniturePlacementListener` 只把右键派给
 * 传动件行为，`BlockBehaviorListener` 收不到家具的点击（点的是实体碰撞箱）。
 * 所以这里直接听 `FurnitureInteractEvent`，按家具 id 认领，不改动已有监听器。
 *
 * 优先级 HIGH + ignoreCancelled：手持家具物品对着盆点时，`FurniturePlacementListener`（NORMAL）
 * 已经按面放置并 cancel，这里自然让位，不会「既放了家具又把物品塞进盆」。
 *
 * ## 线程
 * CE 家具事件在玩家所在 region 线程派发，被点的家具与玩家同区域；驱动入口 [runBasin] 由
 * `ProcessingDriver` 在机器所在 region 线程调用，盆 / 燃烧室在机器正下方 1~3 格，同一区块列，
 * 必然同一 region。全程不用全局调度器。
 *
 * @author linmumua
 */
object BasinMachines {

    const val BASIN_ID = "basin"
    const val BURNER_ID = "blaze_burner"

    /** 机器下方找盆的最大距离：Create 的搅拌器 / 冲压机机头悬在盆上方 2 格，1 格也兼容。 */
    const val MAX_BASIN_DEPTH = 2

    private var installed = false

    fun install(plugin: Plugin) {
        if (installed) return
        installed = true
        val pm = plugin.server.pluginManager
        pm.registerEvents(FurnitureListener(), plugin)
        pm.registerEvents(BurnerChunkListener(), plugin)
        // 必须在 BurnerChunkListener 之后注册：区块加载时先 restamp，再由展示层读取状态补建。
        com.linmumua.mucreate.machine.heat.BlazeBurnerDisplay.install(plugin)
    }

    /**
     * 插件停用时先移除小烈焰人展示实体，再复位 `installed` 标志。
     *
     * Bukkit 在插件停用时自动注销该插件注册的事件监听器；但 [installed] 是单例对象的普通字段，
     * 不清零会导致下次 enable 时 [install] 直接 return、监听器不再注册（盆 / 燃烧室彻底失效）。
     */
    fun shutdown() {
        com.linmumua.mucreate.machine.heat.BlazeBurnerDisplay.shutdown()
        installed = false
    }

    // ------------------------------------------------------------------ 物品 id

    /** 物品 → 带命名空间 id：CE 物品 `create:<id>`，否则 `minecraft:<material>`。 */
    fun idOf(stack: ItemStack): String =
        CeItemId.of(stack)?.let { "create:$it" } ?: stack.type.key.toString()

    /** 配方产物 → ItemStack；取不到 CE 物品时返回 null（不拿底材冒充）。 */
    fun stackOf(output: BasinRecipes.Output): ItemStack? {
        if (output.id.startsWith("create:")) {
            val item = runCatching {
                CraftEngineItems.byId(Key.of("create", output.id.removePrefix("create:")))?.buildBukkitItem()
            }.getOrNull() ?: return null
            item.amount = output.count
            return item
        }
        return BasinStore.vanillaStack(output.id, output.count)
    }

    // ------------------------------------------------------------------ 驱动入口

    /**
     * 在 [machine]（搅拌器 / 冲压机）正下方找盆并执行一次盆配方周期。
     *
     * @return true 表示下方有盆、这次周期已由盆接管（无论是否出货），调用方不再走旧的容器 / 地面逻辑
     */
    fun runBasin(machine: Block, kind: BasinRecipes.Kind, rpm: Double): Boolean {
        val world = machine.world
        val basinY = (1..MAX_BASIN_DEPTH).map { machine.y - it }
            .firstOrNull { BasinStore.exists(world, machine.x, it, machine.z) } ?: return false
        val bx = machine.x
        val bz = machine.z
        val key = ProcessingKey(world.name, machine.x, machine.y, machine.z)

        absorbDroppedItems(world, bx, basinY, bz)
        val contents = BasinStore.load(world, bx, basinY, bz) ?: return true
        val heat = heatBelow(world, bx, basinY, bz)
        val match = BasinRecipes.find(
            kind, BasinStore.countById(contents.inputs, ::idOf), heat,
            com.linmumua.mucreate.machine.recipe.RecipeConfig.basinRecipes(),
        )
        if (match == null) {
            ProcessingProgressStore.clear(key)
            return true
        }
        val duration = ProcessingSpeed.durationTicks(match.recipe.durationTicks, rpm) ?: return true
        val done = ProcessingProgressStore.advance(
            key, match.recipe.id, ProcessingDriver.PERIOD_TICKS.toInt(), duration,
        )
        if (!done) return true

        val products = match.recipe.outputs.map { stackOf(it) ?: return true }
        // 产物槽放不下就不消耗原料（输出堵住即停机，同 Create）
        if (!BasinStore.canFit(contents.outputs, products)) return true
        var outputs = contents.outputs
        products.forEach { outputs = BasinStore.merge(outputs, it).first }
        val inputs = BasinStore.take(contents.inputs, match.consume, ::idOf)
        BasinStore.save(world, bx, basinY, bz, BasinStore.Contents(inputs, outputs))
        return true
    }

    /** 盆正下方燃烧室的加热等级；没有燃烧室为 [HeatLevel.NONE]。 */
    fun heatBelow(world: World, x: Int, basinY: Int, z: Int): HeatLevel =
        BlazeBurnerStore.heatAt(world, x, basinY - 1, z)

    /** 吸收落在盆格子里的掉落物（Create 的盆同样会吸收从上方落入的物品）。 */
    private fun absorbDroppedItems(world: World, x: Int, y: Int, z: Int) {
        val center = Location(world, x + 0.5, y + 0.5, z + 0.5)
        val items = world.getNearbyEntities(center, 0.5, 0.5, 0.5) { it is Item && it.isValid }
        if (items.isEmpty()) return
        val contents = BasinStore.load(world, x, y, z) ?: return
        var inputs = contents.inputs
        var changed = false
        for (entity in items) {
            val item = entity as Item
            val stack = item.itemStack
            val (next, moved) = BasinStore.merge(inputs, stack)
            if (moved <= 0) continue
            inputs = next
            changed = true
            if (moved >= stack.amount) item.remove() else item.itemStack = stack.clone().apply { amount -= moved }
        }
        if (changed) BasinStore.save(world, x, y, z, contents.copy(inputs = inputs))
    }

    // ------------------------------------------------------------------ 玩家交互

    /**
     * 右键盆：手上有东西 → 放进输入槽；空手或放不进 → 先取产物，没有产物再取输入。
     * 口径同 Create `BasinBlock.onUse`（空手取出、手持放入），并与石磨「放不进就取出」一致。
     *
     * @return **这次右键是否真的被业务消费**（放进了东西 / 取走了东西）。
     *         方块形态的 [FurnitureListener.onBlockInteract] 只在 `true` 时取消事件 ——
     *         拿着方块右键盆不该连带阻止玩家放置/使用手里的东西。
     */
    internal fun interactBasin(player: Player, world: World, x: Int, y: Int, z: Int): Boolean {
        BasinStore.mark(world, x, y, z)
        val contents = BasinStore.load(world, x, y, z) ?: return false
        val hand = player.inventory.itemInMainHand
        if (!hand.type.isAir && hand.amount > 0) {
            val (inputs, moved) = BasinStore.merge(contents.inputs, hand)
            if (moved > 0) {
                BasinStore.save(world, x, y, z, contents.copy(inputs = inputs))
                consumeHand(player, hand, moved)
                return true
            }
        }
        val taken = if (contents.outputs.isNotEmpty()) contents.outputs else contents.inputs
        if (taken.isEmpty()) return false
        val rest = if (contents.outputs.isNotEmpty()) contents.copy(outputs = emptyList())
        else contents.copy(inputs = emptyList())
        BasinStore.save(world, x, y, z, rest)
        give(player, taken)
        return true
    }

    /**
     * 右键燃烧室：手持燃料 → 投入（口径同 Create `BlazeBurnerBlock.tryInsert`，玩家投入 forceOverflow=true）。
     *
     * @return 是否真的投入了燃料（空手 / 不可燃 / 已满 都是 `false`，方块形态据此不取消事件）
     */
    internal fun interactBurner(player: Player, world: World, x: Int, y: Int, z: Int): Boolean {
        BlazeBurnerStore.mark(world, x, y, z)
        val hand = player.inventory.itemInMainHand
        if (hand.type.isAir || hand.amount <= 0) return false
        val (fuel, burnTime) = BlazeFuels.fuelOf(idOf(hand)) ?: return false
        val current = BlazeBurnerStore.stateAt(world, x, y, z) ?: return false
        val next = current.tryInsert(fuel, burnTime, forceOverflow = true) ?: return false
        BlazeBurnerStore.put(world, x, y, z, next)
        if (player.gameMode == GameMode.CREATIVE) return true
        val wasLavaBucket = hand.type == Material.LAVA_BUCKET
        consumeHand(player, hand, 1)
        // 原版熔炉吃熔岩桶会还一个空桶，Create 同样（ItemStack.getCraftingRemainingItem）
        if (wasLavaBucket) give(player, listOf(ItemStack(Material.BUCKET)))
        return true
    }

    private fun consumeHand(player: Player, hand: ItemStack, count: Int) {
        if (player.gameMode == GameMode.CREATIVE) return
        hand.amount -= count
        // 显式写回主手：部分平台 getItemInMainHand 返回副本（同 MillstoneBehavior）
        player.inventory.setItemInMainHand(if (hand.amount <= 0) null else hand)
    }

    private fun give(player: Player, stacks: List<ItemStack>) {
        stacks.forEach { stack ->
            player.inventory.addItem(stack).values.forEach { player.world.dropItemNaturally(player.location, it) }
        }
    }

    // ------------------------------------------------------------------ CE 家具事件

    private fun ceIdOf(key: Key?): String? =
        key?.takeIf { it.namespace() == "create" }?.value()?.takeIf { it == BASIN_ID || it == BURNER_ID }

    internal class FurnitureListener : Listener {

        // ------------------------------------------------------------ 旧 CE 家具（兼容层）

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onPlace(event: FurniturePlaceEvent) {
            val id = ceIdOf(runCatching { event.furniture().id() }.getOrNull()) ?: return
            val loc = event.location()
            val world = loc.world ?: return
            when (id) {
                BASIN_ID -> BasinStore.mark(world, loc.blockX, loc.blockY, loc.blockZ)
                BURNER_ID -> BlazeBurnerStore.mark(world, loc.blockX, loc.blockY, loc.blockZ)
            }
        }

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onInteract(event: FurnitureInteractEvent) {
            if (event.hand() != InteractionHand.MAIN_HAND) return
            val id = ceIdOf(runCatching { event.furniture().id() }.getOrNull()) ?: return
            val loc = event.location()
            val world = loc.world ?: return
            // 旧家具路径保持原样：无条件消费（改了会改变旧存量的手感，本批不改旧行为）
            event.isCancelled = true
            when (id) {
                BASIN_ID -> interactBasin(event.player, world, loc.blockX, loc.blockY, loc.blockZ)
                BURNER_ID -> interactBurner(event.player, world, loc.blockX, loc.blockY, loc.blockZ)
            }
        }

        /** 拆除：盆掉落全部内容；燃烧室删记录（剩余燃料不返还，Create 同样）。 */
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onBreak(event: FurnitureBreakEvent) {
            val id = ceIdOf(runCatching { event.furniture().id() }.getOrNull()) ?: return
            val loc = event.location()
            val world = loc.world ?: return
            when (id) {
                BASIN_ID -> dropBasinContents(world, loc.blockX, loc.blockY, loc.blockZ)
                BURNER_ID -> BlazeBurnerStore.remove(world, loc.blockX, loc.blockY, loc.blockZ)
            }
        }

        // ------------------------------------------------------------ 新载体方块（本批）

        /**
         * 新放置：CE 已把 `create:<id>` 方块放好，这里补三件事 —— 身份标记、持久朝向、基座视觉。
         *
         * MONITOR + ignoreCancelled：与旧家具路径同优先级口径（不抢、不改别人的取消决定）。
         * 注册顺序保证在 [BlazeBurnerDisplay] 之前（它在本实例之后注册，见 [install]），
         * 因此燃烧室展示层读到的是本次已写好的朝向。
         */
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onBlockPlaced(event: CustomBlockPlaceEvent) {
            val bare = machineIdOf(event.customBlock().id().asString()) ?: return
            val loc = event.location()
            val world = loc.world ?: return
            val x = loc.blockX
            val y = loc.blockY
            val z = loc.blockZ
            val yaw = MachineCarrier.groundYaw(event.player().location.yaw)
            when (bare) {
                BASIN_ID -> BasinStore.mark(world, x, y, z)
                BURNER_ID -> BlazeBurnerStore.mark(world, x, y, z)
                else -> return
            }
            // 朝向**先于**视觉落库：恢复链只认它；写不出来时宁可没有基座，也不按 0° 画一个反装的机器。
            // 放在 when 之后：只有确认是本模块的 id 才写，避免给别的机器留下无主朝向。
            MachinePose.put(world, x, y, z, bare, yaw)
            MachineBaseDisplay.ensure(world, x, y, z, bare, yaw)
        }

        /**
         * 右键载体方块。
         *
         * **只在业务真的消费时取消**：拿方块右键盆/燃烧室不该阻止玩家放置手里的东西。
         * 副手早退同旧链路（`MAIN_HAND`），避免主副手各触发一次而"投两次燃料"。
         */
        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onBlockInteract(event: CustomBlockInteractEvent) {
            if (event.isCancelled) return
            if (event.hand() != InteractionHand.MAIN_HAND) return
            if (event.action() != CustomBlockInteractEvent.Action.RIGHT_CLICK) return
            val bare = machineIdOf(event.customBlock().id().asString()) ?: return
            val loc = event.location()
            val world = loc.world ?: return
            val consumed = when (bare) {
                BASIN_ID -> interactBasin(event.player(), world, loc.blockX, loc.blockY, loc.blockZ)
                BURNER_ID -> interactBurner(event.player(), world, loc.blockX, loc.blockY, loc.blockZ)
                else -> false
            }
            if (!consumed) return
            // 投料成功 = 加热等级变了，必须让展示层重建小烈焰人。
            // 这条刷新**由消费方显式发起**，不依赖"取消之后仍能收到事件"（那会绕过保护插件的取消）：
            // BlazeBurnerDisplay 的右键监听已改成 ignoreCancelled = true，本事件此刻已取消、它会被跳过。
            if (bare == BURNER_ID) {
                com.linmumua.mucreate.machine.heat.BlazeBurnerDisplay.refresh(world, loc.blockX, loc.blockY, loc.blockZ)
            }
            event.isCancelled = true
        }

        /**
         * 拆载体方块：内容物掉落 + 清朝向 + 摘基座视觉。
         *
         * **本体物品由 CE 方块 loot 掉落**（`default:loot_table/self`），这里**只掉内容物**，
         * 所以不调 `setDropItems(false)`（调了本体就不掉了）。
         */
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onBlockBroken(event: CustomBlockBreakEvent) {
            val bare = machineIdOf(event.customBlock().id().asString()) ?: return
            val loc = event.location()
            val world = loc.world ?: return
            val x = loc.blockX
            val y = loc.blockY
            val z = loc.blockZ
            when (bare) {
                BASIN_ID -> dropBasinContents(world, x, y, z)
                BURNER_ID -> BlazeBurnerStore.remove(world, x, y, z)
                else -> return
            }
            MachinePose.clear(world, x, y, z, bare)
            MachineBaseDisplay.retract(world, x, y, z)
        }

        /** 盆的内容物（输入 + 产物）掉在原地；旧家具路径与新方块路径共用。 */
        private fun dropBasinContents(world: World, x: Int, y: Int, z: Int) {
            val center = Location(world, x + 0.5, y + 0.5, z + 0.5)
            BasinStore.drain(world, x, y, z).forEach { world.dropItemNaturally(center, it) }
        }
    }
}
