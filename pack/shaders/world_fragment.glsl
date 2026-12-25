#ifndef LAB_SHARED
layout(location=LAB_LOC_FIRST) in vec4 labFirst[2];
#define LAB_SHARED labFirst[0],labFirst[1]
#endif
layout(location=LAB_LOC_ANCHOR) in vec4 labAnchor[2];
layout(location=LAB_LOC_WIRE) flat in uvec4 labWire[3];
layout(location=LAB_LOC_CAMERA) flat in vec4 labCamera;
#include <modelui:wire.glsl>
#include <modelui:tile.glsl>
#include <modelui:pose.glsl>
#include <modelui:trace.glsl>
// world.py turns a stretchable proxy by the same matrix.
const mat3 LAB_TILT=mat3(.99013559,.09882867,-.09931975, -.08901303,.99111532,.09882867, .10820443,-.08901303,.99013559);
vec3 labBoxLow,labBoxHigh;      // read by labWorld
int labWall(int slot){return ((labExtra|(labMore<<12))>>(4*slot))&15;}
vec3 labBoxCorner(int bits){
    vec3 side=vec3((bits>>2)&1,(bits>>1)&1,bits&1);
    if((bits&8)==0)return mix(labBoxLow,labBoxHigh,side);
    vec3 half_=.5*(labBoxHigh-labBoxLow);
    return .5*(labBoxLow+labBoxHigh)+LAB_TILT*((2.*side-1.)*(half_*mat3(abs(LAB_TILT[0]),abs(LAB_TILT[1]),abs(LAB_TILT[2]))));
}
mat3 labFrame(vec3 u,vec3 v,float hand){
    vec3 x=normalize(u),y=normalize(v-x*dot(v,x));
    return mat3(x,y,cross(x,y)*hand);
}
// Linear map from data space to the world as turn*diag(size), found from one wall of the proxy.
void labPlacement(vec4 anchor[4],out mat3 turn,out vec3 size,out float hand){
    // Each triangle carries three of the four corners, the fourth keeps weight zero. On an edge
    // one more weight vanishes. There the change towards the next pixel still tells the corner.
    vec3 p[4];
    int missing=0;
    float least=1e9;
    for(int i=0;i<4;i++){
        vec4 a=anchor[i],h=dFdx(a),v=dFdy(a);
        float share=abs(a.w)+abs(h.w)+abs(v.w);
        if(share<least){least=share;missing=i;}
        if(abs(h.w)<abs(v.w))h=v;
        if(abs(a.w)<.5*abs(h.w))a=h;
        p[i]=a.xyz/(a.w==0.?1.:a.w);
    }
    p[missing]=p[missing^1]+p[missing^2]-p[missing^3];
    vec3 u=p[1]-p[0],v=p[2]-p[0],a=labBoxCorner(labWall(0));
    vec3 eu=labBoxCorner(labWall(1))-a,ev=labBoxCorner(labWall(2))-a;
    if((labWall(0)&8)!=0){
        // Three points fix a rotation and three sizes, as long as no box axis is normal to them.
        size=sqrt(max(inverse(transpose(mat3(eu*eu,ev*ev,eu*ev)))*vec3(dot(u,u),dot(v,v),dot(u,v)),1e-12));
        float mean=(size.x+size.y+size.z)/3.;
        if(labMax(abs(size-mean))<.01*mean)size=vec3(sqrt(dot(u,u)/dot(eu,eu)));
    }else{
        // The size across the wall is not visible here, so the display has to scale evenly.
        vec2 s=vec2(length(u)/length(eu),length(v)/length(ev));
        size=vec3(.5*(s.x+s.y));
        size=mix(mix(size,s.xxx,greaterThan(abs(eu),vec3(1e-4))),s.yyy,greaterThan(abs(ev),vec3(1e-4)));
    }
    int facing=int(labCamera.w)>>1;
    vec3 inward=facing==0?vec3(0.):vec3(facing&127,(facing>>7)&127,facing>>14)-64.;
    hand=dot(cross(u,v),inward)*dot(cross(eu,ev),.5*(labBoxLow+labBoxHigh)-a)<0.?-1.:1.;
    turn=labFrame(u,v,hand)*transpose(labFrame(eu*size,ev*size,1.));
}
// Nearest hit in camera-relative world space. Returns false when the ray misses.
bool labWorld(out vec3 point,out vec3 normal,out vec4 color,out bool glow){
    point=normal=vec3(0.);color=vec4(0.);glow=false;
    labReceive();
    mat3 turn;
    vec3 size;
    float hand;
    labBoxLow=labFixed(labRound(labHead(21)),labRound(labHead(22)));
    labBoxHigh=labFixed(labRound(labHead(23)),labRound(labHead(24)));
    vec4 anchor[4]=vec4[4](LAB_SHARED,labAnchor[0],labAnchor[1]);
    labPlacement(anchor,turn,size,hand);
    // The pixel on the wall is exact in both spaces. Distances count from there, so neither a
    // far camera nor a small rounding of the axes moves the picture.
    vec3 place=anchor[0].xyz+anchor[1].xyz+anchor[2].xyz+anchor[3].xyz,spot=vec3(0.);
    for(int i=0;i<4;i++)spot+=anchor[i].w*labBoxCorner(labWall(i));
    bool flat_=(int(labCamera.w)&1)!=0;
    vec3 view=flat_?labCamera.xyz:place-labCamera.xyz;
    float reach=length(view),span=1.5*length(labBoxHigh-labBoxLow);
    view/=reach;
    vec3 ray=(view*turn)/size;
    float unit=length(ray);               // data units per block along this ray
    ray/=unit;
    float back=flat_?span:min(span,reach*unit);
    vec3 start=spot-ray*back;
    float near=flat_?0.:max(0.,back-reach*unit*(1.-.05*gl_FragCoord.w));   // near plane
    LabHit hit;
#ifdef LAB_OUTLINE
    bool layered=false;                 // a silhouette needs no transparency
#else
    bool layered=labGlass;
#endif
    // Ordered dithering stands in for blending, the depth buffer keeps one surface.
    const int bayer[16]=int[16](0,8,2,10,12,4,14,6,3,11,1,9,15,7,13,5);
    ivec2 cell=ivec2(gl_FragCoord.xy)&3;
    float cut=layered?(float(bayer[cell.x+4*cell.y])+.5)/16.:.5;
    for(int layer=0;layer<(layered?6:1);layer++){
        hit.t=back+(hand<0.?span:.5);       // a mirrored display shows the near walls
        if(!labTrace(start,ray,near,hit))return false;
        color=labSurface(hit,normal,glow);
        glow=glow || labLightingMode()==2;
        if(!layered || color.a>=cut){
            point=place+view*((hit.t-back)/unit);
            normal=normalize(turn*(normal/size));
            if((hit.place>>16)==6 && dot(normal,view)>0.)normal=-normal;
            color.a=1.;
            return true;
        }
        cut=(cut-color.a)/(1.-color.a);     // the rest of the coverage goes to the surfaces behind
        near=hit.t+.0015;   // less than the step between stacked faces, see _stack in encode.py
    }
    return false;
}
float labDepth(vec3 point){
    vec4 clip=labProjection*labModelview*vec4(point,1.);
    float z=clip.z/clip.w;
#ifndef RENDERPEARL_DEPTH_IS_ZERO_TO_ONE
    z=z*.5+.5;
#endif
    return clamp(z,0.,1.);
}
