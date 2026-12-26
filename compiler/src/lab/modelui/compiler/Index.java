package lab.modelui.compiler;

import java.util.*;
import static lab.modelui.compiler.Data.*;

/** Balanced median tree. Split on the widest centroid axis. Leaf IDs are stable primitive or instance indices. */
final class Index {
    final double[][] boxes;
    final int[] order;
    final int base,leaf;
    final Tape tape;
    int depth;
    Index(Tape tape,int base,double[][] boxes,boolean top) {
        this.tape=tape; this.base=base; this.boxes=boxes;
        order=new int[boxes.length]; leaf=top?1:3;
        for(int i=0;i<order.length;i++) order[i]=i;
    }
    int build(double[] bounds,int first) { return split(0,order.length,bounds,first,0); }
    private double key(int id,int axis) { return boxes[id][axis]+boxes[id][axis+3]; }
    private void select(int l,int h,int m,int axis) {
        while(l<h) {
            Budget.poll();
            int a=l,b=h;
            double pivot=key(order[(l+h)>>>1],axis);
            while(a<=b) {
                while(key(order[a],axis)<pivot) a++;
                while(key(order[b],axis)>pivot) b--;
                if(a<=b) { int tmp=order[a]; order[a++]=order[b]; order[b--]=tmp; }
            }
            if(m<=b) h=b;
            else if(m>=a) l=a; else break;
        }
    }
    private int split(int begin,int end,double[] root,int first,int level) {
        Budget.poll();
        depth=Math.max(depth,level);
        if(end-begin<=leaf) return (end-begin)<<16 | (leaf==1?order[begin]:first+begin);
        double widest=-1; int axis=0;
        for(int k=0;k<3;k++) {
            double lo=Double.POSITIVE_INFINITY,hi=-lo;
            for(int i=begin;i<end;i++) { double v=key(order[i],k); lo=Math.min(lo,v); hi=Math.max(hi,v); }
            if(hi-lo>widest) { widest=hi-lo; axis=k; }
        }
        int mid=(begin+end)>>>1;
        select(begin,end-1,mid,axis);
        int node=tape.alloc(6);
        for(int j=0;j<2;j++) {
            int a=j==0?begin:mid,b=j==0?mid:end,at=node+3*j;
            double[] range=Geometry.empty();
            for(int i=a;i<b;i++) Geometry.union(range,boxes[order[i]]);
            int ref=split(a,b,root,first,level+1);
            for(int i=0;i<3;i++) {
                double step=255/(root[i+3]-root[i]);
                int low=(int)Math.floor((range[i]-root[i])*step-1e-4);
                int high=(int)Math.ceil((range[i+3]-root[i])*step+1e-4);
                tape.data[at]|=Math.clamp(low,0,255)<<(8*i);
                tape.data[at+1]|=Math.clamp(high,0,255)<<(8*i);
            }
            tape.data[at+2]=ref;
        }
        require((node-base)%6==0 && (node-base)/6<65536,"Invalid BVH address");
        return (node-base)/6;
    }
}
