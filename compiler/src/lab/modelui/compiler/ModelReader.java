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
    private String kind="";
    private final List<Runnable> meshes=new ArrayList<>();
    private final Map<String,Map<Integer,Map<String,Object>>> weights=new HashMap<>();

    private int root=-1;
    private boolean mirrored;

    public ModelReader(Inputs inputs,Path file,Map<String,Object> options) {
        this.inputs=inputs; this.file=file; this.options=options;
    }
    public Scene load() throws IOException { return load(0); }
    private Scene load(int depth) throws IOException {
        require(depth<=4 && ++inputs.models<=64,"Attachment nesting or count limit");
        require(sub(options,"molang").size()<=256,"Too many Molang parameters");
        var doc=inputs.document(file);
        if(flag(options,"cull",false))
            scene.warnings.add("Internal face culling unavailable, retaining all faces");
        if(options.containsKey("seed"))
            scene.warnings.add("Molang random functions are unsupported, seed has no effect");
        String name=file.getFileName().toString();
        if(name.endsWith(".geo.json")) bedrock(doc,name.substring(0,name.length()-9));
        else if(name.equals("courier.json") && doc.containsKey("boxes")) courier(doc);
        else blockbench(doc);
        require(!scene.boxes.isEmpty() || !scene.triangles.isEmpty(),"No visible textured geometry");
        require(scene.bones.size()<=5000,"Too many bones");

        Animation.visibility(scene,options);
        require(rows(options,"attach").size()<=16,"Too many attachments");
        for(var raw:rows(options,"attach")) {
            var cfg=obj(raw);
            require(Set.of("file","to","position","rotation","scale","name","animation","animation_file","layers",
                "blend","molang","texture","geometry","attach").containsAll(cfg.keySet()),"Unsupported attachment option");
            var source=inputs.local(file.getParent(),str(cfg,"file",""));
            require(source.toString().endsWith(".bbmodel") || source.toString().endsWith(".geo.json"),"Attachment type");
            var child=new ModelReader(inputs,source,cfg).load(depth+1);
            mount(child,cfg);
        }
        return scene;
    }
    private static double[] move(double[] v,double[] at,double scale) {
        return new double[]{v[0]*scale+at[0],v[1]*scale+at[1],v[2]*scale+at[2]};
    }
    private void mount(Scene child,Map<String,Object> cfg) {
        require(scene.bones.size()+child.bones.size()<5000 && scene.textures.size()+child.textures.size()<=64 &&
            scene.boxes.size()+child.boxes.size()<=5000 && scene.triangles.size()+child.triangles.size()<=32000,
            "Composite model limit exceeded");
        String to=str(cfg,"to","");
        var spots=scene.locators.stream().filter(l->l.name().equals(to)).toList();
        require(!to.isBlank() && spots.size()<=1,"Missing or ambiguous attachment locator "+to);
        int parent=spots.isEmpty()?scene.bone(to):spots.getFirst().bone();
        double[] spot=spots.isEmpty()?scene.bones.get(parent).pivot():spots.getFirst().position();
        double[] basis=Affine.rotation(new double[3],spots.isEmpty()?new double[3]:spots.getFirst().rotation());
        double[] pos=xyz(cfg,"position"),at=new double[3],turn=new double[12];
        for(int j=0;j<3;j++) at[j]=spot[j]+Affine.dot(basis,4*j,pos);
        Affine.compose(basis,0,Affine.rotation(new double[3],xyz(cfg,"rotation")),0,turn,0);
        Object size=cfg.getOrDefault("scale",1);
        double[] factor=size instanceof List?vec(size,3):new double[]{num(size),num(size),num(size)};
        double scale=factor[0];
        require(scale>0 && scale<=64 && factor[1]==scale && factor[2]==scale,"Attachment requires positive uniform scale");
        int root=scene.bones.size(),shift=root+1,skin=scene.textures.size();
        String prefix=str(cfg,"name","attachment"+root);
        scene.bones.add(new Bone(prefix,prefix,parent,at,Affine.euler(turn)));
        for(var b:child.bones) scene.bones.add(new Bone(prefix+"/"+b.id(),prefix+"/"+b.name(),
            b.parent()<0?root:b.parent()+shift,move(b.pivot(),at,scale),b.rotation()));
        for(var box:child.boxes) {
            Face[] faces=box.faces().clone();
            for(int i=0;i<6;i++) if(faces[i]!=null) faces[i]=new Face(faces[i].image()+skin,faces[i].uv(),faces[i].turn());
            double[] m=box.transform().clone();
            for(int j=0;j<3;j++) {
                int r=4*j;
                m[r+3]=at[j]+scale*m[r+3]-m[r]*at[0]-m[r+1]*at[1]-m[r+2]*at[2];
            }
            scene.boxes.add(new Box(box.bone()+shift,move(box.centre(),at,scale),
                move(box.half(),new double[3],scale),m,faces,box.glow()));
        }
        for(var tri:child.triangles) {
            double[][] points=new double[3][];
            for(int i=0;i<3;i++) points[i]=move(tri.points()[i],at,scale);
            scene.triangles.add(new Triangle(tri.bone()+shift,points,new Face(tri.face().image()+skin,tri.face().uv(),0),tri.glow()));
        }
        for(var l:child.locators) scene.locators.add(new Locator(prefix+"/"+l.name(),shift+l.bone(),move(l.position(),at,scale),l.rotation()));
        scene.textures.addAll(child.textures);
        scene.attachments.add(new Attachment(shift,scale,Animation.select(child,cfg).getFirst()));
        scene.warnings.addAll(child.warnings);
    }
    private void texture(Map<String,Object> t,double w,double h,boolean geo) throws IOException {
        require(scene.textures.size()<64,"Too many textures");
        String source=str(t,"source","");
        Map<String,Object> meta=null;
        byte[] bytes;
        if(source.startsWith("data:image/png;base64,")) {
            inputs.budget.check(3L*source.length());
            bytes=Base64.getDecoder().decode(source.substring(source.indexOf(',')+1));
        }
        else {
            String name=str(t,"relative_path",str(t,"path",str(t,"name","")));
            require(name.toLowerCase(Locale.ROOT).endsWith(".png"),"Expected local PNG");
            bytes=inputs.bytes(inputs.local(file.getParent(),name));
            Path side=inputs.local(file.getParent(),name+".mcmeta");
            if(java.nio.file.Files.exists(side)) {
                var doc=inputs.document(side);
                if(doc.containsKey("animation")) meta=sub(doc,"animation");
            } else inputs.bytes(side);
        }
        require(bytes!=null && bytes.length>24 && bytes[0]==(byte)137 && bytes[1]==80,"Missing PNG texture");
        var reader=ImageIO.getImageReadersByFormatName("png").next();
        try(var stream=new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(stream,true,true);
            int width=reader.getWidth(0),height=reader.getHeight(0);
            require(width>0 && height>0 && width<=4096 && height<=16384,"PNG dimensions");

            inputs.reservePixels((long)width*height);
            boolean project=Set.of("java_block","bedrock","bedrock_block","bedrock_old","modded_entity","skin","geckolib_model").contains(kind);
            double u=project?w:get(t,"uv_width",w),v=project?h:get(t,"uv_height",h);
            if(u==0) u=width;
            if(v==0) v=height;
            require(u>0 && v>0,"UV resolution");
            int frames=geo || Set.of("modded_entity","optifine_entity","optifine_part","skin").contains(kind) ? 1 : Math.max(1,(int)Math.ceil(u*height/(v*width)-.05));
            boolean whole=false;
            if(meta!=null) {
                int fh=integer(meta.getOrDefault("height",Math.min(integer(meta.getOrDefault("width",width)),height)));
                require(fh>0 && height%fh==0 && get(meta,"width",width)==width,"Expected vertical mcmeta strip");
                frames=height/fh;
                whole=frames>1 && Math.abs(u*height/(v*width)-1)<.02;
            }
            require(frames<=255 && height%frames==0,"Invalid flipbook");
            int index=scene.textures.size();
            slots.put(str(t,"uuid",""+index),index);
            if("emissive".equals(t.get("render_mode"))) emissive.add(index);
            String mode=str(t,"render_mode","default");
            require(Set.of("default","emissive","normal").contains(mode),"Unsupported texture render mode "+mode);
            inputs.budget.check();
            reader.addIIOReadProgressListener(new javax.imageio.event.IIOReadProgressListener() {
                public void imageProgress(javax.imageio.ImageReader r,float percent) { inputs.budget.check(); }
                public void imageStarted(javax.imageio.ImageReader r,int i) { inputs.budget.check(); }
                public void imageComplete(javax.imageio.ImageReader r) { inputs.budget.check(); }
                public void readAborted(javax.imageio.ImageReader r) {}
                public void sequenceStarted(javax.imageio.ImageReader r,int i) {}
                public void sequenceComplete(javax.imageio.ImageReader r) {}
                public void thumbnailStarted(javax.imageio.ImageReader r,int i,int j) {}
                public void thumbnailProgress(javax.imageio.ImageReader r,float percent) {}
                public void thumbnailComplete(javax.imageio.ImageReader r) {}
            });
            var image=reader.read(0);
            inputs.budget.check();
            var timing=Flipbook.read(t,meta,frames,kind);
            int fh=height/frames;
            if(timing.order()!=null) {
                int count=timing.order().length;
                inputs.reservePixels((long)width*fh*count);
                var strip=new BufferedImage(width,fh*count,BufferedImage.TYPE_INT_ARGB);
                int[] line=new int[width];
                for(int j=0;j<count;j++) for(int y=0;y<fh;y++) {
                    inputs.budget.check();
                    image.getRGB(0,timing.order()[j]*fh+y,width,1,line,0,width);
                    strip.setRGB(0,j*fh+y,width,1,line,0,width);
                }
                image=strip; frames=count;
            }
            scene.textures.add(new Texture(image,width/u,(whole?height:fh)/v,frames,timing.fps()));
        } finally { reader.dispose(); }
    }
    private void blockbench(Map<String,Object> doc) throws IOException {
        scene.format=str(sub(doc,"meta"),"format_version","");
        require(scene.format.matches("[45]\\..*"),"Blockbench 4.x or 5.x required");
        mirrored=scene.format.startsWith("4.") && !flag(options,"raw_keyframes",false);
        kind=str(sub(doc,"meta"),"model_format","");
        var size=sub(doc,"resolution");
        for(var t:rows(doc,"textures")) texture(obj(t),get(size,"width",0),get(size,"height",0),false);
        for(var e:rows(doc,"elements")) {
            var part=obj(e);
            String id=str(part,"uuid","part"+parts.size());
            require(parts.put(id,part)==null && parts.size()<=5000,"Duplicate or excessive elements");
        }
        for(var g:rows(doc,"groups")) require(groups.put(str(obj(g),"uuid",""),obj(g))==null,
            "Duplicate group UUID");
        var outline=rows(doc,"outliner");
        for(Object n:outline.isEmpty()?parts.keySet():outline) visit(n,-1,0,new double[3],null);
        if(!visited.containsAll(parts.keySet())) scene.warnings.add("Elements outside the visible outliner were excluded");
        meshes.forEach(Runnable::run);
        String name=file.getFileName().toString();
        Path side=inputs.local(file.getParent(),str(options,"animation_file",name.substring(0,name.length()-8)+".animation.json"));
        if(java.nio.file.Files.exists(side) || options.containsKey("animation_file"))
            Animation.gecko(scene,inputs.document(side),options);
        else {
            inputs.bytes(side);
            Animation.blockbench(scene,rows(doc,"animations"),options,mirrored);
        }
    }
    private void visit(Object node,int parent,int depth,double[] shift,String armature) {
        inputs.budget.check();
        require(depth<=128,"Hierarchy too deep");
        var raw=node instanceof String s ? parts.getOrDefault(s,groups.get(s)) : obj(node);
        require(raw!=null,"Unknown outliner entry "+node);
        String id=str(raw,"uuid","group"+scene.bones.size());
        require(visited.add(id),"Duplicate outliner entry "+id);
        var e=new LinkedHashMap<>(groups.getOrDefault(id,Map.of()));
        e.putAll(parts.getOrDefault(id,Map.of()));
        e.putAll(raw);
        if(!flag(e,"visibility",true) || !flag(e,"export",true)) {
            scene.warnings.add("Hidden or non-exported element "+id);
            return;
        }
        String type=str(e,"type",e.containsKey("children")?"group":"cube");
        var pivot=xyz(e,type.equals("locator") || type.equals("null_object")?"position":"origin");
        for(int j=0;j<3;j++) pivot[j]+=shift[j];
        var angles=xyz(e,"rotation");
        if(Set.of("group","armature","armature_bone").contains(type)) {
            int index=scene.bones.size();
            require(index<5000,"Too many bones");
            if(type.equals("armature")) {
                armature=id;
                weights.put(id,new LinkedHashMap<>());
                pivot=new double[3]; angles=new double[3];
            }
            if(type.equals("armature_bone")) {
                require(armature!=null,"Armature bone outside armature");
                weights.get(armature).put(index,sub(e,"vertex_weights"));
            }
            scene.bones.add(new Bone(id,str(e,"name",id),parent,pivot,angles));
            for(Object child:rows(e,"children"))
                visit(child,index,depth+1,type.equals("armature_bone")?pivot:new double[3],armature);
            return;
        }
        if(parent<0 && root<0) {
            root=scene.bones.size();
            scene.bones.add(new Bone("$root","root",-1,new double[3],new double[3]));
        }
        int bone=parent<0?root:parent;
        switch(type) {
            case "cube" -> {
                require(Arrays.equals(shift,new double[3]),"Cube under relative armature bone");
                cube(e,bone,null);
            }
            case "mesh" -> {
                var origin=pivot; var rotation=angles; var table=weights.get(armature);
                meshes.add(()->mesh(e,bone,origin,rotation,table));
            }
            case "locator","null_object" -> {
                require(!e.containsKey("ik_target") || str(e,"ik_target","").isEmpty(),"Bake IK before export");
                scene.locators.add(new Locator(str(e,"name",id),bone,pivot,angles));
            }
            case "camera","bounding_box","reference_image" -> scene.warnings.add("Excluded helper "+id);
            default -> throw new IllegalArgumentException("Unsupported element "+type);
        }
    }
    private int textureIndex(Object ref) {
        String key=ref.toString().replaceFirst("^#","");
        if(slots.containsKey(key)) return slots.get(key);
        int index=integer(key);
        require(index>=0 && index<scene.textures.size(),"Unknown texture "+ref);
        return index;
    }
    private double coordinate(int index,double value,int axis) {
        var t=scene.textures.get(index);
        double pixel=value*(axis==0?t.uScale():t.vScale());
        double edge=axis==0?t.pixels().getWidth():t.pixels().getHeight()/t.frames();
        if((pixel<0 || pixel>edge) && !scene.warnings.contains("UV clamped to image"))
            scene.warnings.add("UV clamped to image");
        return Math.clamp(pixel,0,edge);
    }
    private static boolean apart(double[] n,double[] o,double[] r,double[] s) {
        double dot=0,len=0,test=0;
        for(int i=0;i<3;i++) { double d=o[i]-n[i]; dot+=d*(r[i]-n[i]); len+=d*d; }
        for(int i=0;i<3;i++) {
            double x=n[i]+(o[i]-n[i])*(len==0?0:dot/len);
            test+=(x-r[i])*(s[i]-x);
        }
        return test>0;
    }
    private void mesh(Map<String,Object> e,int bone,double[] origin,double[] angles,
                      Map<Integer,Map<String,Object>> table) {
        var vertices=sub(e,"vertices");
        require(vertices.size()<=65535,"Excessive mesh vertices");
        var turn=Affine.rotation(new double[3],angles);
        String id=str(e,"uuid","");
        String prefix=id.substring(0,Math.min(6,id.length()))+":";
        var owners=new HashMap<String,Integer>();
        if(table!=null) for(var entry:table.entrySet()) {
            inputs.budget.check();
            entry.getValue().forEach((k,v)->{
                var key=k.startsWith(prefix)?k.substring(prefix.length()):k;
                if(vertices.containsKey(key) && num(v)>0)
                    require(owners.put(key,entry.getKey())==null,"Blended vertex weights on "+id);
            });
        }
        Animation.Pose bind=null;
        if(!owners.isEmpty()) {
            bind=new Animation.Pose(scene);
            Animation.bind().pose(scene,0,bind);
        }
        for(var value:sub(e,"faces").values()) {
            inputs.budget.check();
            var face=obj(value);
            require(!face.containsKey("material_instance"),"Unsupported material_instance");
            var names=rows(face,"vertices");
            int n=names.size();
            require(n>=3 && n<=4,"Triangulate non-triangle/quad face in "+id);
            if(!flag(face,"enabled",true)) continue;
            require(face.get("texture")!=null,"Untextured mesh face in "+id);
            int image=textureIndex(face.get("texture"));
            int owner=owners.getOrDefault(names.getFirst(),bone);
            double[][] points=new double[n][3],uv=new double[n][2];
            for(int j=0;j<n;j++) {
                String key=names.get(j).toString();
                require(owners.getOrDefault(key,bone)==owner,"Mesh face spans multiple bones");
                var v=vec(vertices.get(key),3);
                var st=vec(sub(face,"uv").get(key),2);
                for(int i=0;i<2;i++) uv[j][i]=coordinate(image,st[i],i);
                for(int i=0;i<3;i++) points[j][i]=Affine.dot(turn,4*i,v)+origin[i];
                if(owner!=bone) {
                    var delta=new double[3];
                    for(int i=0;i<3;i++) delta[i]=Affine.dot(bind.matrix,bone*12+4*i,points[j])-bind.matrix[owner*12+4*i+3];
                    for(int i=0;i<3;i++) {
                        points[j][i]=0;
                        for(int k=0;k<3;k++) points[j][i]+=bind.matrix[owner*12+4*k+i]*delta[k];
                    }
                }
            }
            int[] order={0,1,2,3};
            if(n==4 && apart(points[1],points[2],points[0],points[3])) order=new int[]{2,0,1,3};
            else if(n==4 && apart(points[0],points[1],points[2],points[3])) order=new int[]{0,2,1,3};
            for(int j=2;j<n;j++) {
                int a=order[0],b=order[j-1],d=order[j];
                require(scene.triangles.size()<32000,"Triangle limit");
                var material=new Face(image,new double[]{uv[a][0],uv[a][1],uv[b][0],uv[b][1],uv[d][0],uv[d][1]},0);
                scene.triangles.add(new Triangle(owner,new double[][]{points[a],points[b],points[d]},material,
                    emissive.contains(image) || get(e,"light_emission",0)>0));
            }
        }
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
        var hidden=new HashSet<String>();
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
                require(!b.containsKey("bind_pose_rotation") && !flag(b,"reset",false),
                    "Unsupported Bedrock bind_pose_rotation/reset on "+name);
                if(flag(b,"neverRender",false) || hidden.contains(parent)) {
                    hidden.add(name);
                    scene.warnings.add("Skipped neverRender hierarchy "+name);
                } else {
                    for(var c:rows(b,"cubes")) cube(obj(c),index,b);
                    sub(b,"locators").forEach((label,value)->{
                        var spot=value instanceof Map?obj(value):map("offset",value);
                        scene.locators.add(new Locator(label,index,mirror(xyz(spot,"offset"),false),
                            mirror(xyz(spot,"rotation"),true)));
                    });
                }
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
            half[i]=Math.max(.003,half[i]);
        }
        if(flag(e,"rescale",false)) for(int axis=0;axis<3;axis++) {
            double t=Math.toRadians(angles[axis]), k=1/Math.max(Math.abs(Math.cos(t)),Math.abs(Math.sin(t)));
            for(int i=0;i<3;i++) if(i!=axis) { half[i]*=k; a[i]=pivot[i]+(a[i]-pivot[i])*k; }
        }
        Object raw=geo?e.getOrDefault("uv",List.of(0,0)):e.getOrDefault("faces",Map.of());
        inputs.budget.check();
        if(!geo && obj(raw).isEmpty() && flag(e,"box_uv",false)) raw=e.getOrDefault("uv_offset",List.of(0,0));
        boolean box=raw instanceof List;
        var faces=box?unfold(vec(raw,2),size,geo?flag(e,"mirror",flag(bone,"mirror",false)):flag(e,"mirror_uv",false)):obj(raw);
        Face[] result=new Face[6];
        boolean glow=true,any=false,lit=false;
        for(int i=0;i<6;i++) {
            Object value=faces.get(SIDES.get(geo && !box && i<2?i^1:i));
            if(value==null) continue;
            var face=obj(value);
            require(!face.containsKey("material_instance"),"Unsupported material_instance");
            Object ref=geo||box?0:face.get("texture");
            if(!flag(face,"enabled",true)) continue;
            if(ref==null) {
                if(!face.containsKey("texture")) scene.warnings.add("Missing cube face texture on "+str(e,"name","cube"));
                continue;
            }
            if(Boolean.FALSE.equals(ref) && Set.of("bedrock","bedrock_block","bedrock_old","modded_entity","skin","geckolib_model").contains(kind)) ref=0;
            if(Boolean.FALSE.equals(ref) || "-1".equals(ref.toString())) { scene.warnings.add("Untextured cube face"); continue; }
            int index=textureIndex(ref);
            require(index>=0 && index<scene.textures.size(),"Unknown texture "+ref);

            double[] uv;
            if(geo && !box) {
                double[] from=vec(face.get("uv"),2),span=face.containsKey("uv_size")?vec(face.get("uv_size"),2)
                    :new double[]{Math.abs(size[i<2?2:0]),Math.abs(size[i/2==1?2:1])};
                double u=from[0],v=from[1],x=u+span[0],y=v+span[1];
                uv=i/2==1?new double[]{x,y,u,v}:new double[]{u,v,x,y};
            } else uv=vec(face.get("uv"),4);
            for(int k=0;k<4;k++) uv[k]=coordinate(index,uv[k],k%2);
            int angle=integer(face.getOrDefault(geo?"uv_rotation":"rotation",0));
            require(angle%90==0,"UV rotation must be a multiple of 90");
            result[i]=new Face(index,uv,Math.floorMod(angle/90,4));
            any=true; lit|=emissive.contains(index); glow&=emissive.contains(index);
        }
        require(!lit || glow || get(e,"light_emission",0)>0,"Mixed emissive and ordinary faces on cube");
        if(!any) scene.warnings.add("No textured faces on "+str(e,"name","cube"));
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
            String color=b.get(2).toString();
            int slot=slots.computeIfAbsent(color,key->slots.size());
            image.setRGB(slot,0,0xff000000|Integer.parseInt(color,16));
            var faces=new Face[6]; Arrays.fill(faces,new Face(0,new double[]{slot,0,slot+1,1},0));
            scene.boxes.add(new Box(g==1||g==2?g:0,vec(b.get(0),3),vec(b.get(1),3),Affine.rotation(new double[3],new double[3]),faces,g==3));
        }
        scene.textures.add(new Texture(image,1,1,1,0));
        Animation.courier(scene);
    }
}
