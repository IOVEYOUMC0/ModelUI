// Carrier for GUI text. Speaks the bindings of entry_text_vertex.glsl, never names of the game.
// 0-2 as in wire.glsl with extra = field of view 8, dial slot+1 4 and more = opacity 8, dial 6
// 3  centre x 16, y 16 | centre z 16, style 5, turned by hand 1, text alpha 8 | sine and cosine of the yaw
// 4  sine of the pitch | offset x, y | GUI pixels per data unit, or the zoom of a player
layout(location=LAB_LOC_WIRE) flat out uvec4 labWire[5];
#define LAB_SEND
#include <modelui:wire.glsl>
#include <modelui:tile.glsl>
vec4 labSwing;                  // sine and cosine of the yaw, sine of the pitch, field of view
vec3 labFrame,labCentre;
int labFree;                    // the 22 bits of an instance tag, -1 without one
ivec2 labStyle,labDial;
float labLens;
#include <modelui:scene.glsl>

// A vanilla confirmation dialog scrolls rows in GUI pixels. Four 18px intervals separate
// anchors. Exactly one anchor spans the fixed index mark. Models, skins and clothes all
// arrive as 8px glyphs whose top is one pixel above the line.
bool labCameraTag(ivec3 tag){
    return tag.r>=41 && tag.r<=43 && (tag.g&192)==128 && (tag.g&31)<24 && (tag.b&96)!=96
        && (tag.r==41 || (tag.b&31)<=16);
}
// Default 26.3 GUI text advance: six per digit, minus and E, two per dot. Two copies of the
// slider value in a centered label give one advance of displacement. Keep this table paired
// with PreviewSlider and PreviewTest. The uniform font adds 4px, moving the left by 2.
int labSliderStep(int w){
    const int widths[9]=int[9](32,24,26,18,56,68,50,12,20);
    const int uniformWidths[9]=int[9](22,15,19,13,39,46,36,10,16);
    for(int i=0;i<9;i++)if(w==widths[i] || w==uniformWidths[i])return i-4;
    return 0;
}
bool labCameraAnchor(ivec3 tag,ivec2 corner,bool player,out float yaw){
    float top=labPosition.y-float(corner.y)*8.+1.;
    float mid=1./abs(labProjection[0][0]);
    if(tag.r!=41){
        bool slider=tag.r==43;
        float height=2./abs(labProjection[1][1]);
        int angle=tag.g&31;
        if(slider){
            float left=labPosition.x-float(corner.x)*8.;
            // The client rounds the width up for the layout, but not for the projection
            int offset=labSliderStep(int(round(floor(ceil(2.*mid-.01)*.5+.01)-left)));
            labDial=ivec2(offset+4,tag.g&63);
            angle+=offset*((tag.g&32)!=0?1:3);
        }
        yaw=fract(float(angle)/24.);
        labLens=.6+.1*float(tag.b&31);
        labCoord=vec2(corner)-.5;
        vec2 span=vec2(player?106.:100.,100.)*(slider?1.:1.44);
        if(slider){
            // The same interpolant drives the model and the tick strip. Only
            // the skin pass needs to draw the strip behind a wardrobe layer.
            labCoord.x*=260./span.x;
            if(corner.y!=0)labCoord.y=.76;
        }
        float y=slider?top-84.:min(height*.5,height-148.);
        gl_Position=labProjection*labModelview*vec4(vec2(mid,y)+labCoord*span,labPosition.z,1.);
        return true;
    }
    // 33px header + 4px text padding + 1 blank line + 4 two-line rows.
    float delta=(118.-top)/18.;
    if(delta < -2. || delta >= 2.){
        gl_Position=vec4(2.,2.,0.,1.);
        return false;
    }
    bool turn=(tag.g&32)!=0;
    yaw=fract((float(tag.g&31)+(turn?delta:0.))/24.);
    float p=mod(float(tag.b&31)+(turn?0.:delta),32.);
    labLens=.6+.1*(16.-abs(p-16.));
    vec2 span=vec2(player?164.:154.,154.);
    labCoord=vec2(corner)-.5;
    if(corner.x==0)labCoord.x-=18./span.x;
    vec2 xy=vec2(mid+18.,122.)+labCoord*span;
    gl_Position=labProjection*labModelview*vec4(xy,labPosition.z,1.);
    return true;
}

