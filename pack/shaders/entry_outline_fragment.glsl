// Entry of core/rendertype_outline.fsh. Only the silhouette of the model glows.
#define LAB_OUTLINE
#ifndef LAB_HAS_DYNAMICTRANSFORMS
#include <minecraft:dynamictransforms.glsl>
#endif
#ifndef LAB_HAS_PROJECTION
#include <minecraft:projection.glsl>
#endif
#ifndef LAB_PROJECTION
#define LAB_PROJECTION ProjMat
#endif
#ifndef LAB_MODELVIEW
#define LAB_MODELVIEW ModelViewMat
#endif
#ifndef LAB_MODULATOR
#define LAB_MODULATOR ColorModulator
#endif
#ifndef LAB_ATLAS
#define LAB_ATLAS Sampler0
#endif
#ifndef LAB_ATLAS_DECLARED
uniform sampler2D LAB_ATLAS;
#endif
#ifndef LAB_OUTPUT
#define LAB_OUTPUT fragColor
#endif
#ifndef LAB_GLOW
#define LAB_GLOW vertexColor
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
mat4 labProjection;
mat4 labModelview;
#include <modelui:world_fragment.glsl>
// Everything declared here starts with lab. A LAB_ binding may expand to any other name, and a local variable of that name would hide it.
void main(){
    labProjection=LAB_PROJECTION;
    labModelview=LAB_MODELVIEW;
    if(labTile.w!=0){
        if(labTile.w==LAB_RASTER){
            LAB_OUTPUT=vec4(LAB_MODULATOR.rgb*LAB_GLOW.rgb,LAB_MODULATOR.a);
            return;
        }
        vec3 labPoint,labNormal;
        vec4 labPixel;
        bool labGlow;
        if(!labWorld(labPoint,labNormal,labPixel,labGlow))discard;
        LAB_OUTPUT=vec4(LAB_MODULATOR.rgb*LAB_GLOW.rgb,LAB_MODULATOR.a);
        return;
    }
    labBaseMain();
}
