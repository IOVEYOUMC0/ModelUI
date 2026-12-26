package lab.modelui.compiler;

import java.util.*;
import static lab.modelui.compiler.Data.*;
import static lab.modelui.compiler.Geometry.*;

/** Group descendants of one driven ancestor. Geometry is baked in the rest frame.
 * Every window uses a uniform grid selected against a denser oracle and authored keys.
 * A single conservative top-level tree is shared by all windows of a clip. */
final class MotionTable {
    static final class Group {
        final int bone;
        final List<Geometry> parts=new ArrayList<>();
        final double[] restBounds=empty(),local=empty(),inverse=new double[12];
        double[] origin;
        Group(int bone) { this.bone=bone; }
        void prepare(double[] bind) {
            origin=mid(restBounds);
            if(bone<0) return;
            int a=12*bone;
            for(int i=0;i<3;i++) for(int j=0;j<3;j++) {
                double r=inverse[4*i+j]=bind[a+4*j+i];
                inverse[4*i+3]+=r*(origin[j]-bind[a+4*j+3]);
            }
        }
    }
    final Scene scene;
    final List<Group> groups;
    final List<Animation> clips;
    final double[] bounds=empty(),centre;
    final double unit,tolerance,span;
    final Budget budget;
    final Animation.Pose pose;
    final double[] scratch;
    int samples,depth;
    double worst;
    MotionTable(Scene scene,List<Geometry> geometry,Map<String,Object> options,Budget budget) {
        this.scene=scene; this.budget=budget;
        pose=new Animation.Pose(scene);
        clips=Animation.select(scene,options);
        tolerance=get(options,"tolerance",.05);
        span=get(options,"window",clips.stream().anyMatch(c->c.length>4)?.5:.25);
        require(span>=.1 && span<=10 && tolerance>=.002 && tolerance<=1,"Invalid window or tolerance");
        int[] group=new int[scene.bones.size()];
        for(int i=0;i<group.length;i++) {
            int p=scene.bones.get(i).parent();
            group[i]=p<0?-1:group[p];
            for(var c:clips) if(c.moves(i)) group[i]=i;
        }
        var byBone=new LinkedHashMap<Integer,Group>();
        for(var g:geometry) {
            var set=byBone.computeIfAbsent(group[g.box.bone()],Group::new);
            set.parts.add(g); union(set.restBounds,g.bounds);
        }
        groups=List.copyOf(byBone.values());
        Animation.select(scene,map("animation","static")).getFirst().pose(scene,0,pose);
        for(var g:groups) g.prepare(pose.matrix);
        scratch=new double[groups.size()*13];
        for(var clip:clips) {
            int n=(int)Math.ceil(clip.length*96);
            require(n<=100000 && (long)n*scene.bones.size()<=8_000_000,"Animation sample budget exceeded");
            for(int k=0;k<=n;k++) measure(clip,n==0?0:k*clip.length/n);
            for(double key:clip.knots()) measure(clip,key);
        }
        require(Double.isFinite(bounds[0]),"No visible geometry");
        centre=mid(bounds);
        double reach=Math.max(.001,extent(bounds));
        for(Group g:groups) {
            if(g.bone<0) g.origin=centre;
            reach=Math.max(reach,extent(g.restBounds));
            for(var part:g.parts) for(double h:part.half) reach=Math.max(reach,h);
        }
        unit=60/reach;
    }
    private void evaluate(Animation clip,double t,double[] dst,int k) {
        budget.check();
        clip.pose(scene,t,pose);
        samples++;
        for(Group g:groups) {
            if(g.bone<0) {
                dst[k]=dst[k+5]=dst[k+10]=1;
                for(int i=0;i<3;i++) dst[k+4*i+3]=g.origin[i];
            } else Affine.compose(pose.matrix,12*g.bone,g.inverse,0,dst,k);
            dst[k+12]=g.bone<0 || pose.shown[g.bone]?1:0;
            k+=13;
        }
    }
    private void measure(Animation clip,double t) {
        evaluate(clip,t,scratch,0);
        for(int k=0;k<scratch.length;k+=13) {
            if(scratch[k+12]==0) continue;
            Group g=groups.get(k/13);
            for(var part:g.parts) for(int i=0;i<3;i++) {
                int r=k+4*i;
                double centre=scratch[r+3],half=0;
                for(int j=0;j<3;j++) {
                    centre+=scratch[r+j]*(part.centre[j]-g.origin[j]);
                    double axis=0;
                    for(int a=0;a<3;a++) axis+=scratch[r+a]*part.axes[4*a+j];
                    half+=Math.abs(axis)*part.half[j];
                }
                bounds[i]=Math.min(bounds[i],centre-half);
                bounds[i+3]=Math.max(bounds[i+3],centre+half);
            }
        }
    }
    private static void align(double[] range) {
        for(int i=0;i<3;i++) {
            range[i]=Math.floor(range[i]*512)/512;
            range[i+3]=Math.ceil(range[i+3]*512)/512;
        }
    }
    private double error(double[] grid,int g,int n,int count) {
        double max=0;
        double radius=extent(groups.get(g).restBounds);
        int stride=scratch.length, step=n/count;
        for(int i=0;i<n;i++) {
            int a=(i/step)*step*stride+13*g, b=a+step*stride, here=i*stride+13*g;
            double f=(double)(i%step)/step;
            if(grid[here+12]!=grid[a+12]) return Double.POSITIVE_INFINITY;
            if(grid[a+12]==0) continue;
            if(grid[b+12]==0) f=0;
            for(int j=0;j<12;j+=4) {
                double delta=0;
                for(int k=j;k<j+4;k++) delta+=Math.abs(grid[here+k]-grid[a+k]-(grid[b+k]-grid[a+k])*f)*(k==j+3?1:radius);
                max=Math.max(max,delta*unit);
            }
        }
        return max;
    }
    private void track(Tape tape,int entry,double[] grid,int g,int n,double[] range,
                       Animation clip,double windowStart,double sampleStep) {
        var group=groups.get(g);
        int stride=scratch.length;
        // Sample at the oracle rate. The shader interpolates rigid tracks by unit quaternion
        // slerp and affine tracks by matrices, so comparing matrix entries at a coarse grid
        // cannot bound the pose seen by the GPU. Dense samples preserve the measured bound;
        // the stronger reduction algorithm can be added later without changing this contract.
        int count=n;
        double residual=0;
        int start=tape.alloc((count+1)*8);
        tape.data[entry]=start;
        tape.data[entry+1]=count|(2<<12);
        for(int i=0;i<=count;i++) {
            int k=i*(n/count)*stride+g*13,at=start+8*i;
            if(grid[k+12]==0) { tape.data[at]=0xffffff; continue; }
            Tape.vector(tape.data,at,(grid[k+3]-centre[0])*unit,(grid[k+7]-centre[1])*unit,(grid[k+11]-centre[2])*unit,512);
            double bound=0;
            for(int r=0;r<3;r++) {
                int p=k+4*r;
                Tape.vector(tape.data,at+2+2*r,grid[p],grid[p+1],grid[p+2],4096);
                if(r==2) tape.data[at+7]&=~1;
                double lo=(grid[p+3]-centre[r])*unit,hi=lo,quant=1./1024;
                for(int j=0;j<3;j++) {
                    double x=grid[p+j],s=j==2 && r==2?2048:4096;
                    double quantized=j==2 && r==2?Math.floor(Math.rint(x*4096)/2)/2048:Math.rint(x*s)/s;
                    quant+=Math.abs(x-quantized)*Math.max(-group.local[j],group.local[j+3]);
                    double a=x*group.local[j],b=x*group.local[3+j];
                    lo+=Math.min(a,b); hi+=Math.max(a,b);
                }
                bound=Math.max(bound,quant);
                range[r]=Math.min(range[r],lo-quant-.01);
                range[r+3]=Math.max(range[r+3],hi+quant+.01);
            }
            worst=Math.max(worst,residual+bound);
            if(i<count && grid[k+n/count*stride+12]==0) tape.data[at+7]|=1;
        }
        // Measure interpolation halfway between the samples the shader actually receives.
        // The old dense-grid-only value described quantization while reporting it as pose error.
        for(int i=0;i<count;i++) {
            evaluate(clip,windowStart+(i+.5)*sampleStep,scratch,0);
            int a=i*stride+g*13,b=a+stride,t=g*13;
            // At the midpoint the shader keeps the first sample's visibility (including a held
            // visible->hidden boundary). Compare that directly with the source state.
            boolean sampledVisible=grid[a+12]!=0,trueVisible=scratch[t+12]!=0;
            if(sampledVisible!=trueVisible) { worst=Math.max(worst,1.0); continue; }
            if(!trueVisible) continue;
            double error=0;
            for(int r=0;r<3;r++) {
                double translate=Math.abs(scratch[t+4*r+3]-(grid[a+4*r+3]+grid[b+4*r+3])*.5);
                error+=translate*unit;
                for(int j=0;j<3;j++) {
                    double interpolated=(grid[a+4*r+j]+grid[b+4*r+j])*.5;
                    error+=Math.abs(scratch[t+4*r+j]-interpolated)*Math.max(
                            Math.abs(group.local[j]),Math.abs(group.local[j+3]));
                }
            }
            worst=Math.max(worst,error);
        }
    }
    List<Object> write(Tape tape,int table) {
        var reports=new ArrayList<Object>();
        for(var clip:clips) {
            int windows=Math.max(1,(int)Math.ceil(clip.length/span));
            require(windows<=1024,"Too many animation windows");
            int stride=2+2*groups.size(),dir=tape.alloc(windows*stride);
            double[][] ranges=new double[groups.size()][];
            for(int g=0;g<groups.size();g++) ranges[g]=groups.get(g).bone<0?groups.get(g).local.clone():empty();
            int n=1;
            while(n<clip.length/windows*128) n*=2;
            budget.check((long)(n+1)*scratch.length*8+16L*1024*1024);
            double[] grid=new double[(n+1)*scratch.length];
            for(int w=0;w<windows;w++) {
                for(int k=0;k<=n;k++) evaluate(clip,clip.length*(w+(double)k/n)/windows,grid,k*scratch.length);
                double windowStart=clip.length*(double)w/windows;
                for(int g=0;g<groups.size();g++) if(groups.get(g).bone>=0)
                    track(tape,dir+w*stride+2+g*2,grid,g,n,ranges[g],clip,windowStart,
                            clip.length/windows/n);
            }
            double[] box=empty();
            for(var r:ranges) {
                if(!Double.isFinite(r[0])) Arrays.fill(r,0);
                for(int j=0;j<6;j++) r[j]=Math.clamp(r[j],-63.9,63.9);
                union(box,r);
            }
            align(box);
            int base=tape.size;
            var tree=new Index(tape,base,ranges,true);
            int root=tree.build(box,0);
            depth=Math.max(depth,tree.depth);
            for(int w=0;w<windows;w++) {
                tape.data[dir+w*stride]=base;
                tape.data[dir+w*stride+1]=root;
            }
            tape.data[table]=clip.rate();
            tape.data[table+1]=windows | List.of("loop","once","hold").indexOf(clip.mode)<<16;
            tape.data[table+2]=dir;
            tape.bounds(table+4,box);
            table+=8;
            for(int i=0;i<6;i++) box[i]=box[i]/unit+centre[i%3];
            reports.add(map("name",clip.name,"seconds",clip.length,"mode",clip.mode,"windows",windows,
                "rate",clip.rate(),"playback_seconds",clip.length==0?0:307200./clip.rate(),"box",box));
        }
        return reports;
    }
}
