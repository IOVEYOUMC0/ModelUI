// Carrier for item models in the world, in hands and in item slots. Speaks the bindings of
// entry_item_vertex.glsl or entry_outline_vertex.glsl, never names of the game.
// Some drivers end at 16 locations and vanilla takes seven. The first two anchors therefore travel
// in outputs of the carrying shader which only ordinary items need, when LAB_SHARE lists them.
#ifndef LAB_SHARE
layout(location=LAB_LOC_FIRST) out vec4 labFirst[2];
#endif
layout(location=LAB_LOC_ANCHOR) out vec4 labAnchor[2];  // corner position and weight
layout(location=LAB_LOC_WIRE) flat out uvec4 labWire[3];    // extra and more: 4 bits for each corner of the wall
layout(location=LAB_LOC_CAMERA) flat out vec4 labCamera;    // xyz eye, or view direction when w is odd. w/2
                                                        // is the transformed face normal in three times 7 bits
#define LAB_SEND
#include <modelui:wire.glsl>
#include <modelui:tile.glsl>
#include <modelui:scene.glsl>
#ifdef LAB_ENABLE_RASTER
#include <modelui:raster.glsl>
#endif
void labCheckProxy(){
#ifdef LAB_ENABLE_RASTER
    if(labCheckRaster())return;
#endif
    labWire[0]=labWire[1]=labWire[2]=uvec4(0u);
    labCamera=labAnchor[0]=labAnchor[1]=vec4(0.);
#ifndef LAB_SHARE
    labFirst[0]=labFirst[1]=vec4(0.);
#endif
    // Every proxy vertex samples its own marker texel in the first two rows.
    ivec2 size=textureSize(LAB_ATLAS,0);
    vec2 spot=labUv*vec2(size);
    ivec2 at=ivec2(floor(spot));
    if(any(lessThan(at,ivec2(0))) || any(greaterThanEqual(at,size)))return;
    ivec3 mark=labRound(texelFetch(LAB_ATLAS,at,0));
    if(mark.x!=183 || (mark.y&248)!=72 || mark.z>23)return;
    int face=mark.z>>2,slot=mark.z&3;
    ivec2 origin=at-ivec2(32+2*face+(slot&1),slot>>1);
    if(any(lessThan(origin,ivec2(0))))return;
    if(any(notEqual(labRound(texelFetch(LAB_ATLAS,origin,0)),ivec3(25,183,157))))return;
    ivec3 dims=labRound(texelFetch(LAB_ATLAS,origin+ivec2(1,0),0));
    if(dims.x<6 || dims.x>10)return;
    int rows=dims.y|(dims.z<<8);
    if(rows<3 || any(greaterThan(origin+ivec2(1<<dims.x,rows),size)))return;
    if(labRound(texelFetch(LAB_ATLAS,origin+ivec2(2,0),0)).x!=5)return;
#ifdef LAB_OUTLINE
    int tag=0;                      // the glow colour takes the place of the instance state
#else
    int tag=labJoin(ivec3(round(labColor.bgr*255.)));
#endif
    float speed=labSpeed(tag>>19);
    int start=tag&32767;
    labOpen(origin,dims.x,LAB_WORLD,(tag>>15)&15,tag>>22,speed,speed==0.?float(start)/32767.:float(start)/24000.);
    // Box corner bits of the four wall corners, 8 marks a tilted box
    int wall=0,normal=0;
    for(int i=0;i<4;i++)wall|=((labRound(texelFetch(LAB_ATLAS,origin+ivec2(32+2*face+(i&1),i>>1),0)).y&7)|(fract(spot.x)<.4?8:0))<<(4*i);
    labSend(wall&4095,wall>>12);
    // The carrying shader may have moved its vertices, but the ray starts from the real ones.
    gl_Position=labProjection*labModelview*vec4(labPosition,1.);
    vec4 here=vec4(labPosition,1.),none=vec4(0.),a0=slot==0?here:none,a1=slot==1?here:none;
    labAnchor[0]=slot==2?here:none;
    labAnchor[1]=slot==3?here:none;
#ifdef LAB_SHARE
    LAB_SHARE(a0,a1)
#else
    labFirst[0]=a0;labFirst[1]=a1;
#endif
#ifndef LAB_OUTLINE
    ivec3 way=ivec3(round(labNormal*63.))+64;   // tells a mirrored display
    normal=way.x|(way.y<<7)|(way.z<<14);
#endif
    // The eye is where clip x, y and w vanish. View bobbing is part of the projection, so solve it.
    mat4 m=labProjection*labModelview;
    mat3 a=mat3(m[0].xyw,m[1].xyw,m[2].xyw);
    if(abs(m[0].w)+abs(m[1].w)+abs(m[2].w)<1e-6){
        // Orthographic item slots: a constant direction keeps clip x and y.
        vec3 x=vec3(m[0].x,m[1].x,m[2].x),y=vec3(m[0].y,m[1].y,m[2].y),z=vec3(m[0].z,m[1].z,m[2].z);
        vec3 direction=normalize(cross(x,y));
        labCamera=vec4(dot(direction,z)>0.?-direction:direction,float(2*normal+1));
    }else labCamera=vec4(-inverse(a)*m[3].xyw,float(2*normal));
}
