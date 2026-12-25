// Entry of core/rendertype_outline.vsh. The glow colour takes the place of the instance state.
#define LAB_OUTLINE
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
#ifndef LAB_UV
#define LAB_UV UV0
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
#ifndef LAB_LOC_FIRST
#define LAB_LOC_FIRST 2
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
// Copies, because a foreign name could also be the name of a local variable of the renderer.
vec3 labPosition;
vec2 labUv;
mat4 labProjection;
mat4 labModelview;
float labTime;
#include <modelui:world_vertex.glsl>
void main(){
    labPosition=LAB_POSITION;
    labUv=LAB_UV;
    labProjection=LAB_PROJECTION;
    labModelview=LAB_MODELVIEW;
    labTime=LAB_TIME;
    labBaseMain();
    labCheckProxy();
}
