// Poses of rigid and affine tracks, evaluated in either stage.
mat3 labBasis(vec4 q){
    vec3 a=q.xyz+q.xyz,u=q.xyz*a,v=q.xxy*a.yzz,w=q.www*a;   // xx yy zz, xy xz yz, wx wy wz
    return mat3(1.-u.y-u.z,v.x+w.z,v.y-w.y, v.x-w.z,1.-u.x-u.z,v.z+w.x, v.y+w.y,v.z-w.x,1.-u.x-u.y);
}
// Smallest three components, 15 bits each. The top bit freezes the following interval.
vec4 labQuaternion(ivec3 a,ivec3 b,out bool hold){
    ivec3 v=ivec3(a.x|((a.y&127)<<8),(a.y>>7)|(a.z<<1)|((b.x&63)<<9),(b.x>>6)|(b.y<<2)|((b.z&31)<<10));
    vec3 s=vec3(v-16384)/23169.;
    float w=sqrt(max(0.,1.-dot(s,s)));
    hold=b.z>127;
    int largest=(b.z>>5)&3;
    return largest==0?vec4(w,s):(largest==1?vec4(s.x,w,s.yz):(largest==2?vec4(s.xy,w,s.z):vec4(s,w)));
}
// Pose x -> turn*x+move from a directory entry (sample address, count and kind).
// frame holds the cofactors of turn, scale its determinant. Returns false when hidden.
bool labPose(int track,ivec3 info,out mat3 turn,out mat3 frame,out vec3 move,out float scale){
    turn=frame=mat3(1.);move=vec3(0.);scale=1.;
    int kind=info.y>>4;
    if(kind==0)return true;
    if(kind==15)return false;
    int count=info.x|((info.y&15)<<8),stride=kind==1?4:8;
    float x=labLow.w*float(count);
    int i=max(0,min(int(x),count-1));
    float f=count==0?0.:x-float(i);
    int at=track+stride*i,to=count==0?at:at+stride;
    // Read both ends at once: a chain of dependent reads costs more than a few spare ones.
    ivec3 high=labBytes(at),a0=labBytes(at+1),a1=labBytes(at+2),a2=labBytes(at+3);
    ivec3 b0=labBytes(to),b1=labBytes(to+1),b2=labBytes(to+2),b3=labBytes(to+3);
    if((f<1.?high:b0)==ivec3(255))return false;
    move=labFixed(high,a0);
    vec3 after=labFixed(b0,b1);
    if(kind==1){
        bool hold,unused;
        vec4 q=labQuaternion(a1,a2,hold),r=labQuaternion(b2,b3,unused);
        if(hold)f=floor(f);   // 1 only at the very end of a clip which holds its last pose
        turn=frame=labBasis(normalize(mix(q,dot(q,r)<0.?-r:r,f)));
        move=mix(move,after,f);
        return true;
    }
    float unit=float(1<<(labClip.w>>4))/8.;   // rows are stored with 1/4096 steps
    ivec3 last=labBytes(at+7);
    if((last.z&1)!=0)f=floor(f);
    vec3 a=mix(labFixed(a1,a2),labFixed(b2,b3),f),b=mix(labVec(at+4),labVec(to+4),f);
    vec3 c=mix(labFixed(labBytes(at+6),last),labVec(to+6),f);
    move=mix(move,after,f);
    turn=transpose(mat3(a,b,c))*unit;
    // Rows of the inverse times the determinant. They also transform normals.
    frame=mat3(cross(turn[1],turn[2]),cross(turn[2],turn[0]),cross(turn[0],turn[1]));
    scale=dot(turn[0],frame[0]);
    return abs(scale)>1e-6;
}
