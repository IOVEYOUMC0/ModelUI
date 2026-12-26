package lab.modelui.compiler;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static lab.modelui.compiler.Data.*;
import static lab.modelui.compiler.Tape.*;

/** Player-clothing atlas. The GLSL consumer is player.glsl and uses 256² RGBA tiles. */
public final class Wardrobe {
    public static final List<String> BONES = List.of("head","body","right_arm","left_arm",
            "right_leg","left_leg","root");
    static final int SIZE=256, HEADER=16, FACE_STRIDE=18, POSE_STRIDE=7, BOUNDS=4*BONES.size(), MAX_FRAMES=120;
    public record Result(BufferedImage image,Map<String,Object> report) {}

    private Wardrobe() {}

    public static Result compile(Path project,String modelFile,Map<String,Object> manifest,Budget budget) throws IOException {
        var supported=Set.of("version","id","name","model","bind","attach","offset","scale","front",
                "animation","animation_file","duration","fps","geometry","texture");
        require(supported.containsAll(manifest.keySet()),
                "unknown wardrobe option " + manifest.keySet().stream().filter(k -> !supported.contains(k)).toList());
        require(integer(manifest.get("version"))==1,"wardrobe format version must be 1");
        var options=new LinkedHashMap<String,Object>();
        options.put("animation","static");
        for(String key:List.of("animation","animation_file","duration","geometry","texture"))
            if(manifest.containsKey(key)) options.put(key,manifest.get(key));
        var inputs=new Inputs(project,budget);
        budget.check(2L<<20);
        var scene=new ModelReader(inputs,inputs.local(project,modelFile),options).load();
        require(scene.triangles.isEmpty(),"Wardrobe cannot represent triangles");
        require(scene.textures.stream().allMatch(t->t.frames()==1),"Wardrobe cannot preserve flipbooks");
        var clips=Animation.select(scene,options);
        var motion=clips.getFirst();
        require(scene.boxes.size()>=1 && scene.boxes.size()<=96,"wardrobe supports 1..96 cubes");
        int[] binding=bindings(scene,manifest);
        var atlas=atlas(scene);
        int textureHeight=atlas.height();
        int tex0=SIZE-textureHeight;
        int n=scene.boxes.size();
        int start=HEADER+n*FACE_STRIDE, stride=BOUNDS+n*POSE_STRIDE;
        int capacity=tex0*SIZE;
        double fps=get(manifest,"fps",20), scale=get(manifest,"scale",1);
        double[] offset=xyz(manifest,"offset");
        require(fps>=1 && fps<=60 && scale>0 && scale<=64,"wardrobe fps or scale out of range");
        require(Set.of("south","north").contains(str(manifest,"front","south")),"Invalid wardrobe front");
        boolean north="north".equals(str(manifest,"front","south"));
        int desired=motion.length==0?1:Math.max(2,round(motion.length*fps));
        int frames=Math.min(MAX_FRAMES,Math.min(desired,(capacity-start-1)/stride));
        require(frames >= (motion.length==0?1:2),"wardrobe animation exceeds tile capacity");
        require(frames==desired,"Requested wardrobe frame count "+desired+" exceeds tile capacity "+frames);
        var image=new BufferedImage(SIZE,SIZE,BufferedImage.TYPE_INT_ARGB);
        atlas.draw(image,tex0);
        write(image,0,rgb(93,206,154)); write(image,1,rgb(211,38,123));
        int ticks=Math.max(round(100*motion.length),frames>1?1:0);
        write(image,2,rgb(1,n,tex0));
        require(ticks<65536,"Wardrobe animation exceeds clock range");
        write(image,3,rgb(frames,ticks&255,ticks>>8));
        int[] counts=new int[BONES.size()], offsets=new int[BONES.size()];
        for(int b=0;b<BONES.size();b++) {
            offsets[b]=scene.boxes.size();
            // Filled below after stable ordering.
        }
        Integer[] order=new Integer[n];
        for(int i=0;i<n;i++) order[i]=i;
        Arrays.sort(order,Comparator.comparingInt(i->binding[i]));
        int[] target=new int[n];
        for(int j=0;j<n;j++) target[j]=binding[order[j]];
        Arrays.fill(counts,0);
        for(int part:target) counts[part]++;
        int first=0;
        for(int b=0;b<BONES.size();b++) {
            offsets[b]=first; write(image,6+b,rgb(first,counts[b],0)); first+=counts[b];
        }
        for(int j=0;j<n;j++) for(int side=0;side<6;side++) {
            int original=order[j], at=HEADER+FACE_STRIDE*j+3*side;
            var face=scene.boxes.get(original).faces()[side];
            if(face==null) { write(image,at+2,0); continue; }
            var mapped=atlas.face(face);
            uv(image,at,mapped[0],mapped[1]); uv(image,at+1,mapped[2],mapped[3]);
            write(image,at+2,rgb(face.turn(),1+(scene.boxes.get(original).glow()?1:0),0));
        }
        var pose=new Animation.Pose(scene);
        boolean visible=false;
        for(int frame=0;frame<frames;frame++) {
            budget.check();
            motion.pose(scene,motion.length*((double)frame/frames),pose);
            int base=start+frame*stride;
            var bounds=new double[BONES.size()][6];
            for(var b:bounds) {
                Arrays.fill(b,0,3,Double.POSITIVE_INFINITY);
                Arrays.fill(b,3,6,Double.NEGATIVE_INFINITY);
            }
            for(int j=0;j<n;j++) {
                int original=order[j];
                var g=new Geometry(scene.boxes.get(original),pose.matrix,12*scene.boxes.get(original).bone());
                double[] c=new double[3],h=new double[3],a=new double[12];
                boolean shown=pose.shown[scene.boxes.get(original).bone()];
                for(int col=0;col<3;col++) {
                    double length=Math.hypot(g.axes[col],Math.hypot(g.axes[4+col],g.axes[8+col]));
                    for(int row=0;row<3;row++) a[row*4+col]=shown && length>1e-12?g.axes[row*4+col]/length:row==col?1:0;
                    h[col]=shown?g.half[col]*length:0;
                }
                for(int row=0;row<3;row++) c[row]=shown?g.centre[row]:0;
                if(shown) require(Math.abs(TrackEncoder.det(a,0)-1)<1e-8,
                    "Wardrobe pose contains shear or reflection at frame "+frame+", cube "+original);
                if(north) {
                    c[0]=-c[0]; c[2]=-c[2];
                    for(int k=0;k<3;k++) { a[k]=-a[k]; a[k+8]=-a[k+8]; }
                }
                for(int k=0;k<3;k++) {
                    c[k]=c[k]*scale+offset[k];
                    h[k]=h[k]>0?Math.max(.003,h[k]*scale):0;
                    require(Math.abs(c[k])+h[k]<63.99,"wardrobe coordinate outside -64..64");
                }
                int at=base+BOUNDS+j*POSE_STRIDE;
                vector(image,at,c,0,512); vector(image,at+2,h,0,512);
                wardrobeQuaternion(image,at+4,a);
                int part=target[j];
                if(h[0]>0||h[1]>0||h[2]>0) {
                    visible=true;
                    var box=bounds[part];
                    for(int k=0;k<3;k++) {
                        double reach=Math.abs(a[4*k])*h[0]+Math.abs(a[4*k+1])*h[1]+Math.abs(a[4*k+2])*h[2];
                        box[k]=Math.min(box[k],c[k]-reach-.015); box[k+3]=Math.max(box[k+3],c[k]+reach+.015);
                    }
                }
            }
            for(int bone=0;bone<BONES.size();bone++) {
                var box=bounds[bone]; if(!Double.isFinite(box[0])) continue;
                require(box[0]>=-63.98 && box[3]<=63.98 && box[1]>=-63.98 && box[4]<=63.98
                        && box[2]>=-63.98 && box[5]<=63.98,
                        "wardrobe bounds exceed tile range: frame="+frame+" bone="+BONES.get(bone)
                                +" bounds="+java.util.Arrays.toString(box));
                vector(image,base+4*bone,new double[]{box[0],box[1],box[2]},0,512);
                vector(image,base+4*bone+2,new double[]{box[3],box[4],box[5]},0,512);
            }
        }
        require(visible,"every wardrobe frame is invisible");
        write(image,capacity-1,rgb(93,206,154));
        var metadata=map("cubes",n,"frames",frames,"animation",motion.name,
                "data_texels",start+stride*frames,"available_texels",capacity,"warnings",scene.warnings);
        var bindings=map();
        for(int b=0;b<BONES.size();b++) if(counts[b]>0) bindings.put(BONES.get(b),counts[b]);
        metadata.put("bindings",bindings);
        return new Result(image,metadata);
    }

