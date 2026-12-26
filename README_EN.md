<div align="right">

[简体中文](README.md) | [English](README_EN.md)

</div>

# ModelUI-Lab

**Interactive 3D model viewing and rendering inside vanilla Minecraft Dialogs.**

ModelUI-Lab uses Minecraft's native Dialog as its interface carrier, with custom fonts, transparent hit glyphs and text sprite objects as rendering entries. An offline compiler encodes model geometry, skeletons, animation, material references and spatial indexes into data textures. Client-side core GLSL shaders restore animated poses, evaluate visible surfaces and produce real-time 3D imagery during interface rendering.

The interaction layer uses native Dialog click regions as server input and combines client-side hover hints to reconstruct view direction and zoom. Players can rotate continuously through 360 degrees, zoom, change animations and inspect outfits inside the vanilla interface without installing a client mod.

The project also retains world-space, item and display-entity rendering plus Ray, Mesh and Native data paths, using them to explore the limits of the vanilla client rendering pipeline.

> This project is still experimental. Some features and third-party compatibility paths have not yet been fully verified.

## Features

### Dialog interaction

- Native Dialogs carry a fixed large-model studio, animation actions, a camera toolbar and settings interfaces.
- Custom bitmap, space and control fonts provide transparent hit regions, pixel spacing, hover hints and visible pixel icons.
- Model sprite objects placed in text layout route ordinary interface draws through ModelUI's core shaders.
- Four visible font icons directly control turn left, turn right, zoom out and zoom in. Each click commits immediately and retains the client pointer.
- The studio keeps one large fixed model canvas without a long ruler list, repeated thumbnail models or a confirmation-based number slider.
- Wrapped yaw and zoom phases let repeated clicks cross both ends and complete a full 360-degree inspection.

### Model Rendering

- Real-time 3D model previews inside GUIs.
- World-space model rendering.
- Rendering in held items, inventories, and display entities.
- Player model and outfit previews.
- Model rotation, zoom, and camera controls.
- World-space depth occlusion, lighting, fog, and glow outlines.
- Per-model directional, ambient, or emissive lighting policies.
- Independent rotation, translation, and scale overrides for world item display contexts.
- A static Mesh backend with explicit descriptors that submits rest-pose models through ordinary rasterized geometry.
- A static Native backend that folds representable axis-aligned boxes back into real Minecraft item models.

### Models and Animation

- Blockbench 4/5 model format support.
- Bedrock and GeckoLib model and animation format support.
- Partial Molang expression support.
- GPU skeletal animation with continuous interpolation.
- Bone visibility animation.
- Dynamic animation state and playback parameter control.
- Compile-time Molang parameter variants and logical playback progress for entity-backed or packet-driven displays.
- Independent clocks, speed, and cycle phase for geometry animation and texture flipbooks.
- Adaptive animation sampling and data texture encoding.

### Rendering Performance

- Real-time GPU ray casting.
- BVH hierarchical bounding volume spatial indexing.
- Compact model and animation data encoding.
- Decoupling of rendering logic from model resources.
- Shared rendering core across multiple model instances.
- A versioned Bukkit `ServicesManager` API for catalog queries, previews, animated carrier items, and managed world displays.
- An optional background conversion coordinator that builds, validates, publishes and hot-reloads artifacts for `/modelui reload` or `/modelui convert`.

### Shader Composer

An independent shader composition tool designed to reduce conflicts between core shader resources.

- Structured GLSL parsing and code injection.
- Shader interface and symbol conflict detection.
- Automatic allocation of available interpolation channels.
- Repeated injection detection.
- Compile validation, diagnostics, and rollback.
- Standalone use, automatic injection, and manual integration.

### CraftEngine Integration

Optional resource-pack workflow integration for CraftEngine.

Through CraftEngine's public APIs, ModelUI-Lab shaders and model resources can be integrated into the resource-pack build workflow.

CraftEngine is not required by the project.

## How It Works

ModelUI-Lab does not depend on client mods and does not create a separate display entity for every model bone. “Vanilla client” describes the interface and rendering carrier. A Paper/Purpur server plugin can create Dialog content and respond to native control events.

A Dialog viewing session combines four parts:

1. **Interface carrier.** Native Dialogs provide a fixed model canvas, a toolbar, buttons and hover descriptions entirely inside the client interface.
2. **Font and text entry.** Custom fonts provide fixed advances, transparent hit glyphs and visible pixel icons. Model sprites placed in the text layout cause ordinary interface draws to enter ModelUI's core shader.
3. **Model data.** The offline compiler stores geometry, skeleton, animation, material and index data in textures. The client needs no display entity per bone and receives no per-frame pose stream.
4. **Real-time rendering and reconstructed interaction.** GLSL evaluates the current animation, time, interface marker and camera parameters. The server immediately updates yaw and zoom from a selected studio icon.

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

