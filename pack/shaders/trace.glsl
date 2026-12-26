// Nearest surface along a ray through one instance, in data space. Independent of the
// carrier: GUI and world fragments only differ in how they build the ray.
#define LAB_STACK 28    // one entry for each level of both trees, encode.py checks it
#ifndef LAB_STEPS
#define LAB_STEPS 900
#endif
#define LAB_LEAF 3      // the largest leaf of bvh.build, a larger count is damaged data
#define LAB_TIE .003    // across the surface, so the winner does not depend on the view
#define LAB_REACH .03   // the most it may be along the ray
// The walk only records where the ray ended. labSurface reads colour and normal afterwards,
// which keeps few values alive in the loop. Register use limits how many pixels run at once.
struct LabHit{
    float t;      // distance, the caller presets the limit
    int prim;
    int place;    // instance | side<<16, side 6 is a triangle
    vec2 st;
};
// Indexing a vector with a variable sends it through memory
float labPick(vec3 v,int axis){return axis==0?v.x:(axis==1?v.y:v.z);}
vec3 labUnit(int axis){return vec3(axis==0,axis==1,axis==2);}
float labMax(vec3 v){return max(max(v.x,v.y),v.z);}
float labMin(vec3 v){return min(min(v.x,v.y),v.z);}
vec3 labSafeInv(vec3 v){return 1./mix(vec3(1e-7),v,greaterThan(abs(v),vec3(1e-7)));}
vec2 labFaceCoord(vec3 n,vec3 p){
    return n.x!=0.?vec2(-n.x*p.z,-p.y):(n.y!=0.?vec2(p.x,n.y*p.z):vec2(n.z*p.x,-p.y));
}
vec2 labCoordinate(int n){
    ivec3 b=labBytes(n);
    return vec2(b.x|((b.z&15)<<8),b.y|((b.z>>4)<<8))/float(1<<labArt.y);
}
vec4 labArtwork(vec2 uv,int head){
    int book=(head>>19)&3;
    ivec2 at=labOrigin.xy+ivec2(floor(uv))+ivec2(0,labArt.x);
    if(book!=0){
        // The current page of a flipbook
        ivec3 page=labPages,plan=labRound(labHead(25+book)),size=labRound(labHead(43+book));
        int frame=book==1?page.x:(book==2?page.y:page.z),columns=max(1,plan.y);
        at+=ivec2(frame%columns*(size.x|((size.z&15)<<8)),frame/columns*(size.y|((size.z>>4)<<8)));
    }
    return texelFetch(LAB_ATLAS,at,0);
}
// st runs from -1 to 1 over an authored face.
vec4 labFacePaint(int faces,int head,int side,vec2 st){
    int turn=(head>>(6+2*side))&3;
    if(turn==1)st=vec2(st.y,-st.x);
    if(turn==2)st=-st;
    if(turn==3)st=vec2(-st.y,st.x);
    int before=head&((1<<side)-1);
    before=(before&21)+((before>>1)&21);
    before=(before&3)+((before>>2)&3)+(before>>4);
    int at=faces+1+2*before;
    return labArtwork(mix(labCoordinate(at),labCoordinate(at+1),clamp(.5*st+.5,.0001,.9999)),head);
}
vec4 labTrianglePaint(int faces,int head,vec2 st){
    st=st*.9997+.0001;   // away from the texels beyond the edges
    return labArtwork(labCoordinate(faces+1)*(1.-st.x-st.y)+labCoordinate(faces+2)*st.x+labCoordinate(faces+3)*st.y,head);
}
// Columns are the box axes, or the normals of a sheared box over its half extents.
mat3 labAxes(ivec3 a,ivec3 b,int shape){
    if(shape==1){
        bool unused;
        return labBasis(labQuaternion(a,b,unused));
    }
    int extra=labJoin(a);
    return mat3(labVec(extra),labVec(extra+2),labVec(extra+4))*(512./32000.);
}
// Planes of the byte grid inside a box along a ray: byte*grid+from
void labGrid(vec3 low,vec3 high,vec3 o,vec3 d,out vec3 grid,out vec3 from){
    vec3 inv=labSafeInv(d);
    grid=(high-low)*inv*(1./255.);
    from=(low-o)*inv;
}
bool labTrace(vec3 start,vec3 ray,float near,inout LabHit hit){
    vec3 o=start,d=ray,grid,from;
    labGrid(labLow.xyz,labHigh,o,d,grid,from);
    vec3 far=from+255.*grid;
    if(max(near,labMax(min(from,far)))>min(hit.t,labMin(max(from,far))))return false;
    int stack[LAB_STACK];
    int top=0,floorAt=-1,base=labClip.y,current=labClip.z,instance=0;
    hit.prim=1<<20;
    for(int guard=0;guard<LAB_STEPS;){
        // Nodes: nearer child first, the other one waits
        while((current>>16)==0 && guard<LAB_STEPS){
            guard++;
            int at=base+6*current;
            vec3 p=vec3(labBytes(at))*grid+from,q=vec3(labBytes(at+1))*grid+from;
            float limit=hit.t+LAB_REACH,e0=max(near,labMax(min(p,q)));
            bool h0=e0<=min(limit,labMin(max(p,q)));
            p=vec3(labBytes(at+3))*grid+from;q=vec3(labBytes(at+4))*grid+from;
            float e1=max(near,labMax(min(p,q)));
            bool h1=e1<=min(limit,labMin(max(p,q)));
            int left=labInt(at+2),right=labInt(at+5);
            if(h0 || h1){
                bool second=!h0 || (h1 && e1<e0);
                if(h0 && h1 && top<LAB_STACK)stack[top++]=second?left:right;
                current=second?right:left;
            }else current=top>max(floorAt,0)?stack[--top]:255<<16;
        }
        if(floorAt<0 && (current>>16)==1){
            // Into an instance: the ray moves to the space of its track
            instance=current&65535;
            floorAt=top;
            int at=labData.w+6*instance;
            mat3 turn,frame;
            vec3 move;
            float scale;
            if(labPose(labInt(labClip.x+2*instance),labBytes(labClip.x+2*instance+1),turn,frame,move,scale)){
                o=((start-move)*frame)/scale;
                d=(ray*frame)/scale;
                current=labInt(at+4);
                if((current>>16)==0){
                    base=labData.z;
                    labGrid(labVec(at),labVec(at+2),o,d,grid,from);
                    continue;
                }
            }else current=255<<16;
        }
        int stride=labClip.w&15,i=current&65535,end=(current>>16)>LAB_LEAF?0:i+(current>>16);
        for(;i<end;i++){
            int at=labData.x+stride*i,ref=labInt(at+4),shape=(ref>>18)&3,faces=labData.y+(ref&262143);
            vec3 q=o-labVec(at),e=labVec(at+2);
            ivec3 r0=labBytes(at+5),r1=labBytes(at+6);
            float tie=i>hit.prim?-LAB_TIE:LAB_TIE;   // the lower index wins ties
            if(shape==2){
                // Two-sided triangle, stored as half edges because an edge may span the whole range
                vec3 g=labVec(at+5),n=cross(e,g),k=cross(q,d);
                float det=-dot(d,n);
                if(abs(det)<1e-9)continue;
                vec3 w=vec3(.5*dot(g,k),-.5*dot(e,k),dot(q,n))/det;
                if(w.x<0. || w.y<0. || w.x+w.y>1. || w.z<near || w.z>hit.t+tie)continue;
                int head=labInt(faces);
                if((head&4194304)==0 && labTrianglePaint(faces,head,w.xy).a<((head&2097152)!=0?.05:.5))continue;
                hit=LabHit(w.z,i,instance|(6<<16),w.xy);
                continue;
            }
            vec3 v=d;
            if(shape==1){
                // The bounding sphere rejects most candidates before the rotation is decoded.
                vec3 aside=q-d*(dot(q,d)/dot(d,d));
                if(dot(aside,aside)>dot(e,e)*1.01)continue;
            }
            if(shape!=0){
                mat3 local=labAxes(r0,r1,shape);
                q=q*local;
                v=v*local;
            }
            // Unit cube space. A negative half extent mirrors the authored faces with it.
            q/=e;v/=e;
            vec3 w=labSafeInv(v),m=(-1.-q)*w,n=(1.-q)*w,lo=min(m,n),hi=max(m,n);
            float first=labMax(lo),second=labMin(hi);
            if(first>second || second<near || first>hit.t+LAB_REACH)continue;
            for(int pass=first<near?1:0;pass<2;pass++){
                float t=pass==0?first:second;
                vec3 plane=pass==0?lo:hi;
                int axis=plane.x==t?0:(plane.y==t?1:2);
                if((t-hit.t)*abs(labPick(v*e,axis))>tie)break;
                bool positive=(labPick(v,axis)<0.)==(pass==0);
                int side=2*axis+(positive?0:1);
                vec3 normal=labUnit(axis)*(positive?1.:-1.);
                vec2 st=labFaceCoord(normal,clamp(q+v*t,-1.,1.));
                if((ref&1048576)==0){
                    int head=labInt(faces);
                    if((head&(1<<side))==0)continue;
                    if((head&4194304)==0 && labFacePaint(faces,head,side,st).a<((head&2097152)!=0?.05:.5))continue;
                }
                hit=LabHit(t,i,instance|(side<<16),st);
                break;
            }
        }
        if(top>max(floorAt,0))current=stack[--top];
        else if(top==0)break;
        else{
            // Back from an instance to the top level
            floorAt=-1;
            o=start;d=ray;
            labGrid(labLow.xyz,labHigh,o,d,grid,from);
            base=labClip.y;
            current=stack[--top];
        }
    }
    return hit.prim<(1<<20);
}
// Colour with straight alpha, and the unit normal in data space.
vec4 labSurface(LabHit hit,out vec3 normal,out bool glow){
    int stride=labClip.w&15,at=labData.x+stride*hit.prim,ref=labInt(at+4);
    int instance=hit.place&65535,side=hit.place>>16,faces=labData.y+(ref&262143),head=labInt(faces);
    mat3 turn,frame;
    vec3 move;
    float scale;
    labPose(labInt(labClip.x+2*instance),labBytes(labClip.x+2*instance+1),turn,frame,move,scale);
    vec3 e=labVec(at+2);
    glow=(head&262144)!=0;
    if(side==6){
        normal=normalize(frame*cross(e,labVec(at+5)))*sign(scale);
        return labTrianglePaint(faces,head,hit.st);
    }
    int axis=side>>1;
    normal=labUnit(axis)*((side&1)==0?1.:-1.)*sign(e);
    if(((ref>>18)&3)!=0)normal=labAxes(labBytes(at+5),labBytes(at+6),(ref>>18)&3)*normal;
    normal=normalize(frame*normal)*sign(scale);
    return labFacePaint(faces,head,side,hit.st);
}
