package lab.modelui.compiler;

import java.util.Arrays;
import static lab.modelui.compiler.Data.*;

/** Every index is a texel address relative to row 2. Low byte = red. */
final class Tape {
    int[] data=new int[1024];
    int size;
    int alloc(int n) {
        int at=size;
        require(n>=0 && n<=1024*1024-size,"Tile exceeds 1024²");
        size+=n;
        if(size>data.length) data=Arrays.copyOf(data,Math.min(1024*1024,Math.max(size,2*data.length)));
        return at;
    }
    static int rgb(int x,int y,int z) {
        require((x|y|z)>>>8==0,"RGB overflow");
        return x|y<<8|z<<16;
    }
    static int word(double x,double scale) {
        int v=round(x*scale)+32768;
        require(Double.isFinite(x) && v>=0 && v<65536,"Fixed-point overflow");
        return v;
    }
    static void vector(int[] out,int at,double x,double y,double z,double scale) {
        int a=word(x,scale),b=word(y,scale),c=word(z,scale);
        out[at]=rgb(a>>8,b>>8,c>>8);
        out[at+1]=rgb(a&255,b&255,c&255);
    }
    void bounds(int at,double[] box) {
        vector(data,at,box[0],box[1],box[2],512);
        vector(data,at+2,box[3],box[4],box[5],512);
    }
    void quaternion(int at,double[] m) { quaternion(data,at,m,null,0); }
    static void quaternion(int[] data,int at,double[] m,double[] decoded,int offset) {
        double[] q={1+m[0]-m[5]-m[10],1-m[0]+m[5]-m[10],1-m[0]-m[5]+m[10],1+m[0]+m[5]+m[10]};
        int largest=0;
        for(int i=1;i<4;i++) if(q[i]>q[largest]) largest=i;
        double denom=2*Math.sqrt(q[largest]);
        if(largest==3) {
            q[0]=(m[9]-m[6])/denom; q[1]=(m[2]-m[8])/denom; q[2]=(m[4]-m[1])/denom;
        } else {
            int i=largest,j=(i+1)%3,k=(i+2)%3;
            q[j]=(m[4*j+i]+m[4*i+j])/denom;
            q[k]=(m[4*k+i]+m[4*i+k])/denom;
            q[3]=(m[4*k+j]-m[4*j+k])/denom;
        }
        long packed=(long)largest<<45;
        double sum=0;
        for(int i=0,b=0;i<4;i++) if(i!=largest) {
            int v=Math.clamp(round(q[i]*23169)+16384,0,32767);
            packed|=(long)v<<b;
            if(decoded!=null) {
                double x=decoded[offset+i]=(v-16384)/23169.;
                sum+=x*x;
            }
            b+=15;
        }
        if(decoded!=null) decoded[offset+largest]=Math.sqrt(Math.max(0,1-sum));
        data[at]=(int)packed&0xffffff; data[at+1]=(int)(packed>>24);
    }
}
