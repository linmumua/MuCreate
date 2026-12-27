package com.linmumua.mucreate.machine.processing

import java.util.concurrent.ConcurrentHashMap

/**
 * 加工模块的节流日志。
 *
 * 为什么需要：驱动是每 [ProcessingDriver.PERIOD_TICKS] tick 跑一轮的常驻任务，
 * 一旦某台机器/某个配方进入"每周期都出错"的状态（异常、CE 产物取不到），
 * 直接 `logger.warning` 会在一秒内刷屏，把真正有用的信息淹没。这里提供两种节流：
 *
 * - [warnOnce]：同一个 key 在整个进程内只打一次（用于"配置性"错误，例如保底产物 id 写错）；
 * - [warnThrottled]：同一个 key 在 [intervalMs] 内最多打一次（用于"运行期"偶发异常）。
 *
 * 线程：底层是并发容器，且这里的调用都发生在拥有该坐标的 region 线程上，
 * 不会阻塞；读改写都是幂等的"是否已警告"标记。
 *
 * @author linmumua
 */
object ProcessingLog {

    /** 已警告过一次的 key（[warnOnce]）。 */
    private val onceKeys = ConcurrentHashMap.newKeySet<String>()

    /** 上次警告时间戳（[warnThrottled]）。 */
    private val lastAt = ConcurrentHashMap<String, Long>()

    /** 同一个 [key] 在整个进程内只执行一次 [block]（例如配置错误只提示一次）。 */
    fun warnOnce(key: String, block: () -> Unit) {
        if (onceKeys.add(key)) block()
    }

    /** 同一个 [key] 在 [intervalMs] 毫秒内最多执行一次 [block]（例如偶发异常）。 */
    fun warnThrottled(key: String, intervalMs: Long, block: () -> Unit) {
        val now = System.currentTimeMillis()
        val prev = lastAt[key]
        if (prev != null && now - prev < intervalMs) return
        lastAt[key] = now
        block()
    }

    /** 清空节流状态（插件 disable / 测试用）。 */
    fun clear() {
        onceKeys.clear()
        lastAt.clear()
    }
}