ModelUI does not receive arbitrary continuous mouse coordinates. Dialog hover hints remain client-side and never send pointer position to the server. The studio maps four clickable pixel icons into discrete camera and zoom states. Wrapping those states supplies a full 360-degree inspection.

## Compatibility

| Environment | Status |
| --- | --- |
| Minecraft 26.3 vanilla client | Supported |
| Paper / Purpur 26.3 Dialog API | Server-side interaction carrier |
| Vanilla OpenGL renderer | Verified |
| Vanilla Vulkan renderer | Verified |
| CraftEngine | Optional integration; real-server verification pending |
| Third-party core shader packs | Partially supported through Shader Composer |
| Sodium | Not yet verified |
| Iris / third-party shader packs | World-space model rendering is not yet supported |

> **Note:** World-space model rendering currently targets the vanilla Minecraft rendering pipeline. It has not yet been adapted to Iris or other third-party shader pipelines.
>
> Shader Composer resolves conflicts between resource-pack core shaders. It does not provide compatibility with third-party shader packs.

ModelUI-Lab extends Minecraft core shaders. Resource packs that modify the same shaders require compatibility handling through Shader Composer or manual integration.

Automatic composition is not guaranteed for every third-party shader.

## Performance

ModelUI-Lab uses GPU spatial indexing, animation interpolation, and compact data encoding to reduce the rendering and storage cost of complex models.

Actual performance depends on:

- Model geometry complexity.
- Skeleton and animation complexity.
- Screen-space coverage of the model.
- Number of visible models.
- GPU architecture and rendering backend.

See the project verification documentation for test environments, performance measurements, and known limitations.

## Limitations

- Only the specified Minecraft client version is currently supported.
- Compatibility with every third-party core shader and shader pack is not guaranteed.
- Some advanced animation features are not yet implemented.
- The `mesh` backend remains experimental and accepts static world item models on devices with eight-lane subgroup support. Without the extension the pack still compiles, but Mesh carriers are not drawn. GUI previews keep using the shared ray core.
- The Native backend accepts static boxes and 26.3 cuboid Euler rotations. It cannot represent skeletal rotation or scale, triangles, shears, animation or flipbooks.
- The lightmap alpha data side channel is an experimental build option disabled by default and still requires OpenGL and Vulkan client validation.
- New models and animations still require rebuilding and loading the resource pack.
- Production conversion and `/modelui convert` use the embedded Java compiler. Python, NumPy, Pillow and a client JAR are no longer required. Python remains an optional reference implementation; see [Java compiler](docs/JAVA_COMPILER.md) for current coverage.
- Runtime parameters are limited by the data channels exposed by the vanilla client.
- The server cannot obtain arbitrary continuous pointer coordinates. Hover hints remain client-side. Interaction state is reconstructed from studio icon hits.
- Low-end GPUs and additional hardware configurations still require further testing.

## Roadmap

- [ ] Expand real-server environment testing.
- [ ] Extend Minecraft version compatibility.
- [ ] Improve third-party shader and shader-pack compatibility.
- [ ] Optimize the ordinary text and item rendering paths.
- [ ] Improve runtime animation control.
- [ ] Provide a stable developer API.
- [ ] Improve model compilation tools and developer documentation.

## Documentation

Project documentation covers:

- Model data format
- Rendering parameter protocol
- World-space rendering
- Shader integration specification
- CraftEngine integration
- Verification and performance test records
- [New model options](MODEL_OPTIONS_EN.md)
- [Render backends and Iris compatibility levels](docs/RENDER_BACKENDS.md)
- [Backend measurements](docs/PERFORMANCE.md)
- [External plugin API](docs/PLUGIN_API_EN.md)
- [Java compiler, CLI and migration limits](docs/JAVA_COMPILER_EN.md)
- [Commands and plugin modules](docs/COMMANDS_EN.md)
- [Dialog interaction and font rendering model](docs/INTERACTION_MODEL_EN.md)

## Contributing

Issues, pull requests, compatibility reports, and performance test results are welcome.

When reporting a rendering issue, please include the Minecraft version, GPU model, rendering backend, resource-pack configuration, and a reproducible model resource whenever possible.

## Technical References

The following projects informed the display-context, raster proxy geometry, carrier recovery, and lighting side-channel work in this branch:

- [Godlander/objmc](https://github.com/Godlander/objmc)
- [JagerMeistars/obj-cubed](https://github.com/JagerMeistars/obj-cubed)
- [JNNGL/vanilla-shaders](https://github.com/JNNGL/vanilla-shaders)
- [DartCat25/CEM-S](https://github.com/DartCat25/CEM-S)

All four projects use the MIT License. ModelUI-Lab retains an independent data format and shader architecture.

## Contributors

Special thanks to [ChengZhiMeow](https://github.com/ChengZhiMeow) for contributing to the renderer architecture, optimization, shader compatibility, and testing.
