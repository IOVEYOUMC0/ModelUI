// Shared by both stages. labTile = atlas origin x, y, log2(width), carrier kind.
// The origin is the third row of a data sprite; its header occupies the two rows above.
#define LAB_PLAIN 0
#define LAB_CHEST 1
#define LAB_DIALOG 2
#define LAB_GRID 3
#define LAB_PEEK 4
#define LAB_BARE 5
#define LAB_SKIN 6
#define LAB_OUTFIT 7
#define LAB_WORLD 8
#define LAB_RASTER 9
vec4 labHead(int n){return texelFetch(LAB_ATLAS,labOrigin.xy+ivec2(n,-2),0);}
vec4 labTexel(int n){return texelFetch(LAB_ATLAS,labOrigin.xy+ivec2(n&((1<<labOrigin.z)-1),n>>labOrigin.z),0);}
ivec3 labRound(vec4 v){return ivec3(v.rgb*255.+.5);}
int labLightingMode(){return int(labRound(labHead(31)).x);}
int labTextureMode(){return int(labRound(labHead(31)).y);}
int labJoin(ivec3 b){return b.x|(b.y<<8)|(b.z<<16);}
int labHeadInt(int n){return labJoin(labRound(labHead(n)));}
ivec3 labBytes(int n){return labRound(labTexel(n));}
int labInt(int n){return labJoin(labBytes(n));}
vec3 labFixed(ivec3 hi,ivec3 lo){return vec3(hi*256+lo-32768)*(1./512.);}
vec3 labVec(int n){return labFixed(labBytes(n),labBytes(n+1));}
vec3 labSpin(vec4 q,vec3 v){return v+2.*cross(q.xyz,cross(q.xyz,v)+q.w*v);}
