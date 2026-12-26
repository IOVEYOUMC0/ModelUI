[简体中文](PLUGIN_API.md) | [English](PLUGIN_API_EN.md)

# 外部插件 API

ModelUI-Lab 通过 Bukkit 服务向服务端插件提供带版本号的调用接口。外部插件可查询已经编译的模型目录、打开
ModelUI 预览、生成带动作状态的原版物品载体，以及放置由 ModelUI 管理的临时展示实体，不需要依赖内部指令类或
数据位域。

API 版本 2 面向 Paper/Purpur 26.3，包含在 `ModelUILab.jar` 内。服务带版本号，未来若出现不兼容修改，会提供
新的服务接口，避免静默改变现有方法含义。

## 依赖与查找

外部插件可声明可选前置：

```yaml
softdepend: [ModelUILab]
```

编译时引用 `ModelUILab.jar`，运行后在 ModelUI 启用完成时查找服务：

```java
import lab.modelui.api.ModelUIService;
import org.bukkit.Bukkit;

ModelUIService modelui = Bukkit.getServicesManager().load(ModelUIService.class);
if (modelui == null || modelui.apiVersion() != ModelUIService.API_VERSION) {
    // ModelUI 不存在，或其 API 版本不兼容。
    return;
}
```

外部插件可以没有 ModelUI 时使用 `softdepend`，必须依赖时使用 `depend`。ModelUI 不反向依赖外部插件。

## 服务操作

```java
public interface ModelUIService {
    int apiVersion();
    List<ModelInfo> models();
    Optional<ModelInfo> model(String id);
    boolean openPreview(Player player, String modelId, int animation);
    ItemStack createItem(String modelId, DisplayAnimation animation, World world);
    AnimationPlayback playback(String modelId, DisplayAnimation animation, World world);
    WorldDisplay place(Plugin owner, Location location, String modelId,
                       DisplayAnimation animation, float scale);
    int clear(Plugin owner);
}
```

| 操作 | 结果 | 线程要求 |
| --- | --- | --- |
| `models()` / `model(id)` | 返回不可变的已编译目录快照 | 任意线程 |
| `openPreview(...)` | 打开指定动作的单模型对话框 | 服务端主线程 |
| `createItem(...)` | 返回新的原版载体 `ItemStack` | 查询传入的 `World` 安全时可跨线程调用 |
| `playback(...)` | 把物品载体、逻辑起点和进度查询组成一次播放会话 | 服务端主线程 |
| `place(...)` | 创建并返回受管理的固定 `ItemDisplay` | 服务端主线程 |
| `clear(owner)` | 移除该插件创建的全部存活展示实体 | 服务端主线程 |

在错误线程调用会抛出 `IllegalStateException`。未知模型、越界动作序号、无效缩放和格式错误会抛出
`IllegalArgumentException`，接口不会自动截断或静默忽略。

`ModelInfo` 提供目录 ID、展示名、带命名空间的物品模型 ID、按线路顺序排列的动作名称、编译得到的模型
高度，以及逐动作的编译时长。`animationInfo(index)` 返回时长秒数和默认播放方式。API 2 之前生成的目录在
重新构建前会返回零秒和 `DEFAULT`。

## 预览

```java
boolean shown = modelui.openPreview(player, "foxmaid", 3);
```

该调用使用与 `/modelui dialog` 相同的目录页面和权限。玩家离线、服务端不能接收对话框，或玩家没有
`modelui.preview` 时返回 `false`。外部插件自行决定何时向玩家提供该功能。

## 带动作的物品

`createItem` 返回一个纸物品载体，其中写入已编译模型的命名空间 `item_model` 和自定义模型数据标签。
返回的 `ItemStack` 可继续放到 `ItemDisplay`、展示框、手持栏、物品栏或其他原版物品渲染上下文中，不限于
ModelUI 自带的世界样例。

```java
ItemStack stack = modelui.createItem(
    "foxmaid",
    DisplayAnimation.looping(3),
    player.getWorld()
);
```

运动中的动作以传入世界当前的游戏刻作为起点。稍后重新创建物品会从起点重新播放。暂停状态不依赖时间：

```java
ItemStack pose = modelui.createItem(
    "foxmaid",
    DisplayAnimation.paused(3, 0.25),
    world
);
```

`DisplayAnimation` 包含：

- 0 到 15 的动作序号；
- `QUARTER`、`HALF`、`THREE_QUARTERS`、`NORMAL`、`ONE_AND_HALF`、`DOUBLE`、`TRIPLE` 或 `PAUSED`
  速度；
