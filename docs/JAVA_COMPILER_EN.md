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

Implemented and used by the production path:

- Blockbench 4.x/5.x, Bedrock `.geo.json`, box and per-face UV, and legacy `courier.json`.
- Bone hierarchy, pivot, affine cube transforms, per-face materials, transparency and emissive markers.
- Compile-time parameters and a validated Molang subset including `q.anim_time`, `q.life_time`, arithmetic and
  common trigonometry.
- Linear and Catmull-Rom transforms, visibility steps and GeckoLib/Bedrock sidecars. Unsupported expressions,
  transform steps, easing modes, animation spaces and elements fail with a diagnostic.
- Version 5 Ray tiles, fixed-point geometry, two-level BVH, rigid motion groups, clipped windows and measured
  animation error.
- Static Native vanilla elements without core-shader recovery requirements.
- Static experimental Mesh descriptors and vertex records.
- Wardrobe 256×256 atlases, bindings, sampled poses, provider fonts and catalog records.
- Pack/module ZIPs, PNG, item/model JSON, catalog/report/receipt, strict artifact validation and existing
  Shader Composer integration.
- Bounded parallel work, cooperative cancellation, timeout and estimated working-set budgets, content cache,
  and rebuilds restricted to changed models.

Still requiring migration for full Python parity:

- Triangle meshes, skinning and every attachment/advanced animation semantic.
- Python-level trajectory pruning, extreme sampling and all discontinuity optimisations. Java currently uses
  denser uniform window samples, so pose error is bounded but tiles can be larger.
- Mesh triangles and complex geometry; dynamic Mesh/Native scheduling is not in the production path.
- All flipbook timing and texture-cropping optimisations.
- Byte-for-byte or pixel-for-pixel equality for every framing and degenerate geometry case.

The Java readers reject constructs that have not been migrated. They never silently substitute a built-in
model or report an invalid staging directory as a successful build. Python remains the reference implementation
until IR, pose, decoded protocol and GPU comparisons pass for each case.

## Transactions and threads

`PackBuilder` touches filesystem outputs only. Paper's `ConverterService` runs it on one background executor.
The server thread handles only completion callbacks, directory exchange and runtime snapshot publication.
Disabling the plugin interrupts work, drops pending callbacks and cleans staging. Installation rollback remains
owned by `ArtifactStore`.

Cache keys include compiler version, model options, digests of consumed model/texture/animation inputs and
protocol options. Cache reads require the exact entry set and a decodable image. ZIP timestamps and entry order
are fixed; cold and cache-hit builds produce identical artifacts.

## Regression checks

The repository uses standalone Java `main` tests:

```powershell
.\gradlew.bat check -PpaperLibs=build/paper-libs
```

`CompilerTest` covers model readers, three backends, animation error and cancellation. `PackTest` covers
cold/warm byte identity, changed-model-only rebuilds, timeout cleanup and Native/Mesh output. Plugin tests retain
resource-pack delivery, installation rollback, public API and converter-flight coverage. The optional Python
reference comparison is:

```powershell
python -X utf8 tools/java_equivalence.py --java-dist dist --python-pack ModelUI-Lab.zip --gpu
```

## Current measured baseline

On 2026-12-26 under Windows and JDK 25.0.3, a cold build of the three bundled models and two wardrobe sets
measured 2,134 ms end-to-end in Python and 701 ms in Java. The Python pack/module were 100,264 and 109,611
bytes; Java produced 135,233 and 144,850 bytes. Java's denser uniform tracks produced 79/389/142-pixel-high
tiles versus Python's 46/79/77.

Java is faster on this baseline but currently consumes more pack space. Reference ray sampling differed by
1.86%, 1.37% and 0.74% for the three models. Off-screen GPU images have close visual composition, not pixel
identity. Trajectory pruning remains necessary before treating the Java size as final.
