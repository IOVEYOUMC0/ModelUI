[简体中文](MODEL_OPTIONS.md) | [English](MODEL_OPTIONS_EN.md)

# New Model Options

These settings may be placed in a model entry in `pack/gallery.json` or in a sibling `models/<model-name>.ui.json`. Models that omit them keep the existing ray renderer and default clock.

## Lighting

```json
{
  "lighting": "ambient"
}
```

- `directional` is the default. `flat` is accepted as a compatibility alias. GUI previews use the configured preview-light direction, rim, and studio ambient term. World-space rendering uses the vanilla light directions and sampled lightmap.
- `ambient` keeps world-space lightmap colour and the ambient term while removing the per-face directional response. GUI previews retain only the studio ambient term.
- `emissive` bypasses directional light for the whole model. Fog, item overlay colour, and colour modulation still apply. Per-face emissive flags continue to work.

The ray backend has no continuous vertex normals and therefore rejects `smooth`. Smooth interpolation requires per-vertex normals from the mesh backend.

## Compile-time Molang parameters

```json
{
  "molang": {
    "query.health": 20,
    "ysm.head_pitch": 0,
    "variable.phase": 0.25
  }
}
```

`molang` accepts up to 256 named numeric values. They enter ModelUI's Molang evaluator while the resource pack
is built and are baked into that model's motion data, so they do not update at runtime. Build a separate model
ID for every parameter set that must represent a different state, then let the server select the corresponding
compiled ID. `tools/import_external.py --parameter QUERY=VALUE` writes this option automatically and converts a
bare name into `query.<name>`.

The parameter organization is close to BetterModel's named query context. ModelUI currently transports
compile-time parameter sets and precompiled animation variants because its GPU program has no per-tick
server-side function evaluation or return channel.

## Independent Texture Clock

```json
{
  "texture_clock": {
    "speed": 0.5,
    "start": 0.25,
    "mode": "hold"
  }
}
```

Texture flipbooks no longer follow the world time used by geometry animation directly. Time is measured in seconds, and each flipbook uses its own exact frame rate and frame count. `speed` is a playback multiplier from 0 through 31.875 in steps of 0.125. `start` is a phase of the complete animation from 0 through 1 and is multiplied by that texture's frame count. `mode` accepts `loop`, `once` (play once, then return to the first frame), and `hold` (play once and remain on the last frame). Speed 0 holds the phase supplied by `start`. Geometry animation remains controlled by the server colour tag, so the two clocks can run, pause and remain at different phases independently. Old v5 data without the feature flag keeps the original speed-1 loop and quarter-FPS precision.

## World Display Contexts

```json
{
  "world": {
    "display": {
      "gui": {"scale": 0.75, "translation": [0, 1, 0]},
      "firstperson_righthand": {"rotation": [0, -20, 0]}
    }
  }
}
```

The supported vanilla contexts are `gui`, `fixed`, `ground`, `head`, `thirdperson_righthand`, `thirdperson_lefthand`, `firstperson_righthand`, and `firstperson_lefthand`. Each context may override only the required fields among `rotation`, `translation`, and `scale`. Scale may be one number or an array of three axis values.

## Static Mesh Backend

```json
{
  "backend": "mesh"
}
```

`ray` is the default backend. With `mesh`, the world item carrier contains one proxy quad per model face. Carrier UVs explicitly select a corner in a 2×2 descriptor block. The descriptor locates a 2×2 vertex record containing raw ItemModel-space position, texture coordinate delta and normal data. The primary carrier face and an east basis face occupy eight vertices. The shader recovers the affine ItemModel, ItemDisplay, rotation, translation and non-uniform scale pose that Minecraft has already baked into incoming vertex positions, then transforms positions and normals before vanilla rasterization, interpolation and depth handling.

The backend remains experimental and has explicit limitations:

- It accepts only static models without periodic animation.
- It replaces only the world item carrier. GUI previews continue to use the shared ray core.
- Directional, ambient, emissive and per-face emissive lighting are supported.
- The vanilla outline path uses the same real vertices instead of tracing the old proxy box.
- `world.stretch` is not supported.
- Mesh requires subgroup ballot/broadcast and eight consecutive lanes per carrier. Extensions use optional `enable`. Composer inserts and deduplicates them but refuses to override a target's explicit `disable`. Without the extensions the pack still loads, while signed Mesh carriers are clipped instead of falling back to visible proxy boxes.
- Each model face adds one proxy quad. Frame rate, shadows, and third-party resource-pack compatibility still require client benchmarks.
- `mesh` does not provide Iris or general shader-pack compatibility. Replacement core programs still require dedicated integration.

## Native Backend

```json
{
  "backend": "native"
}
```

Native folds the unified IR back into real Minecraft item-model elements. It accepts static
boxes, 26.3 cuboid Euler rotations, UV quarter turns and multiple materials. Bone rotation/scale
that cannot move into one element rotation, triangles, shears, mirrored determinants, zero
thickness, flipbooks, emissive faces, `world.stretch`, and non-directional lighting are rejected
explicitly rather than dropped silently.

GUI previews in the full pack still use the shared Ray data. To build only vanilla static models:

```powershell
python -X utf8 pack/make_pack.py --native-only --output native.zip
```

That ZIP contains no core-shader override. Its PNG is cropped to padded artwork and UVs are
rebased, removing Ray headers, geometry/animation tables and Mesh descriptors. It omits the glyph
GUI and Wardrobe preview that depend on custom text shaders. `native_dynamic.plan` groups cubes by
equal rigid trajectories and calculates entity/update/LOD policy; the server scheduler is not yet
implemented. See [Render backends](docs/RENDER_BACKENDS.md).

## Lightmap Data Side Channel

The lightmap side channel is a build option rather than a per-model setting:

```powershell
python -X utf8 pack/make_pack.py --lightmap-telemetry
```

When enabled, `core/lightmap.fsh` stores bytes for 18 lighting fields in lightmap alpha. ModelUI carrying shaders use RGB, and the full state can be read through `labTelemetry` and `labTelemetryVector` in `telemetry.glsl`. The field order is:

| Fields | Value |
|---|---|
| 0–5 | `SkyFactor`, `BlockFactor`, `NightVisionFactor`, `DarknessScale`, `BossOverlayWorldDarkeningFactor`, `BrightnessFactor` |
| 6–8 | `BlockLightTint` |
| 9–11 | `SkyLightColor` |
| 12–14 | `AmbientColor` |
| 15–17 | `NightVisionColor` |

The option is disabled by default because vanilla and other core shaders may treat lightmap alpha as colour transparency. After enabling it, validate output and third-party resource packs on both vanilla OpenGL and Vulkan before making it part of a default release.

The side-channel prototype cannot currently be combined with the `mesh` backend because the ordinary raster branch still runs through the vanilla item fragment shader. It cannot ignore lightmap alpha in the same way as the ray branch. Standalone and Composer/CraftEngine modules now contain the same patched lightmap and activation definition.
