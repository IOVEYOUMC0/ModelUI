<div align="right">

[简体中文](README.md) | [English](README_EN.md)

</div>

# ModelUI-Lab

**在原版 Dialog 中运行的交互式三维模型查看与渲染框架。**

ModelUI-Lab 以 Minecraft 原版 Dialog 作为界面载体，以自定义字体、透明命中字形和文字精灵对象作为渲染入口。离线编译器将模型几何、骨骼、动画、贴图引用和空间索引编码为数据纹理，客户端核心 GLSL 着色器在界面绘制阶段实时恢复姿态、计算可见表面并输出三维画面。

交互层以 Dialog 点击命中区作为服务端输入，配合客户端悬停提示，重建视角方向与缩放倍率。客户端无需安装模组，即可在纯原版界面中完成可循环旋转、缩放、切换动作和查看玩家装扮的 360° 模型浏览。

项目同时保留世界空间、物品和展示实体渲染，以及 Ray、Mesh、Native 三种数据使用方式，用于探索原版客户端渲染管线的能力边界。

> 本项目仍处于实验性开发阶段，部分功能及第三方兼容性尚未完成全面验证。

## Features / 特性

### Dialog 交互查看

- 使用原版 Dialog 承载固定的大模型工作室、动作按钮、视角工具栏和设置界面。
- 使用自定义 bitmap、space 和 control 字体构造透明点击区域、像素间距、悬停提示和可见像素图标。
- 在文字布局中放置模型精灵对象，由核心着色器把普通界面精灵扩展为实时三维画面。
- 使用四个可见字体图标直接控制左转、右转、缩小和放大，点击后立即更新并保留客户端光标。
- 工作室固定显示大尺寸模型，不再叠加长刻度列表、重复小模型或需要二次确认的数字滑条。
- yaw 与缩放相位使用循环步进，连续点击即可跨越首尾并完成完整 360° 查看。

### 模型渲染

- GUI 内实时三维模型预览。
- 世界空间模型渲染。
- 手持物品、物品栏及展示实体渲染。
- 玩家模型与装扮预览。
- 模型旋转、缩放及视角控制。
- 世界空间深度遮挡、光照、雾及发光描边。
- 按模型选择 directional、ambient 或 emissive 光照策略。
- 世界物品的显示上下文可使用独立旋转、平移和缩放覆盖。
- 静态 Mesh 后端，以显式描述符把静止模型提交到普通光栅几何路径。
- Native 静态后端，把可表示的轴对齐盒子折回真正的原版物品模型。

### 模型与动画

- 支持 Blockbench 4/5 模型格式。
- 支持 Bedrock 与 GeckoLib 模型及动画格式。
- 支持部分 Molang 表达式。
- GPU 骨骼动画与连续插值。
- 骨骼可见性动画。
- 动态动画状态及播放参数控制。
- 编译期 Molang 参数变体，以及供真实或发包展示使用的逻辑播放进度。
- 几何动画与纹理翻页使用独立时钟、速度和周期相位。
- 自适应动画采样与数据纹理编码。

### 渲染性能

- GPU 实时射线求交。
- BVH 层次包围盒空间索引。
- 紧凑的模型及动画数据编码。
- 渲染逻辑与模型资源解耦。
- 多模型实例共享渲染核心。
- 通过 Bukkit `ServicesManager` 向外部插件提供版本化目录、预览、物品载体和世界展示接口。
- 可选的后台转换协调器，在 `/modelui reload` 或 `/modelui convert` 时生成、校验并热重载资源包制品。

### Shader Composer

内置独立的着色器合成工具，用于降低核心着色器之间的资源冲突。

- GLSL 结构化解析与代码注入。
- 着色器接口及符号冲突检测。
- 自动分配可用的插值通道。
- 支持重复注入检测。
- 支持编译验证、错误诊断及回滚。
- 支持独立使用、自动注入及手动集成。

### CraftEngine Integration

提供可选的 CraftEngine 资源包工作流集成。

通过 CraftEngine 的公开接口，将 ModelUI-Lab 的着色器及模型资源接入资源包构建流程。

CraftEngine 并非本项目的强制依赖。

## How It Works / 工作原理

ModelUI-Lab 不依赖客户端模组，也不需要为模型的每个骨骼创建独立的展示实体。这里的“纯原版”指客户端界面和渲染载体，服务端仍可使用 Paper/Purpur 插件的 Dialog API 创建内容并响应原版控件事件。

一次 Dialog 查看会话分为四个相互配合的部分：

1. **界面载体。** 原版 Dialog 提供固定模型画布、工具栏、按钮和悬停说明，所有交互都发生在客户端原生界面内。
2. **字体与文字入口。** 自定义字体提供固定步长、透明命中字形和可见像素图标。模型精灵放入文字布局后，普通图形绘制会进入 ModelUI 着色器。
3. **模型数据。** 离线编译器把几何、骨骼、动画、材质和索引写入数据纹理。客户端无需为每个骨骼创建实体，也不需要逐帧接收模型姿态。
4. **实时渲染与交互反推。** GLSL 根据当前动作、时间、界面标记和相机参数计算实时三维画面。服务端根据命中的工作室图标立即更新 yaw 和缩放倍率。

```mermaid
flowchart TD
    A[Model Assets] --> B[Model Compiler]
    B --> C[Data Textures]
    C --> D[GLSL Model Renderer]
    E[Vanilla Dialog] --> F[Custom Font and Text Layout]
    F --> D
    F --> G[Clickable Font Icons and Hover Hints]
    G --> H[Server Camera State]
    H --> E
    D --> I[360-degree Model View]
    C --> J[World, Item and Display Rendering]
```

