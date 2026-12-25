// What a pixel of a model needs from the vertex stage, packed into flat words. Every glyph and
// every vanilla item pays for these outputs too, so their number matters more than unpacking.
//   0  origin x 14, y 14, carrier 4        4  instances 20, page 2 8
//   1  primitives 20, artwork row 10,      5  track directory 20, page 3 8
//      long primitives 1, glass 1          6  top level 20, extra 12
//   2  faces 20, log2(width)-5 3,          7  root index 16, root kind 2, extra 14
//      UV shift 3, affine range 3          8-10  clip box, six words of 16
//   3  nodes 20, page 1 8                  11 window-local time
#ifdef LAB_SEND
ivec4 labTile,labData,labClip;
#define labOrigin labTile
ivec2 labArt;
ivec3 labPages;
vec4 labLow;
vec3 labHigh;
bool labGlass;
float labTextureTime;
uvec3 labHalves(vec3 v){return uvec3(v*512.+32768.5);}
void labSend(int extra,int more){
    uvec3 a=labHalves(labLow.xyz),b=labHalves(labHigh);
    uvec4 data=uvec4(labData);
    labWire[0]=uvec4(uint(labTile.x)|uint(labTile.y)<<14|uint(labTile.w)<<28,
        data.x|uint(labArt.x)<<20|((labClip.w&15)==7?1u<<30:0u)|(labGlass?1u<<31:0u),
        data.y|uint(labTile.z-5)<<20|uint(labArt.y)<<23|uint(labClip.w>>4)<<26,
        data.z|uint(labPages.x)<<20);
    labWire[1]=uvec4(data.w|uint(labPages.y)<<20,uint(labClip.x)|uint(labPages.z)<<20,
        uint(labClip.y)|uint(extra)<<20,uint(labClip.z&65535)|uint(min(labClip.z>>16,3))<<16|uint(more)<<18);
    labWire[2]=uvec4(a.x|a.y<<16,a.z|b.x<<16,b.y|b.z<<16,floatBitsToUint(labLow.w));
}
#else
ivec3 labOrigin;    // unpacked once by labReceive, because every read needs it
#define labTile ivec4(labWire[0].x&16383u,(labWire[0].x>>14)&16383u,((labWire[0].z>>20)&7u)+5u,labWire[0].x>>28)
#define labData ivec4(labWire[0].y&1048575u,labWire[0].z&1048575u,labWire[0].w&1048575u,labWire[1].x&1048575u)
#define labClip ivec4(labWire[1].y&1048575u,labWire[1].z&1048575u,labRoot(int(labWire[1].w&262143u)),5u+((labWire[0].y>>29)&2u)+((labWire[0].z>>22)&112u))
#define labArt ivec2((labWire[0].y>>20)&1023u,(labWire[0].z>>23)&7u)
#define labPages ivec3((labWire[0].w>>20)&255u,(labWire[1].x>>20)&255u,(labWire[1].y>>20)&255u)
#define labLow vec4(vec3(labWire[2].x&65535u,labWire[2].x>>16,labWire[2].y&65535u)*(1./512.)-64.,uintBitsToFloat(labWire[2].w))
#define labHigh (vec3(labWire[2].y>>16,labWire[2].z&65535u,labWire[2].z>>16)*(1./512.)-64.)
#define labGlass (labWire[0].y>>31!=0u)
#define labExtra int(labWire[1].z>>20)
#define labMore int(labWire[1].w>>18)
void labReceive(){labOrigin=labTile.xyz;}
int labRoot(int v){return v>=196608?255<<16:v;}
#endif
