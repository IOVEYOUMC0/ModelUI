<div align="right">

[简体中文](README.md) | [English](README_EN.md)

</div>

# ModelUI-Lab

**GPU-driven 3D rendering for vanilla Minecraft.**

An experimental 3D model rendering framework for vanilla Minecraft clients.

ModelUI-Lab uses native Minecraft resource packs and core shaders to encode model geometry, materials, skeletons, and animation data as GPU-readable resources. It enables real-time 3D model rendering without requiring client mods.

The project explores the limits of the vanilla client rendering pipeline and provides a reusable, extensible foundation for model rendering.

> This project is still experimental. Some features and third-party compatibility paths have not yet been fully verified.

## Features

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
- Independent clocks, speed, and cycle phase for geometry animation and texture flipbooks.
- Adaptive animation sampling and data texture encoding.

### Rendering Performance

- Real-time GPU ray casting.
- BVH hierarchical bounding volume spatial indexing.
- Compact model and animation data encoding.
- Decoupling of rendering logic from model resources.
- Shared rendering core across multiple model instances.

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

ModelUI-Lab does not depend on client mods and does not create a separate display entity for every model bone.

The model compiler encodes geometry, skeletons, animations, materials, and spatial indices into data textures. Core shaders on the client recognize model resources, decode the data, and evaluate poses and visible surfaces in real time.

GUI and world-space rendering use different carriers while sharing the same model data format and rendering core.

```mermaid
flowchart TD
    A[Model Assets] --> B[Model Compiler]
    B --> C[Data Textures]
    C --> D[GPU Rendering Core]
    D --> E[GUI Rendering]
    D --> F[World Rendering]
    D --> G[Item Rendering]
```

## Compatibility

| Environment | Status |
| --- | --- |
| Minecraft 26.3 | Supported |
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
- The `mesh` backend currently accepts static world item models. GUI previews still use the shared ray core.
- The Native backend accepts only static, axis-aligned boxes without mirroring and cannot represent triangles, shears, animation or flipbooks.
- The lightmap alpha data side channel is an experimental build option disabled by default and still requires OpenGL and Vulkan client validation.
- New models and animations still require rebuilding and loading the resource pack.
- Runtime parameters are limited by the data channels exposed by the vanilla client.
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
