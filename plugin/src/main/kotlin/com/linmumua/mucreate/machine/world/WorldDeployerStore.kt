package com.linmumua.mucreate.machine.world

import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType

/**
 * 机械手手持物品的存储：存进机械手所在**区块的 PDC**（随区块持久化，重启不丢）。
 *
 * 为什么用区块 PDC：机械手是 CE 家具，没有原版方块实体可挂库存；区块 PDC 是 Paper 公开 API，
 * 与区块同生命周期，且只能在拥有该区块的区域线程读写 —— 调用方都已在该线程上。
 *
 * @author linmumua
 */
object WorldDeployerStore {

    private fun key(x: Int, y: Int, z: Int) =
        NamespacedKey("mucreate", "deployer_${x}_${y}_${z}".replace('-', 'n'))

    fun peek(world: World, x: Int, y: Int, z: Int): ItemStack? {
        val pdc = world.getChunkAt(x shr 4, z shr 4).persistentDataContainer
        val bytes = pdc.get(key(x, y, z), PersistentDataType.BYTE_ARRAY) ?: return null
        return runCatching { ItemStack.deserializeBytes(bytes) }.getOrNull()?.takeIf { !it.type.isAir && it.amount > 0 }
    }

    fun put(world: World, x: Int, y: Int, z: Int, stack: ItemStack?) {
        val pdc = world.getChunkAt(x shr 4, z shr 4).persistentDataContainer
        if (stack == null || stack.type.isAir || stack.amount <= 0) {
            pdc.remove(key(x, y, z))
        } else {
            pdc.set(key(x, y, z), PersistentDataType.BYTE_ARRAY, stack.serializeAsBytes())
        }
    }

    fun take(world: World, x: Int, y: Int, z: Int): ItemStack? =
        peek(world, x, y, z).also { put(world, x, y, z, null) }
}
