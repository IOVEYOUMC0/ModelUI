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
bool labCheckRaster(){
    ivec2 atlasSize=textureSize(LAB_ATLAS,0);
    ivec2 at=ivec2(floor(labUv*vec2(atlasSize)));
    if(any(lessThan(at,ivec2(0))) || any(greaterThanEqual(at,atlasSize)))return false;
    ivec3 d=labRasterFetch(at);
    int value=d.x|d.y<<8|d.z<<16;
    int signature=value>>8;
    bool primary=signature==LAB_RASTER_MAGIC,basis=signature==LAB_RASTER_BASIS;
    if(!primary && !basis)return false;
#if !defined(GL_KHR_shader_subgroup_basic) || !defined(GL_KHR_shader_subgroup_ballot)
    // The feature is optional. A signed carrier must never fall through to the tiny proxy
    // and render garbage when subgroup operations are unavailable.
    gl_Position=vec4(2.,2.,2.,1.);
    return true;
#else
    int lighting=-1,index=-1,qbits=0;
    bool descriptorOk=true;
    if(primary){
        lighting=(value>>6)&3;
        int dx=(value&7)-3,dy=((value>>3)&7)-3;
        if(dx==0 && dy==2){index=0;qbits=3;}
        else if(dx==1 && dy==2){index=1;qbits=7;}
        else if(dx==-1 && dy==3){index=2;qbits=5;}
        else if(dx==2 && dy==3){index=3;qbits=1;}
        else descriptorOk=false;
    }else{
        qbits=value&7;
        if(qbits<0 || qbits>7)descriptorOk=false;
    }
    if(gl_SubgroupSize<8u){gl_Position=vec4(2.,2.,2.,1.);return true;}
    float code=descriptorOk?float(primary?index+4*lighting:16+qbits):-1.;
    vec3 q=labRasterCorner(qbits);
    vec4 packedPosition=vec4(labPosition,code);
    vec4 positions[8];vec3 corners[8];
    uint ownBase=gl_SubgroupInvocationID&~7u;
#define LAB_RASTER_READ(B) if(gl_SubgroupSize>=uint((B)+8)){vec4 p0=subgroupBroadcast(packedPosition,uint((B)+0)),p1=subgroupBroadcast(packedPosition,uint((B)+1)),p2=subgroupBroadcast(packedPosition,uint((B)+2)),p3=subgroupBroadcast(packedPosition,uint((B)+3)),p4=subgroupBroadcast(packedPosition,uint((B)+4)),p5=subgroupBroadcast(packedPosition,uint((B)+5)),p6=subgroupBroadcast(packedPosition,uint((B)+6)),p7=subgroupBroadcast(packedPosition,uint((B)+7));vec3 q0=subgroupBroadcast(q,uint((B)+0)),q1=subgroupBroadcast(q,uint((B)+1)),q2=subgroupBroadcast(q,uint((B)+2)),q3=subgroupBroadcast(q,uint((B)+3)),q4=subgroupBroadcast(q,uint((B)+4)),q5=subgroupBroadcast(q,uint((B)+5)),q6=subgroupBroadcast(q,uint((B)+6)),q7=subgroupBroadcast(q,uint((B)+7));if(ownBase==uint(B)){positions[0]=p0;positions[1]=p1;positions[2]=p2;positions[3]=p3;positions[4]=p4;positions[5]=p5;positions[6]=p6;positions[7]=p7;corners[0]=q0;corners[1]=q1;corners[2]=q2;corners[3]=q3;corners[4]=q4;corners[5]=q5;corners[6]=q6;corners[7]=q7;}}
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
    int primaryCount=0,basisCount=0,lamp=-1;
    for(int i=0;i<8;i++){
        int c=int(positions[i].w+.5);
        if(c>=0 && c<16){
            primaryCount++;
            int here=c>>2;
            if(lamp<0)lamp=here;
            else if(lamp!=here){gl_Position=vec4(2.,2.,2.,1.);return true;}
        }else if(c>=16 && c<=23)basisCount++;
        else{gl_Position=vec4(2.,2.,2.,1.);return true;}
    }
    if(primaryCount!=4 || basisCount!=4){gl_Position=vec4(2.,2.,2.,1.);return true;}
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
    if(abs(determinant(qq))<1e-8){gl_Position=vec4(2.,2.,2.,1.);return true;}
    mat3 affine=pq*inverse(qq);
    if(abs(determinant(affine))<1e-8){gl_Position=vec4(2.,2.,2.,1.);return true;}
    float residual=0.,reach=0.;
    for(int i=0;i<8;i++){
        vec3 qa=(corners[i]-qm)*50.,p=positions[i].xyz;
        if(any(isnan(p)) || any(isinf(p)) || any(isnan(qa)) || any(isinf(qa))){gl_Position=vec4(2.,2.,2.,1.);return true;}
        residual=max(residual,length(p-(pm+affine*qa)));
        reach=max(reach,length(p-pm));
    }
    if(!(residual<=max(1e-4,.02*reach))){gl_Position=vec4(2.,2.,2.,1.);return true;}
    float mirror=determinant(affine)<0.?-1.:1.;
    labRasterEmpty();
    if(basis){gl_Position=vec4(2.,2.,2.,1.);return true;}

    // When the CPU pose mirrors the model, swap the two opposite output corners so
    // primitive winding keeps the authored outside visible.
    ivec2 cells[4]=ivec2[4](ivec2(0,0),ivec2(1,0),ivec2(1,1),ivec2(0,1));
    ivec2 records[4]=ivec2[4](ivec2(0,2),ivec2(2,2),ivec2(0,4),ivec2(2,4));
    int swap[4]=int[4](0,3,2,1);
    int target=mirror<0.?swap[index]:index;
    ivec2 targetDescriptor=at+cells[target]-cells[index];
    ivec2 record=targetDescriptor+records[target]-cells[target];
    if(any(lessThan(record,ivec2(0))) || any(greaterThanEqual(record+1,atlasSize))){gl_Position=vec4(2.,2.,2.,1.);return true;}
    ivec3 a=labRasterFetch(record),b=labRasterFetch(record+ivec2(1,0));
    ivec3 c=labRasterFetch(record+ivec2(0,1)),e=labRasterFetch(record+ivec2(1,1));
    int wx=a.x<<8|a.y,wy=a.z<<8|c.x,wz=c.y<<8|c.z;
    vec3 authored=vec3(float(wx-32768),float(wy-32768),float(wz-32768))*(1./512.);
    if(any(lessThan(authored,vec3(-16.01))) || any(greaterThan(authored,vec3(32.01)))){gl_Position=vec4(2.,2.,2.,1.);return true;}
    int u=b.x|((b.z&7)<<8),v=b.y|(((b.z>>3)&7)<<8);
    ivec2 art=targetDescriptor+ivec2(u,v)-1024;
    if(any(lessThan(art,ivec2(0))) || any(greaterThanEqual(art,atlasSize))){gl_Position=vec4(2.,2.,2.,1.);return true;}
    vec3 normalRaw=vec3(e-128)*(1./127.);
    if(dot(normalRaw,normalRaw)<.25){gl_Position=vec4(2.,2.,2.,1.);return true;}

    vec3 posed=pm+affine*((authored-qm)*50.);
    vec3 normal=normalize(transpose(inverse(affine))*normalRaw);
    gl_Position=labProjection*labModelview*vec4(posed,1.);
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