ModelUI 不会读取任意连续的鼠标坐标。原版 Dialog 的悬停提示属于客户端界面行为，不会把鼠标位置发送给服务端。工作室把四个可点击像素图标映射为离散的视角与缩放状态，再通过循环选择实现完整的 360° 查看体验。

## Compatibility / 兼容性

| 环境 | 支持状态 |
| --- | --- |
| Minecraft 26.3 原版客户端 | 支持 |
| Paper / Purpur 26.3 Dialog API | 服务端交互载体 |
| 原版 OpenGL 渲染 | 已验证 |
| 原版 Vulkan 渲染 | 已验证 |
| CraftEngine | 可选集成，待真实服务器验证 |
| 第三方核心着色器资源包 | 部分支持，可通过 Shader Composer 集成 |
| Sodium | 尚未验证 |
| Iris / 第三方光影 | 暂不支持世界空间模型渲染 |

> **注意：** 当前世界空间模型渲染仅面向 Minecraft 原版渲染管线，尚未适配 Iris 等第三方光影管线。
>
> Shader Composer 用于解决资源包核心着色器之间的冲突，并不提供第三方光影兼容能力。

ModelUI-Lab 会扩展 Minecraft 核心着色器。对于修改相同着色器的第三方资源包，需要通过 Shader Composer 或手动方式进行兼容处理。

不保证任意第三方着色器均可自动合成。

## Performance / 性能

项目使用 GPU 空间索引、动画插值及紧凑的数据编码，以降低复杂模型的渲染与存储开销。

实际性能取决于：

- 模型几何复杂度。
- 骨骼及动画复杂度。
- 模型的屏幕覆盖面积。
- 同屏模型数量。
- GPU 架构及渲染后端。

详细测试环境、性能数据及已知限制请参阅项目验证文档。

## Limitations / 已知限制

- 当前仅支持指定的 Minecraft 客户端版本。
- 不保证与所有第三方核心着色器及光影兼容。
- 部分高级动画特性尚未实现。
- `mesh` 后端仍为实验性，只支持静态世界物品模型和连续八 lane 的 subgroup 环境。缺少扩展时资源包会安全编译，但 Mesh 载体不绘制；GUI 继续使用共享射线核心。
- Native 后端支持静止盒子和 26.3 方块元素的 Euler 旋转，不能表示三角面、骨骼旋转缩放、剪切、动画和翻页贴图。
- lightmap alpha 数据旁路是默认关闭的实验构建选项，仍需 OpenGL 与 Vulkan 客户端验证。
- 新增模型及动画资源仍需要构建并加载资源包。
- 生产转换与 `/modelui convert` 使用内置 Java 编译器，不再要求 Python、NumPy、Pillow 或客户端 JAR。Python 仍作为可选参考实现；当前迁移边界见 [Java 编译器](docs/JAVA_COMPILER.md)。
- 运行时参数受原版客户端可用数据通道限制。
- 服务端不能获得任意连续的鼠标坐标。Dialog 悬停提示留在客户端，交互状态由工作室图标命中推算。
- 低端 GPU 及不同硬件环境仍需进一步测试。

## Roadmap / 开发计划

- [ ] 完善真实服务器环境测试。
- [ ] 扩展 Minecraft 版本兼容。
- [ ] 完善第三方着色器及光影兼容。
- [ ] 优化普通文本及物品渲染路径。
- [ ] 完善运行时动画控制。
- [ ] 提供稳定的开发者 API。
- [ ] 完善模型编译工具及开发文档。

## Documentation / 文档

项目文档包含：

- 模型数据格式
- 渲染参数协议
- 世界空间渲染
- 着色器接入规范
- CraftEngine 集成
- 验证与性能测试记录
- [新增模型选项](MODEL_OPTIONS.md)
- [渲染后端与 Iris 兼容层级](docs/RENDER_BACKENDS.md)
- [后端性能与资源记录](docs/PERFORMANCE.md)
- [外部插件 API](docs/PLUGIN_API.md)
- [Java 编译器、CLI 与迁移边界](docs/JAVA_COMPILER.md)
- [命令与插件模块](docs/COMMANDS.md)
- [Dialog 交互与字体渲染模型](docs/INTERACTION_MODEL.md)

## Contributing / 参与开发

欢迎提交 Issue、Pull Request、兼容性报告及性能测试结果。

提交渲染问题时，请尽可能提供 Minecraft 版本、GPU 型号、渲染后端、资源包配置及可复现的模型资源。

## 技术参考 / Technical References

以下项目为本分支的显示上下文、光栅代理几何、载体恢复和光照旁路研究提供了重要参考：

- [Godlander/objmc](https://github.com/Godlander/objmc)
- [JagerMeistars/obj-cubed](https://github.com/JagerMeistars/obj-cubed)
- [JNNGL/vanilla-shaders](https://github.com/JNNGL/vanilla-shaders)
- [DartCat25/CEM-S](https://github.com/DartCat25/CEM-S)

这些项目均采用 MIT 许可证。ModelUI-Lab 的实现保持独立数据格式和着色器架构。

## Contributors / 贡献者

Special thanks to [ChengZhiMeow](https://github.com/ChengZhiMeow) for contributing to the renderer architecture, optimization, shader compatibility, and testing.

特别感谢 [橙汁喵（ChengZhiMeow）](https://github.com/ChengZhiMeow) 对渲染器架构重构、性能优化、Shader 兼容及测试工作的贡献。
