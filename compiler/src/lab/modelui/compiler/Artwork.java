package lab.modelui.compiler;

import java.awt.image.*;
import static lab.modelui.compiler.Data.*;

/** One cropped island per material. Edge extrusion is applied only to static artwork. */
final class Artwork {
    final Scene scene;
    final int[] x,y,w,h,book;
    boolean partial;
    int height,width;
    private final int pad;
    Artwork(Scene scene,int pad) {
        this.scene=scene; this.pad=pad;
        int n=scene.textures.size(),page=0;
        x=new int[n]; y=new int[n]; w=new int[n]; h=new int[n]; book=new int[n];
        java.util.Arrays.fill(x,Integer.MAX_VALUE);
        java.util.Arrays.fill(y,Integer.MAX_VALUE);
        for(var box:scene.boxes) for(var f:box.faces()) if(f!=null) {
            int i=f.image(); double[] uv=f.uv();
            Scene.Texture t=scene.textures.get(i);
            for(int j=0;j<4;j+=2) {
                x[i]=Math.min(x[i],Math.min(t.pixels().getWidth()-1,(int)uv[j]));
                y[i]=Math.min(y[i],Math.min(t.pixels().getHeight()/t.frames()-1,(int)uv[j+1]));
                w[i]=Math.max(w[i],(int)Math.ceil(uv[j]));
                h[i]=Math.max(h[i],(int)Math.ceil(uv[j+1]));
            }
        }
        for(int i=0;i<n;i++) if(x[i]!=Integer.MAX_VALUE) {
            w[i]=Math.max(1,w[i]-x[i]); h[i]=Math.max(1,h[i]-y[i]);
            var t=scene.textures.get(i);
            if(t.frames()>1) book[i]=++page;
            width=Math.max(width,w[i]+2*pad);
            height+=h[i]*t.frames()+2*pad;
        }
        require(page<=3 && width>0,"Invalid artwork or too many flipbooks");
    }
    void draw(BufferedImage out,int start) {
        int cursor=0;
        for(int i=0;i<w.length;i++) if(w[i]>0) {
            var t=scene.textures.get(i);
            BufferedImage src=t.pixels();
            for(int v=-pad;v<h[i]*t.frames()+pad;v++) {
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
        return face.uv()[component]+(component%2==0?x[i]:y[i]);
    }
}
