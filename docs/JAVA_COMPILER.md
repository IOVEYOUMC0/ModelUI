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
{"level":"info","ok":true,"models":3,"outfits":2,"packBytes":79237,"cacheHits":0,"elapsedMs":3317}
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

## 覆盖矩阵

本轮对照基线为 `e918e176d6003690d3a90d4e268d05776b2ade7b`。保持六个 Gradle 模块和现有 GLSL。以下“支持”限于表中列出的输入和协议。测试范围见[差分和性能记录](compiler/RESULTS.md)。

| Python 参考路径与功能 | Java 实现 | 边界与诊断 |
|---|---|---|
| `bb.py`、`gecko.py` 的几何和坐标 | `ModelReader`、`Geometry` 读取 Blockbench 4/5、Bedrock 几何和旧版信使，处理父子层级、枢轴、旋转、镜像轴、盒 UV、逐面 UV、膨胀和拉伸 | 显式拒绝缺失或循环父级、Bedrock poly_mesh、texture_meshes、bind_pose_rotation、reset 和 material_instance。隐藏、未导出、缺纹理和辅助对象有相应提示 |
| `bb.py` 的网格与骨架 | 三角面、四边形重排和三角化、独立顶点 UV、相对骨骼和刚性顶点绑定 | 多边形需预先三角化。混合权重、跨骨骼面、IK 和量化后坍缩的三角形会报错 |
| `ir.py` 的插值与动作空间 | `Animation`、`Affine` 支持线性、step、pre/post、Catmull-Rom、Bezier、四元数旋转、全局旋转、可见性继承、动作选择、加法及覆盖混合、独立层速度和偏移 | 不能对齐窗口的阶跃、附件相对挂点的全局旋转会报错。骨骼以外的音效和粒子等事件仅列入警告。复杂约束需预烘焙 |
| `gecko.py` 的动画侧车 | 显式路径和同名 `.animation.json`，目标关键帧 easing、阶梯、正弦、幂、指数、圆形、回弹和弹性等曲线 | 不支持自定义时间更新、延迟或动态权重控制器。未知插值报错 |
| `molang.py` 的表达式 | `Molang`、`Easing` 支持编译期参数、局部赋值、同一动作内已声明变量、逻辑比较、条件表达式、角度数学、插值、math.ease_*、anim_time、life_time、time_stamp 和 delta_time | 暂无随机族、空值合并和运行时实体查询，未知表达式报错。纯表达式限制为 1,024 字符，嵌套低于 64 层，展开成本上限 512 |
| `bb.py`、`encode.py` 的材质和翻页 | `Flipbook`、`Artwork` 处理内嵌与外部 PNG、纵向帧条、mcmeta、倒序、往返、自定义时长、裁剪、透明度、发光和独立纹理时钟 | 最多 3 本翻页图，每本展开后最多 255 帧。拒绝插值翻页、混合发光与普通面的单个未整体发光立方体。相同裁剪范围与内容的贴图才共享，未迁移任意图块拼合 |
| `bb.py`、`ir.py` 的附件 | 按骨骼或 locator 挂接子模型，支持平移、旋转、正等比缩放、嵌套和子动作。子动作与父周期不整除时给出重启提示 | 最多 4 层、每个节点 16 个附件、总共 64 个模型文件。拒绝非等比和负缩放 |
| `wardrobe.py` 的时装 | `Wardrobe` 生成 256² 图集，含七个身体部位的绑定、动作、逐帧边界、朝向和材质 | 1–96 个立方体，最多 120 帧。拒绝三角形、剪切、镜像、翻页和超容量采样，避免自动降低指定帧数。纹理缩放有警告 |
| `encode.py` 的 Ray v5 | 主后端。`MotionTable`、`TrackEncoder`、`RayTile` 和 `Index` 实现 5/7 字图元、固定点姿态、材质共享、BLAS、TLAS 和窗口目录 | 保留完整输入几何，尚未迁移 Python 全部无损内面剔除、任意分块排版和按窗口优化的树。显式开启 cull 时提示保留面 |
| `encode.py` 的 Mesh | 实验后端。`Mesh` 为静态立方体和三角形生成 4×6 描述符，包含 south/east 载体、角点、UV 偏移、法线和光照 | 仅静态贴图和绑定姿态。已有字节级测试，尚未用真实客户端验证子组解码 |
| 原版 Native | `NativeModel` 直接导出静态世界模型。`native` 子命令的 ZIP 不带核心 Shader 和 Ray 索引 | 仅支持原版可表达的静态立方体，不支持网格、翻页、自发光、动画或世界拉伸 |

