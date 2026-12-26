package lab.modelui.compiler;

import java.awt.image.*;
import java.util.*;
import static lab.modelui.compiler.Data.*;
import static lab.modelui.compiler.Geometry.*;
import static lab.modelui.compiler.Tape.*;

/** Protocol v5. One tape for fixed-point data, plus an RGBA image containing the final artwork. */
public final class RayTile {
    private final Tape tape=new Tape();
    private final Scene scene;
    private final Map<String,Object> options;
    private final String backend;
    private final List<Geometry> geometry;
    private final MotionTable motion;
    private final Artwork art;
    private final int[] head=new int[64];
    private final int lighting;
    private int depth,faceBase,uvShift,width,height,artY,meshStart,faceCount;
    private final double[] bounds=empty();
    public RayTile(Scene scene,Map<String,Object> options,Budget budget) {
        this.scene=scene; this.options=options;
        backend=str(options,"backend","ray");
        require(List.of("ray","mesh","native").contains(backend),"Unknown backend "+backend);
        if(backend.equals("native")) NativeModel.validate(scene,options);
        lighting=List.of("directional","ambient","emissive").indexOf(str(options,"lighting","directional").replace("flat","directional"));
        require(lighting>=0,"Invalid lighting");
        geometry=rest(scene); motion=new MotionTable(scene,geometry,options,budget);
        if(!backend.equals("ray")) require(motion.clips.stream().allMatch(a->a.length==0),"Static backend requires static clips");
        art=new Artwork(scene,backend.equals("native")?2:0);
    }
    private void buildGeometry() {
        int first=0;
        head[4]=tape.alloc(geometry.size()*7);
        head[7]=tape.alloc(motion.groups.size()*6);
        head[6]=tape.size;
        var ordered=new ArrayList<Geometry>();
        int instance=head[7];
        for(var group:motion.groups) {
            double[][] boxes=new double[group.parts.size()][6];
            for(int j=0;j<boxes.length;j++) {
                var g=group.parts.get(j);
                for(int k=0;k<6;k++) {
                    double v=(g.bounds[k]-group.origin[k%3])*motion.unit;
                    boxes[j][k]=(k<3?Math.floor(v*512-16):Math.ceil(v*512+16))/512;
                }
                union(group.local,boxes[j]);
            }
            var tree=new Index(tape,head[6],boxes,false);
            int root=tree.build(group.local,first);
            depth=Math.max(depth,tree.depth);
            tape.bounds(instance,group.local); tape.data[instance+4]=root;
            instance+=6;
            for(int j:tree.order) {
                Geometry g=group.parts.get(j);
                ordered.add(g);
                int at=7*first++;
                vector(tape.data,at,(g.centre[0]-group.origin[0])*motion.unit,(g.centre[1]-group.origin[1])*motion.unit,
                    (g.centre[2]-group.origin[2])*motion.unit,512);
                vector(tape.data,at+2,Math.max(.012,g.half[0]*motion.unit),Math.max(.012,g.half[1]*motion.unit),
                    Math.max(.012,g.half[2]*motion.unit),512);
                if(Math.abs(g.axes[0]+g.axes[5]+g.axes[10]-3)>1e-10) {
                    tape.data[at+4]=1<<18;
                    tape.quaternion(at+5,g.axes);
                }
                for(var f:g.box.faces()) if(f!=null) faceCount++;
            }
        }
        head[5]=faceBase=tape.alloc(ordered.size()+2*faceCount);
        for(int i=0;i<ordered.size();i++) {
            var g=ordered.get(i);
            int at=faceBase++;
            tape.data[7*i+4]|=at-head[5];
            int flags=g.box.glow()?1<<18:0,page=-1;
            for(int side=0;side<6;side++) {
                var f=g.box.faces()[side]; if(f==null) continue;
                int book=art.book[f.image()];
                require(page<0 || page==book,"Cannot mix flipbook clocks on a single cube");
                page=book;
                flags|=1<<side | f.turn()<<(6+side*2) | book<<19;
                faceBase+=2;
            }
            tape.data[at]=flags;
        }
        materialOrder=ordered;
    }
    private List<Geometry> materialOrder;
    private void materials() {
        uvShift=Math.min(4,Integer.numberOfTrailingZeros(Integer.highestOneBit(4095/Math.max(width,art.height))));
        for(int i=0;i<materialOrder.size();i++) {
            var g=materialOrder.get(i);
            int at=head[5]+(tape.data[7*i+4]&262143);
            if(art.partial) tape.data[at]|=1<<21;
            for(var f:g.box.faces()) if(f!=null) for(int coord=0;coord<4;coord+=2) {
                int u=round(art.uv(f,coord)*(1<<uvShift)),v=round(art.uv(f,coord+1)*(1<<uvShift));
                require((u|v)>>>12==0,"UV overflow");
                tape.data[++at]=rgb(u&255,v&255,(u>>8)|(v>>8)<<4);
            }
        }
    }
    private void layout() {
        int limit=integer(options.getOrDefault("max_size",1024));
        require(limit>=64 && limit<=1024 && Integer.bitCount(limit)==1,"Invalid max_size");
        long score=Long.MAX_VALUE;
        for(int w=64;w<=limit;w*=2) {
            if(w<art.width) continue;
            int rows=(tape.size+w-1)/w;
            int raster=backend.equals("mesh")?6*((faceCount*4+w-1)/w):0;
            int h=3+rows+raster+art.height;
            if(h>limit || (long)w*h>=score) continue;
            score=(long)w*h; width=w; height=h; artY=2+rows+raster; meshStart=2+rows;
        }
        require(width>0,"No tile layout within max_size "+limit);
        motion.budget.check(score*20);
    }
    private static int colour(Object value) {
        int n=Integer.parseInt(value.toString().replace("#",""),16);
        return rgb(n>>16,(n>>8)&255,n&255);
    }
    private void style() {
        double spinSeconds=get(options,"spin",12);
        require(spinSeconds==0 || spinSeconds>=1 && spinSeconds<=25,"GUI spin must be 0 or 1..25 seconds");
        int pitch=round(get(options,"pitch",16)),spin=round(spinSeconds*10);
        require(pitch>=-70 && pitch<=70,"GUI pitch out of range");
        int yaw=round((get(options,"yaw",24)%360+360)%360*255/360);
        Object bg=options.getOrDefault("background","default");
        boolean def=bg.equals("default"),transparent=bg.equals("transparent");
        int flags=(flag(options,"border",def)?1:0)|(flag(options,"pedestal",def)?2:0);
        if(!def && !transparent) {
            flags|=4;
            var colors=bg instanceof List?list(bg):List.of(bg,bg);
            head[11]=colour(colors.get(0)); head[12]=colour(colors.get(1));
        }
        head[10]=colour(str(options,"accent","71dcc8"));
        head[13]=rgb(flags,round(get(options,"opacity",transparent?0:1)*255),90+pitch);
        head[14]=rgb(yaw,spin,round(get(options,"fov",0)));
        for(int i=0;i<2;i++) {
            var view=sub(sub(options,"views"),i==0?"chest":"dialog");
            var offset=vec(view.getOrDefault("offset",options.getOrDefault("offset",List.of(0,0))),2);
            head[15+i]=rgb(round(get(view,"scale",get(options,"scale",1))*100),128+round(offset[0]),128+round(offset[1]));
        }
        var light=sub(options,"light");
        head[30]=rgb(round(get(light,"ambient",1)*100),round(get(light,"diffuse",1)*100),round(get(light,"rim",1)*100));
        if(light.containsKey("direction")) {
            var v=xyz(light,"direction"); double s=127/Math.hypot(Math.hypot(v[0],v[1]),v[2]);
            require(Double.isFinite(s),"Light direction");
            head[29]=rgb(128+round(s*v[0]),128+round(s*v[1]),128+round(s*v[2]));
        }
        double [] frameLow={Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY},
                frameHigh={Double.NEGATIVE_INFINITY,Double.NEGATIVE_INFINITY,Double.NEGATIVE_INFINITY};
        for(var g:geometry) for(int b=0;b<8;b++) {
            for(int axis=0;axis<3;axis++) {
                double value=g.corner(axis,b);
                frameLow[axis]=Math.min(frameLow[axis],value);
                frameHigh[axis]=Math.max(frameHigh[axis],value);
            }
        }
        double [] frameCentre={(frameLow[0]+frameHigh[0])/2,(frameLow[1]+frameHigh[1])/2,
                (frameLow[2]+frameHigh[2])/2};
        double angle=Math.toRadians(pitch),yawAngle=Math.PI*2*yaw/255;
        double c=Math.cos(angle),s=Math.sin(angle),cy=Math.cos(yawAngle),sy=Math.sin(yawAngle);
        double radius=0,rise=0,across=0,along=0;
        for(var g:geometry) for(int b=0;b<8;b++) {
            double qx=g.corner(0,b)-frameCentre[0],qy=g.corner(1,b)-frameCentre[1],
                    qz=g.corner(2,b)-frameCentre[2];
            double r=Math.hypot(qx,qz);
            radius=Math.max(radius,r);
            rise=Math.max(rise,Math.abs(qy)*c+Math.abs(s)*r);
            across=Math.max(across,Math.abs(qx*cy-qz*sy));
            along=Math.max(along,Math.abs(qy*c-(qx*sy+qz*cy)*s));
        }
        double fit=Math.min(37/Math.max(.001,radius),31/Math.max(.001,rise));
        if(spin==0){radius=across;rise=along;}
        double pixelWidth=Math.min(37,radius*fit),pixelHeight=Math.min(31,rise*fit);
        vector(head,17,frameCentre[0]-motion.centre[0],frameCentre[1]-motion.centre[1],
            frameCentre[2]-motion.centre[2],512);
        head[19]=Math.min(0xffffff,round(65536*fit/motion.unit));
        head[20]=rgb(Math.min(255,(int)Math.ceil(4*(pixelWidth+.125))),
                Math.min(255,(int)Math.ceil(4*(pixelHeight+.125))),0);
        var clock=sub(options,"texture_clock");
        int mode=List.of("loop","once","hold").indexOf(str(clock,"mode","loop"));
        double speed=get(clock,"speed",1),phase=get(clock,"start",0);
        require(mode>=0 && phase>=0 && phase<=1 && speed*8==Math.rint(speed*8),"Texture clock");
        head[31]=rgb(lighting,128|mode,round(speed*8)); head[47]=round(phase*65535);
        for(int i=0;i<art.w.length;i++) if(art.book[i]>0) {
            int b=art.book[i]-1;
            var t=scene.textures.get(i);
            head[26+b]=rgb(t.frames(),1,Math.clamp(round(t.fps()*4),1,255));
            head[44+b]=rgb(art.w[i]&255,art.h[i]&255,(art.w[i]>>8)|(art.h[i]>>8)<<4);
            head[48+b]=round(t.fps()*1000);
        }
    }