- `DEFAULT`、`LOOP`、`ONCE` 或 `HOLD` 播放方式；
- 仅用于暂停状态的相位。

`DEFAULT` 使用所选动作编译时记录的默认方式。速度表及限制与当前模型协议一致。`standard`、`looping`、
`once`、`holding` 和 `paused` 是便捷工厂方法。

通过 `createItem` 创建的物品由外部插件自行管理，包括它所在的实体或物品栏。ModelUI 不会追踪或移除该实体。

## 播放进度与发包展示

把物品发送给真实或虚拟展示实体时，同时创建播放会话：

```java
AnimationPlayback playback = modelui.playback(
    "foxmaid",
    DisplayAnimation.looping(3),
    world
);

ItemStack initialMetadata = playback.itemStack();
double progress = playback.progress();
double seconds = playback.durationSeconds();
boolean ended = playback.finished();
```

`progress()` 是根据传入 Bukkit 世界时间计算的逻辑相位。实际渲染相位由客户端着色器计算，着色器没有回传
通道，因此画面相位可能按正常客户端时钟延迟略晚于该值。`elapsedSeconds()` 是 ModelUI 的 24000 刻时间
窗口内已经经过的秒数。`durationSeconds()` 是编译后的有效播放周期，包含编码器为对齐世界时钟所做的小幅
循环漂移修正。暂停状态直接保存相位，所以结果精确。

代管展示可通过 `worldDisplay.playback()` 获取同一会话。调用 `play` 会开始新会话。

该会话同样适用于类似 CraftEngine 的纯发包 `ItemDisplay`。外部发包适配器把 `itemStack()` 返回的
`ItemStack` 写入虚拟展示实体元数据，并保存返回的会话对象。切换动作时创建新会话并重新发送物品元数据。
ModelUI 自己不发送虚拟实体数据包，也不代管适配器的查看者列表和移除生命周期。ModelUI 不会因此增加
ProtocolLib、PacketEvents 或 CraftEngine 依赖。

CraftEngine 的 `item_display` 家具元素采用同一种载体形式。它先发送虚拟 `minecraft:item_display` 添加实体
数据包，再发送实体数据，物品元数据由 CE 物品 ID 和物品补丁生成。因此 CE 配置必须生成匹配的 ModelUI
`item_model` 与 `custom_model_data.colors[0]`，或者由单独的适配器发送 API 会话中的物品载体。CE 家具配置
不能直接接收 Bukkit `ItemStack`。

进度只对应几何动画。纹理翻页继续使用独立的编译时钟。

## 代管世界展示

```java
WorldDisplay display = modelui.place(
    this,
    location,
    "foxmaid",
    new DisplayAnimation(3, DisplayAnimation.Speed.DOUBLE,
        DisplayAnimation.Playback.LOOP, 0),
    1.5f
);

display.play(DisplayAnimation.holding(2));
display.scale(2.0f);
display.remove();
```

展示实体是不持久化的固定 `ItemDisplay`，位置和朝向取自传入的 `Location`。`play` 使用实体所在世界当前的
游戏刻重新开始动作。`scale` 修改 0.1 到 16 范围内的等比缩放。`remove` 可重复调用，只有实体仍带创建插件
对应的 ModelUI 所有者标记时才会移除。

ModelUI 按传入 `place` 的 `Plugin` 管理展示实体，并在以下情况清理：

1. 所有者调用 `WorldDisplay.remove()` 或 `modelui.clear(owner)`；
2. 所有者插件禁用；
3. ModelUI 禁用。

每个外部插件默认最多同时拥有 256 个代管展示实体。可在 ModelUI 的 `config.yml` 中修改
`api.max-displays-per-plugin` 并重启。通过 `createItem` 创建的物品由调用方持有，不计入该限制。

## 自动转换与热重载

`converter.enabled` 关闭时，`/modelui reload` 只重新载入当前目录。开启后，它与 `/modelui convert` 都会
调用构建器，并在成功后热重载新目录。两个命令均需要 `modelui.reload` 权限。

配置现有 ModelUI 项目目录：

```yaml
converter:
  enabled: true
  project-root: "/srv/modelui-lab"
  python-executable: "python"
  client-jar: ""
  output-directory: "generated"
  timeout-seconds: 600
  resource-pack:
    url: "https://pack.example/modelui/ModelUI-Lab.zip"
    prompt: "ModelUI model pack"
    force: false
```

插件在后台进程调用 `pack/make_pack.py`，不会经过系统命令行解释器。在配置项目的 `models/` 中添加或替换
模型后执行 `/modelui convert`。构建器会按原有目录规则扫描这些输入。

