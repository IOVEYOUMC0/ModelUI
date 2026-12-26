# Java Model Compiler

ModelUI's production compiler is a multi-module Java build. The Paper plugin, standalone CLI and future
third-party tools share one implementation. They require no Python, NumPy or Pillow installation and start
no hidden Python process.

## Modules

| Gradle project | Directory | Responsibility |
|---|---|---|
| `modelui-composer` | `composer/` | Shader composition, conflict checks, extension analysis and module validation |
| `modelui-compiler` | `compiler/` | Model readers, shared scene data, animation, Molang, indexes, data textures and backends |
| `modelui-pack` | `java-pack/` | Packs, module protocol, wardrobe atlases, validation, cache and transactional output |
| `modelui-api` | `plugin/src/lab/modelui/api` | Stable Bukkit Service value types and interfaces |
| `modelui-plugin` | `plugin/` | Paper runtime, conversion executor, reload and resource-pack delivery |
| `modelui-cli` | `cli/` | Standalone build tool |

Compiler and pack code has no Bukkit, Paper, NMS or CraftEngine dependency. Paper types remain in the API and
runtime modules.

## Build and run

```powershell
.\gradlew.bat :modelui-cli:jar :modelui-plugin:jar :modelui-composer:jar
java -jar cli\build\libs\ModelUI-CLI.jar build `
  --project . --output dist --jobs 2 --memory-mb 512 --cache build\model-cache
```

On Linux and macOS use `./gradlew` and `/` separators. Progress and diagnostics are emitted as one JSON object
per line. Commands are:

```text
build   generate the pack, module, models.tsv, models-report.json and build.json
native  export only gallery entries with backend=native and animation=static
check   verify protocol, ZIP/CRC, catalog consistency and receipt
version print compiler and cache protocol version
```

`native` has no Ray/Mesh data texture, spatial index or core-shader override. `build` refuses to overwrite a
non-empty directory by default. Paper compiles into a sibling staging directory and gives successful output to
the existing install, backup and rollback path.

## Current coverage

The [coverage matrix](JAVA_COMPILER.md) and [measurements](compiler/RESULTS.md) document the migration against `e918e176`. See the [decoded comparison](compiler/equivalence.json) and [per-run benchmarks](compiler/benchmark.json) for machine-readable results.

| Reference | Java implementation | Remaining limits |
|---|---|---|
| Blockbench and Bedrock | Cubes, pivots, rotations, box and face UV, rigid triangles, quad triangulation, relative armature bones, locators | Bake IK and blended skinning first. Unsupported Bedrock meshes and material instances fail |
| Animation | Linear, step, pre/post, Catmull-Rom, Bezier, global rotation, quaternion interpolation, visibility and layers | Jumps must align to a representable window. Arbitrary procedural extrema are unverified |
| GeckoLib and Molang | Sidecars, destination easing, clocks, bounded assignments, compile-time parameters, arithmetic, logic, conditionals and easing functions | No dynamic entity state, random functions or null coalescing |
| Materials and composition | Cropped artwork, shared textures and face data, vertical flipbooks, independent clocks, uniform-scale attachments | Up to three books of 255 frames. Interpolated textures and nonuniform attachment scale fail |
| Wardrobe | Body bindings, packed fixed-point poses, per-frame bounds and orientation | Cube geometry only, 96 cubes and 120 frames at most. Shear and reflection fail |
| Ray | Primary v5 GPU backend. Static and moving groups, adaptive rigid and affine tracks, shared records, conservative clip trees | Retains internal faces. Layout and acceleration structure can differ from Python |
| Mesh | Experimental static raster descriptors with triangle support | Requires appropriate shader and subgroup support |
| Native | Static vanilla world geometry without a core shader override | No triangles, animation or emissive materials |

The fitter checks decoded poses at dense sample times, authored knots, left limits and selected analytic extrema. Its default maximum displacement is 0.05 data units at the checked points. Finite sampling cannot guarantee a continuous error bound for arbitrary expressions.

## Transactions and threads

Paper queues one conversion or reload at a time. Worker threads handle building, compression and file validation. The main thread handles the callback, file stamp check and publication. Cancellation is cooperative. Shutdown suppresses pending callbacks and cleans staging after workers exit. Time spent in blocking operations and GC can exceed the deadline.

The build divides an estimated memory budget between at most 16 model workers. Admission checks cover file sizes, image dimensions before decoding, model complexity and sample counts. This does not isolate the server heap. Cache keys include compiler and protocol versions, Minecraft target, options, backend, ray steps and dependency hashes including absent sidecars. Entries are checksum-checked and replaced under a file lock. Limits are 24 MiB per entry, 256 MiB total, 512 entries and 30 days of inactivity. Cache hits still read inputs and rebuild clothing and packs.

## Regression checks

Run `./gradlew check` with JDK 25 and public Maven repositories. Jupiter discovers regular tests and the standalone test launcher finds compiled test mains. The workflow also exercises the packaged CLI, Composer, plugin and API, then runs the Python reference and CPU differential checks. The optional desktop GL comparison needs local game assets and a compatible LWJGL runtime. No live Minecraft or Paper performance test was run.
