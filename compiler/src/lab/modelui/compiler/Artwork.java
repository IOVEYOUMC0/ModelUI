package lab.modelui.compiler;

import java.awt.image.*;
import static lab.modelui.compiler.Data.*;

/** One cropped island per material. Edge extrusion is applied only to static artwork. */
final class Artwork {
    final Scene scene;
    final int[] x,y,w,h,book,canonical;
    boolean partial;
    int height,width;
    private final int pad;
    Artwork(Scene scene,int pad) {
        this.scene=scene; this.pad=pad;
        int n=scene.textures.size(),page=0;
        canonical=new int[n]; x=new int[n]; y=new int[n]; w=new int[n]; h=new int[n]; book=new int[n];
        java.util.Arrays.fill(x,Integer.MAX_VALUE);
        java.util.Arrays.fill(y,Integer.MAX_VALUE);
        var faces=new java.util.ArrayList<Scene.Face>();
        for(var box:scene.boxes) for(var f:box.faces()) if(f!=null) faces.add(f);
        for(var tri:scene.triangles) faces.add(tri.face());
        for(var f:faces) {
            int i=f.image(); double[] uv=f.uv();
            Scene.Texture t=scene.textures.get(i);
            for(int j=0;j<uv.length;j+=2) {
                x[i]=Math.min(x[i],Math.min(t.pixels().getWidth()-1,(int)uv[j]));
                y[i]=Math.min(y[i],Math.min(t.pixels().getHeight()/t.frames()-1,(int)uv[j+1]));
                w[i]=Math.max(w[i],(int)Math.ceil(uv[j]));
                h[i]=Math.max(h[i],(int)Math.ceil(uv[j+1]));
            }
        }
        for(int i=0;i<n;i++) if(x[i]!=Integer.MAX_VALUE) {
            w[i]=Math.max(1,w[i]-x[i]); h[i]=Math.max(1,h[i]-y[i]);
            var t=scene.textures.get(i);
            canonical[i]=i;
            for(int j=0;j<i;j++) if(w[j]>0 && x[i]==x[j] && y[i]==y[j] && w[i]==w[j] && h[i]==h[j]
                && t.frames()==scene.textures.get(j).frames() && t.fps()==scene.textures.get(j).fps()
                && same(t.pixels(),scene.textures.get(j).pixels())) {
                canonical[i]=canonical[j]; book[i]=book[j]; break;
            }
            if(canonical[i]!=i) continue;
            if(t.frames()>1) book[i]=++page;
            width=Math.max(width,w[i]+2*pad);
            height+=h[i]*t.frames()+2*pad;
        }
        require(page<=3 && width>0,"Invalid artwork or too many flipbooks");
    }
    private static boolean same(BufferedImage a,BufferedImage b) {
        if(a.getWidth()!=b.getWidth() || a.getHeight()!=b.getHeight()) return false;
        for(int j=0;j<a.getHeight();j++) {
            Budget.poll();
            for(int i=0;i<a.getWidth();i++)
                if(a.getRGB(i,j)!=b.getRGB(i,j)) return false;
        }
        return true;
    }
    private long inspected;
    int alpha(Scene.Face face) {
        var t=scene.textures.get(face.image());
        var src=t.pixels();
        int fh=src.getHeight()/t.frames(),x0=src.getWidth()-1,y0=fh-1,x1=0,y1=0;
        for(int k=0;k<face.uv().length;k+=2) {
            x0=Math.min(x0,(int)face.uv()[k]); y0=Math.min(y0,(int)face.uv()[k+1]);
            x1=Math.max(x1,(int)Math.ceil(face.uv()[k]));
            y1=Math.max(y1,(int)Math.ceil(face.uv()[k+1]));
        }
        x1=Math.max(x0+1,x1); y1=Math.max(y0+1,y1);
        inspected+=(long)(x1-x0)*(y1-y0)*t.frames();
        require(inspected<=128L<<20,"Texture inspection budget exceeded");
        int flags=2;
        for(int f=0;f<t.frames();f++) for(int row=y0;row<y1;row++) {
            Budget.poll();
            for(int col=x0;col<x1;col++) {
                int a=src.getRGB(col,row+f*fh)>>>24;
                if(a>0 && a<255) return 1;
                if(a==0) flags=0;
            }
        }
        return flags;
    }
    void draw(BufferedImage out,int start) {
        int cursor=0;
        for(int i=0;i<w.length;i++) if(w[i]>0) {
            var t=scene.textures.get(i);
            if(canonical[i]!=i) {
                x[i]=x[canonical[i]]; y[i]=y[canonical[i]];
                continue;
            }
            BufferedImage src=t.pixels();
            for(int v=-pad;v<h[i]*t.frames()+pad;v++) {
                Budget.poll();
                int row=Math.clamp(v,0,h[i]*t.frames()-1);
                int sy=y[i]+row%h[i]+row/h[i]*(src.getHeight()/t.frames());
                for(int u=-pad;u<w[i]+pad;u++) {
                    int pixel=src.getRGB(x[i]+Math.clamp(u,0,w[i]-1),sy);
                    int alpha=pixel>>>24;
                    partial|=alpha>0 && alpha<255;
                    out.setRGB(u+pad,start+cursor+v+pad,pixel);
                }
            }
            x[i]=pad-x[i]; y[i]=cursor+pad-y[i];
            cursor+=h[i]*t.frames()+2*pad;
        }
    }
    double uv(Scene.Face face,int component) {
        int i=face.image();
        double value=face.uv()[component];
        if(face.uv().length==4 && value==face.uv()[component^2]) {
            var t=scene.textures.get(i);
            int size=component%2==0?t.pixels().getWidth():t.pixels().getHeight()/t.frames();
            value=Math.min(size-1,Math.floor(value))+.5;
        }
        return value+(component%2==0?x[i]:y[i]);
    }
}
