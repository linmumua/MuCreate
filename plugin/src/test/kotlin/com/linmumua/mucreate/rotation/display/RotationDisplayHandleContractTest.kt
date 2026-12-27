package com.linmumua.mucreate.rotation.display

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 「旋转层展示句柄只走发包、没有真实实体兜底」这条不变式的静态契约。
 *
 * ## 为什么必须钉
 *
 * r18 的冻结目标之一是**本插件所属真实 Display 归零**。四个展示类
 * （[SpinLayerDisplay] / [MotionDisplay] / [CasingDisplay] / [SpinDisplay]）
 * 全部通过 [RotationDisplayHandle] 写视觉，所以「会不会悄悄退回真实 `ItemDisplay`」
 * 完全取决于这个文件里还剩什么：
 * - 若有人把 `RealRotationHandle` 加回来，并在后端不可用时改用它 → 真实实体重新出现在世界里，
 *   用户侧表现为「明明说好零真实 Display，服务器上却又有一堆 `/kill @e[type=item_display]` 清得掉的实体」；
 * - 若有人删掉接口成员（比如 `restartInterpolation`），四个调用方会编译失败 —— 这是好事，
 *   但若改成「保留成员、内部空实现」，齿轮会从连续补间退化成台阶，且没有任何编译错误。
 *
 * 这里**不启动服务器、不构造任何 Bukkit 对象**，只做类型与签名的静态断言，
 * 因此可以在纯 JVM 单测里跑。运行期行为（发包、可见性、线程）不在此覆盖。
 *
 * ## 改坏什么会变红
 * - 重新引入 `RealRotationHandle`（或任何真实实体实现类）→ 「兜底实现已移除」变红；
 * - 接口方法签名里出现 `ItemDisplay` / `BlockDisplay` / `TextDisplay` → 「不承载真实实体面」变红；
 * - 增删接口成员 → 「成员集合被钉住」变红（四个调用方按这 11 个成员写死）；
 * - 工厂多出/少掉入口 → 「工厂只暴露两个入口」变红。
 */
class RotationDisplayHandleContractTest {

    /**
     * 把 getter 归一化成属性名：`getNeedsRegionThread()` → `needsRegionThread`。
     *
     * Kotlin 对 `is` 前缀的 Boolean 属性生成 `isValid()` 而不是 `getIsValid()`，
     * 两种拼法在这里都归一到 `isValid`，避免测试因为编译器的命名选择而假红。
     */
    private fun memberNames(type: Class<*>): Set<String> =
        type.declaredMethods.map { m ->
            val n = m.name
            if (n.startsWith("get") && n.length > 3) {
                n.substring(3).replaceFirstChar { it.lowercase() }
            } else {
                n
            }
        }.toSet()

    @Test
    fun `接口成员集合被钉住`() {
        // 四个展示类只用这 11 个成员（逐个核对过调用点）；少一个就编译失败，多一个就是没人用的面。
        val expected = setOf(
            "isValid",
            "needsRegionThread",
            "transformation",
            "setTransformation",
            "setTransformationMatrix",
            "setInterpolationDuration",
            "restartInterpolation",
            "setItem",
            "showTo",
            "showNearby",
            "remove",
        )
        assertEquals(expected, memberNames(RotationDisplayHandle::class.java))
    }

    @Test
    fun `接口不承载真实实体面`() {
        // 接口一旦出现真实实体类型（参数或返回值），就说明「真实 Display 兜底」又从签名上回来了。
        val realEntityTypes = listOf(
            "org.bukkit.entity.ItemDisplay",
            "org.bukkit.entity.BlockDisplay",
            "org.bukkit.entity.TextDisplay",
        ).map { Class.forName(it) }.toSet()

        val offenders = RotationDisplayHandle::class.java.declaredMethods.filter { m ->
            m.returnType in realEntityTypes || m.parameterTypes.any { it in realEntityTypes }
        }.map { it.name }

        assertTrue(
            offenders.isEmpty(),
            "接口签名里不该再出现真实展示实体类型，命中：$offenders",
        )
    }

    @Test
    fun `真实展示兜底实现已移除`() {
        // 这个类曾经是「ProtocolLib 不可用时退回真实 ItemDisplay」的实现，r18 已删。
        // 若它被加回来，说明兜底路径也在回来的路上 —— 直接红。
        assertFailsWith<ClassNotFoundException> {
            Class.forName("com.linmumua.mucreate.rotation.display.RealRotationHandle")
        }
    }

    @Test
    fun `唯一实现是纯发包句柄`() {
        // 虚拟句柄必须是接口的实现方，且工厂返回的就是它（不是某个真实实体包装）。
        assertTrue(RotationDisplayHandle::class.java.isAssignableFrom(VirtualRotationHandle::class.java))

        // 工厂的返回类型必须是接口本身（可空性在字节码里不可见，所以只钉类型与参数个数：
        // 4 个参数 = world / location / item / configure）。
        val factory = RotationDisplayHandles::class.java.declaredMethods.single { it.name == "virtualItem" }
        assertEquals(RotationDisplayHandle::class.java.name, factory.returnType.name)
        assertEquals(4, factory.parameterCount)
    }

    @Test
    fun `工厂只暴露两个入口`() {
        // virtualAvailable：探测后端；virtualItem：建实体。
        // 这里刻意不允许出现第三个入口 —— 例如「virtualItemOrReal」这种兜底工厂。
        assertEquals(
            setOf("virtualAvailable", "virtualItem"),
            memberNames(RotationDisplayHandles::class.java),
        )
    }
}
