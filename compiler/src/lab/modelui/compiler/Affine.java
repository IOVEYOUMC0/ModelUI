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
}
