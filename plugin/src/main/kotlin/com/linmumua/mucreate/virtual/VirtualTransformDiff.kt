package com.linmumua.mucreate.virtual

import org.bukkit.util.Transformation
import kotlin.math.abs

/**
 * 变换差异检测：判断一份 [Transformation] 里**哪几个分量**变了。
 *
 * 为什么需要它：Display 的变换在协议上不是「一个对象」，而是 4 个独立字段
 * （translation / scale / leftRotation / rightRotation，见 [VirtualMetadata]）。
 * 动画代码每 tick 改的通常只有旋转（自转、机械臂），
 * 若每 tick 把 4 个字段全量重发，带宽与客户端重建都是白费的；
 * 反过来，若只比较「整个 Transformation 对象引用」又会漏掉「内容变了但对象是同一个」的情形
 * （现有代码大量复用 `Matrix4f` 工作区，然后把分解结果写进新的 Transformation——
 * 也可能有人原地 `translation.set(...)`）。
 *
 * 因此这里按**分量逐项比较**：只对真正变了的分量发包。
 *
 * 四元数的比较用 `|q1·q2| ≈ 1`（而不是逐分量差）：
 * 四元数 `q` 与 `-q` 表示**同一个**旋转，逐分量比较会把「整体取反」误判成变了，
 * 于是每一帧都白发一次包；但逐分量做「取绝对值再比」又是错的
 * （`(0.707,0,0,0.707)` 与 `(0.707,0,0,-0.707)` 是 +90° 与 -90°，不是同一个旋转）。
 * 点积判据同时满足这两点。
 *
 * @author linmumua
 */
object VirtualTransformDiff {

    /** 变换的 4 个分量，与元数据里的 4 个字段一一对应。 */
    enum class Part {
        TRANSLATION,
        SCALE,
        LEFT_ROTATION,
        RIGHT_ROTATION,
    }

    /**
     * 默认容差。
     *
     * 1e-6：float 在 1.0 附近的机器精度量级。放大到 1e-4 会漏掉真实的小幅旋转
     * （例如每 tick 转 0.05° 的慢速齿轮，四元数分量差只有 ~4e-4）。
     */
    const val EPS = 1.0e-6f

    /**
     * [from] → [to] 之间发生变化的分量集合；完全相同时返回空集合。
     *
     * [from] 为 `null` 表示「客户端还没有这份变换」，此时 4 个分量全都算变。
     */
    fun changed(from: Transformation?, to: Transformation, eps: Float = EPS): Set<Part> {
        if (from == null) return Part.entries.toSet()
        val out = LinkedHashSet<Part>(4)
        if (!sameVec(from.translation, to.translation, eps)) out += Part.TRANSLATION
        if (!sameVec(from.scale, to.scale, eps)) out += Part.SCALE
        if (!sameRotation(from.leftRotation, to.leftRotation, eps)) out += Part.LEFT_ROTATION
        if (!sameRotation(from.rightRotation, to.rightRotation, eps)) out += Part.RIGHT_ROTATION
        return out
    }

    /** 逐分量绝对差比较（平移与缩放是普通向量，没有符号等价问题）。 */
    fun sameVec(a: org.joml.Vector3f, b: org.joml.Vector3f, eps: Float = EPS): Boolean =
        abs(a.x - b.x) <= eps && abs(a.y - b.y) <= eps && abs(a.z - b.z) <= eps

    /**
     * 四元数「是否同一个旋转」。
     *
     * 判据：先各自归一化，再取 `min(|q₁-q₂|, |q₁+q₂|) <= eps`。三条理由：
     * - **q 与 -q 等价**：两者相加为 0，所以「整体取反」不会被判成变了（不白发包）；
     * - **分量逐步取绝对差是错的**：`+90°` 与 `-90°` 绕同一轴时分量对称，
     *   但这显然是不同旋转 —— 差向量判据能分开（两者差向量模是 √2）；
     * - **不能只看点积**：`|dot|≈1` 与角度的关系是 θ² 量级，
     *   eps=1e-6 时只能分辨约 0.3°，慢速齿轮（每 tick 0.05°）会被判成"没转"，
     *   画面直接静止。差向量判据是线性的：0.05° 对应 4e-4，远高于 float 噪声（~1e-7）。
     *
     * 归一化是必需的前置：调用方给的未必是单位四元数（有从 `AxisAngle4f` 转来的、
     * 也有把同一份 mul 过若干次的），长度差异不该算成"变了"。
     */
    fun sameRotation(a: org.joml.Quaternionf, b: org.joml.Quaternionf, eps: Float = EPS): Boolean {
        val la = kotlin.math.sqrt(a.lengthSquared())
        val lb = kotlin.math.sqrt(b.lengthSquared())
        if (la < TINY || lb < TINY) {
            // 退化四元数（全 0）：只能逐分量比，避免除零
            return abs(a.x - b.x) <= eps && abs(a.y - b.y) <= eps &&
                abs(a.z - b.z) <= eps && abs(a.w - b.w) <= eps
        }
        val ax = a.x / la; val ay = a.y / la; val az = a.z / la; val aw = a.w / la
        val bx = b.x / lb; val by = b.y / lb; val bz = b.z / lb; val bw = b.w / lb

        val dx = ax - bx; val dy = ay - by; val dz = az - bz; val dw = aw - bw
        val minus = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz + dw * dw)

        val sx = ax + bx; val sy = ay + by; val sz = az + bz; val sw = aw + bw
        val plus = kotlin.math.sqrt(sx * sx + sy * sy + sz * sz + sw * sw)

        return minOf(minus, plus) <= eps
    }

    /** 视为"退化四元数"的模长下限。 */
    private const val TINY = 1.0e-6f
}
