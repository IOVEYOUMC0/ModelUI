package lab.modelui.compiler;

import java.util.*;
import static lab.modelui.compiler.Data.*;

/** One baked orientation per cube, never an object per corner or sample. */
final class Geometry {
    final Scene.Box box;
    final double[] centre=new double[3], half, axes=new double[12];
    final double[] bounds=empty();

    Geometry(Scene.Box box,double[] pose,int at) {
        this.box=box;
        half=box.half();
        Affine.compose(pose,at,box.transform(),0,axes,0);
        for(int i=0;i<3;i++) {
            int r=4*i;
            double x=centre[i]=Affine.dot(axes,r,box.centre());
            double h=Math.abs(axes[r])*half[0]+Math.abs(axes[r+1])*half[1]+Math.abs(axes[r+2])*half[2];
            bounds[i]=x-h; bounds[i+3]=x+h;
        }
    }
    double corner(int row,int bits) {
        double x=centre[row];
        for(int i=0;i<3;i++) x+=axes[row*4+i]*half[i]*((bits&(4>>i))==0?-1:1);
        return x;
    }
    static double[] empty() {
        return new double[]{Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,Double.NEGATIVE_INFINITY,Double.NEGATIVE_INFINITY};
    }
    static void union(double[] dst,double[] src) {
        for(int i=0;i<3;i++) { dst[i]=Math.min(dst[i],src[i]); dst[i+3]=Math.max(dst[i+3],src[i+3]); }
    }
    static double[] mid(double[] b) {
        return new double[]{(b[0]+b[3])/2,(b[1]+b[4])/2,(b[2]+b[5])/2};
    }
    static double extent(double[] b) { return Math.max(b[3]-b[0],Math.max(b[4]-b[1],b[5]-b[2]))/2; }
    static List<Geometry> rest(Scene scene) {
        var pose=new Animation.Pose(scene);
        Animation.select(scene,map("animation","static")).getFirst().pose(scene,0,pose);
        return scene.boxes.stream().map(b->new Geometry(b,pose.matrix,12*b.bone())).toList();
    }
}
