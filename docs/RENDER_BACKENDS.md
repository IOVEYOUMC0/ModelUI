# Render Backends / 渲染后端

This document describes the implementation in the 26.3 source tree. A backend record is also
written to `models-report.json` and can be queried from Python with
`backends.capabilities(name)`.

本文以 26.3 当前源码为准。`models-report.json` 会写入后端能力，Python 开发者也可调用
`backends.capabilities(name)`。

## Capability matrix / 能力表

| Capability | Ray | Mesh (experimental) | Native |
|---|---:|---:|---:|
| GUI glyph preview | Yes | Through the shared Ray data | Through the shared Ray data in the full pack |
| World item, hand, frame, ground and inventory carriers | Yes | Yes | Yes |
| Arbitrary box, triangle, rotation and shear | Yes | Yes | No |
| Skeletal animation | Yes | Not yet | No |
| Texture flipbook clock | Exact per-book FPS | Exact per-book FPS | Vanilla only |
| Directional / ambient / emissive lighting | Yes | Yes | Directional only |
| Per-face emissive | Yes | Yes | No |
| Vanilla outline carrier | Yes | Yes | Uses the normal vanilla item model |
| Core shader required for world drawing | Yes | Yes | **No** |
| Works when Iris replaces ModelUI core programs | No | No | **Yes for the native item model** |

“Native works when Iris replaces the programs” does not mean Iris has been tested by this source
change. It follows from using only vanilla item-model geometry, UVs and render states. A real Iris
client run is still required before making a verified compatibility claim.

“Native 使用原版物品模型”不代表本轮已在 Iris 客户端实测。这里只确认它不依赖 ModelUI 的
世界顶点着色器，正式兼容结论仍需真实客户端验证。

## Mesh protocol / Mesh 协议

Mesh geometry lives in a 4×6 texel block per face. Each carrier element exposes two faces:
a primary south face samples the upper-left 2×2 descriptor block and an east basis face samples
the upper-right 2×2 texels. Each primary descriptor contains:

- an exact 16-bit signature;
- the model-wide lighting mode in two bits;
- signed 3-bit X and Y offsets to a 2×2 vertex record.

The carrier model uses 2×2 UV rectangles over those descriptor and basis blocks. Vanilla assigns
one UV corner to each vertex. The shader never reads `gl_VertexIndex`. The eight vertices carry
the three-dimensional CPU-baked affine pose, including ItemModel,
ItemDisplay, rotation, translation and non-uniform scale. A centered least-squares fit recovers
that affine transform, applies its inverse transpose to the authored normal, and maps the stored
model-space vertex through it. A negative determinant swaps opposite output corners to retain
authored winding.

每个 Mesh 面占一个 4×6 纹素块。载体元素包含主南面和东侧基准面，分别用 2×2 UV 采样
描述符与基准块。八个顶点共同携带 CPU 已烘焙的 ItemModel、ItemDisplay、旋转、平移和非等比
缩放矩阵。着色器通过带中心化的最小二乘恢复该仿射矩阵，用逆转置变换法线，再把模型空间
顶点映射到 CPU 姿态空间。负行列式会交换对角输出顶点以保持绕序。主面顶点仍只读取一个描述符
和四个记录纹素，普通物品在签名检查处即退出。

Vertex records contain:

- three raw ItemModel-space coordinates in signed fixed point;
- an 11-bit signed texture-coordinate delta from the descriptor;
- a normalized face normal in three signed bytes.

The carrier geometry submitted by Minecraft is already CPU-transformed by the ItemStack render
state. Mesh inference uses that actual incoming vertex space rather than assuming that all
ItemDisplay transforms remain in `ModelViewMat`. Camera projection remains in the ordinary
`Projection * ModelViewMat` path.

Model-space negative scale reverses face winding before normals are stored. A negative determinant
in the CPU-baked carrier affine also swaps output corners. The public world options still reject
negative display scales, but the Mesh inference path was tested off-screen with a mirrored CPU
matrix.

