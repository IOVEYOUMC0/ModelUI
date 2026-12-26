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
        // Use Python's directional support points only to choose the quantization origin.
        // All source corners still participate in reach, framing and BVH bounds.
        private double[] quantizationOrigin() {
            int count=parts.stream().mapToInt(Geometry::corners).sum();
            if(count<=96) return mid(restBounds);
            double[] points=new double[3*count],bounds=empty();
            int p=0;
            for(var part:parts) for(int k=0;k<part.corners();k++) for(int j=0;j<3;j++)
                points[p++]=part.corner(j,k);
            for(int k=0;k<400;k++) {
                Budget.poll();
                double z=1-2*(k+.5)/400,turn=(k+.5)*Math.PI*(3-Math.sqrt(5)),r=Math.sqrt(1-z*z);
                double x=r*Math.cos(turn),y=r*Math.sin(turn),best=Double.NEGATIVE_INFINITY;
                int at=0;
                for(int i=0;i<points.length;i+=3) {
                    double dot=points[i]*x+points[i+1]*y+points[i+2]*z;
                    if(dot>best) { best=dot; at=i; }
                }
                for(int i=0;i<3;i++) {
                    bounds[i]=Math.min(bounds[i],points[at+i]);
                    bounds[i+3]=Math.max(bounds[i+3],points[at+i]);
                }
            }
            return mid(bounds);
        }
        void prepare(double[] bind,boolean quantize) {
            origin=quantize && bone>=0?quantizationOrigin():mid(restBounds);
            if(bone<0) return;
            int a=12*bone;
            for(int i=0;i<3;i++) for(int j=0;j<3;j++) {
                double r=inverse[4*i+j]=bind[a+4*j+i];
                inverse[4*i+3]+=r*(origin[j]-bind[a+4*j+3]);
            }
        }
    }
    final Scene scene;
    List<Group> groups;
    final List<Animation> clips;
    final double[] bounds=empty(),centre;
    final double unit,tolerance,span;
    final Budget budget;
    final Animation.Pose pose;
    double[] scratch;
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
            var set=byBone.computeIfAbsent(group[g.bone],Group::new);
            set.parts.add(g); union(set.restBounds,g.bounds);
        }
        groups=List.copyOf(byBone.values());
        Animation.bind().pose(scene,0,pose);
        double[] bind=pose.matrix.clone();
        for(var g:groups) g.prepare(bind,false);
        var sharing=new Sharing(groups.size());
        scratch=new double[groups.size()*13];
        for(var clip:clips) {
            var plan=plan(clip);
            plans.put(clip,plan);
            long total=(long)plan.windows*(plan.grid+1)+2L*plan.keys.length;
            require(total<=300000 && total*scene.bones.size()<=8_000_000 &&
                total*geometry.size()<=40_000_000,"Animation sample budget exceeded");
            for(int w=0;w<plan.windows;w++)
                for(double t:times(plan,w,clip.length)) {
                    measure(clip,time(clip,plan,w,t));
                    sharing.refine();
                }
            if(primary==null && Double.isFinite(bounds[0])) {
                primary=clip;
                union(frameBounds,bounds);
            }
        }
        sharing.merge(bind);
        require(Double.isFinite(bounds[0]),"No visible geometry");
        centre=mid(bounds);
        double reach=Math.max(.001,extent(bounds));
        for(Group g:groups) {
            if(g.bone<0) {
                g.origin=centre;
                for(int j=0;j<6;j++) reach=Math.max(reach,Math.abs(g.restBounds[j]-centre[j%3]));
            }
            for(int j=0;j<6;j++) reach=Math.max(reach,60./63.5*Math.abs(g.restBounds[j]-g.origin[j%3]));
            reach=Math.max(reach,extent(g.restBounds));
            for(var part:g.parts) for(double h:part.half) reach=Math.max(reach,h);
        }
        unit=60/reach;
    }
    // Refine equivalence classes for every sampled bind-relative transform. Compare all
    // components and visibility after hash lookup, including the identity (static) class.
    private final class Sharing {
        final int n;
        final int[] owner,next,table,chain;
        final double[] data;
        boolean unique;
        Sharing(int count) {
            n=count+1;
            owner=new int[n]; next=new int[n]; chain=new int[n];
            table=new int[Integer.highestOneBit(n)*4];
            data=new double[13*n];
            data[0]=data[5]=data[10]=data[12]=1;
        }
        void refine() {
            if(unique) return;
            Arrays.fill(table,-1);
            int classes=0;
            for(int i=0;i<n;i++) {
                int at=13*i;
                if(i>0) {
                    System.arraycopy(scratch,at-13,data,at,13);
                    double[] origin=groups.get(i-1).origin;
                    for(int r=0;r<3;r++) for(int j=0;j<3;j++)
                        data[at+4*r+3]-=data[at+4*r+j]*origin[j];
                }
                int hash=owner[i];
                for(int j=at;j<at+13;j++) hash=31*hash+Double.hashCode(data[j]+0.);
                int slot=(hash^(hash>>>16))&(table.length-1);
                int match=table[slot];
                while(match>=0) {
                    if(owner[i]==owner[match] && Arrays.equals(data,at,at+13,data,13*match,13*match+13)) break;
                    match=chain[match];
                }
                if(match<0) {
                    next[i]=i;
                    chain[i]=table[slot];
                    table[slot]=i;
                    classes++;
                } else next[i]=match;
            }
            System.arraycopy(next,0,owner,0,n);
            unique=classes==n;
        }
        void merge(double[] bind) {
            var shared=new LinkedHashMap<Integer,Group>();
            for(int i=1;i<n;i++) {
                var old=groups.get(i-1);
                int bone=owner[i]==0?-1:groups.get(owner[i]-1).bone;
                Group g=shared.computeIfAbsent(bone,Group::new);
                g.parts.addAll(old.parts); union(g.restBounds,old.restBounds);
            }
            groups=List.copyOf(shared.values());
            for(var g:groups) g.prepare(bind,true);
            scratch=new double[13*groups.size()];
        }
    }
    private void evaluate(Animation clip,double t,double[] dst,int k) {
        budget.check();
        clip.pose(scene,t,pose);
        require(++samples<=1800000 && (long)samples*scene.bones.size()<=48_000_000,"Total pose budget exceeded");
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
            for(int i=0;i<12;i++) if(i%4!=3) {
                while(Math.abs(scratch[k+i])>7.99*(1<<shift)) {
                    require(++shift<=6,"Animation scale overflow");
                }
            }
            Group g=groups.get(k/13);
            for(var part:g.parts) for(int i=0;i<3;i++) {
                int r=k+4*i;
                if(part.triangle()) {
                    for(double[] p:part.vertices) {
                        double x=scratch[r+3];
                        for(int j=0;j<3;j++) x+=scratch[r+j]*(p[j]-g.origin[j]);
                        bounds[i]=Math.min(bounds[i],x); bounds[i+3]=Math.max(bounds[i+3],x);
                    }
                    continue;
                }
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
    private record Plan(int windows,int grid,double[] keys) {}
    private final Map<Animation,Plan> plans=new IdentityHashMap<>();
    private Plan plan(Animation clip) {
        if(clip.length==0) return new Plan(1,2,new double[0]);
        double[] keys=clip.knots(),jumps=clip.jumps();
        int want=Math.max(1,round(clip.length/span));
        require(keys.length<=20000 && want<=1024,"Animation window or key budget exceeded");
        // Align discontinuities to window boundaries, so both sides have independent poses.
        int windows=want;
        if(jumps.length>0) {
            double best=Double.POSITIVE_INFINITY;
            for(int w=1;w<=1024;w++) {
                budget.check();
                boolean fits=true;
                for(double t:jumps) {
                    double x=t*w/clip.length;
                    if(Math.abs(x-Math.rint(x))>1e-8) { fits=false; break; }
                }
                if(fits && Math.abs(w-want)<best) { windows=w; best=Math.abs(w-want); }
            }
            require(Double.isFinite(best),"Step time cannot be aligned to 1024 windows: "+clip.name);
        } else if(keys.length>2) {
            for(int w=Math.max(1,(int)Math.ceil(want/1.8));w<want;w++) {
                if((keys.length-1)%w!=0) continue;
                int density=(int)Math.ceil(clip.length/w*96);
                int n=density<=24?24:density<=48?48:120;
                boolean aligned=true;
                for(double t:keys) {
                    double x=t*w*n/clip.length;
                    if(Math.abs(x-Math.rint(x))>.002) { aligned=false; break; }
                }
                if(aligned) { windows=w; break; }
            }
        }
        int grid=48;
        while(grid<clip.length/windows*256) grid*=2;
        if(keys.length>2) {
            // Preserve the authored sample cadence (e.g. 24 Hz) as an exact divisor.
            int cadence=Math.max(1,round((keys.length-1.)/windows));
            if(cadence<=grid/2) grid=2*cadence*((grid+2*cadence-1)/(2*cadence));
        }
        return new Plan(windows,grid,keys);
    }
    private double[] times(Plan plan,int w,double length) {
        int n=plan.grid;
        if(length==0) return new double[]{0,.5,1};
        var extra=new ArrayList<Double>();
        for(double t:plan.keys) {
            double x=t*plan.windows/length-w;
            if(x>0 && x<=1) {
                extra.add(x);
                extra.add(Math.max(0,x-1e-8));
            }
        }
        double[] times=new double[n+1+extra.size()];
        for(int k=0;k<=n;k++) times[k]=(double)k/n;
        for(int k=0;k<extra.size();k++) times[n+1+k]=extra.get(k);
        return times;
    }
    private static double time(Animation clip,Plan plan,int w,double x) {
        double t=clip.length*(w+x)/plan.windows;
        return x==1 && w+1<plan.windows?Math.nextDown(t):t;
    }
    double[] frame(double pitch,double yaw,boolean spin) {
        double[] origin=mid(frameBounds);
        double radius=0,rise=0,across=0,along=0;
        double c=Math.cos(pitch),s=Math.sin(pitch),cy=Math.cos(yaw),sy=Math.sin(yaw);
        Plan plan=plans.get(primary);
        double[] v=new double[3],q=new double[3];
        for(int w=0;w<plan.windows;w++) for(double t:times(plan,w,primary.length)) {
            evaluate(primary,time(primary,plan,w,t),scratch,0);
            int k=0;
            for(Group g:groups) {
                if(scratch[k+12]!=0) for(var part:g.parts) for(int b=0;b<part.corners();b++) {
                    for(int j=0;j<3;j++) v[j]=part.corner(j,b)-g.origin[j];
                    for(int j=0;j<3;j++) q[j]=Affine.dot(scratch,k+4*j,v)-origin[j];
                    double r=Math.hypot(q[0],q[2]);
                    radius=Math.max(radius,r);
                    rise=Math.max(rise,Math.abs(q[1])*c+Math.abs(s)*r);
                    across=Math.max(across,Math.abs(q[0]*cy-q[2]*sy));
                    along=Math.max(along,Math.abs(q[1]*c-(q[0]*sy+q[2]*cy)*s));
                }
                k+=13;
            }
        }
        double fit=Math.min(37/Math.max(.001,radius),31/Math.max(.001,rise));
        return new double[]{(origin[0]-centre[0])*unit,(origin[1]-centre[1])*unit,(origin[2]-centre[2])*unit,
            fit/unit,Math.min(37,(spin?radius:across)*fit),Math.min(31,(spin?rise:along)*fit)};
    }
    int shift,stored;
    private Animation primary;
    private final double[] frameBounds=empty();
    List<Object> write(Tape tape,int table) {
        var reports=new ArrayList<Object>();
        var encoder=new TrackEncoder(this,tape);
        for(var clip:clips) {
            var plan=plans.get(clip);
            int windows=plan.windows;
            require(windows<=1024,"Too many animation windows");
            int stride=2+2*groups.size(),dir=tape.alloc(windows*stride);
            double[][] ranges=new double[groups.size()][];
            for(int g=0;g<groups.size();g++) ranges[g]=groups.get(g).bone<0?groups.get(g).local.clone():empty();
            for(int w=0;w<windows;w++) {
                double[] times=times(plan,w,clip.length);
                long size=(long)times.length*scratch.length;
                budget.check(size*8+plan.grid*160L+8L*1024*1024);
                var grid=new double[Math.toIntExact(size)];
                for(int k=0;k<times.length;k++) evaluate(clip,time(clip,plan,w,times[k]),grid,k*scratch.length);
                for(int g=0;g<groups.size();g++) if(groups.get(g).bone>=0)
                    encoder.fit(dir+w*stride+2+g*2,grid,g,plan.grid,times,ranges[g]);
            }
            stored=encoder.stored;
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
