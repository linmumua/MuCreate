package com.linmumua.mucreate.valuebox

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.Yaml

/**
 * 调值面板「ArcMenu 菜单 YAML」的序列化器。
 *
 * 参照 UltimateShop-ArcMenu 的做法：界面不再是插件用 `spawnPrivate` 摆的世界实体，而是一份
 * 由代码生成、用 `api.menus().register(plugin, id, menu, animations)` 注册的 **ArcMenu 菜单**。
 * 菜单由 ArcMenu 按画布 / 屏幕平面渲染，所以在任意玩家位置、朝向、俯仰、与马达距离下，
 * 面板都钉在同一块屏幕平面上（配合 MOUSE 指针模式固定视野），不再随世界坐标漂移。
 *
 * 纯计算（布局 / 拖换算 / 决策）全在 [ValueBoxMenuMath]，本对象只负责把它的数据模型
 * 转成 ArcMenu 可解析的 YAML 字符串（SnakeYAML，与 [ValueBoxStore] 同库）。
 *
 * 为什么底板用 rectangle + 已烘好小图、旋钮用 text 字形：ArcMenu 注册期对 image 节点的 source 只接受
 * **固定的小写 PNG 虚拟路径**（正则 `/[a-z0-9_./-]+\.(png|gif)`），不接受 `{meta:...}` 占位符；而拖动期
 * 「不重建菜单」唯一能原地刷新的是节点文本 content 的 `{meta:...}`。所以旋钮不用 image 节点，改成 text 节点：
 * `content = {meta:<槽位键>}`、`font = arcmenu:images`，META 值填 ArcMenu 索引出的旋钮字形字符（或空串）。
 * 这样菜单定义固定、image.source 全部合法，拖动只 `api.refresh` 个别 text 节点。
 *
 * @author linmumua
 */
object ValueBoxPanel {

    /**
     * 菜单定义的序列化结果缓存。菜单定义**与具体数值无关**、打开到关闭不变，所以整份 YAML 只需在
     * 进程内序列化一次（首次打开或首次测试时惰性生成）。此前每次打开都在服务器线程上重新
     * SnakeYAML dump 一份上百节点的文档 + 让 ArcMenu 重新解析，是「打开延迟大」的一个直接来源。
     */
    private val menuYamlCache: String by lazy { dump(ValueBoxMenuMath.buildMenuDoc()) }

    /** 动画文档缓存（同 [menuYamlCache]）。 */
    private val animationsYamlCache: String by lazy { dump(ValueBoxMenuMath.buildAnimationsDoc()) }

    /**
     * 把调值面板的完整菜单文档序列化为 YAML（结果按 [menuYamlCache] 缓存，重复调用不再重新序列化）。
     *
     * 菜单定义与具体数值无关（数值/滑块位置由会话 META 占位符在渲染 / `api.refresh` 时解析），
     * 所以整份菜单在一次会话里只注册一次、打开到关闭不变，拖动期间不重建。
     */
    fun menuYaml(): String = menuYamlCache

    /** 动画文档（最小可用，已缓存）。 */
    fun animationsYaml(): String = animationsYamlCache

    /** 仅供测试：清掉缓存以验证「缓存前后内容一致 / 确实只序列化一次」。 */
    internal fun peekMenuYamlForTest(): String = menuYamlCache

    private fun dump(root: Any): String {
        val options = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            isPrettyFlow = true
            indent = 2
        }
        return Yaml(options).dump(root)
    }
}
