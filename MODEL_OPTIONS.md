[简体中文](MODEL_OPTIONS.md) | [English](MODEL_OPTIONS_EN.md)

# 新增模型选项

这些设置可以写入 `pack/gallery.json` 的模型条目，或放在 `models/<模型名>.ui.json`。未设置的模型继续使用原有射线渲染和默认时钟。

## 光照

```json
{
  "lighting": "ambient"
}
```

- `directional` 是默认值，`flat` 是其兼容别名。GUI 使用预览灯的方向、边缘和工作室环境光，世界空间使用原版方向光与采样到的 lightmap。
- `ambient` 保留世界空间的光照贴图颜色和环境项，移除方向光对面部的分面效果。GUI 只保留工作室环境项。
- `emissive` 让整个模型绕过方向光。雾、物品叠加颜色和颜色调制仍然生效，单个面的发光标记继续有效。

射线后端没有连续顶点法线，因此暂不接受 `smooth`。平滑插值需要普通网格后端提供每顶点法线。

## 编译期 Molang 参数

```json
{
  "molang": {
    "query.health": 20,
    "ysm.head_pitch": 0,
    "variable.phase": 0.25
  }
}
```

`molang` 接受最多 256 个命名数值。数值在资源包构建期送入 Molang 求值器并烘焙到该模型的动作数据，运行期不会更新。需要不同状态时，应为每个参数组构建不同模型 ID 的变体，再由服务端选择相应模型。`tools/import_external.py --parameter QUERY=VALUE` 可自动写入此设置，裸名称会转换为 `query.<名称>`。

这与 BetterModel 的命名查询上下文采用相近的参数组织方式。区别在于 ModelUI 的 GPU 程序没有服务端逐帧函数求值或回读通道，因此当前传送的是编译期参数组和预编译动作变体。

## 独立纹理时钟

```json
{
  "texture_clock": {
    "speed": 0.5,
    "start": 0.25,
    "mode": "hold"
  }
}
```

纹理翻页不再直接跟随几何动画的世界时间。时间以秒计算，每本翻页贴图使用自己的精确帧率和帧数。`speed` 是播放倍率，可为 0 至 31.875，步长 0.125。`start` 是 0 至 1 的整段动画相位，会乘以该贴图的帧数。`mode` 支持 `loop` 循环、`once` 播放一次后回到首帧、`hold` 播放一次后停在末帧。速度为 0 时使用 `start` 作为固定相位。几何动画仍由服务器携带的颜色标签控制，因此两者可以独立播放、暂停和停在不同相位。旧 v5 数据没有新特性标志时继续使用原来的 1 倍速循环和四分之一 FPS 精度。

## 世界显示上下文

```json
{
  "world": {
    "display": {
      "gui": {"scale": 0.75, "translation": [0, 1, 0]},
      "firstperson_righthand": {"rotation": [0, -20, 0]}
    }
  }
}
```

可覆盖的原版上下文为 `gui`、`fixed`、`ground`、`head`、`thirdperson_righthand`、`thirdperson_lefthand`、`firstperson_righthand` 和 `firstperson_lefthand`。每个上下文可只写 `rotation`、`translation`、`scale` 中需要调整的项。缩放可用一个数或三轴数组。

## 静态网格后端

```json
{
  "backend": "mesh"
}
```

`ray` 是默认后端。`mesh` 为世界物品载体的每个面生成一个代理四边形。载体 UV 明确选择 2×2 描述符中的角标，描述符再定位对应的 2×2 顶点记录。主载体面与东侧基准面共八个顶点，着色器从 Minecraft 已经烘焙到顶点坐标中的 ItemModel、ItemDisplay、旋转、平移和非等比缩放恢复仿射矩阵，再变换位置和法线。之后交给原版光栅化、插值和深度路径。

该后端仍标记为实验性，有以下明确限制：

- 只支持没有周期动画的静态模型。
- 只替换世界物品载体，GUI 仍使用共享射线核心。
- 支持 directional、ambient、emissive 和逐面发光。
- 原版轮廓路径使用同一批真实顶点，不再追踪代理盒形状。
- 暂不支持 `world.stretch`。
- Mesh 顶点阶段需要图形设备支持 subgroup ballot/broadcast，载体元素占连续的八个 subgroup lane。扩展使用可选 `enable`，Composer 会去重并拒绝覆盖目标的显式 `disable`。没有扩展时资源包仍可加载，但签名 Mesh 载体被裁到屏幕外，不会回退显示小代理盒。
- 每个模型面增加一个代理四边形。性能、阴影和第三方资源包兼容性仍需客户端基准验证。
- `mesh` 不提供 Iris 或任意光影兼容。光影替换核心程序时仍需要专门的接入工作。

## Native 后端

```json
{
  "backend": "native"
}
```

Native 把统一 IR 折回真正的原版物品模型元素，不需要 ModelUI 世界顶点着色器恢复几何。它接受静止盒子、26.3 方块元素支持的 Euler 旋转、UV 四分之一转和多材质。无法移入单元素旋转的骨骼旋转缩放、三角面、剪切、镜像负行列式、零厚度、翻页贴图、发光面、`world.stretch` 和非 directional 光照会明确拒绝，不会静默丢失。

完整资源包中的 GUI 预览仍使用共享 Ray 数据。仅需要原版静态模型时使用：

```powershell
python -X utf8 pack/make_pack.py --native-only --output native.zip
```

该 ZIP 不包含任何核心着色器覆盖，并将 PNG 裁成带透明边距的纯美术区域、重定 UV，从而移除 Ray 头部、几何与动画表以及 Mesh 描述符。它也不含依赖定制文字着色器的 GUI 与 Wardrobe 预览。`native_dynamic.plan` 可按相同刚体轨迹分组 Cube 并计算实体、更新频率和 LOD 策略，服务端调度器尚未实现。详细协议见 [渲染后端](docs/RENDER_BACKENDS.md)。

## Lightmap 数据旁路

lightmap 旁路是构建开关，不属于单个模型：

```powershell
python -X utf8 pack/make_pack.py --lightmap-telemetry
```

启用后，`core/lightmap.fsh` 把 18 个光照字段的字节写入 lightmap 的 alpha。ModelUI 的传送着色器使用 RGB，完整状态可通过 `telemetry.glsl` 的 `labTelemetry` 和 `labTelemetryVector` 读取。字段顺序为：

| 字段 | 内容 |
|---|---|
| 0–5 | `SkyFactor`、`BlockFactor`、`NightVisionFactor`、`DarknessScale`、`BossOverlayWorldDarkeningFactor`、`BrightnessFactor` |
| 6–8 | `BlockLightTint` |
| 9–11 | `SkyLightColor` |
| 12–14 | `AmbientColor` |
| 15–17 | `NightVisionColor` |

该选项默认关闭，因为原版和其他核心着色器可能把 lightmap alpha 当作颜色透明度。启用构建后需要在原版 OpenGL 与 Vulkan 客户端上重新验证画面和第三方资源包，再决定是否默认发布。

旁路原型目前不能与 `mesh` 后端同时启用，因为普通光栅分支仍由原版物品片段着色器完成，无法像射线分支一样只读取 lightmap RGB。standalone 与 Composer/CraftEngine 模块现在都会携带相同的 lightmap 补丁和启用定义。