    private static int[] bindings(Scene scene,Map<String,Object> manifest) {
        Object fallback=manifest.get("attach");
        String defaultName=fallback==null?null:fallback.toString();
        if(defaultName!=null) require(BONES.contains(defaultName),"unknown wardrobe anchor "+defaultName);
        var targets=new HashMap<Integer,String>();
        for(var row:sub(manifest,"bind").entrySet()) {
            int bone=scene.bone(row.getKey());
            String name=row.getValue().toString();
            require(BONES.contains(name),"unknown wardrobe anchor "+name);
            targets.put(bone,name);
        }
        var inherited=new String[scene.bones.size()];
        var out=new int[scene.boxes.size()];
        for(int i=0;i<scene.bones.size();i++) {
            var bone=scene.bones.get(i);
            inherited[i]=targets.getOrDefault(i,bone.parent()<0?defaultName:inherited[bone.parent()]);
        }
        for(int i=0;i<scene.boxes.size();i++) {
            String name=inherited[scene.boxes.get(i).bone()];
            require(name!=null,"visible cube is not bound to a wardrobe anchor");
            out[i]=BONES.indexOf(name);
        }
        return out;
    }

    private static final class Atlas {
        final int[] x,y;
        final BufferedImage image;
        Atlas(Scene scene) {
            int n=scene.textures.size();
            require(n>=1 && n<=16,"wardrobe needs 1..16 textures");
            x=new int[n]; y=new int[n];
            image=new BufferedImage(SIZE,128,BufferedImage.TYPE_INT_ARGB);
            for(int limit:new int[]{128,96,64,48,32}) {
                int cursorX=0,cursorY=0,rowHeight=0; boolean fits=true;
                for(int i=0;i<n;i++) {
                    var source=scene.textures.get(i).pixels();
                    int frameHeight=source.getHeight()/scene.textures.get(i).frames();
                    double ratio=Math.min(1,limit/(double)Math.max(source.getWidth(),frameHeight));
                    int w=Math.max(1,round(source.getWidth()*ratio)),h=Math.max(1,round(frameHeight*ratio));
                    if(cursorX+w>SIZE) { cursorX=0; cursorY+=rowHeight; rowHeight=0; }
                    if(cursorY+h>128) { fits=false; break; }
                    x[i]=cursorX; y[i]=cursorY; cursorX+=w; rowHeight=Math.max(rowHeight,h);
                }
                if(fits) {
                    for(int i=0;i<n;i++) {
                        var source=scene.textures.get(i).pixels();
                        int frameHeight=source.getHeight()/scene.textures.get(i).frames();
                        int w=Math.max(1,round(source.getWidth()*ratio(limit,source.getWidth(),frameHeight)));
                        int h=Math.max(1,round(frameHeight*ratio(limit,source.getWidth(),frameHeight)));
                        if(w!=source.getWidth() || h!=frameHeight)
                            scene.warnings.add("Wardrobe texture "+i+" resized to "+w+"x"+h);
                        for(int v=0;v<h;v++) for(int u=0;u<w;u++)
                            image.setRGB(x[i]+u,y[i]+v,source.getRGB(u*source.getWidth()/w,v*frameHeight/h));
                    }
                    finalHeight=cursorY+rowHeight;
                    this.limit=limit;
                    return;
                }
            }
            throw new IllegalArgumentException("wardrobe atlas exceeds 256x128");
        }
        int finalHeight;
        int height() { return finalHeight; }
        static double ratio(int limit,int w,int h) { return Math.min(1,limit/(double)Math.max(w,h)); }
        void draw(BufferedImage target,int atY) {
            for(int yy=0;yy<finalHeight;yy++) for(int xx=0;xx<SIZE;xx++)
                target.setRGB(xx,atY+yy,image.getRGB(xx,yy));
        }
        double[] face(Scene.Face face) {
            var texture=sceneTexture.textures.get(face.image());
            var source=texture.pixels();
            int sourceHeight=source.getHeight()/texture.frames();
            double r=ratio(limit,source.getWidth(),sourceHeight);
            int w=Math.max(1,round(source.getWidth()*r)),h=Math.max(1,round(sourceHeight*r));
            // Source texture metadata is in original pixels; UV is already multiplied by its scale.
            return new double[]{x[face.image()]+face.uv()[0]*w/source.getWidth(),
                    y[face.image()]+face.uv()[1]*h/sourceHeight,
                    x[face.image()]+face.uv()[2]*w/source.getWidth(),
                    y[face.image()]+face.uv()[3]*h/sourceHeight};
        }
        Scene sceneTexture; int limit;
    }

