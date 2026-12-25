// Entry of core/text.vsh, GUI variant. The carrying shader has become labBaseMain, see docs/shader-integration.md.
// This file is the only place which knows names of the game. Every LAB_ binding may be defined beforehand.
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
#ifndef LAB_LOC_WIRE
#define LAB_LOC_WIRE 4
#endif
#ifdef LAB_LOC_COORD
layout(location=LAB_LOC_COORD) out vec2 labCoord;
#else
#ifndef LAB_COORD
#define LAB_COORD texCoord0
#endif
#define labCoord LAB_COORD  // a picture has no use for the glyph UV
#endif
// Copies, because a foreign name could also be the name of a local variable of the renderer.
vec3 labPosition;
vec4 labColor;
vec2 labUv;
mat4 labProjection;
mat4 labModelview;
float labTime;
#include <modelui:gui_vertex.glsl>
void main(){
    labPosition=LAB_POSITION;
    labColor=LAB_COLOR;
    labUv=LAB_UV;
    labProjection=LAB_PROJECTION;
    labModelview=LAB_MODELVIEW;
    labTime=LAB_TIME;
#ifdef LAB_LOC_COORD
    labCoord=vec2(0.);
#endif
    labBaseMain();
    labCheckTile();
}
