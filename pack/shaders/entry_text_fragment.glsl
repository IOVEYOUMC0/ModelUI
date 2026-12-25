// Entry of core/text.fsh, GUI variant. Glyphs without a model run the carrying shader as it is.
#ifndef LAB_HAS_DYNAMICTRANSFORMS
#include <minecraft:dynamictransforms.glsl>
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
#ifndef LAB_LOC_WIRE
#define LAB_LOC_WIRE 4
#endif
#ifdef LAB_LOC_COORD
layout(location=LAB_LOC_COORD) in vec2 labCoord;
#else
#ifndef LAB_COORD
#define LAB_COORD texCoord0
#endif
#define labCoord LAB_COORD
#endif
#include <modelui:gui_fragment.glsl>
// Everything declared here starts with lab. A LAB_ binding may expand to any other name, and a local variable of that name would hide it.
// Two branches here, because an early return made a screen full of ordinary text 5% slower. entry_item_fragment.glsl is the other way round.
void main(){
    if(labTile.w>0){
        vec4 labPixel=labDraw();
        labPixel.a*=labAlpha*LAB_MODULATOR.a;
        if(labPixel.a<.1)discard;
        LAB_OUTPUT=labPixel;
    }else labBaseMain();
}
