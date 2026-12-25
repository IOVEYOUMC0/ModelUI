// 26.3 GUI text has no depth buffer. The skin is submitted first. On the
// second glyph the opaque body boxes also participate in the nearest-hit test.
// A body hit emits transparent pixels, keeping the already drawn skin intact.
vec2 labUV(int n){
    ivec3 b=labBytes(n);
    return vec2(b.xy+256*ivec2(b.z & 15,b.z >> 4))/8.;
}
vec4 labOrientation(int at){
    ivec2 w=labBytes(at+6).xy;
    return normalize(vec4(labVec(at+4),float(w.x*256+w.y-32768)/512.));
}
// Outfit tiles: 16 header texels, 18 per cube for its six faces. labData = pose, artwork row, cubes.
vec4 labPaint(int group,int axis,vec3 n,vec3 p,out bool glow){
    int face=16+18*group+3*(2*axis+(n[axis]<0.?1:0));
    ivec3 style=labBytes(face+2);
    glow=style.y==2;
    if(style.y==0)return vec4(0.);
    vec2 st=labFaceCoord(n,p);
    if(style.x==1)st=vec2(st.y,-st.x);
    if(style.x==2)st=-st;
    if(style.x==3)st=vec2(-st.y,st.x);
    vec2 uv=mix(labUV(face),labUV(face+1),clamp(.5*st+.5,.0001,.9999));
    ivec2 texel=clamp(ivec2(floor(uv))+ivec2(0,labData.y),ivec2(0,labData.y),ivec2(255));
    return texelFetch(LAB_ATLAS,texel,0);
}
mat3 labRotX(float a){
    float c=cos(a), s=sin(a);
    return mat3(1.,0.,0., 0.,c,s, 0.,-s,c);
}
mat3 labRotY(float a){
    float c=cos(a), s=sin(a);
    return mat3(c,0.,-s, 0.,1.,0., s,0.,c);
}
mat3 labRotZ(float a){
    float c=cos(a), s=sin(a);
    return mat3(c,s,0., -s,c,0., 0.,0.,1.);
}

// Rest space is in skin pixels. Feet are at y=0, the face looks along +Z.
// Indices match wardrobe.BONES. Transform rays back into each joint's space
// once, even when many boxes are bound to that joint.
mat3 labJoint(int part,out vec3 pivot,out vec3 center,out vec3 halfSize){
    float side=(part==2 || part==4) ? -1. : 1.;
    float breath=labFrame.x, stepPhase=labFrame.y;
    bool walk=labStyle.x==1, wave=labStyle.x==2;
    pivot=vec3(0.);
    center=vec3(0.);
    halfSize=vec3(0.);
    if(part==0){
        pivot=vec3(0.,24.,0.);
        center=vec3(0.,28.,0.);
        halfSize=vec3(4.);
        return labRotY(.12*breath)*labRotX(.05*breath)*labRotZ(wave?.12:0.);
    }
    if(part==1){
        center=vec3(0.,18.,0.);
        halfSize=vec3(4.,6.,2.);
        return mat3(1.);
    }
    if(part==2 || part==3){
        pivot=vec3(5.*side,22.,0.);
        float width=(labStyle.y&1)==0?2.:1.5;
        center=vec3((4.+width)*side,18.,0.);
        halfSize=vec3(width,6.,2.);
        float spread=side*(.08+.035*breath);
        if(wave && part==2)return labRotZ(-2.51+.29*stepPhase)*labRotX(-.15);
        return labRotZ(spread)*labRotX(side*(walk?.66*stepPhase:.042*breath));
    }
    if(part==4 || part==5){
        pivot=vec3(2.*side,12.,0.);
        center=vec3(2.*side,6.,0.);
        halfSize=vec3(2.,6.,2.);
        return labRotX(walk?-.66*side*stepPhase:0.);
    }
    return mat3(1.);
}

vec4 labSkin(int part, bool outer, vec3 size, vec3 n, vec3 p){
    const ivec2 baseUV[6]=ivec2[6](ivec2(0),ivec2(16),ivec2(40,16),ivec2(32,48),ivec2(0,16),ivec2(16,48));
    const ivec2 layerUV[6]=ivec2[6](ivec2(32,0),ivec2(16,32),ivec2(40,32),ivec2(48,48),ivec2(0,32),ivec2(0,48));
    vec2 uv=vec2(outer?layerUV[part]:baseUV[part]);
    vec2 span=size.xy;
    if(n.y!=0.){
        uv.x+=size.z+(n.y<0.?size.x:0.);
        span=size.xz;
    }else{
        uv.y+=size.z;
        if(n.x!=0.){
            uv.x+=n.x>0.?size.z+size.x:0.;
            span=size.zy;
        }else uv.x+=n.z>0.?size.z:2.*size.z+size.x;
    }
    vec2 st=labFaceCoord(n,p)*.5+.5;
    return texelFetch(LAB_ATLAS,ivec2(uv+clamp(st,.0001,.9999)*span),0);
}