每次构建写入新的 `.converter-*` 暂存目录。插件确认四份制品齐全且两个 ZIP 均可读取后，才替换
`plugins/ModelUILab` 下配置的直接子目录，例如 `generated/`。超时、失败或制品不完整时，已发布目录保持
不变。安装成功后，ModelUI 停止旧预览运行状态、载入新目录、重建预览组件，并原地更新已经注册给外部
插件的同一个 `ModelUIService` 对象。

配置 `resource-pack.url` 后，ModelUI 计算 SHA-256 并向在线玩家发送新资源包。该 URL 必须由 HTTP 服务实际
提供对应 ZIP。URL 留空时只完成本地生成和目录热重载。客户端仍需完成资源重载后才会显示新增贴图及着色器。

这一层是 ModelUI Python 编译器的协调器。服务端必须提供 Python、NumPy、Pillow 和配置的项目目录，
ModelUI 不内嵌这些运行库，也不是 BetterModel 那种纯 Java 同进程转换器。

## 暂存外部模型导出

`tools/import_external.py` 是供导出 Blockbench 工程及 GeckoLib 兼容动画侧车的外部插件或转换器使用的可选
构建期桥接工具。ModelUI 不会在运行期加载该导出插件。

```powershell
python -X utf8 tools/import_external.py path/to/model.bbmodel `
  --id foxmaid --name "Fox Maid" `
  --animation-file path/to/gecko.json `
  --animation idle --animations "parallel0,parallel1" `
  --parameter ysm.head_pitch=0 --parameter ysm.is_close_eyes=0 `
  --output models
```

该命令会：

1. 校验目录 ID、展示名、模型及侧车；
2. 复制 `.bbmodel`、其内嵌贴图、可解析的本地 PNG 引用及对应 `.mcmeta`；
3. 把侧车复制为 `<id>.animations.json` 并生成 `<id>.ui.json`；
4. 使用 ModelUI 常规 Blockbench 与动画读取器读取暂存文件，构建选中的动作并输出提示；
5. 目标已有不同文件时拒绝覆盖，只有传入 `--force` 才明确替换。

`--animations all` 会按来源顺序在协议的 16 条动作槽限制内选择全部动作。主动作占用一个槽，因此还会选择
最多 15 个附加动作，多出的名称会被明确输出。显式逗号列表超过限制时直接报错。省略 `--animations` 时只
选择主动作。

`--parameter QUERY=VALUE` 按 BetterModel 命名查询上下文的思路，为 ModelUI 的编译期 Molang 求值器提供固定
数值。裸名称会写成 `query.<name>`。数值会烘焙进该模型变体，运行期不会自动变化。需要表达多个
BetterModel 风格状态时，用不同 ID 和参数组分别调用导入器，再由服务端选择对应的已编译模型 ID。这样原本
因缺少查询参数而被跳过的独立通道可以继续转换。

这一步只负责暂存与解析预检。`pack/make_pack.py` 仍负责正式编码及后端检查，生成的资源包仍需安装并加载
到客户端。

## 服务不负责的内容

`ModelUIService` 的渲染方法只操作已经编译进目录的模型，不会编译外部插件传入的任意模型。独立的管理员
转换流程可以在替换生成制品后调用离线编译器，再更新服务端目录。

对于 MaidTalesCore 这类第三方模型来源：

1. 其构建或转换工具生成支持的 `.bbmodel`，需要时同时生成 GeckoLib 动画侧车文件；
2. `tools/import_external.py` 把选中的文件暂存到 `models/`，再由 ModelUI 的离线资源包构建器编译，并把
   选中的动作写入目录；
3. 服务端发布或加载生成的资源包及 `models.tsv`；
4. 外部插件使用本接口引用编译后的目录 ID。

这样 BetterModel、CraftEngine 与 ModelUI 保持互相可选。第三方素材继续遵守各自许可证，不能在未取得兼容
授权时作为 ModelUI 的 MIT 资源一同发布。

此接口不改变渲染后端与 Iris 兼容级别中的后端限制。Mesh 仍为实验性后端，Native 仍是静态原版物品路线。

## 验证范围

API 值转换、载体标签、逻辑进度、参数校验、Paper 26.3 编译、Bukkit 服务注册和插件生命周期代码已做
离线检查。本轮不宣称已经完成真实 Paper 服务端、Folia、CraftEngine 虚拟展示联动、Sodium、Iris 或
Minecraft 客户端联调。
