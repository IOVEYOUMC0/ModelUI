package lab.modelui.compiler;

/** Rz Ry Rx about an author-space pivot. Scratch storage may be reused between samples. */
public final class Affine {
    private Affine() {}
    public static final int STRIDE=12;
    public static double[] rotation(double[] pivot,double[] angles) {
        double[] m=new double[12];
        set(m,0,pivot,angles,0,null);
        return m;
    }
    static void set(double[] m,int at,double[] p,double[] a,int offset,double[] state) {
        double x=Math.toRadians(a[offset]), y=Math.toRadians(a[offset+1]), z=Math.toRadians(a[offset+2]);
        double cx=Math.cos(x),sx=Math.sin(x),cy=Math.cos(y),sy=Math.sin(y),cz=Math.cos(z),sz=Math.sin(z);
        m[at]=cz*cy; m[at+1]=cz*sy*sx-sz*cx; m[at+2]=cz*sy*cx+sz*sx;
        m[at+4]=sz*cy; m[at+5]=sz*sy*sx+cz*cx; m[at+6]=sz*sy*cx-cz*sx;
        m[at+8]=-sy; m[at+9]=cy*sx; m[at+10]=cy*cx;
        for(int i=0;i<3;i++) {
            int r=at+4*i;
            double t=p[i]+(state==null?0:state[offset+3+i]);
            for(int j=0;j<3;j++) {
                if(state!=null) m[r+j]*=state[offset+6+j];
                t-=m[r+j]*p[j];
            }
            m[r+3]=t;
        }
    }
    public static void compose(double[] a,int i,double[] b,int j,double[] out,int k) {
        for(int r=0;r<3;r++,i+=4,k+=4)
            for(int c=0;c<4;c++)
                out[k+c]=a[i]*b[j+c]+a[i+1]*b[j+c+4]+a[i+2]*b[j+c+8]+(c==3?a[i+3]:0);
    }
    public static double dot(double[] m,int at,double[] p) {
        return m[at]*p[0]+m[at+1]*p[1]+m[at+2]*p[2]+m[at+3];
    }
    static double[] euler(double[] r) {
        double y=Math.asin(Math.clamp(-r[8],-1,1)),x,z;
        if(Math.abs(Math.cos(y))<1e-8) { x=0; z=Math.atan2(-r[1],r[5]); }
        else { x=Math.atan2(r[9],r[10]); z=Math.atan2(r[4],r[0]); }
        return new double[]{Math.toDegrees(x),Math.toDegrees(y),Math.toDegrees(z)};
    }
    static void global(double[] world,int p,double[] m,double[] pivot,double[] state,int offset) {
        double[] frame=new double[9];
        double dot=0;
        for(int j=0;j<2;j++) {
            double norm=0;
            for(int r=0;r<3;r++) {
                double v=frame[3*j+r]=world[p+4*r+j]-dot*frame[r];
                norm+=v*v;
            }
            double s=(j==0 && TrackEncoder.det(world,p)<0?-1:1)/Math.max(1e-12,Math.sqrt(norm));
            for(int r=0;r<3;r++) frame[3*j+r]*=s;
            if(j==0) for(int r=0;r<3;r++) dot+=frame[r]*world[p+4*r+1];
        }
        for(int i=0;i<3;i++) {
            int a=(i+1)%3,b=(i+2)%3;
            frame[6+i]=frame[a]*frame[3+b]-frame[b]*frame[3+a];
        }
        for(int c=0;c<3;c++) {
            double x=m[c],y=m[4+c],z=m[8+c];
            for(int r=0;r<3;r++) m[4*r+c]=frame[3*r]*x+frame[3*r+1]*y+frame[3*r+2]*z;
        }
        for(int r=0;r<3;r++) m[4*r+3]=pivot[r]+state[offset+3+r]
            -m[4*r]*pivot[0]-m[4*r+1]*pivot[1]-m[4*r+2]*pivot[2];
    }
    private static double[] quaternion(Molang.Expr[] key,double t,double life) {
        double x=Math.toRadians(key[0].at(t,life))/2,y=Math.toRadians(key[1].at(t,life))/2,z=Math.toRadians(key[2].at(t,life))/2;
        double a=Math.sin(x),b=Math.sin(y),c=Math.sin(z),d=Math.cos(x),e=Math.cos(y),f=Math.cos(z);
        return new double[]{a*e*f-d*b*c,d*b*f+a*e*c,d*e*c-a*b*f,d*e*f+a*b*c};
    }
    static void slerp(double[] base,Molang.Expr[] a,Molang.Expr[] b,double t,double life,double f,double[] state,int offset) {
        double[] q=quaternion(a,t,life),r=quaternion(b,t,life);
        double dot=0;
        for(int i=0;i<4;i++) dot+=q[i]*r[i];
        double theta=Math.acos(Math.min(1,Math.abs(dot)));
        double l=theta<1e-9?1-f:Math.sin((1-f)*theta)/Math.sin(theta);
        double h=Math.copySign(theta<1e-9?f:Math.sin(f*theta)/Math.sin(theta),dot);
        for(int i=0;i<4;i++) q[i]=q[i]*l+r[i]*h;
        double x=q[0],y=q[1],z=q[2],w=q[3];
        double[] m={1-2*(y*y+z*z),2*(x*y-z*w),2*(x*z+y*w),0,
            2*(x*y+z*w),1-2*(x*x+z*z),2*(y*z-x*w),0,
            2*(x*z-y*w),2*(y*z+x*w),1-2*(x*x+y*y),0};
        double[] out=new double[12];
        compose(rotation(new double[3],base),0,m,0,out,0);
        System.arraycopy(euler(out),0,state,offset,3);
    }
}
