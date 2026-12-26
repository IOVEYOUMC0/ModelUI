# Backend measurements / 后端性能记录

These measurements are reproducible with `tools/benchmark_backends.py`. They describe a synthetic
static scene, not a complete Minecraft frame. GPU timings come from the off-screen LWJGL harness
on the development machine and do not include world rendering, GUI, entity updates or resource
loading.

## Scene

- 24 non-overlapping axis-aligned cubes, 144 faces.
- One opaque 32×32 random texture shared by every face.
- No animation.
- PNG compression level from `make_pack.png`.
- Median after one warm-up build.

## CPU build and resource size

Measured on 2026-12-25, Python 3.14:

| Backend | Encode median | PNG | Decoded RGBA | Geometry JSON |
|---|---:|---:|---:|---:|
| Same scene as compact vanilla template | — | 3,721 B | 4,096 B | 7,226 B |
| Ray | 60.942 ms | 4,496 B | 9,984 B | 0 B |
| Mesh before this review | 159.784 ms | 6,916 B | 47,104 B | not stored |
| Mesh current CPU-pose protocol | 183.394 ms | 8,256 B | 23,808 B | 39,014 B |
| Native | 84.274 ms | 4,508 B | 10,496 B | 16,228 B |

The new Mesh protocol uses half the decoded texture memory of the old rectangular table because
it fits six faces across a 64-pixel row. Its encoded PNG and JSON are larger because each face has
explicit descriptors and compact records, and unused cells inside the 4×6 blocks compress poorly.
Its compiler cost is about 15% higher in this scene. The extra JSON and descriptor bytes come from
the second carrier face needed to recover CPU-baked rotation and non-uniform scale. This is a
correctness tradeoff, not a compression improvement.

Native uses less texture area than Mesh and costs close to Ray to build, but the full pack still
carries Ray header/data rows because its GUI preview uses the same sprite. It is therefore larger
than a dedicated vanilla model. `--native-only` now crops the sprite to padded artwork, rebases
UVs and removes Ray headers, geometry/animation tables and Mesh descriptors.

## Off-screen draw timing

One 128×96 off-screen item draw containing the 144 Mesh carrier faces was repeated 400 times on
an NVIDIA RTX 5070 Laptop GPU through OpenGL 4.5:

| Mesh implementation | Median draw | p95 | Mean |
|---|---:|---:|---:|
| Previous scan-based vertices | 1.28 µs | 1.51 µs | 1.43 µs |
| Explicit descriptors + affine CPU-pose fit | 1.09 µs | 1.66 µs | 1.30 µs |

The current vertex stage performs fixed subgroup broadcasts and a 3×3 affine fit, so its median
and mean remain close to the old implementation while its tail is noisier. This is an independent
tiny draw timing. It is not a whole-frame FPS result and must not be presented as Minecraft client
frame time.

## Global effect on ordinary items and text

The resource pack now enables the Mesh branch only when at least one catalog model uses
`backend: "mesh"`. The default gallery and Ray/Native-only packs define no `LAB_ENABLE_RASTER`,
so their `core/item` and outline programs contain no descriptor fetch for ordinary items.

In a pack that does contain a Mesh model:

- plain text does not compile the Mesh branch;
- ordinary items pay one descriptor-signature texel fetch and reject before the four record
  fetches;
- the old up-to-1024-texel scan is gone.

An off-screen ordinary item quad, repeated 500 times on the same GPU, measured 0.992 µs median
with the Ray-only pack and 0.960 µs with the Mesh-enabled program. Mean values were 1.257 µs and
1.264 µs. The descriptor rejection is therefore inside measurement noise for this tiny draw, not
a demonstrated frame-time improvement.

No complete-client frame-time claim is made for that mixed pack. A real OpenGL/Vulkan client,
Sodium and Iris benchmark is still required.

## Whole-client measurements still required

The development environment used for this change had a 26.3 shader archive and LWJGL, but no
complete playable Minecraft client directory. The following remain unmeasured:

- full frame CPU and GPU time in the client;
- ordinary text and item baseline over many frames;
- varying model and instance counts in-world;
- ZIP installation and resource reload time;
- ItemDisplay resize/upload and server tick cost for dynamic Native;
- Sodium and Vulkan client frame time;
- Iris shader-pack behavior.
