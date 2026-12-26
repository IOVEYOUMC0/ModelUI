// Opt-in proxy-mesh backend. Primary south-face corners sample a 2x2 descriptor block.
// An adjacent east face samples a 2x2 basis block. Eight consecutive lanes therefore carry
// the complete CPU-baked affine pose, including arbitrary rotation and non-uniform scale.
#define LAB_RASTER_MAGIC 0xD3A5
#define LAB_RASTER_BASIS 0xD3B5
ivec3 labRasterFetch(ivec2 p){return labRound(texelFetch(LAB_ATLAS,p,0));}
vec3 labRasterCorner(int bits){
    return vec3((bits>>2)&1,(bits>>1)&1,bits&1)*.02+7.99;
}
void labRasterEmpty(){
    labTile=ivec4(0,0,5,LAB_RASTER);
    labData=ivec4(0);labClip=ivec4(0);labArt=ivec2(0);labPages=ivec3(0);labTextureTime=0.;
    labLow=vec4(0);labHigh=vec3(0);labGlass=false;
    labAnchor[0]=vec4(0);labAnchor[1]=vec4(0);labCamera=vec4(0);
    labSend(0,0);
}
bool labRasterBlock(ivec2 block,ivec2 size){
    if(any(lessThan(block,ivec2(0))) || any(greaterThanEqual(block+ivec2(3,5),size)))return false;
    for(int j=0;j<8;j++){
        ivec3 mark=labRasterFetch(block+ivec2(j&3,j>>2));
        if((mark.y|(mark.z<<8))!=((j&2)==0?LAB_RASTER_MAGIC:LAB_RASTER_BASIS))return false;
    }
    return true;
}
bool labCheckRaster(){
    ivec2 atlasSize=textureSize(LAB_ATLAS,0);
    ivec2 at=ivec2(floor(labUv*vec2(atlasSize)));
    if(any(lessThan(at,ivec2(0))) || any(greaterThanEqual(at,atlasSize)))return false;
    ivec3 d=labRasterFetch(at);
    int value=d.x|d.y<<8|d.z<<16;
    int signature=value>>8;
    bool primary=signature==LAB_RASTER_MAGIC,basis=signature==LAB_RASTER_BASIS;
    if(!primary && !basis)return false;
    int lighting=(value>>6)&3,index=-1,qbits=value&7;
    ivec2 cell=ivec2(0);
    if(primary){
        int dx=(value&7)-3,dy=((value>>3)&7)-3;
        if(dx==0 && dy==2){index=0;qbits=3;}
        else if(dx==1 && dy==2){index=1;qbits=7;cell=ivec2(1,0);}
        else if(dx==-1 && dy==3){index=2;qbits=5;cell=ivec2(1);}
        else if(dx==2 && dy==3){index=3;qbits=1;cell=ivec2(0,1);}
    }else if((value&255)>=4 && (value&255)<=7){
        index=7-qbits;
        cell=ivec2(2+(index&1),index>>1);
    }
    // A single RGB collision in an ordinary item is not an identity. Require the
    // entire south/east descriptor rectangle before touching vanilla outputs.
    ivec2 block=at-cell;
    if(index<0 || !labRasterBlock(block,atlasSize)){
        // A damaged role must still suppress the signed proxy if its siblings identify it.
        bool found=false;
        for(int i=0;i<4;i++)
            found=found || labRasterBlock(at-ivec2((basis?2:0)+(i&1),i>>1),atlasSize);
        if(!found)return false;
        index=-1;
    }
    labRasterEmpty();
#ifndef LAB_SHARE
    labFirst[0]=labFirst[1]=vec4(0.);
#endif
    gl_Position=vec4(2.,2.,2.,1.);
#if !defined(GL_KHR_shader_subgroup_basic) || !defined(GL_KHR_shader_subgroup_ballot) || defined(LAB_DISABLE_SUBGROUP)
    return true;
#else
    if(index<0 || gl_SubgroupSize<8u || gl_SubgroupSize>128u)return true;
    float code=float(primary?index+4*lighting:16+qbits);
    vec4 packedPosition=vec4(labPosition,code);
    uint tag=0u;
#ifndef LAB_OUTLINE
    tag=uint(labJoin(ivec3(round(labColor.bgr*255.))));
#endif
    uvec3 identity=uvec3(block,tag),sources[8];
    vec4 positions[8];vec3 corners[8];
    uint ownBase=gl_SubgroupInvocationID&~7u;
    uvec4 lanes=subgroupBallot(true);
    // Literal IDs keep broadcasts valid on SPIR-V versions requiring constants.
    // The ballot condition is uniform, including for sparse or reordered draws.
#define LAB_RASTER_LANE(B,I) {vec4 p=subgroupBroadcast(packedPosition,uint((B)+(I)));uvec3 src=subgroupBroadcast(identity,uint((B)+(I)));if(ownBase==uint(B)){positions[I]=p;sources[I]=src;}}
#define LAB_RASTER_READ(B) if(gl_SubgroupSize>=uint((B)+8) && ((lanes[(B)/32]>>((B)%32))&255u)==255u){LAB_RASTER_LANE(B,0) LAB_RASTER_LANE(B,1) LAB_RASTER_LANE(B,2) LAB_RASTER_LANE(B,3) LAB_RASTER_LANE(B,4) LAB_RASTER_LANE(B,5) LAB_RASTER_LANE(B,6) LAB_RASTER_LANE(B,7)}
    LAB_RASTER_READ(0)
    LAB_RASTER_READ(8)
    LAB_RASTER_READ(16)
    LAB_RASTER_READ(24)
    LAB_RASTER_READ(32)
    LAB_RASTER_READ(40)
    LAB_RASTER_READ(48)
    LAB_RASTER_READ(56)
    LAB_RASTER_READ(64)
    LAB_RASTER_READ(72)
    LAB_RASTER_READ(80)
    LAB_RASTER_READ(88)
    LAB_RASTER_READ(96)
    LAB_RASTER_READ(104)
    LAB_RASTER_READ(112)
    LAB_RASTER_READ(120)
#undef LAB_RASTER_READ
#undef LAB_RASTER_LANE
    if(((lanes[ownBase/32u]>>(ownBase%32u))&255u)!=255u)return true;
    int roles=0,lamp=-1;
    const int south[4]=int[4](3,7,5,1);
    for(int i=0;i<8;i++){
        vec4 p=positions[i];
        if(any(notEqual(sources[i],identity)) || any(isnan(p)) || any(isinf(p))
            || p.w<0. || p.w>23. || p.w!=floor(p.w))return true;
        int c=int(p.w);
        if(c<16){
            if(lamp>=0 && lamp!=(c>>2))return true;
            lamp=c>>2;
            roles|=1<<(c&3);
            corners[i]=labRasterCorner(south[c&3]);
        }else{
            if(c<20)return true;
            roles|=1<<(c-16);
            corners[i]=labRasterCorner(c-16);
        }
    }
    if(roles!=255)return true;
    // Centered least-squares affine fit. Scaling the 0.02-wide carrier to about unit
    // size keeps the 3x3 normal equations well conditioned on 32-bit GPUs.
    vec3 qm=vec3(0.),pm=vec3(0.);
    for(int i=0;i<8;i++){qm+=corners[i];pm+=positions[i].xyz;}
    qm*=.125;pm*=.125;
    mat3 qq=mat3(0.),pq=mat3(0.);
    for(int i=0;i<8;i++){
        vec3 qa=(corners[i]-qm)*50.,pa=positions[i].xyz-pm;
        qq+=outerProduct(qa,qa);pq+=outerProduct(pa,qa);
    }
    if(abs(determinant(qq))<1e-8)return true;
    mat3 affine=pq*inverse(qq);
    float determinantValue=determinant(affine);
    if(isnan(determinantValue) || isinf(determinantValue) || abs(determinantValue)<1e-8)return true;
    float residual=0.,reach=0.;
    for(int i=0;i<8;i++){
        vec3 qa=(corners[i]-qm)*50.,p=positions[i].xyz;
        if(any(isnan(p)) || any(isinf(p)) || any(isnan(qa)) || any(isinf(qa)))return true;
        residual=max(residual,length(p-(pm+affine*qa)));
        reach=max(reach,length(p-pm));
    }
    if(!(residual<=max(1e-4,.02*reach)))return true;
    float mirror=determinant(affine)<0.?-1.:1.;
    // Every lane validates the same four payloads. A malformed corner cannot
    // leave two transformed vertices and one clip-space sentinel in a triangle.
    const ivec2 cells[4]=ivec2[4](ivec2(0,0),ivec2(1,0),ivec2(1,1),ivec2(0,1));
    const int swap[4]=int[4](0,3,2,1);
    int target=mirror<0.?swap[index]:index;
    vec3 authored=vec3(0.),normalRaw=vec3(0.);
    ivec2 art=ivec2(0);
    for(int j=0;j<4;j++){
        ivec2 record=block+ivec2(2*(j&1),2+2*(j>>1));
        ivec3 a=labRasterFetch(record),b=labRasterFetch(record+ivec2(1,0));
        ivec3 c=labRasterFetch(record+ivec2(0,1)),e=labRasterFetch(record+ivec2(1,1));
        vec3 point=vec3(a.x<<8|a.y,a.z<<8|c.x,c.y<<8|c.z)*(1./512.)-64.;
        if(any(lessThan(point,vec3(-16.01))) || any(greaterThan(point,vec3(32.01))))return true;
        ivec2 sampleAt=block+cells[j]+ivec2(b.x|((b.z&7)<<8),b.y|(((b.z>>3)&7)<<8))-1024;
        if(any(lessThan(sampleAt,ivec2(0))) || any(greaterThanEqual(sampleAt,atlasSize)))return true;
        vec3 axis=vec3(e-128)*(1./127.);
        if(dot(axis,axis)<.25)return true;
        if(j==target){authored=point;normalRaw=axis;art=sampleAt;}
    }
    if(basis)return true;
    vec3 posed=pm+affine*((authored-qm)*50.);
    vec3 normal=normalize(transpose(inverse(affine))*normalRaw);
    vec4 clipPosition=labProjection*labModelview*vec4(posed,1.);
    if(any(isnan(clipPosition)) || any(isinf(clipPosition)))return true;
    gl_Position=clipPosition;
#ifndef LAB_OUTLINE
    // Vertex Color is the Ray animation tag, never material colour.
    vec4 lit=vec4(1.);
    if(lighting==0)lit=minecraft_mix_light(Light0_Direction,Light1_Direction,normal,vec4(1.));
    if(lighting>=2)lightMapColor=vec4(1.);
    vec2 uv=(vec2(art)+.5)/vec2(atlasSize);
    LAB_SHARE(lit,vec4(fog_spherical_distance(posed),fog_cylindrical_distance(posed),uv));
#endif
    return true;
#endif
}