The pose fit requires vertex-stage subgroup ballot/broadcast. Mesh-enabled packs declare
`GL_KHR_shader_subgroup_basic` and `GL_KHR_shader_subgroup_ballot` to `item.vsh` and the outline
vertex program with `enable`, not `require`, and cover subgroup sizes from 8 through 128.
Composer inserts missing declarations after `#version`, preserves existing declarations,
deduplicates repeats and refuses explicit `disable`. Without the extensions the pack still
compiles, but signed Mesh carriers are clipped instead of showing tiny proxy boxes. Ray and Native
do not require subgroup operations. Each carrier element must occupy eight consecutive subgroup
lanes, as vanilla baked quads do.
The explicit UV signatures identify primary and basis vertices; no `gl_VertexIndex` arithmetic is
used to derive the model face. Active roles, lighting agreement, conditioning, finite inputs and
least-squares residual are checked before geometry is emitted. Driver lane ordering remains a
device contract, so Mesh stays experimental.

## Lighting and material color / 光照与材质色

Ray and Mesh both carry the Ray server tag in vertex `Color`. Mesh never treats that tag as
material colour. Directional lighting uses the stored normal and white material colour, ambient
lighting keeps the sampled lightmap, and emissive mode writes white lightmap/vertex terms.
Item dye/overlay, fog and `ColorModulator` remain in the vanilla fragment epilogue. The Mesh
outline path submits the same real vertices and does not ray-trace the old proxy shape.

## Native backend / Native 后端

`backend: "native"` folds the unified IR back into ordinary Minecraft item-model elements. Each
unrotated `from/to` box may carry one 26.3 Euler cuboid rotation around its pivot. Multiple source
textures share the packed sprite and retain face UV quarter turns. It refuses:

- triangles;
- bone rotation, scale or shear that cannot become one cuboid rotation;
- mirrored or negative-determinant elements;
- emissive faces;
- flipbook textures;
- zero-thickness elements;
- `world.stretch`;
- animation and non-directional lighting policies.

Artwork keeps the original pixels but is placed in the same data sprite with one transparent texel
of padding to reduce mip bleeding. Native model faces omit custom-model-data tint indices.

`backend: "native"` 接受静止盒子以及 26.3 方块元素支持的 Euler 旋转、UV 四分之一转和多材质。
无法准确表示的三角面、骨骼旋转缩放、剪切、镜像负缩放、翻页贴图、发光面和零厚度元素都会
明确拒绝。贴图保留原始像素并增加一纹素透明边距，减少 mipmap 串色。

Use `python -X utf8 pack/make_pack.py --native-only --output native.zip` to generate a ZIP that
contains no core-shader override. The sprite is cropped to the padded artwork and UVs are rebased,
removing Ray headers, geometry/animation tables and Mesh descriptors. The archive deliberately
omits the glyph GUI and Wardrobe preview, which depend on ModelUI core shaders.

## Dynamic native research / 动态 Native 研究

The encoder already separates rigid motion groups into track instances. A dynamic native exporter
would create one display entity per distinct rigid motion track, not one per cube. Static or
co-moving cubes can share one entity. Moving bones, visibility changes and independent
transforms require separate entities.

This reduces entity count when many cubes share a rigid body, but hierarchy branches can approach
one entity per moving bone. Each entity costs an item display spawn, transformation updates,
client interpolation, culling and network traffic.

`native_dynamic.plan(model,motions,options)` groups cubes whose evaluated matrices and visibility
agree in every motion, including different bones following the same trajectory. It reports entity
count, moving entities, entity limit, update frequency/ticks, LOD distance and an upper-bound
transform update rate. The server-side ItemDisplay scheduler is not yet implemented, so dynamic
Native remains a planned runtime feature.

## Iris levels / Iris 兼容层级

1. **Iris installed, shader pack off:** ordinary vanilla core programs run. Ray, Mesh and Native
   are expected to run, subject to normal resource-pack rules.
2. **Iris with a third-party shader pack:** the pack replaces core programs. Native item geometry
   still follows its vanilla item program. Ray and Mesh do not run their ModelUI logic.
3. **Pack-specific adapter:** would need a separate Iris program integration for Mesh vertex,
   normal, depth, shadow, translucent and glowing passes. No universal GLSL merge can produce it.
4. **Optional client compatibility mod:** may provide a real vertex/mesh interface, but is outside
   the vanilla-only core goal.

Only the first two levels are architectural expectations here. Neither level with Iris was run in
a real 26.3 client during this change.
