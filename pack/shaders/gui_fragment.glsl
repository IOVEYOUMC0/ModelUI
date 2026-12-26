layout(location=LAB_LOC_WIRE) flat in uvec4 labWire[5];
#define labTurned ((labWire[3].y&2097152u)!=0u)
#define labAlpha (float((labWire[3].y>>22)&255u)*(1./255.))
#define labStyle ivec2((labWire[3].y>>16)&31u,labMore&255)
#define labView (labExtra&255)
#define labCentre (vec3(labWire[3].x&65535u,labWire[3].x>>16,labWire[3].y&65535u)*(1./512.)-64.)
#define labSwing uintBitsToFloat(uvec3(labWire[3].zw,labWire[4].x))
#define labFrame uintBitsToFloat(labWire[4].yzw)
#include <modelui:wire.glsl>
#include <modelui:tile.glsl>
#include <modelui:pose.glsl>
#include <modelui:trace.glsl>
// The camera looks along -eye. It never rolls, so right stays level.
void labLook(out vec3 eye,out vec3 right,out vec3 up){
    vec3 s=labSwing;
    float level=sqrt(max(0.,1.-s.z*s.z));
    eye=vec3(s.x*level,s.z,s.y*level);
    right=vec3(s.y,0.,-s.x);
    up=cross(eye,right);
}
#include <modelui:player.glsl>
vec4 labCard(vec2 pt,vec2 halfSize,vec3 accent,bool portrait){
    vec2 edge=halfSize-abs(pt);
    float d=min(edge.x,edge.y);
    vec3 ink=vec3(.045,.073,.115);
    if((labClip.z>>16)==255)return vec4(d<.65?ink:vec3(.080,.111,.145),1.);
    bool selected=(labStyle.x&16)!=0;
    vec3 gold=vec3(1.,.753,.426);
    vec3 glow=selected?gold:accent;
    vec3 bg=mix(ink,.22*accent+vec3(.052,.072,.094),max(0.,1.-length(pt/halfSize)*.82));
    // Grid cards always cover the inventory slots, including transparent detail views.
    if((labStyle.x&4)!=0)bg=mix(labHead(11).rgb,labHead(12).rgb,.5+labCoord.y);
    if(selected)bg=mix(bg,gold,.15);
    if(d<.67)bg=ink;
    else if(d<1.45 && (portrait||selected))bg=selected?gold:accent*.75;
    else if(d<1.1)bg=mix(ink,glow,.20);
    if((portrait||selected) && d>2. && d<2.7 && max(edge.x,edge.y)<6.)bg=glow;
    if(portrait){
        float r=length(vec2(pt.x,(pt.y+29.)*4.8));
        if(r<18.)bg*=.65;
        if(abs(r-18.)<.8||abs(r-15.)<.55)bg=accent*.85;
    }
    return vec4(bg,1.);
}
vec4 labBackdrop(vec2 pt,float hw,vec3 accent,bool chest){
    vec2 ap=abs(pt);
    vec3 bg=mix(vec3(.032,.060,.101),.245*accent+vec3(.022,.045,.063),max(0.,1.-length(pt)/59.));
    if((labStyle.x&4)!=0)bg=mix(labHead(11).rgb,labHead(12).rgb,.5-pt.y/90.);
    if((labStyle.x&1)!=0){
        float edge=min(hw-ap.x,45.-ap.y);
        if(edge<1.1)bg=vec3(.36,.245,.17);
        if(edge>=1.1 && edge<1.9)bg=vec3(.87,.58,.31);
        vec2 corner=vec2(hw-3.,42.)-ap;
        if(min(corner.x,corner.y)>=0. && min(corner.x,corner.y)<1. && max(corner.x,corner.y)<8.)
            bg=vec3(1.,.78,.45);
        vec2 pixel=floor(pt)+.5;
        if(chest){
            vec2 q=abs(pixel)-vec2(61.,0.);
            float d=abs(q.x)+q.y;
            if(abs(d-7.)<.6 || d<3.1)bg=mix(accent,vec3(.92,.63,.31),step(4.,d));
            if(abs(q.x)<.55 && q.y>10. && q.y<29.)bg=vec3(.29,.41,.4);
            if(abs(q.x)+abs(q.y-32.)<1.6)bg=vec3(.92,.63,.31);
        }
    }
    if((labStyle.x&2)!=0){
        vec2 ground=vec2(pt.x,(pt.y+33.)*4.5);
        float radius=length(ground);
        if(radius<26.) bg*=.68;
        if(abs(radius-26.)<.96||abs(radius-22.)<.7){
            // The mark turns with the model, from the yaw it starts at
            float turn=atan(labSwing.x,labSwing.y)-(labTurned?0.:labHead(14).r*6.283185307);
            bg=accent*(.76+.32*cos(atan(ground.y,ground.x)*3.+turn*3.));
        }
    }
    return vec4(bg,float(labStyle.y)/255.);
}
vec3 labAccent(){return labHead(10).rgb;}
// The model alone. pt is in data units from the centre of the view. rgb is its light, a the share of the backdrop.
// The backdrop is painted afterwards, which keeps its values out of the walk.
vec4 labModel(vec2 pt){
    vec3 eye,right,up;
    labLook(eye,right,up);
    vec3 offset=right*pt.x+up*pt.y,start=labCentre+offset+eye*200.,ray=-eye;
    if(labView>0){
        float distance_=45.*65536./tan(radians(float(labView))*.5)/float(labJoin(labRound(labHead(19))));
        start=labCentre+eye*distance_;
        ray=normalize(offset-eye*distance_);
    }
    // Most pixels of a card miss the model
    vec3 inv=labSafeInv(ray),a=(labLow.xyz-start)*inv,b=(labHigh-start)*inv;
    if(max(.01,labMax(min(a,b)))>labMin(max(a,b)))return vec4(0.,0.,0.,1.);
    bool layered=labGlass;
    vec3 sum=vec3(0.);
    float through=1.,near=.01;
    for(int layer=0;layer<(layered?5:1);layer++){
        LabHit hit;
        hit.t=1000.;
        if(!labTrace(start,ray,near,hit))break;
        vec3 normal;
        bool glow;
        vec4 paint=labSurface(hit,normal,glow);
        vec3 color=paint.rgb;
        int lighting=labLightingMode();
        if(!glow && lighting!=2){
            ivec3 lamp=labRound(labHead(29));
            vec3 strength=vec3(labRound(labHead(30)))*.01;
            vec3 light=up*1.15-right*.62+eye*.78;
            if(lamp!=ivec3(0)){
                vec3 v=vec3(lamp-128);
                light=right*v.x+up*v.y+eye*v.z;
            }
            // Triangles are two-sided.
            if((hit.place>>16)==6 && dot(normal,ray)>0.)normal=-normal;
            float lit=max(0.,dot(normalize(light),normal)),rim=pow(clamp(1.+dot(normal,ray),0.,1.),3.);
            if(lighting==1)color*=vec3(.64,.66,.71)*strength.x;
            else color=color*(vec3(.64,.66,.71)*strength.x+vec3(.55,.53,.49)*lit*strength.y)+labAccent()*.14*rim*strength.z;
        }
        float cover=layered?paint.a:1.;
        sum+=through*cover*min(color,vec3(1.));
        through*=1.-cover;
        near=hit.t+.0015;   // less than the step between stacked faces, see _stack in encode.py
        if(through<.02)break;
    }
    return vec4(sum,through);
}
vec4 labDraw(){
    labReceive();
    bool person=labTile.w==LAB_SKIN || labTile.w==LAB_OUTFIT;
    if(person)return labPlayer();
    bool grid=labTile.w==LAB_GRID,portrait=grid && (labStyle.x&8)!=0,chest=labTile.w==LAB_CHEST;
    vec2 halfSize=grid?(portrait?vec2(27.,36.):vec2(18.)):vec2(chest?81.:45.,45.);
    vec2 pt=labCoord*halfSize*vec2(2.,-2.);
    bool bare=grid?(labClip.z>>16)==255:labTurned && (labStyle.x&1)!=0 && max(abs(pt.x),abs(pt.y))>43.1;
    vec4 model=bare?vec4(0.,0.,0.,1.):labModel((pt-labFrame.xy)/labFrame.z);
    if(model.a<=0.)return vec4(model.rgb,1.);
    vec4 backdrop=vec4(0.);
    if(grid)backdrop=labCard(pt,halfSize,labAccent(),portrait);
    else if(labTile.w!=LAB_BARE)backdrop=labBackdrop(pt,halfSize.x,labAccent(),chest);
    if(bare)return backdrop;
    float alpha=1.-model.a*(1.-backdrop.a);
    return alpha<=0.?vec4(0.):vec4((model.rgb+model.a*backdrop.a*backdrop.rgb)/alpha,alpha);
}