    private static Atlas atlas(Scene scene) {
        var out=new Atlas(scene);
        out.sceneTexture=scene;
        return out;
    }

    private static void write(BufferedImage image,int at,int word) {
        image.setRGB(at%SIZE,at/SIZE,0xff000000|(word&255)<<16|(word&65280)|(word>>>16&255));
    }
    private static void vector(BufferedImage image,int at,double[] value,double ignored,double scale) {
        int x=word(value[0],scale),y=word(value[1],scale),z=word(value[2],scale);
        write(image,at,rgb(x>>8,y>>8,z>>8));
        write(image,at+1,rgb(x&255,y&255,z&255));
    }
    private static void uv(BufferedImage image,int at,double u,double v) {
        int U=round(u*8),V=round(v*8);
        require(U>=0 && V>=0 && U<=4095 && V<=4095,"wardrobe UV out of range");
        write(image,at,rgb(U&255,V&255,(U>>8)|(V>>8)<<4));
    }
    private static void wardrobeQuaternion(BufferedImage image,int at,double[] m) {
        double x=m[0],y=m[5],z=m[10];
        double[] d={1+x-y-z,1-x+y-z,1-x-y+z,1+x+y+z};
        int i=0; for(int k=1;k<4;k++) if(d[k]>d[i]) i=k;
        double[] q={d[0],m[1]+m[4],m[2]+m[8],m[9]-m[6]};
        if(i==1) q=new double[]{m[1]+m[4],d[1],m[6]+m[9],m[2]-m[8]};
        if(i==2) q=new double[]{m[2]+m[8],m[6]+m[9],d[2],m[4]-m[1]};
        if(i==3) q=new double[]{m[9]-m[6],m[2]-m[8],m[4]-m[1],d[3]};
        double norm=Math.hypot(Math.hypot(q[0],q[1]),Math.hypot(q[2],q[3]));
        for(int k=0;k<3;k++) q[k]/=norm; q[3]/=norm;
        vector(image,at+0,new double[]{q[0],q[1],q[2]},0,32256);
        int w=word(q[3],32256); write(image,at+2,rgb(w>>8,w&255,0));
    }
}
