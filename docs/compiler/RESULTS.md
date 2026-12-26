# Java 编译器差分与实测

基线为 `e918e176d6003690d3a90d4e268d05776b2ade7b`。本轮 Java 编译器标识为 `2.0.0-java-5`。测试使用仓库默认的 3 个 Ray 模型和 2 套时装。[覆盖矩阵与限制](../JAVA_COMPILER.md)　[差分原始结果](equivalence.json)　[逐轮性能数据](benchmark.json)

## 生成体积

下表为宽×高、PNG 文件字节数、报告中的姿态样本数。PNG 取自 ZIP 内部，使用条目解压后的文件大小。姿态样本统计受轨迹共享方式影响，另以几何和解码误差核对。

| 模型 | Java 基线 | 本轮 Java | Python 参考 |
|---|---:|---:|---:|
| 铜翼信使 courier | 128×79 / 9,368 / 1,523 | 64×31 / 3,298 / 238 | 64×46 / 5,184 / 286 |
| 星潮鳐 manta | 64×389 / 50,454 / 3,066 | 64×75 / 6,298 / 310 | 64×79 / 8,493 / 310 |
| 暖光提灯 lantern | 64×142 / 11,929 / 1,018 | 64×75 / 3,296 / 52 | 64×77 / 4,975 / 52 |
| 三张 Ray PNG 合计 | 71,751 B | 12,892 B | 18,652 B |
| 两张时装 PNG 合计 | 20,491 B | 23,553 B | 38,036 B |
| 完整包 | 135,233 B | 79,237 B | 100,264 B |
| 模块包 | 144,850 B | 88,854 B | 109,611 B |

Ray PNG 合计较旧 Java 缩小 82.03%，较 Python 缩小 30.88%。三张图解码后的矩形区域合计由 44,096 降至 11,584 个像素，Python 合计 12,928 个像素。没有扣除头、填充和美术区。完整包分别缩小 41.41% 和 20.97%。修复时装字段覆盖后，其 PNG 比旧 Java 大，两个图集的解码像素均与参考一致。编码实现、PNG 过滤和 ZIP 压缩也会影响字节数。

## 构建、内存和缓存

Windows，JDK 25.0.3，Python 3.14。最终 JAR 各跑 3 轮，每次新建进程，表中取各指标中位数。Java 使用 `-Xms64m -Xmx512m -Xlog:gc`、2 个模型工作线程和独立空缓存，随后复用该缓存构建到另一目录。Python 使用 make_pack 的默认并发，读取本地 26.3 客户端资源。墙钟包括进程启动和退出，构建计时取 Java CLI 的 elapsedMs。两种语言的启动、库和并发不同。

| 版本和模式 | 构建计时 ms | 进程墙钟 ms | 峰值工作集 MiB | GC 暂停次数 | 累计暂停 ms |
|---|---:|---:|---:|---:|---:|
| 旧 Java 冷构建 | 2,788 | 3,276 | 133.93 | 3 | 48.562 |
| 本轮 Java 冷构建 | 3,317 | 3,802 | 136.53 | 3 | 60.978 |
| 旧 Java 命中 3/3 | 2,672 | 3,211 | 134.49 | 3 | 31.461 |
| 本轮 Java 命中 3/3 | 2,618 | 3,110 | 131.96 | 3 | 30.353 |
| Python 参考 | — | 6,722 | 47.23 | — | — |

冷构建计时上升 19.0%，端到端增加 526 ms，GC 暂停增加 12.416 ms。工作量包含更密的误差验证、完整图元边界和修正的时装写入，尚未用剖析器拆分各项成本。命中 3 个模型时，比本轮冷构建少 699 ms，约 21.1%。依赖读取、时装、合成、压缩与核验仍会发生。三轮均检验了新 Java 冷热两个 ZIP、目录、报告和回执逐字节一致。

直接采样 JAVA_HOME 中的 JVM 进程，使用 psutil 的 Windows peak_wset，三轮新 Java 冷构建的最高读数为 137.98 MiB。该数字包含 JVM、堆和进程原生开销。GC 从每个进程的暂停日志求和，只统计暂停时间。没有测量 GC 并发 CPU 时间、Paper 堆增量或游戏 tick 延迟。预算只用于工作量准入，不能保证实际内存上限。

## 渲染差异

### 相同相机下对比两种 v5 数据

新工具以同一 GUI 视线、源空间起点和采样时刻测试两个 Java 版本和 Python 编码结果。每款模型采样 45×45 个点，动作相位为 0、0.29、0.57，三款共 18,225 条射线。单侧命中单独计数。旧工具在各自图块的 GUI 构图下比较原始场景，且只在双方命中时才累计差异，两组指标不可直接互换。

| 模型 | 共命中 | 旧 Java 对 Python 颜色或发光差异 | 本轮差异 | 本轮单侧命中 | 本轮最大法向深度差 |
|---|---:|---:|---:|---:|---:|
| courier | 1,480 | 25 | 0 | 0 | 0.016088 |
| manta | 868 | 19 | 0 | 0 | < 3×10⁻¹³ |
| lantern | 1,061 | 7 | 0 | 0 | < 2×10⁻¹³ |

解码后法线和前向透明混合也未超过阈值。RGBA 和预乘混合的单通道阈值为 0.01，发光位须相同，法线点积至少 0.999。源场景与图块之间允许姿态 0.05 加几何 0.02 数据单位，两个图块的法向深度差上限为两份误差之和。深度投影使用射线与表面法线的点积绝对值，避免擦边时放大沿射线距离。阈值是本次回归判据。