// Instance tag, red 64 to 127: a bare model whose clip, turn and size the server chooses.
// clip 4 | yaw 6 in 64ths of a turn | pitch 4, 0 the model's own, else (n-8) times 10 degrees |
// zoom 4, 2^((n-8)/4) | speed 3 as in the world tag | spin 1. See docs/protocol.md.
bool labInstanceTag(ivec3 tag){return (tag.r&192)==64;}
// The model spins continuously. Card flags: 1 border, 2 pedestal, 4 own background,
// 8 portrait, 16 selected.
void labCamera(int kind,ivec3 tag,float manualYaw){
    const float tau=6.283185307;
    float sec=labTime*1200.;
    ivec3 style=labRound(labHead(13)),view=labRound(labHead(14));
    float yaw=(view.y==0?0.:tau*sec*10./float(view.y))+tau*float(view.x)/255.;
    if(labLens>0.)yaw=tau*manualYaw;
    float pitch=radians(float(style.z-90));
    if(labFree>=0){
        int tilt=(labFree>>10)&15;
        yaw=tau*float((labFree>>4)&63)/64.+(labFree>>21==0?0.:tau*sec*(view.y==0?.125:10./float(view.y)));
        if(tilt!=0)pitch=radians(float(tilt-8)*10.);
    }
    labSwing=vec4(sin(yaw),cos(yaw),sin(pitch),view.z);
    labStyle=kind==LAB_BARE?ivec2(0):style.xy;
    labCentre=labFixed(labRound(labHead(17)),labRound(labHead(18)));
    if(kind==LAB_GRID || kind==LAB_PEEK){
        bool portrait=kind==LAB_GRID && (tag.g&1)!=0;
        labStyle.x=(labStyle.x&7)|(portrait?8:0)|(kind==LAB_GRID && (tag.g&2)!=0?16:0);
        vec2 half_=max(vec2(1.),vec2(labRound(labHead(20)).xy)*.25);
        vec2 zoom=(portrait?vec2(24.,31.):vec2(15.))/half_;
        labFrame=vec3(0.,portrait?1.:0.,min(zoom.x,zoom.y));
        labTile.w=LAB_GRID;
        if(kind==LAB_GRID && (tag.g&8)!=0)labClip=ivec4(0,0,255<<16,0);
    }else{
        ivec3 framing=labRound(labHead(kind==LAB_CHEST?15:16));
        labFrame=vec3(framing.y-128,130-framing.z,float(framing.x)*.01);
        if(labLens>0.)labFrame.z*=labLens;
    }
    labFrame.z*=float(labJoin(labRound(labHead(19))))/65536.;
    if(labFree>=0)labFrame.z*=exp2(float((labFree>>14)&15)*.25-2.);
}
// Adventure head and wardrobe glyphs share the same 8px anchor. The RGB tag is
// set only on these two components, never on a whole message or player's name.
void labPlayerVertex(ivec2 corner, ivec3 tag, bool outfit){
    int flags=tag.b;
    float manualYaw=0.;
    if(labCameraTag(tag)){
        // Restrict the extra color range to the right-hand glyph of the ruler.
        float x=labPosition.x-float(corner.x)*8.-1./abs(labProjection[0][0]);
        if(tag.r==41 && abs(x-104.)>12.)return;
        if(tag.r==43 && (x < -90. || x > 1.))return;
        if(tag.r==42 && abs(labPosition.y-float(corner.y)*8.+69.-2./abs(labProjection[1][1]))>8.)return;
        if(!labCameraAnchor(tag,corner,true,manualYaw))return;
        flags=((tag.b>>5)&3)|((tag.b&128)>>2);
    }else if(tag.r!=41 || tag.g!=212 || tag.b<128)return;
    float sec = labTime * 1200.;
    bool chest = (flags & 64) != 0;
    int view = (flags >> 2) & 7;
    float yaw = view==0 ? .38 : (view==1 ? 0. : (view==2 ? 1.57079633 :
                (view==3 ? 3.14159265 : sec*.62831853)));
    if(labLens>0.)yaw=manualYaw*6.283185307;
    float pitch = .12;
    labSwing = vec4(sin(yaw), cos(yaw), sin(pitch), 0.);
    labStyle = ivec2(flags & 3, ((flags >> 5) & 1) | (chest ? 2 : 0));
    labFrame = vec3(sin(sec*2.0943951), sin(sec*6.2831853), labLens);
    // Outfit tiles are plain 256px font textures without the two header rows.
    labTile = ivec4(0,0,8,LAB_SKIN);
    if(outfit){
        ivec3 data = labBytes(2), clockData = labBytes(3);
        float duration = max(.01, float(clockData.y+256*clockData.z)*.01);
        int frame = min(clockData.x-1, int(fract(sec/duration)*float(clockData.x)));
        int first = 16+18*data.y, stride = 28+7*data.y;
        if(data.x!=1 || data.y<1 || data.y>96 || clockData.x<1 || clockData.x>120 ||
           first+stride*clockData.x>=256*data.z){
            labTile = ivec4(0);
            return;
        }
        labTile.w = LAB_OUTFIT;
        labData = ivec4(first+stride*frame, data.z, data.y, 0);
    }
    if(labLens>0.)return;
    labCoord = vec2(corner)-.5;
    vec2 span = chest ? vec2(162.,90.) : vec2(124.,116.);
    vec2 offset = labCoord*(span-8.) + vec2(0.,chest ? 53. : 55.);
    gl_Position = labProjection*labModelview*vec4(labPosition+vec3(offset,0.),1.);
}
void labModelVertex(ivec2 origin,int bits,ivec2 corner){
    ivec3 tag=ivec3(round(labColor.rgb*255.));
    int kind=tag.r>=LAB_CHEST && tag.r<=LAB_BARE?tag.r:LAB_DIALOG;
    int clip=kind==LAB_GRID || labCameraTag(tag)?0:tag.g&15;
    if(kind!=tag.r && !labCameraTag(tag))clip=0;
    float speed=1.;
    if(labInstanceTag(tag)){
        labFree=labJoin(tag.bgr)&4194303;
        kind=LAB_BARE;
        clip=labFree&15;
        speed=labSpeed(labFree>>18);
    }
    float manualYaw=0.;
    labCoord=vec2(corner)-.5;
    if(labCameraTag(tag)){
        if(!labCameraAnchor(tag,corner,false,manualYaw))return;
    }else{
        // Top left offset and size relative to the 8px carrier
        vec4 area=vec4(0.,1.,90.,90.);
        if(kind==LAB_CHEST)area=vec4(-36.,12.,162.,90.);
        if(kind==LAB_GRID)area=(tag.g&1)!=0?vec4(0.,12.,54.,72.):vec4(0.,(tag.g&4)!=0?48.:12.,36.,36.);
        if(kind==LAB_PEEK)area=vec4(0.,19.,54.,54.);
        vec2 place=labPosition.xy-vec2(corner)*8.+area.xy+vec2(corner)*area.zw;
        gl_Position=labProjection*labModelview*vec4(place,labPosition.z,1.);
    }
    labOpen(origin,bits,kind,clip,1,speed,0.);   // without a start time one-shot clips have to loop
    labCamera(kind,tag,manualYaw);
}
void labFindTile(){
    labClip=ivec4(0,0,0,5);
    labData=ivec4(0);
    labArt=ivec2(0);
    labPages=ivec3(0);
    labLow=labSwing=vec4(0.);
    labHigh=labFrame=labCentre=vec3(0.);
    labStyle=ivec2(0);
    labDial=ivec2(-1,0);
    labLens=0.;
    labFree=-1;
    labGlass=false;
    ivec2 size = textureSize(LAB_ATLAS, 0);
    if(all(equal(size,ivec2(64)))){
        ivec3 tag = ivec3(round(labColor.rgb*255.));
        if(tag.r<41 || tag.r>43)return;
        // Only the exact face UVs of a player object. The vanilla hat stays untouched.
        vec2 face = labUv*8.-1.;
        ivec2 corner = ivec2(round(face));
        if(any(notEqual(vec2(corner),face)) || any(lessThan(corner,ivec2(0))) ||
           any(greaterThan(corner,ivec2(1)))) return;
        labPlayerVertex(corner,tag,false);
        return;
    }
    // A sprite or a full font tile touches texel boundaries. No reads on ordinary glyphs.
    vec2 edge = labUv*vec2(size);
    ivec2 at = ivec2(round(edge));
    if(any(greaterThan(abs(edge-vec2(at)),vec2(.02))))return;
    if(all(equal(size,ivec2(256)))){
        if((at.x==0 || at.x==256) && (at.y==0 || at.y==256)){
            labTile=ivec4(0,0,8,0);
            bool outfit=all(equal(labBytes(0),ivec3(93,206,154))) && all(equal(labBytes(1),ivec3(211,38,123)));
            labTile=ivec4(0);
            if(outfit)labPlayerVertex(at/256,ivec3(round(labColor.rgb*255.)),true);
        }
        return;
    }
    ivec2 origin,corner;
    int bits;
    if(labCorner(at,origin,bits,corner))labModelVertex(origin,bits,corner);
}
void labCheckTile(){
    labTile=ivec4(0);
    labFindTile();
    for(int i=0;i<5;i++)labWire[i]=uvec4(0u);
    if(labTile.w==0)return;
    labSend(int(labSwing.w)|(labDial.x+1)<<8,labStyle.y|labDial.y<<8);
    uvec3 centre=labHalves(labCentre);
    labWire[3]=uvec4(centre.x|centre.y<<16,centre.z|uint(labStyle.x)<<16|(labLens>0.?1u<<21:0u)|uint(labColor.a*255.+.5)<<22,floatBitsToUint(labSwing.xy));
    labWire[4]=uvec4(floatBitsToUint(labSwing.z),floatBitsToUint(labFrame));
}
