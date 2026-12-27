package com.linmumua.mucreate.machine.core

/**
 * 一台加工机器的身份：世界名 + 方块整数坐标。
 *
 * 为什么单独一个类型而不是 `Triple<Int,Int,Int>`：世界名必须进 key。
 * 多世界服里 `world` 与 `world_nether` 的 (0, 64, 0) 是两台不同的机器，
 * 用三元组当 key 会让它们共用同一份库存与进度 —— 这类串台 bug
 * 在单世界测试服上永远复现不出来。
 *
 * 文件名与类名带 `Processing` 前缀：`machine.core` 是多个 agent 共用的包。
 *
 * @author linmumua
 */
data class ProcessingKey(val world: String, val x: Int, val y: Int, val z: Int) {

    /** 诊断用可读标识。 */
    override fun toString(): String = "$world($x,$y,$z)"
}
