package lab.modelui.compiler;

import java.awt.image.BufferedImage;
import java.util.*;
import static lab.modelui.compiler.Data.*;

/** Item JSON is shared by pure vanilla packs and gallery packs. All world dimensions are in blocks. */
public record Product(BufferedImage image,Map<String,Object> item,Map<String,Object> model,Map<String,Object> report) {
    static List<Object> worldBounds(double[] bounds,Map<String,Object> options) {
        var world=sub(options,"world");
        double scale=get(world,"scale",1);
        require(scale>=.01 && scale<=64 && !flag(world,"stretch",false),"Unsupported world scale or stretch");
        double[] origin=xyz(world,"origin");
        var out=new ArrayList<Object>();
        for(int k=0;k<2;k++) {
            double[] side=new double[3];
            for(int i=0;i<3;i++) side[i]=(bounds[k*3+i]-origin[i])*scale/16;
            out.add(values(side));
        }
        return out;
    }
    static Product create(String id,Map<String,Object> options,BufferedImage image,double[] bounds,
                          List<Object> elements,Map<String,Object> report) {
        String sprite="modelui:item/"+id;
        var world=worldBounds(bounds,options);
        double[] lo=vec(world.get(0),3),hi=vec(world.get(1),3),mid=new double[3],half=new double[3];
        double scale=0;
        for(int i=0;i<3;i++) {
            half[i]=(hi[i]-lo[i])/2;
            scale=Math.max(scale,half[i]*2/3);
            mid[i]=(lo[i]+hi[i])*.5*(i==1?1:-1);
        }
        var transform=map("translation",List.of(.5+mid[0]+scale/2,.5+mid[1]-scale/2,.5+mid[2]+scale/2),
            "left_rotation",List.of(0,1,0,0),"scale",List.of(scale,scale,scale),"right_rotation",List.of(0,0,0,1));
        var model=map("type","minecraft:model","model",sprite,"transformation",transform,
            "tints",List.of(map("type","minecraft:custom_model_data","index",0,"default",0)));
        var display=map();
        String[] keys={"gui","fixed","ground","head","thirdperson_righthand","thirdperson_lefthand","firstperson_righthand","firstperson_lefthand"};
        double[][] places={{20,30,0,0},{0,180,.75,0},{0,0,.4,2},{0,180,1,4},{75,225,.5,2.5},{75,225,.5,2.5},{0,-25,.45,3},{0,-25,.45,3}};
        for(int i=0;i<keys.length;i++) {
            double[] p=places[i],move=new double[3];
            double[] r=Affine.rotation(new double[3],new double[]{-p[0],-p[1],0});
            double size=0;
            for(int k=0;k<2;k++) size=Math.max(size,Math.abs(r[k])*half[0]+Math.abs(r[k+4])*half[1]+Math.abs(r[k+8])*half[2]);
            double s=Math.min(4,i==0?.46/size:p[2]/(3*scale));
            for(int k=0;k<3;k++) move[k]=Math.clamp((k==1?p[3]:0)-16*s*(r[k]*mid[0]+r[k+4]*mid[1]+r[k+8]*mid[2]),-80,80);
            var entry=map("rotation",List.of(p[0],p[1],0),"scale",List.of(s,s,s),"translation",values(move));
            var custom=sub(sub(sub(options,"world"),"display"),keys[i]);
            for(var value:custom.entrySet()) {
                Object v=value.getValue();
                if(v instanceof Number && value.getKey().equals("scale")) v=List.of(v,v,v);
                require(entry.containsKey(value.getKey()),"Unknown display override");
                entry.put(value.getKey(),values(vec(v,3)));
            }
            display.put(keys[i],entry);
        }
        report.put("world_bounds",world);
        return new Product(image,map("model",model),map("textures",map("d",sprite,"particle",sprite),
            "display",display,"elements",elements),report);
    }
}
