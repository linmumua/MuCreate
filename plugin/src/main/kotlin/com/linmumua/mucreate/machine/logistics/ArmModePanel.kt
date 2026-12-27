package com.linmumua.mucreate.machine.logistics

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml

/**
 * 「分配方法」面板的 ArcMenu 菜单 YAML 序列化器（与 [com.linmumua.mucreate.valuebox.ValueBoxPanel] 同口径）。
 *
 * 主路径已经换成 Paper Dialog（见 [ArmModeDialogPanel]），这里是 **Dialog 不可用时的回退面板**，
 * 由 [ArmModeFeature.openArcMenu] 注册与打开。
 *
 * 菜单定义与具体模式无关（模式字形 / 名称都走 `{meta:...}`），所以整份 YAML 只序列化一次并缓存；
 * 打开时 `api.menus().register(...)`，之后每玩家复用同一份注册。
 *
 * @author linmumua
 */
object ArmModePanel {

    private val menuYamlCache: String by lazy { dump(ArmModeMath.buildMenuDoc()) }

    private val animationsYamlCache: String by lazy { dump(ArmModeMath.buildAnimationsDoc()) }

    fun menuYaml(): String = menuYamlCache

    fun animationsYaml(): String = animationsYamlCache

    private fun dump(root: Any): String {
        val options = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            isPrettyFlow = true
            indent = 2
        }
        return Yaml(options).dump(root)
    }
}
