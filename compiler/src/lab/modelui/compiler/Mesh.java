package lab.modelui.compiler;

import java.awt.image.BufferedImage;
import java.util.*;
import static lab.modelui.compiler.Data.*;
import static lab.modelui.compiler.RayTile.put;
import static lab.modelui.compiler.Tape.*;

/** A 4x6 descriptor rectangle for each face, matching raster.glsl's south/east carrier pair. */
final class Mesh {
    static Map<String,Object> uv(double x,double y,int w,int h) {
        return map("texture","#d","tintindex",0,"uv",List.of(x*16/w,y*16/h,(x+1)*16/w,(y+1)*16/h));
    }
    static List<Object> write(List<Geometry> geometry,Artwork art,BufferedImage image,int start,int lighting,double[] centre,double fit) {
        int width=image.getWidth(),height=image.getHeight();
        List<Object> elements=new ArrayList<>();
        int[] dx={0,1,1,0},dy={0,0,1,1},basis={7,6,4,5};
        int[] local=new int[3],p=new int[3],normal=new int[3];
        for(var g:geometry) for(int side=0;side<g.faces.length;side++) {
            Budget.poll();
            var face=g.faces[side];
            if(face==null) continue;
            require(art.book[face.image()]==0,"Mesh requires static textures");
            int x=elements.size()%(width/4)*4,y=start+6*(elements.size()/(width/4));
            int axis=side/2,sign=1-2*(side%2);
            if(g.triangle()) RayTile.normal(g.vertices,normal);
            else for(int i=0;i<3;i++) normal[i]=round(127*g.axes[4*i+axis]*sign)+128;
            for(int j=0;j<4;j++) {
                int rx=2*(j%2),ry=2+2*(j/2),tx=x+dx[j],ty=y+dy[j];
                put(image,tx,ty,0xd3a500|((g.glow?3:lighting)<<6)|((ry-dy[j]+3)<<3)|(rx-dx[j]+3));
                put(image,tx+2,ty,0xd3b500|basis[j]);
                local[axis]=sign;
                local[(axis+1)%3]=2*(sign>0?dx[j]:dy[j])-1;
                local[(axis+2)%3]=2*(sign>0?dy[j]:dx[j])-1;
                int bits=(local[0]>0?4:0)|(local[1]>0?2:0)|(local[2]>0?1:0);
                if(g.triangle()) bits=Math.min(j,2);
                for(int i=0;i<3;i++) p[i]=word(8+(g.corner(i,bits)-centre[i])*fit,512);
                int u=axis==0?-sign*local[2]:axis==1?local[0]:sign*local[0],v=axis==1?sign*local[2]:-local[1];
                for(int i=0;i<face.turn();i++) { int a=u;u=v;v=-a; }
                int du=(int)art.uv(face,g.triangle()?2*(j%3):u<0?0:2)-tx+1024;
                int dv=height-1-art.height+(int)art.uv(face,g.triangle()?2*(j%3)+1:v<0?1:3)-ty+1024;
                require((du|dv)>>>11==0,"Mesh UV offset");
                put(image,x+rx,y+ry,rgb(p[0]>>8,p[0]&255,p[1]>>8));
                put(image,x+rx,y+ry+1,rgb(p[1]&255,p[2]>>8,p[2]&255));
                put(image,x+rx+1,y+ry,rgb(du&255,dv&255,(du>>8)|(dv>>8)<<3));
                put(image,x+rx+1,y+ry+1,rgb(normal[0],normal[1],normal[2]));
            }
            elements.add(map("from",Collections.nCopies(3,7.99),"to",Collections.nCopies(3,8.01),"shade",false,
                "faces",map("south",uv(x+.5,y+.5,width,height),"east",uv(x+2.5,y+.5,width,height))));
        }
        return elements;
    }
}