vec4 labPlayerStage(vec2 pt,vec2 span){
    vec2 edge=.5*span-abs(pt);
    float d=min(edge.x,edge.y);
    vec3 copper=vec3(.98,.69,.38), teal=vec3(.38,.84,.78);
    vec3 bg=mix(vec3(.045,.079,.12),vec3(.105,.252,.283),
                max(0.,1.-length(pt*vec2(.014,.019))));
    // A small plinth fixes the feet visually while the walk cycle lifts them.
    float ring=length(vec2(pt.x,(pt.y+17.65)*4.3));
    if(ring<10.5)bg*=.63;
    if(abs(ring-10.5)<.29 || abs(ring-9.25)<.16)bg=mix(teal,bg,.32);
    if(d<.8)bg=vec3(.12,.19,.22);
    else if(d<1.6)bg=mix(teal,bg,.6);
    vec2 q=abs(edge-3.);
    if(min(q.x,q.y)<.55 && max(edge.x,edge.y)<10. && min(edge.x,edge.y)>2.5)bg=copper;
    float x=abs(pt.x)-span.x*.39;
    if(abs(x)<.14 && abs(pt.y)>4. && abs(pt.y)<12.)bg=mix(bg,teal,.42);
    float jewel=abs(x)+abs(pt.y);
    if(jewel<.84 || abs(jewel-2.)<.20)bg=copper;
    return vec4(bg,1.);
}

vec4 labPlayer(){
    bool clothes=labTile.w==LAB_OUTFIT;
    bool chest=(labStyle.y&2)!=0;
    vec2 span=chest?vec2(162.,90.):vec2(124.,116.);
    vec2 pt=labCoord*vec2(span.x,-span.y)*(42./span.y);
    vec4 result=clothes?vec4(0.):labPlayerStage(pt,span*(42./span.y));
    if(labTurned){
        vec2 edge=span*(21./span.y)-abs(pt);
        if(min(edge.x,edge.y)<1.6)return result;
        pt/=labFrame.z;
    }
    if(!clothes && abs(pt.x)>18.)return result;
    vec3 eye,right,up;
    labLook(eye,right,up);
    float lift=labStyle.x==1?.5*abs(labFrame.y):0.;
    vec3 start=vec3(0.,17.5-lift,0.)+pt.x*right+pt.y*up+eye*100.;
    vec3 light=normalize(up*1.1-right*.68+eye*.92);
    float best=220.;
    for(int part=0;part<(clothes?7:6);part++){
        vec3 pivot,center,h;
        mat3 rotation=labJoint(part,pivot,center,h);
        mat3 inverseJoint=transpose(rotation);
        vec3 src=pivot+inverseJoint*(start-pivot);
        vec3 dir=inverseJoint*(-eye), inv=labSafeInv(dir);
        if(part<6){
            vec3 o=src-center;
            for(int layer=0;layer<(clothes?1:2);layer++){
                vec3 ext=h+(layer==0?0.:(part==0?.5:.25));
                vec3 a=(-ext-o)*inv,b=(ext-o)*inv,lo=min(a,b);
                float t=labMax(lo);
                if(t>labMin(max(a,b)) || t>=best || t<0.)continue;
                if(clothes){
                    best=t;
                    result=vec4(0.);
                    continue;
                }
                int axis=lo.x==t?0:(lo.y==t?1:2);
                vec3 n=vec3(0.);
                n[axis]=dir[axis]<0.?1.:-1.;
                vec4 paint=labSkin(part,layer==1,h*2.,n,(o+dir*t)/ext);
                if(paint.a<.5)continue;
                best=t;
                float shade=.68+.48*max(0.,dot(rotation*n,light));
                result=vec4(paint.rgb*shade,1.);
            }
        }
        if(!clothes)continue;
        ivec2 group=labBytes(6+part).xy;
        if(group.y==0 || group.x+group.y>labData.z)continue;
        int bounds=labData.x+4*part;
        vec3 a=(labVec(bounds)-src)*inv,b=(labVec(bounds+2)-src)*inv;
        float nearT=labMax(min(a,b)), farT=labMin(max(a,b));
        if(nearT>farT || nearT>=best || farT<0.)continue;
        for(int i=group.x;i<group.x+group.y;i++){
            int at=labData.x+28+7*i;
            vec3 off=src-labVec(at),ext=labVec(at+2);
            if(ext.x==0.)continue;
            vec3 dst=off+dir*min(best,-dot(off,dir));
            if(dot(dst,dst)>dot(ext,ext)+.01)continue;
            vec4 q=labOrientation(at),iq=vec4(-q.xyz,q.w);
            vec3 o=labSpin(iq,off),rd=labSpin(iq,dir),ir=labSafeInv(rd);
            vec3 v0=(-ext-o)*ir,v1=(ext-o)*ir,lo=min(v0,v1),hi=max(v0,v1);
            float enter=labMax(lo),leave=labMin(hi);
            if(enter>leave || enter>=best || leave<0.)continue;
            // Cut-out faces can expose the opposite face of the same box.
            for(int hit=0;hit<2;hit++){
                float t=hit==0?enter:leave;
                if(t>=best)break;
                if(t<0.)continue;
                vec3 plane=hit==0?lo:hi;
                int axis=plane.x==t?0:(plane.y==t?1:2);
                vec3 n=vec3(0.);
                n[axis]=(hit==0?-1.:1.)*(rd[axis]<0.?-1.:1.);
                bool glow;
                vec4 paint=labPaint(i,axis,n,clamp((o+rd*t)/ext,-1.,1.),glow);
                if(paint.a<.5)continue;
                best=t;
                vec3 normal=rotation*labSpin(q,n);
                float shade=.68+.48*max(0.,dot(normal,light));
                result=vec4(paint.rgb*(glow?1.:shade),1.);
                break;
            }
        }
    }
    return result;
}