    static void put(BufferedImage image,int x,int y,int word) {
        image.setRGB(x,y,0xff000000|(word&255)<<16|(word&65280)|(word>>>16&255));
    }
    private List<Object> proxy(BufferedImage image,double fit) {
        int[][] corners={{1,0,4,5},{2,3,7,6},{6,4,0,2},{3,1,5,7},{2,0,1,3},{7,5,4,6}};
        var faces=map();
        for(int f=0;f<6;f++) {
            double x=32.5+2*f;
            faces.put(List.of("down","up","north","south","west","east").get(f),Mesh.uv(x,.5,width,height));
            for(int i=0;i<4;i++) {
                int u=i/2,v=(i==1 || i==2)?1:0;
                put(image,32+2*f+u,v,rgb(183,72|(corners[f][i]^2),4*f+u+2*v));
            }
        }
        double[] a=new double[3],b=new double[3];
        for(int i=0;i<3;i++) {
            double half=(bounds[i+3]-bounds[i])*.5*fit*(i==1?-1:1);
            a[i]=Math.clamp(8-half,-16,32); b[i]=Math.clamp(8+half,-16,32);
        }
        return List.of(map("from",values(a),"to",values(b),"faces",faces,"shade",false));
    }
    public Product compile(String id) {
        buildGeometry();
        head[8]=tape.alloc(motion.clips.size()*8);
        var animations=motion.write(tape,head[8]);
        require(depth+motion.depth<=28,"Shader stack overflow");
        for(Object raw:animations) {
            var clip=obj(raw);
            double[] box=(double[])clip.remove("box");
            union(bounds,box); clip.put("world_bounds",Product.worldBounds(box,options));
        }
        if(backend.equals("native")) NativeModel.expand(geometry,motion.centre,bounds);
        layout();
        var image=new BufferedImage(width,height,BufferedImage.TYPE_INT_ARGB);
        Arrays.fill(((DataBufferInt)image.getRaster().getDataBuffer()).getData(),0xff000000);
        art.draw(image,artY);
        materials();
        style();
        head[2]=rgb(5,art.partial?3:1,animations.size());
        head[3]=rgb(artY&255,artY>>8,uvShift);
        head[9]=motion.groups.size()|7<<16;
        for(int i=0;i<2;i++) vector(head,21+2*i,(bounds[3*i]-motion.centre[0])*motion.unit,
            (bounds[3*i+1]-motion.centre[1])*motion.unit,(bounds[3*i+2]-motion.centre[2])*motion.unit,512);
        for(int i=0;i<52;i++) put(image,i,0,head[i]);
        for(int i=0;i<tape.size;i++) put(image,i%width,2+i/width,tape.data[i]);
        int[] magic={rgb(25,183,157),rgb(240,72,119),rgb(118,41,201),rgb(62,219,34)};
        for(int i=0;i<4;i++) {
            int x=(i%2)*(width-1),y=i/2*(height-1);
            put(image,x,y,magic[i]);
            put(image,x==0?1:x-1,y,Integer.numberOfTrailingZeros(width)|(height<<8));
        }
        double fit=24/extent(bounds);
        List<Object> elements=proxy(image,fit);
        if(backend.equals("native")) elements=NativeModel.elements(geometry,art,motion.centre,fit,width,height,artY);
        if(backend.equals("mesh")) elements=Mesh.write(geometry,art,image,meshStart,lighting,motion.centre,fit);
        if(motion.worst>motion.tolerance) scene.warnings.add("Measured pose error exceeds tolerance");
        var caps=map("world",true,"gui",backend.equals("ray"),"animated",backend.equals("ray"),
            "needs_core_shader_for_world",!backend.equals("native"),"experimental",backend.equals("mesh"),
            "requires_subgroup",backend.equals("mesh"),"emissive_faces",!backend.equals("native"));
        var report=map("format",scene.format,"backend",backend,"capabilities",caps,"animations",animations,
            "tile_version",5,"size",List.of(width,height),"input_cubes",geometry.size(),"primitives",geometry.size(),
            "instances",motion.groups.size(),"bones",scene.bones.size(),"index_depth",List.of(motion.depth,depth),
            "pose",map("samples",motion.samples,"max_error",motion.worst,"tolerance",motion.tolerance),
            "unit",motion.unit,"centre",values(motion.centre),"warnings",scene.warnings,
            "native_elements",backend.equals("native")?elements.size():0,"raster_faces",backend.equals("mesh")?elements.size():0);
        return Product.create(id,options,image,bounds,elements,report);
    }
}