### 对照未量化的原始场景

| 模型 | 旧工具原始比例 | 本轮源场景与 Java | 逐项定位 |
|---|---:|---:|---|
| courier | 1.86% | 46 / 1,480，3.11% | 46 条都换了首个命中图元，其中 41 条命中共面候选。3 条法向深度超出 0.07，也都切换了图元，Python 编码在同一位置出现相同的超差 |
| manta | 1.37% | 5 / 868，0.58% | 4 条仍在同一个盒子上但命中法线改变，1 条在同面采到了不同颜色 |
| lantern | 0.74% | 3 / 1,061，0.28% | 3 条都在同一图元、相近法线下改变颜色，符合固定点位移跨越纹理采样边界的表现 |

信使的原始比例上升。旧工具使用原始最近面作为唯一答案，共面几何存在多个同深度候选。对齐 Python 的面分离和构图规则后，仍保留这 46 条计数，不能据此宣称全部几何误差已消除。共面判据为沿法线小于 0.003 数据单位。同面取色差异仍需用逐片元 UV 追踪确认。

### 分层检查和修正

- **坐标与姿态**　改为依据动态可见几何计算尺度和 GUI 构图，分别处理静态中心、骨骼绑定逆矩阵和运动组局部原点。与 Python 编码的中心差小于 10⁻¹³，比例差小于 10⁻¹²。对 19、51、51 组时刻的解码姿态进行抽查，最大偏差分别为 0.04020、0.04937、0.01448。按顶点集合一对一匹配的最大偏差分别为 0.04544、0.05090、0.01580。均为数据单位。
- **插值与量化**　按解码后的刚体归一化插值和仿射插值拟合，修正仿射保持位在最后一个字的 bit 16，刚体使用 bit 23。对齐盒子按两个端点落到同一网格，三角形共用量化顶点，避免独立取整产生裂缝。较大运动组用 400 个方向的极点选择量化原点，边界仍检查全部几何。
- **材质与求交**　固定参考构图后，按作者顺序分开重叠共面，按材质记录透明、软混合和发光属性，处理零跨度 UV。图元表连续写入，随后才是索引节点。检查 BLAS 叶子覆盖、重复归属和两级祖先包围盒包含性。CPU 求交使用独立暴力求交器，GPU 画面实际走现有 Shader。未逐条记录 GPU 的 BVH 遍历顺序。
- **时装协议**　修正识别标记的 RGB 顺序、三分量高低字节、四元数 W 的偏移、北向旋转和边界投影。aurora 的 40 帧、sunwing 的 48 帧共 3,112 个立方体姿态，含头、UV、边界、姿态、贴图的两张 256² 图集与 Python 解码后逐像素一致。

### GPU 读回

在桌面 OpenGL 环境下使用 26.3 材料和 GUI text Shader，分别渲染两份包。在 480×270 画布的 0、0.58、1.73 秒检查 RGBA。每帧只要有一个通道变化就计入差异像素。

| 模型 | 0 s | 0.58 s | 1.73 s |
|---|---:|---:|---:|
| courier | 4 | 13 | 12 |
| manta | 0 | 2 | 1 |
| lantern | 4 | 6 | 2 |
| aurora | 0 | 0 | 0 |
| sunwing | 0 | 0 | 0 |

三款 Ray 共 44 个不同像素，单通道最大差为 237/255，仍有可见的局部取色或遮挡差异。工具要求图像非空，Ray 每帧差异像素占比不超过 0.02%，时装保持零差异。未测试 Minecraft 客户端、真实 Paper 负载、Iris、Sodium 或 Java Mesh 的实际子组渲染。

## 复现与测试

使用 JDK 25。Python 只用于开发对照。`--baseline-dist` 可选，指向用原提交 CLI 生成的目录。`--gpu` 需要从 Python 生成的包、`MODELUI_CLIENT_JAR` 和 `MODELUI_RUNTIME_ROOT` 指向的本地运行库。只测 CPU 时可省略 `--gpu` 和 `--python-pack`。

```sh
./gradlew check --rerun-tasks
java -jar cli/build/libs/ModelUI-CLI.jar build --output build/new --jobs 2
java -jar cli/build/libs/ModelUI-CLI.jar check --output build/new
java -jar composer/build/libs/ModelUI-Composer.jar standalone --module build/new/ModelUI-Lab-module.zip --output build/standalone.zip
python -m pip install -r requirements.txt psutil
python pack/make_pack.py --jar "$MODELUI_CLIENT_JAR" --output build/reference
python tools/java_equivalence.py --java-dist build/new --baseline-dist build/old --gpu --python-pack build/reference/ModelUI-Lab.zip --output build/equivalence.json
python tools/compiler_benchmark.py --baseline build/e918.jar --client "$MODELUI_CLIENT_JAR" --rounds 3 --output build/benchmark.json
```

实际执行了 Gradle 全量检查，28 个任务执行，10 个独立 main 和 15 个普通 JUnit 测试通过，涵盖三个后端、缓存损坏与并发、超时、中断、禁用清理、发布回滚、API、Composer 和 CraftEngine。另运行 CLI 打包与检查、Composer standalone、插件 JAR 条目检查和独立 API 的 javap。Composer 单独命令未传 LWJGL 进行编译验证，GPU 差分另行编译并执行了 GUI Shader。

Python 回归通过 151 项，含 test_ir 43 项、test_encode 76 项、test_flipbook 6 项、test_backend_gpu 与 test_extended 共 26 项。GitHub Actions 配置已新增，未在远程执行。
