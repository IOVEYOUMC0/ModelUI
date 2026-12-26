package lab.modelui.compiler;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import static lab.modelui.compiler.Data.*;
import static lab.modelui.compiler.Scene.*;

public final class ModelReader {
    private final Scene scene=new Scene();
    private final Inputs inputs;
    private final Path file;
    private final Map<String,Object> options;
    private final Map<String,Map<String,Object>> parts=new LinkedHashMap<>(), groups=new HashMap<>();
    private final Set<String> visited=new HashSet<>();
    private final Map<String,Integer> slots=new HashMap<>();
    private final Set<Integer> emissive=new HashSet<>();
    private long pixels;
    private int root=-1;
    private boolean mirrored;

    public ModelReader(Inputs inputs,Path file,Map<String,Object> options) {
        this.inputs=inputs; this.file=file; this.options=options;
    }
    public Scene load() throws IOException {
        var doc=inputs.document(file);
        String name=file.getFileName().toString();
        if(name.endsWith(".geo.json")) bedrock(doc,name.substring(0,name.length()-9));
        else if(name.equals("courier.json") && doc.containsKey("boxes")) courier(doc);
        else blockbench(doc);
        require(!scene.boxes.isEmpty() && scene.boxes.size()<=5000,"Expected 1..5000 cubes");
        if(options.containsKey("animation_file") && !name.endsWith(".geo.json"))
            Animation.gecko(scene,inputs.document(inputs.local(file.getParent(),str(options,"animation_file",""))),options);
        Animation.visibility(scene,options);
        return scene;
    }
    private void texture(Map<String,Object> t,double w,double h,boolean geo) throws IOException {
        String source=str(t,"source","");
        byte[] bytes;
        if(source.startsWith("data:image/png;base64,")) bytes=Base64.getDecoder().decode(source.substring(source.indexOf(',')+1));
        else {
            String name=str(t,"relative_path",str(t,"path",str(t,"name","")));
            require(name.toLowerCase(Locale.ROOT).endsWith(".png"),"Expected local PNG");
            bytes=inputs.bytes(inputs.local(file.getParent(),name));
        }
        require(bytes!=null && bytes.length>24 && bytes[0]==(byte)137 && bytes[1]==80,"Missing PNG texture");
        var reader=ImageIO.getImageReadersByFormatName("png").next();
        try(var stream=new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(stream);
            int width=reader.getWidth(0),height=reader.getHeight(0);
            require(width>0 && height>0 && width<=4096 && height<=16384,"PNG dimensions");
            pixels+=(long)width*height;
            inputs.budget.check(pixels*16);
            double u=get(t,"uv_width",w),v=get(t,"uv_height",h);
            require(u>0 && v>0,"UV resolution");
            int frames=geo ? 1 : Math.max(1,(int)Math.ceil(u*height/(v*width)-.05));
            require(frames<=255 && height%frames==0,"Invalid flipbook");
            int index=scene.textures.size();
            slots.put(str(t,"uuid",""+index),index);
            if("emissive".equals(t.get("render_mode"))) emissive.add(index);
            scene.textures.add(new Texture(reader.read(0),width/u,height/frames/v,frames,get(t,"fps",7)));
        } finally { reader.dispose(); }
    }
    private void blockbench(Map<String,Object> doc) throws IOException {
        scene.format=str(sub(doc,"meta"),"format_version","");
        require(scene.format.matches("[45]\\..*"),"Blockbench 4.x or 5.x required");
        mirrored=scene.format.startsWith("4.") && !flag(options,"raw_keyframes",false);
        var size=sub(doc,"resolution");
        for(var t:rows(doc,"textures")) texture(obj(t),get(size,"width",16),get(size,"height",16),false);
        for(var e:rows(doc,"elements")) {
            var part=obj(e);
            String id=str(part,"uuid","part"+parts.size());
            require(parts.put(id,part)==null && parts.size()<=5000,"Duplicate or excessive elements");
        }
        for(var g:rows(doc,"groups")) groups.put(str(obj(g),"uuid",""),obj(g));
        var outline=rows(doc,"outliner");
        for(Object n:outline.isEmpty()?parts.keySet():outline) visit(n,-1,0);
        Animation.blockbench(scene,rows(doc,"animations"),options,mirrored);
    }
    private void visit(Object node,int parent,int depth) {
        inputs.budget.check();
        require(depth<=128,"Hierarchy too deep");
        var raw=node instanceof String s ? parts.getOrDefault(s,groups.get(s)) : obj(node);
        require(raw!=null,"Unknown outliner entry "+node);
        String id=str(raw,"uuid","group"+scene.bones.size());
        require(visited.add(id),"Duplicate outliner entry "+id);
        var e=new LinkedHashMap<>(groups.getOrDefault(id,Map.of()));
        e.putAll(raw);
        if(!flag(e,"visibility",true) || !flag(e,"export",true)) return;
        String type=str(e,"type",e.containsKey("children")?"group":"cube");
        if(type.equals("group")) {
            int index=scene.bones.size();
            scene.bones.add(new Bone(id,str(e,"name",id),parent,xyz(e,"origin"),xyz(e,"rotation")));
            for(Object child:rows(e,"children")) visit(child,index,depth+1);
        } else if(type.equals("cube")) {
            if(parent<0 && root<0) {
                root=scene.bones.size();
                scene.bones.add(new Bone("$root","root",-1,new double[3],new double[3]));
            }
            cube(e,parent<0?root:parent,null);
        } else require(Set.of("locator","null_object","camera").contains(type),"Unsupported element "+type);
    }
    private static double[] mirror(double[] a,boolean rotation) {
        a[0]*=-1; if(rotation) a[1]*=-1; return a;
    }
    private void bedrock(Map<String,Object> doc,String stem) throws IOException {
        scene.format="Bedrock "+str(doc,"format_version","");
        var matches=rows(doc,"minecraft:geometry").stream().map(Data::obj).filter(g->!options.containsKey("geometry")
            || options.get("geometry").equals(sub(g,"description").get("identifier"))).toList();
        require(matches.size()==1,"Select a unique geometry");
        var geom=matches.getFirst();
        var d=sub(geom,"description");
        texture(map("path",str(options,"texture",stem+".png")),get(d,"texture_width",16),get(d,"texture_height",16),true);
        var todo=new LinkedHashMap<String,Map<String,Object>>();
        var indices=new HashMap<String,Integer>();
        for(var raw:rows(geom,"bones")) {
            var b=obj(raw); String id=str(b,"name","");
            require(!id.isBlank() && todo.put(id,b)==null && todo.size()<=5000,"Invalid bone "+id);
        }
        while(!todo.isEmpty()) {
            int old=todo.size();
            var iter=todo.entrySet().iterator();
            while(iter.hasNext()) {
                inputs.budget.check();
                var entry=iter.next();
                var b=entry.getValue(); String parent=str(b,"parent",""),name=entry.getKey();
                if(!parent.isEmpty() && !indices.containsKey(parent)) continue;
                int index=scene.bones.size();
                require(!b.containsKey("poly_mesh") && !b.containsKey("texture_meshes"),"Unsupported Bedrock mesh");
                scene.bones.add(new Bone(name,name,indices.getOrDefault(parent,-1),
                    mirror(xyz(b,"pivot"),false),mirror(xyz(b,"rotation"),true)));
                indices.put(name,index);
                if(!flag(b,"neverRender",false)) for(var c:rows(b,"cubes")) cube(obj(c),index,b);
                iter.remove();
            }
            require(todo.size()<old,"Cyclic hierarchy or missing parent");
        }
        Path animation=inputs.local(file.getParent(),str(options,"animation_file",stem+".animation.json"));
        if(java.nio.file.Files.exists(animation) || options.containsKey("animation_file")) Animation.gecko(scene,inputs.document(animation),options);
        else inputs.bytes(animation);
    }
    private void cube(Map<String,Object> e,int parent,Map<String,Object> bone) {
        boolean geo=bone!=null;
        double[] pivot=geo?mirror(vec(e.getOrDefault("pivot",bone.getOrDefault("pivot",List.of(0,0,0))),3),false):xyz(e,"origin");
        double[] angles=xyz(e,"rotation"), a=vec(e.get(geo?"origin":"from"),3), size=vec(e.get(geo?"size":"to"),3);
        double[] s=e.containsKey("stretch")?xyz(e,"stretch"):new double[]{1,1,1},half=new double[3];
        double inflate=get(e,"inflate",geo?get(bone,"inflate",0):0);
        if(geo) { mirror(angles,true); mirror(a,false); size[0]*=-1; }
        for(int i=0;i<3;i++) {
            if(!geo) size[i]-=a[i];
            a[i]+=size[i]*.5;
            half[i]=(Math.abs(size[i])*.5+inflate)*s[i];
            require(half[i]>=0,"Inverted extent");
            half[i]=Math.max(.0001,half[i]);
        }
        if(flag(e,"rescale",false)) for(int axis=0;axis<3;axis++) {
            double t=Math.toRadians(angles[axis]), k=1/Math.max(Math.abs(Math.cos(t)),Math.abs(Math.sin(t)));
            for(int i=0;i<3;i++) if(i!=axis) { half[i]*=k; a[i]=pivot[i]+(a[i]-pivot[i])*k; }
        }
        Object raw=geo?e.getOrDefault("uv",List.of(0,0)):e.getOrDefault("faces",Map.of());
        if(!geo && obj(raw).isEmpty() && flag(e,"box_uv",false)) raw=e.getOrDefault("uv_offset",List.of(0,0));
        boolean box=raw instanceof List;
        var faces=box?unfold(vec(raw,2),size,geo?flag(e,"mirror",flag(bone,"mirror",false)):flag(e,"mirror_uv",false)):obj(raw);
        Face[] result=new Face[6];
        boolean glow=true,any=false;
        for(int i=0;i<6;i++) {
            Object value=faces.get(SIDES.get(geo && !box && i<2?i^1:i));
            if(value==null) continue;
            var face=obj(value);
            Object ref=geo||box?0:face.get("texture");
            if(ref==null || !flag(face,"enabled",true)) continue;
            int index=ref instanceof String key && slots.containsKey(key)?slots.get(key):integer(ref);
            require(index>=0 && index<scene.textures.size(),"Unknown texture "+ref);
            var image=scene.textures.get(index);
            double[] uv;
            if(geo && !box) {
                double[] from=vec(face.get("uv"),2),span=face.containsKey("uv_size")?vec(face.get("uv_size"),2)
                    :new double[]{Math.abs(size[i<2?2:0]),Math.abs(size[i/2==1?2:1])};
                double u=from[0],v=from[1],x=u+span[0],y=v+span[1];
                uv=i/2==1?new double[]{x,y,u,v}:new double[]{u,v,x,y};
            } else uv=vec(face.get("uv"),4);
            for(int k=0;k<4;k++) uv[k]=(k%2==0)?Math.clamp(uv[k]*image.uScale(),0,image.pixels().getWidth())
                :Math.clamp(uv[k]*image.vScale(),0,image.pixels().getHeight()/image.frames());
            int angle=integer(face.getOrDefault(geo?"uv_rotation":"rotation",0));
            require(angle%90==0,"UV rotation must be a multiple of 90");
            result[i]=new Face(index,uv,Math.floorMod(angle/90,4));
            any=true; glow&=emissive.contains(index);
        }
        if(any) scene.boxes.add(new Box(parent,a,half,Affine.rotation(pivot,angles),result,glow||get(e,"light_emission",0)>0));
        require(scene.boxes.size()<=5000,"Too many cubes");
    }
    private static Map<String,Object> unfold(double[] uv,double[] size,boolean mirror) {
        double u=uv[0],v=uv[1],w=Math.floor(Math.abs(size[0])+1e-7),h=Math.floor(Math.abs(size[1])+1e-7),d=Math.floor(Math.abs(size[2])+1e-7);
        double x=u+d,y=v+d;
        double[][] rect={{u,y,x,y+h},{x+w,y,x+w+d,y+h},{x+w,y,x,v},{x+2*w,v,x+w,y},
                         {x+d+w,y,x+d+2*w,y+h},{x,y,x+w,y+h}};
        var out=map();
        for(int i=0;i<6;i++) {
            var r=rect[i];
            if(mirror) { double t=r[0]; r[0]=r[2]; r[2]=t; }
            out.put(SIDES.get(mirror && i<2?i^1:i),map("uv",values(r)));
        }
        return out;
    }
    private void courier(Map<String,Object> doc) {
        scene.format="legacy";
        var data=rows(doc,"boxes");
        require(!data.isEmpty() && data.size()<=5000,"Invalid palette");
        var image=new BufferedImage(data.size(),1,BufferedImage.TYPE_INT_ARGB);
        for(int i=0;i<3;i++) {
            String id=List.of("body","left_wing","right_wing").get(i);
            scene.bones.add(new Bone(id,id,i==0?-1:0,new double[]{i==0?0:i==1?-3:3,-.5,0},new double[3]));
        }
        for(int i=0;i<data.size();i++) {
            var b=list(data.get(i)); int g=integer(b.get(3));
            image.setRGB(i,0,0xff000000|Integer.parseInt(b.get(2).toString(),16));
            var faces=new Face[6]; Arrays.fill(faces,new Face(0,new double[]{i,0,i+1,1},0));
            scene.boxes.add(new Box(g==1||g==2?g:0,vec(b.get(0),3),vec(b.get(1),3),Affine.rotation(new double[3],new double[3]),faces,g==3));
        }
        scene.textures.add(new Texture(image,1,1,1,0));
        Animation.courier(scene);
    }
}
