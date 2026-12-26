package lab.modelui.compiler;

import java.util.*;
import static lab.modelui.compiler.Data.*;
import static lab.modelui.compiler.Molang.Expr;

public final class Animation {
    private record Key(double time,Expr[] pre,Expr[] post,String mode,Easing easing,double[][] handles) {}
    private final Set<Integer> global=new HashSet<>(),smooth=new HashSet<>();
    private int keyCount;
    private boolean dynamic;
    private final double declared;
    private record Channel(int bone,int offset) {}
    private final Map<Channel,NavigableMap<Double,Key>> tracks=new LinkedHashMap<>();
    public final String name;
    public double length;
    public final String mode;

    private Animation(String name,double length,String mode) {
        require(length>=0 && length<=3600 && !name.isBlank() && !name.matches(".*[,\\p{Cntrl}].*"),"Invalid clip "+name);
        require(List.of("loop","once","hold").contains(mode),"Invalid mode "+mode);
        this.name=name; this.declared=length; this.length=length; this.mode=mode;
    }
    private final Map<String,Molang.Binding> variables=new HashMap<>();
    private Expr[] point(Object v,int offset,boolean mirror,Map<String,Object> params) {
        if(v instanceof Map && obj(v).containsKey("vector")) v=obj(v).get("vector");
        if(v instanceof List && list(v).size()==1) v=list(v).getFirst();
        require(!(v instanceof List) || list(v).size()==3,"Animation value needs one or three coordinates");
        Expr[] a=new Expr[3];
        for(int i=0;i<3;i++) {
            Object x=v instanceof List?list(v).get(i):v instanceof Map?obj(v).getOrDefault("xyz".substring(i,i+1),offset==6?1:0):v;
            Expr e=Molang.compile(x,params,variables);
            a[i]=mirror && (offset==0 && i!=2 || offset==3 && i==0) ? (t,life)->-e.at(t,life) : e;
        }
        return a;
    }
    private void key(int bone,String channel,double time,Object pre,Object post,String interpolation,
                     boolean mirror,Map<String,Object> params) {
        key(bone,channel,time,pre,post,interpolation,mirror,params,Map.of());
    }
    private void key(int bone,String channel,double time,Object pre,Object post,String interpolation,
                     boolean mirror,Map<String,Object> params,Map<String,Object> raw) {
        Budget.poll();
        require(++keyCount<=50000,"Animation key budget exceeded");
        int at=switch(channel) { case "rotation"->0; case "position"->3; case "scale"->6; case "visible"->9;
            default->throw new IllegalArgumentException("Unknown animation channel "+channel); };
        require(List.of("linear","step","catmullrom","bezier").contains(interpolation),"Unsupported interpolation "+interpolation);
        require(time>=0 && time<=3600,"Invalid key time");
        var start=point(pre,at,mirror,params);
        double[][] handles=null;
        if(interpolation.equals("bezier")) {
            handles=new double[4][];
            for(int j=0;j<2;j++) {
                String prefix=j==0?"bezier_left_":"bezier_right_";
                handles[j*2]=vec(raw.getOrDefault(prefix+"time",Collections.nCopies(3,j==0?-.1:.1)),3);
                double[] values=handles[j*2+1]=xyz(raw,prefix+"value");
                if(mirror && at<=3) { values[0]*=-1; if(at==0) values[1]*=-1; }
            }
        }
        dynamic|=pre.toString().contains("time") || post.toString().contains("time");
        Key key=new Key(time,start,Objects.equals(pre,post)?start:point(post,at,mirror,params),interpolation,Easing.read(raw),handles);
        var keys=tracks.computeIfAbsent(new Channel(bone,at),k->new TreeMap<>());
        require(keys.put(time,key)==null,"Duplicate key at "+time);
        if(declared==0) length=Math.max(length,time);
    }
    static void blockbench(Scene scene,List<Object> clips,Map<String,Object> options,boolean mirror) {
        if("static".equals(options.get("animation")) && !options.containsKey("animations") && !options.containsKey("blend")) return;
        for(var row:clips) {
            var clip=obj(row);
            for(String property:List.of("anim_time_update","blend_weight","start_delay","loop_delay"))
                if(!(switch(property) {
                    case "blend_weight" -> Set.of("","1","1.0");
                    case "anim_time_update" -> Set.of("");
                    default -> Set.of("","0","0.0");
                }).contains(str(clip,property,"").strip()))
                    throw new IllegalArgumentException("Unsupported animation property "+property);
            String mode=str(clip,"loop","once");
            var a=new Animation(str(clip,"name",""),get(clip,"length",0),mode);
            for(var pair:sub(clip,"animators").entrySet()) {
                var animator=obj(pair.getValue());
                if("effects".equals(pair.getKey())) {
                    scene.warnings.add("Non-skeletal effects not encoded for "+a.name);
                    continue;
                }
                int bone=scene.bone(scene.bones.stream().anyMatch(b->pair.getKey().equals(b.id()))?
                    pair.getKey():str(animator,"name",pair.getKey()));
                if(flag(animator,"rotation_global",false)) a.global.add(bone);
                if(flag(animator,"quaternion_interpolation",false)) a.smooth.add(bone);
                for(var raw:rows(animator,"keyframes")) {
                    var frame=obj(raw); var points=rows(frame,"data_points");
                    require(!points.isEmpty() && points.size()<=2,"Missing key values");
                    a.key(bone,str(frame,"channel",""),get(frame,"time",0),points.getFirst(),points.getLast(),
                        str(frame,"interpolation","linear"),mirror,sub(options,"molang"),frame);
                }
            }
            if(a.length==0 && a.dynamic) {
                a.length=2;
                scene.warnings.add("Assuming 2 second expression period for "+a.name);
            }
            require(scene.clips.size()<256,"Animation clip limit");
            require(scene.clips.put(a.name,a)==null,"Duplicate clip "+a.name);
        }
    }
    static void gecko(Scene scene,Map<String,Object> doc,Map<String,Object> options) {
        require(!sub(doc,"animations").isEmpty(),"Animation sidecar is missing animations");
        sub(doc,"animations").forEach((name,raw)->{
            var clip=obj(raw);
            String loop=str(clip,"loop","false");
            require(Set.of("true","false","loop","hold","hold_on_last_frame","once").contains(loop),
                "Unsupported GeckoLib loop mode "+loop);
            for(String property:List.of("anim_time_update","blend_weight","start_delay","loop_delay"))
                require(!clip.containsKey(property),"Unsupported GeckoLib property "+property);
            for(String effect:List.of("particle_effects","sound_effects","timeline"))
                if(clip.containsKey(effect)) scene.warnings.add("Non-skeletal "+effect+" not encoded for "+name);
            var a=new Animation(name,get(clip,"animation_length",0),Set.of("true","loop").contains(loop)?"loop":Set.of("hold","hold_on_last_frame").contains(loop)?"hold":"once");
            sub(clip,"bones").forEach((boneName,channels)->{
                int bone=scene.bone(boneName);
                obj(channels).forEach((channel,data)->{
                    Map<String,Object> rows=data instanceof Map && Collections.disjoint(obj(data).keySet(),List.of("vector","pre","post"))
                        ? obj(data):map("0",data);
                    require(!rows.isEmpty(),"Empty GeckoLib channel "+channel);
                    rows.forEach((time,s)->{
                        var k=s instanceof Map?obj(s):map("vector",s);
                        Object v=k.getOrDefault("vector",k.getOrDefault("post",k.get("pre")));
                        require(v!=null,"Unsupported GeckoLib key "+k);
                        a.key(bone,channel,num(time),k.getOrDefault("pre",v),k.getOrDefault("post",v),
                            str(k,"lerp_mode","linear"),true,sub(options,"molang"),k);
                    });
                });
            });
            if(a.length==0 && a.dynamic) {
                a.length=2;
                scene.warnings.add("Assuming 2 second expression period for "+a.name);
            }
            require(scene.clips.size()<256,"Animation clip limit");
            require(scene.clips.put(name,a)==null,"Duplicate animation "+name);
        });
    }
    static void visibility(Scene scene,Map<String,Object> options) {
        sub(options,"visibility").forEach((clip,bones)->{
            Animation a=scene.clips.get(clip);
            require(a!=null,"Unknown visibility clip "+clip);
            obj(bones).forEach((name,times)->obj(times).forEach((t,shown)->{
                require(num(t)<=a.length,"Visibility outside clip");
                int x=(boolean)shown?1:0;
                a.key(scene.bone(name),"visible",num(t),x,x,"step",false,Map.of());
            }));
        });
    }
    static void courier(Scene scene) {
        Animation a=new Animation("hover",2.4,"loop");
        for(int i=0;i<3;i++) {
            var value=i==0?List.of(0,"0.32*math.sin(q.anim_time*150)",0)
                :List.of(0,0,(i==1?"-":"")+"(22.3453540101+25.2101429858*math.sin(q.anim_time*300))");
            a.key(i,i==0?"position":"rotation",0,value,value,"linear",false,Map.of());
        }
        scene.clips.put(a.name,a);
    }
    private record Layer(Animation clip,int shift,double gain,double weight,boolean override,
                         double speed,double offset,boolean loop) {
        double local(double t,double end) {
            double x=t*speed+offset;
            if(clip.length==0) return x;
            if(!loop) return Math.min(x,clip.length);
            double local=x%clip.length;
            return t==end && x>0 && local<1e-10?clip.length:local;
        }
    }
    private final List<Layer> layers=new ArrayList<>();
    static Animation bind() { return new Animation("static",0,"loop"); }
    private void layer(Layer l) {
        require(l.clip!=null && l.speed>=.01 && l.speed<=16 && l.offset>=0 && Math.abs(l.weight)<=10,
            "Invalid animation layer");
        layers.add(l);
        for(int bone:l.clip.global) global.add(bone+l.shift);
        length=Math.max(length,l.clip.length/l.speed);
    }
    public static List<Animation> select(Scene scene,Map<String,Object> options) {
        var names=scene.clips.keySet();
        String fallback=names.stream().filter(n->n.toLowerCase(Locale.ROOT).matches("(.*\\.)?idle"))
            .findFirst().orElse(names.stream().findFirst().orElse("static"));
        Object choice=options.getOrDefault("animation",fallback);
        String first=null;
        for(var candidate:choice instanceof List?list(choice):List.of(choice)) {
            String n=candidate.toString();
            if(names.contains(n) || n.equals("static")) { first=n; break; }
            var matches=names.stream().filter(v->v.substring(v.lastIndexOf('.')+1).equalsIgnoreCase(n)).toList();
            if(matches.size()==1) { first=matches.getFirst(); break; }
        }
        require(first!=null,"Missing clip "+choice);
        var configs=new LinkedHashMap<String,Map<String,Object>>();
        configs.put(first,options);
        for(Object raw:"all".equals(options.get("animations"))?names:rows(options,"animations")) {
            Map<String,Object> settings=raw instanceof Map?obj(raw):map("animation",raw);
            String name=str(settings,"animation","");
            require(settings.size()==1 || !configs.containsKey(name),"Duplicate configured clip "+name);
            configs.putIfAbsent(name,settings);
        }
        require(configs.size()<=16,"More than 16 clips");
        var out=new ArrayList<Animation>();
        configs.forEach((name,cfg)->{
            Animation original=name.equals("static")?bind():scene.clips.get(name);
            require(original!=null,"Missing clip "+name);
            var clip=new Animation(name,0,str(cfg,"loop_mode",str(options,"loop_mode",original.mode)));
            clip.layer(new Layer(original,0,1,1,false,1,0,clip.mode.equals("loop")));
            require(rows(cfg,"layers").size()<=32 && rows(cfg,"blend").size()<=32,"Too many animation layers");
            for(Object n:rows(cfg,"layers")) {
                require(!name.equals(n),"Duplicate layer "+n);
                clip.layer(new Layer(scene.clips.get(n),0,1,1,false,1,0,true));
            }
            for(Object raw:rows(cfg,"blend")) {
                var b=obj(raw);
                require(Set.of("animation","weight","mode","speed","offset","loop_mode").containsAll(b.keySet()),
                    "Unsupported animation blend property");
                String mix=str(b,"mode","add"),loop=str(b,"loop_mode","loop");
                require(Set.of("add","override").contains(mix) && Set.of("loop","hold").contains(loop),
                    "Invalid blend mode");
                clip.layer(new Layer(scene.clips.get(b.get("animation")),0,1,get(b,"weight",1),mix.equals("override"),
                    get(b,"speed",1),get(b,"offset",0),loop.equals("loop")));
            }
            if(cfg.containsKey("duration") && clip.length>0) {
                clip.length=get(cfg,"duration",0);
                require(clip.length>=.1 && clip.length<=60,"Duration outside 0.1..60");
            }
            double parentPeriod=clip.length;
            for(var child:scene.attachments) for(var l:child.animation().layers) {
                require(l.clip.global.isEmpty(),"Global rotation relative to an attachment mount is unsupported");
                clip.layer(new Layer(l.clip,l.shift+child.shift(),l.gain*child.scale(),l.weight,l.override,
                    l.speed,l.offset,l.loop));
            }
            if(parentPeriod>0 && !scene.attachments.isEmpty()) {
                clip.length=parentPeriod;
                for(var child:scene.attachments) if(child.animation().length>0 &&
                    Math.abs(Math.IEEEremainder(parentPeriod,child.animation().length))>1e-7)
                    scene.warnings.add("Attachment cycle not aligned with "+name+"; restarts with parent");
            }
            require(clip.length<=3600,"Composite animation too long");
            out.add(clip);
        });
        return out;
    }
    boolean moves(int bone) {
        if(!layers.isEmpty()) {
            for(var l:layers) if(l.clip.moves(bone-l.shift)) return true;
            return false;
        }
        return global.contains(bone) || tracks.keySet().stream().anyMatch(c->c.bone==bone);
    }
    public int rate() {
        if(length==0) return 0;
        double loops=1200/length;
        if(mode.equals("loop") && loops>=1 && Math.abs(Math.rint(loops)/loops-1)<=.03) loops=Math.rint(loops);
        return Math.min(0xffffff,round(loops*256));
    }
    private double[] unroll(boolean jumps) {
        var points=new TreeSet<Double>();
        for(var layer:layers) {
            var c=layer.clip;
            double[] keys=jumps?c.jumps():c.knots();
            if(keys.length==0 && !layer.loop) continue;
            if(c.length==0) continue;
            double period=c.length/layer.speed;
            double first=layer.loop?-(layer.offset%c.length)/layer.speed:-layer.offset/layer.speed;
            require(!layer.loop || length/period<20000,"Too many layer repeats");
            int repeats=0;
            for(double base=first;base<=length;base+=period) {
                require(++repeats<=20002,"Too many layer repeats");
                Budget.poll();
                if(layer.loop && base>0 && base<length) points.add(base);
                for(double key:keys) {
                    if(points.size()>20000) throw new IllegalArgumentException("Too many unrolled keys");
                    double time=base+key/layer.speed;
                    if(time>=0 && time<=length) points.add(time);
                }
                require(points.size()<=20000,"Too many unrolled keys");
                if(!layer.loop) break;
            }
        }
        return points.stream().mapToDouble(Double::doubleValue).toArray();
    }
    double[] jumps() {
        if(!layers.isEmpty()) return unroll(true);
        var jumps=new TreeSet<Double>();
        for(var track:tracks.values()) {
            Key prev=null;
            for(Key key:track.values()) {
                Budget.poll();
                if(key.time>0 && key.time<=length && (key.pre!=key.post || prev!=null && prev.mode.equals("step")))
                    jumps.add(key.time);
                if(prev!=null && key.easing!=null && key.easing.curve().equals("step")) {
                    int count=(int)key.easing.argument();
                    require(jumps.size()+count<=20000,"Too many easing steps");
                    for(int i=1;i<=count;i++) jumps.add(prev.time+(key.time-prev.time)*i/count);
                }
                prev=key;
            }
        }
        return jumps.stream().mapToDouble(Double::doubleValue).toArray();
    }
    public double[] knots() {
        if(!layers.isEmpty()) return unroll(false);
        var result=new TreeSet<Double>();
        for(var keys:tracks.values()) {
            result.addAll(keys.keySet());
            if(dynamic) continue;
            Key a=null;
            for(var b:keys.values()) {
                Budget.poll();
                if(a!=null && (a.mode.equals("catmullrom") || b.mode.equals("catmullrom"))
                        && !a.mode.equals("step") && b.easing==null) {
                    // Recover the cubic coefficients from four evenly spaced values, then
                    // add both stationary points to the targets used by framing and fitting.
                    double span=b.time-a.time;
                    for(int i=0;i<3;i++) {
                        double u=a.post[i].at(a.time),v=b.pre[i].at(b.time);
                        double y=sample(keys,a.time+span/3,i),z=sample(keys,b.time-span/3,i);
                        double A=4.5*(v-3*z+3*y-u),B=4.5*(z-2*y+u)-A,C=v-u-A-B;
                        double d=B*B-3*A*C;
                        if(d<0) continue;
                        for(int sign=-1;sign<=1;sign+=2) {
                            double t=Math.abs(A)<1e-12?-C/(2*B):(-B+sign*Math.sqrt(d))/(3*A);
                            if(t>0 && t<1) result.add(a.time+t*span);
                        }
                    }
                }
                a=b;
            }
        }
        return result.stream().mapToDouble(Double::doubleValue).toArray();
    }
    private double sample(NavigableMap<Double,Key> track,double t,int i) { return sample(track,t,t,i); }
    private double sample(NavigableMap<Double,Key> track,double t,double life,int i) {
        var left=track.floorEntry(t);
        if(left==null) return track.firstEntry().getValue().pre[i].at(t,life);
        var a=left.getValue(); var right=track.higherEntry(t);
        double u=a.post[i].at(t,life);
        if(right==null) return u;
        Key b=right.getValue();
        double f=(t-a.time)/(b.time-a.time),v=b.pre[i].at(t,life);
        if(b.easing!=null && !b.easing.curve().equals("catmullrom")) return u+(v-u)*b.easing.at(f);
        if(a.mode.equals("step")) return u;
        if(!a.mode.equals("catmullrom") && !b.mode.equals("catmullrom") && b.easing==null) {
            if(a.handles==null && b.handles==null) return u+(v-u)*f;
            double span=b.time-a.time;
            double r=a.handles==null?0:Math.clamp(a.handles[2][i]/span,0,1);
            double l=b.handles==null?1:1+Math.clamp(b.handles[0][i]/span,-1,0);
            double lo=0,hi=1;
            for(int k=0;k<46;k++) {
                double x=(lo+hi)/2,y=1-x;
                if(3*y*y*x*r+3*y*x*x*l+x*x*x<f) lo=x; else hi=x;
            }
            double x=(lo+hi)/2,y=1-x;
            return y*y*y*u+3*y*y*x*(u+(a.handles==null?0:a.handles[3][i]))
                +3*y*x*x*(v+(b.handles==null?0:b.handles[1][i]))+x*x*x*v;
        }
        var prev=track.lowerEntry(a.time); var next=track.higherEntry(b.time);
        if(mode.equals("loop") && track.size()>=3) {
            if(prev==null) prev=track.lowerEntry(track.lastKey());
            if(next==null) next=track.higherEntry(track.firstKey());
        }
        double p=prev==null || a.pre!=a.post?u:prev.getValue().post[i].at(t,life);
        double q=next==null || b.pre!=b.post?v:next.getValue().pre[i].at(t,life);
        return u+.5*f*(v-p+f*(2*p-5*u+4*v-q+f*(3*(u-v)+q-p)));
    }
    public static final class Pose {
        public final double[] matrix;
        public final boolean[] shown;
        private final double[] state,local=new double[12],tmp=new double[3];
        public Pose(Scene scene) {
            int n=scene.bones.size(); matrix=new double[n*12]; shown=new boolean[n]; state=new double[10*n];
        }
    }
    public void pose(Scene scene,double t,Pose out) {
        var state=out.state;
        for(int i=0;i<scene.bones.size();i++) {
            System.arraycopy(scene.bones.get(i).rotation(),0,state,i*10,3);
            Arrays.fill(state,i*10+3,i*10+6,0);
            Arrays.fill(state,i*10+6,i*10+10,1);
        }
        for(var layer:layers) layer.clip.apply(scene,layer.local(t,length),t*layer.speed+layer.offset,out,layer);
        if(layers.isEmpty() && !tracks.isEmpty()) apply(scene,t,t,out,new Layer(this,0,1,1,false,1,0,false));
        for(int i=0;i<scene.bones.size();i++) {
            var b=scene.bones.get(i);
            Affine.set(out.local,0,b.pivot(),state,10*i,state);
            if(b.parent()>=0 && global.contains(i)) Affine.global(out.matrix,12*b.parent(),out.local,b.pivot(),state,10*i);
            if(b.parent()<0) System.arraycopy(out.local,0,out.matrix,12*i,12);
            else Affine.compose(out.matrix,b.parent()*12,out.local,0,out.matrix,i*12);
            out.shown[i]=state[10*i+9]>.5 && (b.parent()<0 || out.shown[b.parent()]);
        }
    }
    private void apply(Scene scene,double t,double life,Pose out,Layer layer) {
        var state=out.state;
        for(var track:tracks.entrySet()) {
            Channel c=track.getKey();
            int bone=c.bone+layer.shift;
            double[] rotation=scene.bones.get(bone).rotation();
            boolean spherical=false;
            if(c.offset==0 && smooth.contains(c.bone)) {
                var keys=track.getValue();
                var left=keys.floorEntry(t); var right=keys.higherEntry(t);
                Key a=left==null?keys.firstEntry().getValue():left.getValue();
                Key b=right==null?a:right.getValue();
                double f=left==null || a==b || a.mode.equals("step")?0:(t-a.time)/(b.time-a.time);
                Affine.slerp(rotation,left==null?a.pre:a.post,b.pre,t,life,f,out.tmp,0);
                spherical=true;
            }
            for(int j=0;j<(c.offset==9?1:3);j++) {
                int k=bone*10+c.offset+j;
                double value=spherical?out.tmp[j]-rotation[j]:sample(track.getValue(),t,life,j);
                if(c.offset==3) value*=layer.gain;
                require(Double.isFinite(value),"Non-finite animation");
                if(c.offset==9) {
                    if(layer.override && layer.weight>=.5) state[k]=value;
                    else if(layer.weight>0 && value<=.5) state[k]=0;
                } else if(layer.override) state[k]+=(value+(c.offset==0?rotation[j]:0)-state[k])*layer.weight;
                else if(c.offset==6) state[k]*=1+(value-1)*layer.weight;
                else state[k]+=value*layer.weight;
            }
        }
    }
}
