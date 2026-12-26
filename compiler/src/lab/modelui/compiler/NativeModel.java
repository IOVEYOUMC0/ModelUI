package lab.modelui.compiler;

import java.util.*;
import java.awt.image.BufferedImage;
import static lab.modelui.compiler.Geometry.*;
import static lab.modelui.compiler.Data.*;

/** Vanilla route. Does not construct Ray buffers, tracks, descriptors or indexes. */
public final class NativeModel {
    private NativeModel() {}
    static void validate(Scene scene,Map<String,Object> options) {
        require(scene.triangles.isEmpty(),"Native cannot represent triangles");
        require(!flag(sub(options,"world"),"stretch",false),"Native cannot stretch");
        require(Animation.select(scene,options).stream().allMatch(a->a.length==0 && a.name.equals("static")),
            "Native requires a static pose");
        require(scene.textures.stream().allMatch(t->t.frames()==1) && scene.boxes.stream().noneMatch(Scene.Box::glow),
            "Native cannot preserve emissive or animated materials");
        require("directional".equals(str(options,"lighting","directional")) && !options.containsKey("texture_clock"),
            "Native requires vanilla lighting and textures");
    }
    public static Product compile(String id,Scene scene,Map<String,Object> options,Budget budget) {
        validate(scene,options);
        budget.check((1L<<20)+scene.boxes.size()*8192L);
        var geometry=rest(scene);
        var bounds=empty();
        for(var g:geometry) union(bounds,g.bounds);
        var centre=mid(bounds);
        expand(geometry,centre,bounds);
        var art=new Artwork(scene,2);
        int width=Math.max(8,Integer.highestOneBit(art.width-1)*2);
        require(width<=4096 && art.height<=4096,"Native artwork exceeds 4096");
        budget.check(12L*width*art.height);
        var image=new BufferedImage(width,art.height,BufferedImage.TYPE_INT_ARGB);
        art.draw(image,0);
        return Product.create(id,options,image,bounds,elements(geometry,art,centre,24/extent(bounds),width,art.height,0),map());
    }
    static void expand(List<Geometry> geometry,double[] centre,double[] b) {
        for(var g:geometry) for(int i=0;i<3;i++) {
            double h=Math.max(b[i+3]-centre[i],Math.abs(g.centre[i]-centre[i])+g.half[i]);
            b[i]=centre[i]-h; b[i+3]=centre[i]+h;
        }
    }
    static List<Object> elements(List<Geometry> geometry,Artwork art,double[] centre,double fit,int w,int h,int start) {
        var elements=new ArrayList<Object>();
        for(var g:geometry) {
            Budget.poll();
            double[] lo=new double[3],hi=new double[3],origin=new double[3],angles=Affine.euler(g.axes);
            double[] reconstructed=Affine.rotation(new double[3],angles);
            for(int i=0;i<3;i++) {
                for(int k=0;k<3;k++) require(Math.abs(g.axes[4*i+k]-reconstructed[4*i+k])<1e-6,"Non-rotational transform");
                origin[i]=8+(g.centre[i]-centre[i])*fit;
                lo[i]=origin[i]-g.half[i]*fit;
                hi[i]=origin[i]+g.half[i]*fit;
                require(lo[i]>=-16.00001 && hi[i]<=32.00001,"Native coordinate range");
                lo[i]=Math.max(-16,lo[i]); hi[i]=Math.min(32,hi[i]);
            }
            var faces=map();
            for(int i=0;i<6;i++) {
                var face=g.box.faces()[i];
                if(face==null) continue;
                var value=map("texture","#d","uv",List.of(16*art.uv(face,0)/w,16*(start+art.uv(face,1))/h,
                    16*art.uv(face,2)/w,16*(start+art.uv(face,3))/h));
                if(face.turn()!=0) value.put("rotation",90*face.turn());
                faces.put(Scene.SIDES.get(i),value);
            }
            var element=map("from",values(lo),"to",values(hi),"faces",faces);
            if(Arrays.stream(angles).anyMatch(a->Math.abs(a)>1e-9))
                element.put("rotation",map("origin",values(origin),"x",angles[0],"y",angles[1],"z",angles[2]));
            elements.add(element);
        }
        return elements;
    }
}
