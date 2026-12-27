# 08 调值界面 ArcMenu 模板（原版 Create ValueSettingsScreen 复刻）

作者：linmumua

本文记录创造马达 / 调速器调值界面的做法，作为以后其它「原版 Create GUI → ArcMenu」的模板。
流程是：反编译原版取常量 → 裁贴图 → 先做 ArcMenu 菜单原型进服调外观 → 外观确认后再接进插件代码。

## 1. 原版来源（反编译 create-1.21.1-6.0.10.jar）

用 `javap -p -c -constants` 读字节码，没有用反编译器。

| 类 / 方法 | 取到的内容 |
|---|---|
| `foundation.gui.AllGuiTextures`（枚举构造 `(name, ordinal, texture, x, y, w, h)`） | 所有贴图 UV |
| `content.kinetics.motor.KineticScrollValueBehaviour.createBoard` | `maxValue=256`、`milestoneInterval=32`、两行标签 `⟳`（正转）/ `⟲`（反转） |
| `foundation.blockEntity.behaviour.ValueSettingsScreen.init` | `cellWidth = max>128 ? 1 : 2`、`milestoneSize = 4`、`valueBarWidth = (max+1)·cell + 1 + 9·4 = 294`、窗口高 `rows·11` |
| `ValueSettingsScreen.renderWindow` | 左框（标签列）+ 右框（值条区）、槽底拉伸、每行一条值条 + 9 个刻度 |
| `ValueSettingsScreen.renderBrassFrame` | 黄铜框九宫格：角 4×4，边 3 宽 |
| `ValueSettingsScreen.getCoordinateOfValue` | 钮的 x、每行中心 y（公式见 `ValueBoxBoardMath.knobX / rowCenterY`） |

`widgets.png` 只有通用按钮 / 槽位，没有调值滑块；滑块全部在 `value_settings.png`。

## 2. 贴图（value_settings.png 的 UV）

| 常量 | x,y,w,h | 含义 | 裁切文件 |
|---|---|---|---|
| `VALUE_SETTINGS_BAR` | 7,0,249,8 | 值条轨道（原版按 248 宽平铺） | `slider_track.png` |
| `VALUE_SETTINGS_BAR_BG` | 75,9,1,1 | 槽底色 `#0E0000` | `slider_track_bg.png` |
| `VALUE_SETTINGS_CURSOR_LEFT/CURSOR/CURSOR_RIGHT` | 0,9,3,14 / 4,9,56,14 / 61,9,3,14 | 数值钮左端 / 中段（拉伸）/ 右端 | `knob_left/mid/right.png` |
| `VALUE_SETTINGS_MILESTONE` | 0,0,7,8 | 刻度 | `tick.png` |
| `VALUE_SETTINGS_LABEL_BG` | 0,31,161,11 | 标签底板 | `label_bg.png` |
| `BRASS_FRAME_*` | 见 `AllGuiTextures` | 黄铜框九宫格 8 片 | `frame_*.png` |

裁切图放两处：
- 项目：`craftengine/create/resourcepack/assets/create/textures/font/valuebox/`
- 测试服 ArcMenu：`plugins/ArcMenu/images/valuebox/`（菜单里用 `/valuebox/xxx.png` 引用）

## 3. 原型菜单

- 生成器：`tools/gen_valuebox_menu.py`（改常量重新跑，不要手改 YAML）
- 输出：`plugins/ArcMenu/menus/valuebox-prototype.yml`，菜单 id `valuebox-prototype`
- 打开：新增图片后 `/arcmenu reload all`，只改 YAML 用 `/arcmenu reload`；然后 `/arcmenu open valuebox-prototype`
- 画布：400×160、`pixels-per-block 42.7`（不能改，改了鼠标不可见）、`distance 3`、`depth-mode layered`
- 设计坐标：Create GUI 像素、左上原点、y 向下；输出时 `(设计 − 画布中心) × SCALE`，`SCALE = 0.65`
- 内容窗口左上角 `OX=36, OY=52`；左框比右框下移 7 个设计单位（进服实测对齐）

## 4. ArcMenu 渲染踩坑（这次进服实测得出）

| 现象 | 原因 | 做法 |
|---|---|---|
| 整块超出屏幕 | `distance 3` 下约 320 画布单位就占满屏宽 | 全局 `SCALE` 缩小，内容控制在屏宽七成左右 |
| 1×1 小图拉伸成槽底后整条错位、超出框 | 小图拉伸后位置和宽度都会偏 | 纯色块一律用 `rectangle` |
| 九宫格 8 片拼框，角和边错开 | 缩放后每片只有 2～3 单位，各自偏差不同 | 用 PIL 先烘成一整张图（`label_box.png`） |
| 宽图（302 px）的框上边断开、下边跑进内容 | 大尺寸图片位置不准；切成两半也没用 | 大框改用 12 个 `rectangle` 叠 3 层 1 px 边：`#704630` / `#F4C86A` / `#CB9E59` |
| `rectangle` 顶部少 10% | ArcMenu 已知行为 | 高度设 `h/0.9`，底边不动 |
| 文字不居中 | `text` 的 `offset.y` 约等于文字底边，且每种字形墨迹不同 | 按截图量偏差逐个修正（钮上数字上移 4、右移 1.2；⟳/⟲ 各自修正） |
| 重叠元素闪烁 | 同 z 打架 | 重叠的元素 z 必须不同 |

调整方法：用户进服截图 → PIL 按颜色量边缘像素 → 换算成设计单位修常量 → 重新生成。

## 5. 接入插件（创造马达 / 调速器）

托管应用 `mucreate:valuebox` 没有元素 API，只能 `spawnPrivate` 显示实体，所以：

1. `tools/bake_valuebox_board.py` 把静态部分（两个黄铜框 + 槽底 + 两条值条 + 刻度）烘成 `board.png`（335×27），钮烘成 `knob.png`（24×14），放进 `plugins/ArcMenu/images/valuebox/`，`/arcmenu reload all` 后被 ArcMenu 索引成字体字形。
2. `ValueBoxPanel` 用 `api.resources().image("/valuebox/board.png")` 取 `ArcMenuImageAsset`（字形字符 + 字体），各用一个 `TextDisplay` 显示。共 7 个实体：底板、钮、钮上数字、⟳、⟲、标题、提示。
3. 坐标全部走 `ValueBoxBoardMath`：板坐标（board.png 左上原点）→ 设计坐标 → 画布坐标，与原型同口径。
4. 交互同原版：指针在上行是正转、下行是反转，值跟随指针横向位置（`valueAtCanvas` 照 `getClosestCoordinate` 先挑行再挑值）。ArcMenu 没有按下 / 松开事件，所以是「左键开始 → 移动指针 → 再左键确认」，右键取消恢复原值。
5. 幂等：一个会话只生成一次实体；同尺寸画布只平移；数值变化只移动钮、改数字。同一玩家已有会话时不再 `openApplication`。
6. 图片未索引（没执行 `reload all`）时只打一次警告，调值仍可用，只是缺贴图。

## 6. 复用到其它界面

1. 在 `AllGuiTextures` 里找到该界面用到的常量，读对应 Screen 的 `init/render*` 取布局公式。
2. 复制 `tools/gen_valuebox_menu.py`，换常量和元素；先出原型菜单给用户进服看。
3. 小图、九宫格、宽图按第 4 节处理。
4. 确认后照第 5 节：静态部分烘整图，动态部分单独实体，布局公式抽成纯函数并写单测。
