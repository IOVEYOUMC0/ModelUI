<div align="right">

[简体中文](README.md) | [English](README_EN.md)

</div>

# ModelUI-Lab

**GPU-driven 3D rendering for vanilla Minecraft.**

面向 Minecraft 原版客户端的实验性三维模型渲染框架。

ModelUI-Lab 利用 Minecraft 原生资源包与核心着色器，将模型几何、材质、骨骼及动画数据编码为 GPU 可读取的资源，实现无需客户端模组的实时三维模型渲染。

项目旨在探索原版客户端渲染管线的能力边界，并提供可复用、可扩展的模型渲染基础设施。

> 本项目仍处于实验性开发阶段，部分功能及第三方兼容性尚未完成全面验证。

## Features / 特性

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
- 几何动画与纹理翻页使用独立时钟、速度和周期相位。
- 自适应动画采样与数据纹理编码。

### 渲染性能

- GPU 实时射线求交。
- BVH 层次包围盒空间索引。
- 紧凑的模型及动画数据编码。
- 渲染逻辑与模型资源解耦。
- 多模型实例共享渲染核心。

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

ModelUI-Lab 不依赖客户端模组，也不需要为模型的每个骨骼创建独立的展示实体。

模型编译器将模型几何、骨骼、动画、材质及空间索引编码为数据纹理。客户端通过核心着色器识别模型资源，解码数据并实时计算模型姿态与可见表面。

GUI 与世界空间渲染使用不同的渲染载体，但共享模型数据格式及渲染核心。

```mermaid
flowchart TD
    A[Model Assets] --> B[Model Compiler]
    B --> C[Data Textures]
    C --> D[GPU Rendering Core]
    D --> E[GUI Rendering]
    D --> F[World Rendering]
    D --> G[Item Rendering]
```

## Compatibility / 兼容性

| 环境 | 支持状态 |
| --- | --- |
| Minecraft 26.3 | 支持 |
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
- `mesh` 后端目前只支持静态世界物品模型，GUI 仍使用共享射线核心。
- Native 后端只接受静止、轴对齐且无镜像的盒子，不能表示三角面、剪切、动画和翻页贴图。
- lightmap alpha 数据旁路是默认关闭的实验构建选项，仍需 OpenGL 与 Vulkan 客户端验证。
- 新增模型及动画资源仍需要构建并加载资源包。
- 运行时参数受原版客户端可用数据通道限制。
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
