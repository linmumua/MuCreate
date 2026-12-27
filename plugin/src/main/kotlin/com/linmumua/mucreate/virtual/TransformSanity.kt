package com.linmumua.mucreate.virtual

import org.bukkit.util.Transformation

/**
 * 组帧写入前的**姿态合法性预检**（纯逻辑，无 Bukkit 服务端依赖）。
 *
 * ## 为什么必须在"写任何一个成员之前"完成
 *
 * [VirtualEntityHub.commitFrame] 的契约是**全有或全无**。合法性检查若放在逐个成员应用
 * 的过程中，就会出现"前四个部件写进去了、第五个因为一个 NaN 抛异常"的半组状态 ——
 * 客户端看到断肢，而调用方只收到一条异常。因此检查与写入必须分成两段：
 * 先整组预检，全部通过才动第一个成员。
 *
 * ## 检查什么，不检查什么
 *
 * 检查（会导致客户端渲染出错或整帧作废的量）：
 * - 平移 / 缩放 / 四元数的每个分量必须**有限**（NaN / Infinity 一律拒绝）；
 * - 四元数必须**非退化**（模长 > [MIN_QUATERNION_LENGTH]）。全零四元数不是合法旋转，
 *   原版客户端拿它做插值会得到 NaN 方向；
 * - 插值时长必须 **≥ 0**（负数在原版里等价于"不动"，但那是配置错误，不应静默接受）。
 *
 * **不检查**（有既有语义，不能无依据拒绝）：
 * - **零缩放**：现有代码用它表达"暂时看不见但实体仍在"（例如某层被置为 0 尺寸），
 *   一律拒绝会把这些件变成永久不刷新。因此只要求有限，不要求非零；
 * - **四元数是否已归一化**：调用方给的多半是各单位四元数的乘积，长度 0.999… 很常见，
 *   强制归一化会引入与既有显示不一致的微小旋转。[VirtualTransformDiff] 比较时自己会归一化。
 *
 * @author linmumua
 */
internal object TransformSanity {

    /** 视为"退化四元数"的模长下限（与 [VirtualTransformDiff] 同口径）。 */
    const val MIN_QUATERNION_LENGTH: Float = 1.0e-6f

    /**
     * 预检一份本帧姿态。
     *
     * @param pose 本帧要写入的姿态；`null` = 本帧不改姿态（只重开插值 / 改插值时长）
     * @param interpolationTicks 本帧插值时长；`null` = 不改
     * @param label 诊断标识（结构身份 + 成员名），只用于错误信息
     * @return `null` = 合法；否则是**拒绝原因**（调用方整帧零写入）
     */
    fun check(pose: Transformation?, interpolationTicks: Int?, label: String): String? {
        if (interpolationTicks != null && interpolationTicks < 0) {
            return "插值时长非法：$label 的 interpolationTicks=$interpolationTicks（必须 ≥ 0）"
        }
        if (pose == null) return null

        val t = pose.translation
        if (!finite(t.x, t.y, t.z)) {
            return "平移非法：$label 的 translation=(${t.x},${t.y},${t.z})（含 NaN/Infinity）"
        }
        val s = pose.scale
        if (!finite(s.x, s.y, s.z)) {
            return "缩放非法：$label 的 scale=(${s.x},${s.y},${s.z})（含 NaN/Infinity）"
        }
        val left = pose.leftRotation
        if (!finite(left.x, left.y, left.z, left.w)) {
            return "左旋非法：$label 的 leftRotation=(${left.x},${left.y},${left.z},${left.w})（含 NaN/Infinity）"
        }
        if (lengthSquared(left) <= MIN_QUATERNION_LENGTH * MIN_QUATERNION_LENGTH) {
            return "左旋退化：$label 的 leftRotation 模长过小（全零/近零四元数不是合法旋转）"
        }
        val right = pose.rightRotation
        if (!finite(right.x, right.y, right.z, right.w)) {
            return "右旋非法：$label 的 rightRotation=(${right.x},${right.y},${right.z},${right.w})（含 NaN/Infinity）"
        }
        if (lengthSquared(right) <= MIN_QUATERNION_LENGTH * MIN_QUATERNION_LENGTH) {
            return "右旋退化：$label 的 rightRotation 模长过小（全零/近零四元数不是合法旋转）"
        }
        return null
    }

    private fun finite(vararg values: Float): Boolean {
        for (value in values) {
            if (!value.isFinite()) return false
        }
        return true
    }

    private fun lengthSquared(q: org.joml.Quaternionf): Float =
        q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w
}
