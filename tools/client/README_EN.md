[简体中文](README.md) | [English](README_EN.md)

# Vanilla Client Test Bench

`run.py` launches an **unmodified** vanilla 26.3 client in an isolated directory with a fresh flat single-player world. `Bench.java` runs inside the same JVM, follows a JSON script, captures screenshots, and measures frame time. It uses no mixins or bytecode changes and requires no account, dedicated server, or EULA acceptance.

```text
python -X utf8 tools/client/run.py --pack ModelUI-Lab.zip --script scene.json --output <directory>
```

| Option | Meaning |
|---|---|
| `--pack` | A resource-pack ZIP or directory. May be repeated; later entries take priority. Omit it to run vanilla. |
| `--script`, `--output` | Script path and output directory for screenshots, `results.json`, raw per-frame `measure-<name>.json`, and `client.log`. |
| `--backend` | `opengl` (default) or `vulkan`. |
| `--datapack` | A datapack directory or ZIP. May be repeated. Scripts may also use `"datapacks": ["path relative to the script"]`. |
| `--width`, `--height` | Window dimensions. Default: 1280×720. |
| `--java`, `--jvm=…` | JDK 25 Java executable. A matching `javac` must be beside it, or set `MODELUI_JAVAC`. Also appends JVM arguments. |
| `--timeout`, `--retries` | Timeout per launch, default 300 seconds. Native crashes are retried up to three launches. |
| `--lenient` | Log warnings do not affect the return value. |
| `--keep` | Preserve the game directory after the run. |
| `--visible` | Show the window on the current desktop. The default runs off-screen without activation or a taskbar entry, does not lock the pointer, and does not move the mouse, so the computer remains usable. |

Environment variables: `MODELUI_RUNTIME` (a `runtime.json` providing the classpath and assets), `MODELUI_JAVA`, `MODELUI_JAVAC`, and `MODELUI_UDS` (a short directory for Unix sockets).

Return code 0 means the script completed, every step succeeded, the resource pack took effect, and the log contained no related warnings. The `log` field in `results.json` groups findings into shader, texture, model, font, pack, and crash categories, merging repeated causes into counts.

## Scripts

The top level may be an array of steps or an object such as `{"steps": […], "options": {"guiScale": 2}, "datapacks": […], "stop_on_error": true}`. Entries in `options` are written to `options.txt`.

Each step is an object whose **first key is the step name**. Adding `"optional": true` prevents a failure from affecting the overall result.

| Step | Meaning |
|---|---|
| `{"command": "summon …"}`, `{"commands": […]}` | Runs as the player with full permissions in the integrated server. A failed command fails the step. |
| `{"tp": [x,y,z,yaw,pitch]}` | Teleports the player's feet, keeps the player airborne, and waits for chunk compilation. Ground level is y=0 and yaw 0 faces +Z. |
| `{"camera": [x,y,z,yaw,pitch]}` | Same as `tp`, but the coordinates specify the eye position. |
| `{"screenshot": "a.png"}` | Reads the main framebuffer after three rendered frames, or after `"frames": n`, with exact pixel output. |
| `{"open_dialog": "ns:id"}` or inline JSON | Opens a dialog. Use `"pause": false`; otherwise the integrated server pauses. |
| `{"open_container_title": <text component>, "rows": 6, "items": {"49": "minecraft:compass"}}` | Opens a chest with an arbitrary title. Items may be complete ItemStack JSON. |
| `{"close_screen": true}` | Closes the screen and returns the pointer to its default position. |
| `{"hover": [x,y]}`, `{"click": [x,y], "button": 1}`, `{"drag": [x0,y0,x1,y1]}`, `{"scroll": -3, "at": [x,y]}` | GUI input in screen coordinates. Buttons: 1 left, 2 middle, 3 right. The pointer is fixed at (0,0) by default, so the physical mouse does not affect captures. |
| `{"gui_scale": n}`, `{"window": [w,h]}`, `{"hide_hud": true}` | Changes and reports the effective values. Vanilla may reduce a GUI scale that does not fit. |
| `{"time": "noon"}` | Sets the world time. The default is noon with time frozen. |
| `{"freeze": true}`, `{"tick_step": n}` | Equivalent to `tick freeze` and single-stepping. Newly created display entities need several ticks before they become visible while frozen. |
| `{"game_time": n}` | Sets game time. While frozen, the shader's `GameTime` is exactly n/24000, allowing reproducible pixel captures. |
| `{"measure": {"name": "x", "frames": 600, "warmup": 200, "max_seconds": 60}}` | Collects a frame-time measurement as described below. |
| `{"reload": true}` | Reloads resource packs, like F3+T. |
| `{"wait_ticks": n}`, `{"wait_frames": n}`, `{"wait_ms": n}`, `{"log": "…"}` | Waits or records a diagnostic marker. |
| `{"for": "t", "in": [0,5,10], "steps": [{"game_time": "${t}"}, {"screenshot": "f${t}.png"}]}` | Expands a loop. |

## Measurements

Vertical synchronization is disabled and the frame rate is unlimited. Other timed operations use 60 frames per second. `frame_ms` is the interval between consecutive frames. `render_cpu_ms` is the client's own render CPU time. `gpu_ms` comes from the client's built-in `TimerQuery` on both backends and covers the full frame from draw submission through the swap-chain copy. Only one query is in flight, so `gpu_ms.n` can be smaller than the number of frames.

- In very light scenes, CPU work is often the bottleneck and `frame_ms` may not reveal shader differences. Compare `gpu_ms.p50`.
- GPU time includes the whole interface and world. Use an empty scene from the same run as the reference. `gpu_before` records GPU occupancy before launch. System load can raise the mean and p95.

## Shader Compatibility Tests

```text
python -X utf8 tools/client/compat.py --pack <make_pack output directory> --output <directory> --backend opengl --libraries <client libraries> [--baseline <old output directory>] [--other real-pack.zip]
```

This launches the client five to nine times, each taking about a minute, entirely off-screen. Every run is frozen at the same instant and captures the same set of images for pixel-by-pixel comparison.

| Comparison | Requirement |
|---|---|
| Vanilla / this pack | Text, shadows, fonts, avatars, titles, signs, items, enchantment glint, outlines, glass, display entities, and other captures must match. |
| Third-party pack / composed third-party pack | The same regions must match while retaining the third-party effects. |
| This pack / composed third-party pack | Model rendering must match. |
| This pack / previous version | Everything covered by the previous version must match. |
| Before / after reload in each run | Captures must match. |

- The control copy contains the same models and textures but omits the shader. Atlas layout changes can legitimately affect enchantment-glint phase and reduced texture sampling.
- Third-party samples come from [tests/shaderpacks.py](../../tests/shaderpacks.py) and are written for this project. `--other` only reads a real resource pack and composes a copy. Warnings already present in that pack are ignored; newly introduced warnings fail the run.
- Flowing water changes between frames and is excluded from pixel comparison. Enchantment-glint speed is set to zero.

## Known Issues

- On this machine, roughly half of vanilla client launches terminate silently with 0xC0000005 while loading resources, independently of the resource pack. Under a debugger, the fault is a JIT write eight pages below the stack in a shaderc compiler thread. The evidence points to a deep stack conflicting with the HotSpot shadow area. `run.py` adds `-XX:StackShadowPages=38`, after which 27 launches completed without another occurrence. Retries remain a fallback.
- The vignette is disabled by default because its brightness changes tick by tick and prevents identical captures. Set `"vignette": true` in `options` when needed.
- The test bench does not run the Paper plugin. Plugin interfaces require equivalent title or dialog JSON. Custom click events will not receive a server response.
