[简体中文](README.md) | [English](README_EN.md)

# 原版客户端测试台

`run.py` 启动**未修改**的原版 26.3 客户端（离线，隔离目录，全新平坦单人世界），`Bench.java` 在同一 JVM 里按 JSON 脚本操作、截图、测帧时间。没有 mixin、没有改字节码，不需要账号、专用服务端或 EULA。

```
python -X utf8 tools/client/run.py --pack ModelUI-Lab.zip --script scene.json --output <目录>
```

| 参数 | 含义 |
|---|---|
| `--pack` | 资源包 zip 或目录，可重复，后者优先；省略为纯原版 |
| `--script` `--output` | 脚本；输出目录（截图、`results.json`、`measure-<名>.json` 逐帧原始数据、`client.log`） |
| `--backend` | `opengl`（默认）或 `vulkan` |
| `--datapack` | 数据包目录或 zip，可重复；也可在脚本里写 `"datapacks": ["相对脚本的路径"]` |
| `--width --height` | 窗口尺寸，默认 1280×720 |
| `--java` `--jvm=…` | JDK 25 的 java（同目录要有 javac，或设 `MODELUI_JAVAC`）；附加 JVM 参数 |
| `--timeout` `--retries` | 单次启动时限 300 秒；原生崩溃时最多启动 3 次 |
| `--lenient` | 日志警告不影响返回值 |
| `--keep` | 保留游戏目录 |
| `--visible` | 在当前桌面显示窗口。默认全程在屏幕外、不激活、不进任务栏，不会锁定或移动鼠标，可以边测边用电脑 |

环境变量：`MODELUI_RUNTIME`（runtime.json，提供 classpath、assets）、`MODELUI_JAVA`、`MODELUI_JAVAC`、`MODELUI_UDS`（Unix 套接字短目录）。

返回 0 表示脚本跑完、步骤全部成功、资源包生效、日志没有相关警告。`results.json` 的 `log` 按 shader/texture/model/font/pack/crash 归组，同一原因合并计数。

## 脚本

顶层可以是步骤数组，或 `{"steps": […], "options": {"guiScale": 2}, "datapacks": […], "stop_on_error": true}`。`options` 直接写入 options.txt。每步一个对象，**第一个键是步骤名**；加 `"optional": true` 则失败不影响结果。

| 步骤 | 说明 |
|---|---|
| `{"command": "summon …"}` `{"commands": […]}` | 以玩家身份、满权限在内置服务端执行；失败即步骤失败 |
| `{"tp": [x,y,z,yaw,pitch]}` | 脚部坐标，悬停不下落，等区块编译完。地面 y=0，yaw 0 朝 +Z |
| `{"camera": [x,y,z,yaw,pitch]}` | 同上，但坐标是眼睛位置 |
| `{"screenshot": "a.png"}` | 等 3 帧（`"frames": n` 可改）后读主帧缓冲，像素精确 |
| `{"open_dialog": "ns:id"}` 或内联 JSON | 对话框 JSON 建议带 `"pause": false`，否则服务端会停住 |
| `{"open_container_title": 文本组件, "rows": 6, "items": {"49": "minecraft:compass"}}` | 任意标题的箱子；物品可写完整 ItemStack JSON |
| `{"close_screen": true}` | 关闭界面，鼠标归位 |
| `{"hover": [x,y]}` `{"click": [x,y], "button": 1}` `{"drag": [x0,y0,x1,y1]}` `{"scroll": -3, "at": [x,y]}` | GUI 坐标。按键 1 左 2 中 3 右。默认鼠标固定在 (0,0)，真实鼠标不影响画面 |
| `{"gui_scale": n}` `{"window": [w,h]}` `{"hide_hud": true}` | 返回实际值；放不下的 GUI 比例会被原版压低 |
| `{"time": "noon"}` | 昼夜时间（默认正午，不流逝） |
| `{"freeze": true}` `{"tick_step": n}` | `tick freeze` / 单步。**冻结时生成的展示实体要先走几刻才会显示** |
| `{"game_time": n}` | 设游戏时间；冻结时着色器的 `GameTime` 恰为 n/24000，截图可逐像素复现 |
| `{"measure": {"name": "x", "frames": 600, "warmup": 200, "max_seconds": 60}}` | 见下 |
| `{"reload": true}` | 重载资源包（等同 F3+T） |
| `{"wait_ticks": n}` `{"wait_frames": n}` `{"wait_ms": n}` `{"log": "…"}` | |
| `{"for": "t", "in": [0,5,10], "steps": [{"game_time": "${t}"}, {"screenshot": "f${t}.png"}]}` | 展开循环 |

## 测量

垂直同步关闭、帧率不限（其余时间限 60 帧）。`frame_ms` 是相邻两帧的间隔，`render_cpu_ms` 是客户端自己记的渲染 CPU 时间，`gpu_ms` 来自客户端内置的 `TimerQuery`（两个后端都有），范围为整帧绘制到交换链复制。它同时只有一个查询在途，所以 `gpu_ms.n` 少于帧数。

- 场景很轻时瓶颈在 CPU，`frame_ms` 看不出着色器差异，比较 `gpu_ms.p50`。
- GPU 时间含整个界面与世界，用同一次运行里的空场景作对照。`gpu_before` 记录启动前的显卡占用，机器忙时均值和 p95 会偏高。

## 着色器兼容测试

```
python -X utf8 tools/client/compat.py --pack <make_pack 输出目录> --output <目录> --backend opengl --libraries <客户端 libraries> [--baseline <旧版输出目录>] [--other 真实资源包.zip]
```

依次启动 5 到 9 次客户端，每次约一分钟，全程在屏幕外。每次冻结在同一刻，拍同一批画面，再逐像素比较：

| 比较 | 要求 |
|---|---|
| 原版 / 本包 | 文字、阴影、字体、头像、标题、告示牌、物品、附魔、描边、玻璃、展示实体等画面相同 |
| 第三方包 / 接入后的第三方包 | 同上，第三方的特效保持不变 |
| 本包 / 接入后的第三方包 | 模型画面相同 |
| 本包 / 旧版 | 全部相同，旧版没有的功能除外 |
| 每次运行的重载前后 | 相同 |

- 没有接入的一侧装上同样的模型与贴图，只去掉着色器。图集布局不同时，附魔光效的相位和缩小贴图的取样本来就会改变。
- 第三方样本来自 [tests/shaderpacks.py](../../tests/shaderpacks.py)，由本项目编写。`--other` 的资源包只读取，在副本上接入；它自己原有的日志警告不算失败，接入后新出现的才算。
- 水会流动，不参与逐像素比较。附魔光效的速度设为 0。

## 已知问题

- 本机上原版客户端约一半的启动会在资源加载时以 0xC0000005 静默退出，与资源包无关。调试器里看到的是 JIT 代码在 shaderc 编译线程上写栈下方 8 页处时出错，推断是深栈与 HotSpot 影子区冲突。`run.py` 加了 `-XX:StackShadowPages=38`，之后 27 次启动没有再出现，重试只是后备。
- 暗角默认关闭，因为它的亮度逐刻渐变，两次截图会不同。需要时在 `options` 写 `"vignette": true`。
- 不经过 Paper 插件：插件界面要用等价的标题或对话框 JSON 复现，自定义点击事件没有服务端响应。
