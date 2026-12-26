# Java 模型编译器

ModelUI 的生产编译链由 Java 多模块工程实现。`modelui-plugin`、独立 CLI 和后续外部工具共用同一条路径，
不需要安装 Python、NumPy、Pillow，也不会启动隐藏的 Python 子进程。

## 模块

| Gradle 模块 | 目录 | 职责 |
|---|---|---|
| `modelui-composer` | `composer/` | 着色器合成、冲突检测、扩展作用域分析和模块校验 |
| `modelui-compiler` | `compiler/` | 输入读取、统一场景结构、动画、Molang、索引、数据纹理及后端编码 |
| `modelui-pack` | `java-pack/` | 资源包、模块协议、时装图集、制品验证、缓存与事务输出 |
| `modelui-api` | `plugin/src/lab/modelui/api` | Bukkit Service 的稳定值类型和接口 |
| `modelui-plugin` | `plugin/` | Paper 运行时、转换执行器、热重载和资源包发布 |
| `modelui-cli` | `cli/` | 可单独部署的命令行构建器 |

编译器核心不依赖 Bukkit、Paper、NMS 或 CraftEngine。Paper 类型只出现在 API 和运行时模块。Gradle
Wrapper 固定在 `gradle/wrapper/gradle-wrapper.properties`。

## 构建与使用

Windows：

```powershell
.\gradlew.bat :modelui-cli:jar :modelui-plugin:jar :modelui-composer:jar
java -jar cli\build\libs\ModelUI-CLI.jar build `
  --project . --output dist --jobs 2 --memory-mb 512 --cache build\model-cache
```

Linux/macOS 使用 `./gradlew` 和 `/` 路径。CLI 的诊断和进度各占一行 JSON：

```json
{"level":"progress","completed":2,"total":3,"model":"lantern"}
{"level":"info","ok":true,"models":3,"outfits":2,"packBytes":135244,"cacheHits":0,"elapsedMs":739}
```

其他命令：

```text
build   生成资源包、模块、models.tsv、models-report.json 和 build.json
native  只导出 gallery 中 backend=native 且 animation=static 的纯原版 ZIP
check   校验已有目录中的协议、ZIP/CRC、目录一致性及回执
version 输出编译器和缓存协议版本
```

`native` 不创建 Ray/Mesh 数据纹理、空间索引或核心着色器。`build` 默认不覆盖非空目录，避免把失败或
不完整的暂存目录发布成成功结果。Paper 转换器先写入同级暂存目录，再交给现有安装、备份和回滚流程。

## 当前迁移范围

已可运行并参与生产构建：

- Blockbench 4.x/5.x 工程、Bedrock `.geo.json`、盒 UV 与逐面 UV、旧版 `courier.json`。
- 骨骼父子层级、枢轴、层级顺序、立方体变换、逐面材质、透明与自发光标记。
- `q.anim_time`、`q.life_time`、编译期参数和常用算术、三角函数的受限 Molang 表达式。
- 线性与 Catmull-Rom 关键帧以及可见性阶梯；变换本身使用阶梯插值时，在阶跃编码迁移完成前会明确拒绝。
- 第 5 版 Ray 数据纹理、固定点几何、两级 BVH、刚体运动组、分窗口动画目录和自适应误差检查。
- 可选的静态 Native 原版元素导出；数据纹理、物品定义、模型定义和原版光照不依赖核心着色器。
- 可选的静态 Mesh 描述符和顶点记录；仍标记为实验性，不宣称支持任意 Iris 光影。
- 时装 256×256 数据图集、挂点绑定、逐帧姿态、打包字体和多套时装目录。
- 独立 Java 资源包与模块生成、PNG、原版物品 JSON、目录、报告、Composer 合成及制品校验。
- 后台并行编译、协作取消、超时、估算内存预算、内容寻址缓存和只重建变动模型。

仍需继续补齐的生产等价能力：

- Blockbench 三角网格、骨骼蒙皮、折叠/分组细节、附件合成及全部高级动画空间和表达式语义。
- 对长期动画的 Python 级轨迹裁剪、极值采样和全部窗口突变优化。Java 当前使用更密的均匀窗口采样，
  姿态误差受控但纹理可能更大。
- Mesh 的三角面和复杂静态几何；动态 Mesh、动态 Native 调度器仍未进入 Java 生产编译路径。
- 纹理翻页的独立时钟与美化裁剪优化尚未达到 Python 版的全部功能和体积。
- 与每种 Python 构图、纹理裁剪及极端退化几何的逐字节或逐像素完全等价。

这些缺口会在编码前校验并给出诊断；不会被静默替换成内置模型或伪装成成功构建。Python 参考实现仍需
保留，直到相应用例的 IR、姿态、解码结果和 GPU 画面比对全部通过。

## 事务与线程

`PackBuilder` 只写文件，不接触 Bukkit。Paper 的 `ConverterService` 在单一后台执行器运行它；主线程只
执行完成回调、备份交换和运行时快照提交。禁用插件会中断任务、取消待提交回调并清理暂存目录。提交失败
沿用 `ArtifactStore` 的旧目录恢复逻辑。

缓存条目只保存编译结果，读取时会校验固定条目集合和图像可解码性。缓存键包含编译器版本、模型选项、
已访问模型/贴图/动画侧车文件摘要和协议参数。结果中的 ZIP 使用固定时间戳和排序顺序，冷构建与缓存
命中生成相同制品。

## 回归测试

本仓库使用独立 Java `main` 测试，检查命令是：

```powershell
.\gradlew.bat check -PpaperLibs=build/paper-libs
```

`CompilerTest` 检查模型读取、三种后端、动画误差和取消；`PackTest` 检查冷/热构建、逐字节一致性、
超时清理和 Native-only；插件测试继续覆盖公共 API、资源包发布、安装回滚及转换任务互斥。

## 当前实测基线

2026-12-26，Windows、JDK 25.0.3、仓库自带 3 款模型和 2 套时装的冷构建：

| 指标 | Python 参考 | Java |
|---|---:|---:|
| 端到端墙钟时间 | 2,134 ms | 701 ms |
| 资源包 ZIP | 100,264 B | 135,233 B |
| 模块 ZIP | 109,611 B | 144,850 B |
| 三款模型数据纹理 | 46 / 79 / 77 像素高 | 79 / 389 / 142 像素高 |

Java 当前用更密的均匀采样换取较小的姿态误差，因而构建更快但占用更大。后续轨迹裁剪迁移后应同时
降低纹理和包体积，不能把当前体积视为最终目标。参考射线抽样的不一致比例分别为 1.86%、1.37% 和
0.74%；离屏 GPU 画面视觉构图接近，但尚非逐像素相同。
