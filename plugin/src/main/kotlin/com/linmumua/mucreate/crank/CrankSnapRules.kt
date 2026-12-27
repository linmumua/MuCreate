package com.linmumua.mucreate.crank

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import com.linmumua.mucreate.gear.PlacementRules

/**
 * 手摇曲柄「轴心吸附」的判定规则（纯函数，不碰 Bukkit，可直接单测）。
 *
 * 口径（对标 Create 的 `HandCrankBlock`）：
 * 曲柄不是独立方块，而是装在某个转动件的**轴心**上；因此它的自转轴必须与宿主完全一致，
 * 并且同一个转动件上只能装一个曲柄。把判定单独抽出来，是为了让
 * [CrankSnapHandler] 只负责「读事件 / 落地 / 反馈」，规则本身可以脱离服务器验证。
 *
 * 判定顺序是刻意的（先给出最具体的原因）：
 * 1. 方块没登记 → [Decision.NotApplicable]，交给常规放置流程；
 * 2. 宿主是曲柄 → [Reason.HOST_IS_CRANK]：曲柄本身没有轴心可装；
 * 3. 宿主已有曲柄 → [Reason.ALREADY_MOUNTED]：一个转动件只能装一个；
 * 4. 轴向不一致 → [Reason.AXIS_MISMATCH]：装上去也传不了动力。
 *
 * @author linmumua
 */
object CrankSnapRules {

    /**
     * 一次吸附判定的结果。
     *
     * [NotApplicable] 与 [Reject] 的区别很重要：前者表示「这不是吸附场景」，
     * 常规放置流程必须照常执行；后者表示「玩家确实想吸附，但不满足条件」，
     * 调用方应当取消放置并给出原因，否则曲柄会掉到旁边一格变成一个转不起来的摆设。
     */
    sealed interface Decision {

        /** 可以吸附到 [host] 的轴心。 */
        data class Snap(val host: PlacementRules.Placed) : Decision

        /**
         * 拒绝吸附。
         *
         * @param reason 拒绝原因（决定提示文案）
         * @param host 被点击的转动件；[Reason.HOST_IS_CRANK] 时它是曲柄本身
         */
        data class Reject(val reason: Reason, val host: PlacementRules.Placed) : Decision

        /** 被点击的方块不是已登记的转动件：不进入吸附流程。 */
        data object NotApplicable : Decision
    }

    /** 拒绝吸附的原因。 */
    enum class Reason {
        /** 想装到另一个曲柄上。 */
        HOST_IS_CRANK,

        /** 宿主上已经装了一个曲柄。 */
        ALREADY_MOUNTED,

        /** 曲柄轴向与宿主自转轴不一致。 */
        AXIS_MISMATCH,
    }

    /**
     * 判定曲柄能否吸附到被点击的转动件上。
     *
     * @param crankAxis 曲柄的安装轴向（由玩家点击的面推导，见 [GearAxis.of]）
     * @param host 被点击方块已登记的传动件；未登记传 null
     * @param hasMountedCrank 该坐标是否已经吸附了一个曲柄
     */
    fun evaluate(
        crankAxis: GearAxis,
        host: PlacementRules.Placed?,
        hasMountedCrank: Boolean,
    ): Decision {
        if (host == null) return Decision.NotApplicable

        // 曲柄没有盘面、也没有可安装的轴心：它只能作为"输入"，不能作为"宿主"。
        if (host.type == GearType.CRANK) return Decision.Reject(Reason.HOST_IS_CRANK, host)

        // 一个转动件只允许一个曲柄：两个曲柄共位会重复贡献应力容量，视觉上也会叠模。
        if (hasMountedCrank) return Decision.Reject(Reason.ALREADY_MOUNTED, host)

        // 轴向必须严格相等：不同轴装上去只是穿模，传动网上也不会建立任何边。
        if (host.axis != crankAxis) return Decision.Reject(Reason.AXIS_MISMATCH, host)

        return Decision.Snap(host)
    }

    /**
     * 某个轴向的转动件「哪个面」能被曲柄吸附，用于拒绝提示。
     *
     * 映射与 [GearAxis.of] 完全一致：点顶/底面得到 Y 轴，点东西面得到 X 轴，点南北面得到 Z 轴。
     */
    fun snapFaces(axis: GearAxis): String = when (axis) {
        GearAxis.Y -> "顶面或底面"
        GearAxis.X -> "东面或西面"
        GearAxis.Z -> "南面或北面"
    }
}
