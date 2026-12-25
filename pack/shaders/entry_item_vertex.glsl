// Entry of core/item.vsh, cutout variants. See entry_text_vertex.glsl.
#ifndef LAB_HAS_GLOBALS
#include <minecraft:globals.glsl>
#endif
#ifndef LAB_HAS_DYNAMICTRANSFORMS
#include <minecraft:dynamictransforms.glsl>
#endif
#ifndef LAB_HAS_PROJECTION
#include <minecraft:projection.glsl>
#endif
#ifndef LAB_POSITION
#define LAB_POSITION Position
#endif
#ifndef LAB_COLOR
#define LAB_COLOR Color
#endif
#ifndef LAB_UV
#define LAB_UV UV0
#endif
#ifndef LAB_NORMAL
#define LAB_NORMAL Normal
#endif
#ifndef LAB_PROJECTION
#define LAB_PROJECTION ProjMat
#endif
#ifndef LAB_MODELVIEW
#define LAB_MODELVIEW ModelViewMat
#endif
#ifndef LAB_TIME
#define LAB_TIME GameTime
#endif
#ifndef LAB_ATLAS
#define LAB_ATLAS Sampler0
#endif
#ifndef LAB_ATLAS_DECLARED
uniform sampler2D LAB_ATLAS;
#endif
#ifndef LAB_LOC_ANCHOR
#define LAB_LOC_ANCHOR 7
#endif
#ifndef LAB_LOC_WIRE
#define LAB_LOC_WIRE 9
#endif
#ifndef LAB_LOC_CAMERA
#define LAB_LOC_CAMERA 12
#endif
#ifndef LAB_LOC_FIRST
#ifndef LAB_SHARE
#define LAB_SHARE(a,b) vertexColor=a;sphericalVertexDistance=b.x;cylindricalVertexDistance=b.y;texCoord0=b.zw;
#endif
#endif
// Copies, because a foreign name could also be the name of a local variable of the renderer.
vec3 labPosition;
vec4 labColor;
vec2 labUv;
vec3 labNormal;
mat4 labProjection;
mat4 labModelview;
float labTime;
#include <modelui:world_vertex.glsl>
void main(){
    labPosition=LAB_POSITION;
    labColor=LAB_COLOR;
    labUv=LAB_UV;
    labNormal=LAB_NORMAL;
    labProjection=LAB_PROJECTION;
    labModelview=LAB_MODELVIEW;
    labTime=LAB_TIME;
    labBaseMain();
    labCheckProxy();
}
