package lab.modelui.compiler;

import java.util.*;
import static lab.modelui.compiler.Data.*;
import static lab.modelui.compiler.Tape.*;

/** Fit uniform intervals against decoded v5 poses, including the shader's nlerp and hold bits. */
final class TrackEncoder {
    private final MotionTable motion;
    private final Tape tape;
    private final Map<java.nio.IntBuffer,Integer> shared=new HashMap<>();
    private final double[] matrix=new double[12],rot=new double[12];
    private double[] decoded,quat,blend,freeze;
    private int[] words;
    private boolean rigid;
    private int step,scale;
    int stored;

    TrackEncoder(MotionTable motion,Tape tape) {
        this.motion=motion;
        this.tape=tape;
    }
    private void prepare(int n) {
        if(words!=null && words.length>=8*n) return;
        words=new int[8*n];
        decoded=new double[13*n];
        quat=new double[4*n];
        blend=new double[n];
        freeze=new double[n];
    }
    static double det(double[] a,int k) {
        return a[k]*(a[k+5]*a[k+10]-a[k+6]*a[k+9])
            +a[k+1]*(a[k+6]*a[k+8]-a[k+4]*a[k+10])
            +a[k+2]*(a[k+4]*a[k+9]-a[k+5]*a[k+8]);
    }
    private static boolean rigid(double[] a,int k) {
        if(det(a,k)<=0) return false;
        for(int i=0;i<3;i++) for(int j=i;j<3;j++) {
            double v=a[k+i]*a[k+j]+a[k+i+4]*a[k+j+4]+a[k+i+8]*a[k+j+8];
            if(Math.abs(v-(i==j?1:0))>1e-8) return false;
        }
        return true;
    }
    private void encode(double[] a,int k,int i) {
        int at=i*step,d=13*i;
        for(int r=0;r<3;r++) {
            int j=4*r+3;
            double x=(a[k+j]-motion.centre[r])*motion.unit;
            decoded[d+j]=(word(x,512)-32768)/512.;
            if(!rigid) {
                int p=k+j-3;
                vector(words,at+2+2*r,a[p],a[p+1],a[p+2],scale);
                for(int c=0;c<3;c++) {
                    int v=word(a[p+c],scale);
                    if(r==2 && c==2) v&=~1;
                    decoded[d+4*r+c]=(v-32768)/(double)scale;
                }
            }
        }
        if(rigid) {
            System.arraycopy(a,k,matrix,0,12);
            quaternion(words,at+2,matrix,quat,4*i);
        } else words[at+7]&=~(1<<16);
        vector(words,at,decoded[d+3],decoded[d+7],decoded[d+11],512);
        decoded[d+12]=a[k+12];
        if(a[k+12]==0) words[at]=0xffffff;
    }
    private void interpolate(int i,int j,double f) {
        int a=i*13,b=j*13;
        for(int k=0;k<12;k++) matrix[k]=decoded[a+k]+f*(decoded[b+k]-decoded[a+k]);
        if(!rigid) return;
        double dot=0,n=0;
        for(int k=0;k<4;k++) dot+=quat[4*i+k]*quat[4*j+k];
        for(int k=0;k<4;k++) {
            double v=rot[k]=(1-f)*quat[4*i+k]+Math.copySign(f,dot)*quat[4*j+k];
            n+=v*v;
        }
        double x=rot[0],y=rot[1],z=rot[2],w=rot[3],s=2/n;
        matrix[0]=1-s*(y*y+z*z); matrix[1]=s*(x*y-z*w); matrix[2]=s*(x*z+y*w);
        matrix[4]=s*(x*y+z*w); matrix[5]=1-s*(x*x+z*z); matrix[6]=s*(y*z-x*w);
        matrix[8]=s*(x*z-y*w); matrix[9]=s*(y*z+x*w); matrix[10]=1-s*(x*x+y*y);
    }
    // Exact max L-infinity displacement of the local AABB, without allocating its corners.
    private double error(double[] src,int k,double[] box,int i,int j,double f) {
        interpolate(i,j,f);
        boolean shown=decoded[i*13+12]!=0 && (rigid || Math.abs(det(matrix,0))>1e-6);
        boolean visible=src[k+12]!=0 && Math.abs(det(src,k))>1e-6;
        if(shown!=visible) return Double.POSITIVE_INFINITY;
        if(!shown) return 0;
        double worst=0;
        for(int r=0;r<3;r++) {
            int p=4*r;
            double lo=matrix[p+3]-(src[k+p+3]-motion.centre[r])*motion.unit,hi=lo;
            for(int c=0;c<3;c++) {
                double delta=matrix[p+c]-src[k+p+c];
                double x=box[c]*delta,y=box[c+3]*delta;
                lo+=Math.min(x,y); hi+=Math.max(x,y);
            }
            worst=Math.max(worst,Math.max(-lo,hi));
        }
        return worst;
    }
    private void bounds(double[] range,double[] box,int n) {
        for(int i=0;i<=n;i++) {
            if(decoded[13*i+12]==0) continue;
            interpolate(i,i,0);
            // Affine interpolation is inside the endpoint hull. For nlerp enclose the
            // whole arc by padding both endpoints with a bound on the chord deviation.
            double pad=.01;
            if(rigid) for(int j=Math.max(0,i-1);j<=Math.min(i+1,n);j++) {
                double dot=0,radius=0;
                for(int k=0;k<4;k++) dot+=quat[i*4+k]*quat[j*4+k];
                for(int k=0;k<3;k++) radius+=Math.pow(Math.max(-box[k],box[k+3]),2);
                pad=Math.max(pad,.01+Math.sqrt(radius)*4*(1-Math.min(1,Math.abs(dot))));
            }
            for(int r=0;r<3;r++) {
                double lo=matrix[4*r+3],hi=lo;
                for(int c=0;c<3;c++) {
                    double x=matrix[4*r+c]*box[c],y=matrix[4*r+c]*box[c+3];
                    lo+=Math.min(x,y); hi+=Math.max(x,y);
                }
                range[r]=Math.min(range[r],lo-pad);
                range[r+3]=Math.max(range[r+3],hi+pad);
            }
        }
    }
    void fit(int entry,double[] src,int g,int grid,double[] times,double[] range) {
        int stride=motion.scratch.length,start=g*13;
        var group=motion.groups.get(g);
        double[] box=group.local;
        prepare(grid/2+1);
        rigid=true;
        boolean hidden=true;
        for(int k=start;k<src.length;k+=stride) {
            if(src[k+12]!=0) hidden=false;
            rigid&=rigid(src,k);
        }
        if(hidden) { tape.data[entry+1]=15<<12; return; }
        step=rigid?4:8;
        scale=4096>>motion.shift;
        for(int n=0;n<=Math.min(grid/2,4095);n++) {
            if(n!=0 && grid%(2*n)!=0) continue;
            motion.budget.check();
            for(int i=0;i<=n;i++) encode(src,start+(n==0?0:i*(grid/n))*stride,i);
            Arrays.fill(blend,0,n+1,0);
            Arrays.fill(freeze,0,n+1,0);
            double worst=0;
            for(int k=0;k<times.length;k++) {
                if((k&1023)==0) motion.budget.check();
                double u=times[k]*n;
                int i=(int)Math.floor(u+1e-12),j=Math.min(n,i+1);
                int at=start+k*stride;
                double held=error(src,at,box,i,i,0);
                freeze[i]=Math.max(freeze[i],held);
                double e=decoded[j*13+12]==0?Double.POSITIVE_INFINITY:
                    error(src,at,box,i,j,Math.max(0,u-i));
                blend[i]=Math.max(blend[i],e);
                worst=Math.max(worst,Math.min(freeze[i],blend[i]));
                if(worst>motion.tolerance) break;
            }
            if(worst>motion.tolerance) continue;
            for(int i=0;i<n;i++) if(freeze[i]<blend[i])
                words[(i+1)*step-1]|=rigid?1<<23:1<<16;
            motion.worst=Math.max(motion.worst,worst);
            bounds(range,box,n);
            int size=(n+1)*step;
            var key=java.nio.IntBuffer.wrap(words,0,size);
            Integer address=shared.get(key);
            if(address==null) {
                address=tape.alloc(size);
                System.arraycopy(words,0,tape.data,address,size);
                shared.put(java.nio.IntBuffer.wrap(tape.data,address,size),address);
                stored+=n+1;
            }
            tape.data[entry]=address;
            tape.data[entry+1]=n|((rigid?1:2)<<12);
            return;
        }
        throw new IllegalArgumentException("Cannot represent bone "+group.bone+
            " at tolerance "+motion.tolerance+" (check jump alignment, visibility or fixed-point precision)");
    }
}
