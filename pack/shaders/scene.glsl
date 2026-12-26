// Vertex stage. Locate a data sprite, pick the clip, window and local time.
// A corner texel repeats the tile size, so any single corner finds the origin.
bool labCorner(ivec2 p,out ivec2 origin,out int bits,out ivec2 corner){
    ivec2 size=textureSize(LAB_ATLAS,0);
    origin=ivec2(0);bits=0;corner=ivec2(0);
    for(int i=0;i<4;i++){
        ivec2 c=ivec2(i&1,i>>1),at=p-c;
        if(any(lessThan(at,ivec2(0))) || any(greaterThanEqual(at,size)))continue;
        ivec3 magic=i==0?ivec3(25,183,157):(i==1?ivec3(240,72,119):(i==2?ivec3(118,41,201):ivec3(62,219,34)));
        if(any(notEqual(labRound(texelFetch(LAB_ATLAS,at,0)),magic)))continue;
        ivec2 other=at+ivec2(1-2*c.x,0);
        if(other.x<0 || other.x>=size.x)continue;
        ivec3 dims=labRound(texelFetch(LAB_ATLAS,other,0));
        if(dims.x<6 || dims.x>10)continue;
        ivec2 span=ivec2(1<<dims.x,dims.y|(dims.z<<8));
        origin=p-c*span;bits=dims.x;corner=c;
        if(span.y<3 || any(lessThan(origin,ivec2(0))) || any(greaterThan(origin+span,size)))continue;
        return labRound(texelFetch(LAB_ATLAS,origin+ivec2(2,0),0)).x==5;
    }
    return false;
}
float labSpeed(int index){
    const float speeds[8]=float[8](1.,.25,.5,.75,1.5,2.,3.,0.);
    return speeds[index&7];
}
// start is a fraction of 24000 ticks. A paused clip shows start as its phase.
void labOpen(ivec2 origin,int bits,int kind,int clip,int mode,float speed,float start){
    labTile=ivec4(origin.x,origin.y+2,bits,kind);
    ivec3 info=labRound(labHead(2)),art=labRound(labHead(3)),table=labRound(labHead(9));
    labData=ivec4(labJoin(labRound(labHead(4))),labJoin(labRound(labHead(5))),
                  labJoin(labRound(labHead(6))),labJoin(labRound(labHead(7))));
    int at=labJoin(labRound(labHead(8)))+8*min(clip,info.z-1);
    int count=table.x|(table.y<<8);
    labArt=ivec2((art.x|(art.y<<8))-2,art.z);
    labGlass=(info.y&2)!=0;
    ivec3 look=labRound(labHead(31)),clockStart=labRound(labHead(47));
    bool textureExtension=(look.y&128)!=0;
    int textureMode=textureExtension?(look.y&127):0;
    float textureSpeed=float(textureExtension?look.z:8)*(1./8.);
    float textureStart=textureExtension?float(clockStart.x|(clockStart.y<<8))*(1./65535.):0.;
    labTextureTime=labTime*textureSpeed;
    for(int i=0;i<3;i++){
        ivec3 book=labRound(labHead(26+i));
        if(book.x==0){labPages[i]=0;continue;}
        float fps=textureExtension?float(labHeadInt(48+i))*.001:float(book.z)*.25;
        float frame=labTime*1200.*fps*textureSpeed+textureStart*float(book.x);
        int page;
        if(textureMode==0)page=int(mod(max(0.,frame),float(book.x)));
        else if(frame<0.)page=0;
        else if(frame>=float(book.x))page=textureMode==1?0:book.x-1;
        else page=int(frame);
        labPages[i]=page;
    }
    float rate=float(labInt(at))/256.;
    ivec3 plan=labBytes(at+1);
    int windows=max(1,plan.x|(plan.y<<8));
    if(mode==0)mode=plan.z+1;
    // The client clock runs up to a few ticks behind the server, so a clip may be asked for just before it starts.
    float age=fract(labTime-start);
    if(mode!=1 && age>.999)age=0.;
    float x=age*rate*speed;
    float phase=speed==0.?start:(mode==1?fract(x):(x<1.?x:(mode==2?0.:1.)));
    if(rate==0.)phase=0.;
    float place=phase*float(windows);
    int window=min(windows-1,int(place));
    int directory=labInt(at+2)+window*(2+2*count);
    ivec3 root=labBytes(directory+1);
    labClip=ivec4(directory+2,labInt(directory),labJoin(root),table.z);
    labLow=vec4(labVec(at+4),place-float(window));
    labHigh=labVec(at+6);
}
