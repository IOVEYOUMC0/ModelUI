// Entry of core/item.fsh, cutout variants. Light, overlay and fog are those of the carrying shader.
#ifndef LAB_HAS_LIGHT
#include <minecraft:light.glsl>
#endif
#ifndef LAB_HAS_FOG
#include <minecraft:fog.glsl>
#endif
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
#ifndef LAB_LIGHT
#define LAB_LIGHT lightMapColor
#endif
#ifndef LAB_OVERLAY
#define LAB_OVERLAY overlayColor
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
#ifndef LAB_SHARED
#define LAB_SHARED vertexColor,vec4(sphericalVertexDistance,cylindricalVertexDistance,texCoord0)
#endif
#endif
// Copies, because a foreign name could also be the name of a local variable of the renderer.
mat4 labProjection;
mat4 labModelview;
#include <modelui:world_fragment.glsl>
#include <modelui:telemetry.glsl>
// Everything declared here starts with lab. A LAB_ binding may expand to any other name, and a local variable of that name would hide it.
// The early return stays. With two branches the Vulkan driver needs 177 instead of 168 registers.
void main(){
    labProjection=LAB_PROJECTION;
    labModelview=LAB_MODELVIEW;
    if(labTile.w!=0){
        if(labTile.w==LAB_RASTER){
            gl_FragDepth=gl_FragCoord.z;
            labBaseMain();
            return;
        }
        vec3 labPoint,labNormal;
        vec4 labPixel;
        bool labGlow;
        if(!labWorld(labPoint,labNormal,labPixel,labGlow))discard;
        gl_FragDepth=labDepth(labPoint);
        if(!labGlow){
            int lighting=labLightingMode();
            if(lighting==1)labPixel.rgb*=LAB_LIGHT.rgb;
            else labPixel.rgb=minecraft_mix_light(Light0_Direction,Light1_Direction,labNormal,labPixel).rgb*LAB_LIGHT.rgb;
        }
        labPixel.rgb=mix(LAB_OVERLAY.rgb,labPixel.rgb,LAB_OVERLAY.a);
        LAB_OUTPUT=apply_fog(labPixel*LAB_MODULATOR,fog_spherical_distance(labPoint),fog_cylindrical_distance(labPoint),
            FogEnvironmentalStart,FogEnvironmentalEnd,FogRenderDistanceStart,FogRenderDistanceEnd,FogColor);
        return;
    }
    gl_FragDepth=gl_FragCoord.z;    // the carrying shader may still write its own
    labBaseMain();
}