## 动画压缩与误差

按最近的运动祖先聚合几何，在绑定姿态下比较整个采样序列的矩阵和可见性，拆分静态组、刚体组和仿射组。每个窗口保留密集参考网格、原始关键点及其左侧样本，额外求静态 Catmull-Rom 曲线的驻点。阶跃优先对齐窗口边界。对每个组从恒定变换开始试算更密的候选，先量化再按 GLSL 的四元数归一化插值或仿射插值解码，比较局部包围盒最大坐标偏移。未通过容差的轨迹不能写入。隐藏窗口、重复轨迹和每个动作的保守顶层树可共享。

默认姿态容差为 0.05 数据单位。该检测只覆盖实际求值的时刻，不能证明任意高频 Molang 在连续时间上的误差上界。极值求解也未覆盖所有 Bezier、复合层和程序化曲线。

## Paper、预算与缓存

- `ConverterService` 在主线程读取配置，一次只允许一个转换或重载操作。后台完成输入读取、编译、PNG 与 ZIP、哈希和制品校验。主线程处理完成回调、文件状态复核、目录交换和运行时提交。禁用时中断任务、抑制过期回调并在工作线程退出后清理暂存目录。
- `PackBuilder` 将模型并发数限制为请求值、模型数和估算预算允许的较小值，每 64 MiB 允许一个工作线程，至少一个，最多 16 个。模型任务分摊预算并共享期限。文件分块、图片进度、采样、索引和归档等路径检查超时或中断。阻塞 I/O、JVM GC 和第三方调用的返回时间没有硬保证。
- 单个输入文件最多 32 MiB，配置 2 MiB，PNG 最大 4096×16384，骨骼最多 5,000，三角形最多 32,000，单动作最多 3,600 秒、50,000 个键，输出最多 16 个动作，每个动作最多 1,024 个窗口。按骨骼和几何数量另限求值总量。各阶段在大数组分配或图片解码前按估算检查，`--memory-mb` **不提供堆或进程硬隔离**。
- `ModelCache` 在 `modelui-v5` 下对编译器版本、v5、协议 1.0、目标 26.3、包格式 97.1、后端、raySteps、完整模型选项和依赖摘要取 SHA-256。依赖包括附件、外部 PNG、动画与材质侧车及可选文件缺失状态。线程数不改变输出。命中仍读取模型和依赖，时装及整包合成仍执行。
- 只读入有固定条目集合、大小、校验和及 PNG 尺寸匹配的缓存，损坏时重编。写入使用临时文件、跨进程锁和同目录原子替换，文件系统不支持时在锁内普通替换。单项上限 24 MiB，总量 256 MiB 或 512 项，30 天未访问的条目和一天前的临时文件会被清理。

## 测试入口

使用 JDK 25 和公开 Maven 仓库运行 `./gradlew check`，Windows 用 `.\gradlew.bat check`。`gradle/test/StandaloneTest.java` 从各模块的测试输出中发现独立 main，JUnit Jupiter 同时运行普通测试。检查包含四个交付 JAR 的构建、CLI 启动、API 元数据隔离加载、Composer 和插件测试。可选的 `paperLibs` 仅供本地替代仓库依赖。GitHub Actions 额外运行命令行构建与校验、Composer 独立合成、Python 参考回归和 CPU 差分。GPU 测试需要本地客户端资产及 OpenGL 环境。
