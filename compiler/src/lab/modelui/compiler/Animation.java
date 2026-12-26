package lab.modelui.compiler;

import java.util.*;
import static lab.modelui.compiler.Data.*;
import static lab.modelui.compiler.Molang.Expr;

public final class Animation {
    private record Key(double time,Expr[] pre,Expr[] post,String mode) {}
    private record Channel(int bone,int offset) {}
    private final Map<Channel,NavigableMap<Double,Key>> tracks=new LinkedHashMap<>();
    public final String name;
    public double length;
    public final String mode;

    private Animation(String name,double length,String mode) {
        require(length>=0 && length<=3600 && !name.isBlank() && !name.matches(".*[,\\p{Cntrl}].*"),"Invalid clip "+name);
        require(List.of("loop","once","hold").contains(mode),"Invalid mode "+mode);
        this.name=name; this.length=length; this.mode=mode;
    }
    private static Expr[] point(Object v,int offset,boolean mirror,Map<String,Object> params) {
        Expr[] a=new Expr[3];
        for(int i=0;i<3;i++) {
            Object x=v instanceof List?list(v).get(i):v instanceof Map?obj(v).getOrDefault("xyz".substring(i,i+1),offset==6?1:0):v;
            Expr e=Molang.compile(x,params);
            a[i]=mirror && (offset==0 && i!=2 || offset==3 && i==0) ? t->-e.at(t) : e;
        }
        return a;
    }
    private void key(int bone,String channel,double time,Object pre,Object post,String interpolation,
                     boolean mirror,Map<String,Object> params) {
        int at=switch(channel) { case "rotation"->0; case "position"->3; case "scale"->6; case "visible"->9;
            default->throw new IllegalArgumentException("Unknown animation channel "+channel); };
        require(List.of("linear","step","catmullrom").contains(interpolation),"Unsupported interpolation "+interpolation);
        require(!interpolation.equals("step") || at==9,
                "Step transform encoding is not migrated; convert the keyframes to linear or static");
        require(time>=0 && time<=3600,"Invalid key time");
        var start=point(pre,at,mirror,params);
        Key key=new Key(time,start,pre==post?start:point(post,at,mirror,params),interpolation);
        var keys=tracks.computeIfAbsent(new Channel(bone,at),k->new TreeMap<>());
        require(keys.put(time,key)==null,"Duplicate key at "+time);
        length=Math.max(length,time);
    }
    static void blockbench(Scene scene,List<Object> clips,Map<String,Object> options,boolean mirror) {
        if("static".equals(options.get("animation")) && !options.containsKey("animations")) return;
        for(var row:clips) {
            var clip=obj(row);
            String mode=str(clip,"loop","once");
            var a=new Animation(str(clip,"name",""),get(clip,"length",0),mode);
            for(var pair:sub(clip,"animators").entrySet()) {
                var animator=obj(pair.getValue());
                if("effects".equals(pair.getKey()) || rows(animator,"keyframes").isEmpty()) continue;
                require(!flag(animator,"rotation_global",false) && !flag(animator,"quaternion_interpolation",false),"Unsupported animator space");
                int bone=scene.bone(pair.getKey());
                for(var raw:rows(animator,"keyframes")) {
                    var frame=obj(raw); var points=rows(frame,"data_points");
                    require(!points.isEmpty() && points.size()<=2,"Missing key values");
                    a.key(bone,str(frame,"channel",""),get(frame,"time",0),points.getFirst(),points.getLast(),
                        str(frame,"interpolation","linear"),mirror,sub(options,"molang"));
                }
            }
            require(scene.clips.put(a.name,a)==null,"Duplicate clip "+a.name);
        }
    }
    static void gecko(Scene scene,Map<String,Object> doc,Map<String,Object> options) {
        sub(doc,"animations").forEach((name,raw)->{
            var clip=obj(raw);
            String loop=str(clip,"loop","false");
            var a=new Animation(name,get(clip,"animation_length",0),loop.equals("true")?"loop":loop.equals("hold_on_last_frame")?"hold":"once");
            sub(clip,"bones").forEach((boneName,channels)->{
                int bone=scene.bone(boneName);
                obj(channels).forEach((channel,data)->{
                    Map<String,Object> rows=data instanceof Map && Collections.disjoint(obj(data).keySet(),List.of("vector","pre","post"))
                        ? obj(data):map("0",data);
                    rows.forEach((time,s)->{
                        var k=s instanceof Map?obj(s):map("vector",s);
                        Object v=k.getOrDefault("vector",k.getOrDefault("post",k.get("pre")));
                        require(v!=null && !k.containsKey("easing"),"Unsupported GeckoLib key "+k);
                        a.key(bone,channel,num(time),k.getOrDefault("pre",v),k.getOrDefault("post",v),
                            str(k,"lerp_mode","linear"),true,sub(options,"molang"));
                    });
                });
            });
            require(scene.clips.put(name,a)==null,"Duplicate animation "+name);
        });
    }
    static void visibility(Scene scene,Map<String,Object> options) {
        sub(options,"visibility").forEach((clip,bones)->{
            Animation a=scene.clips.get(clip);
            require(a!=null,"Unknown visibility clip "+clip);
            obj(bones).forEach((name,times)->obj(times).forEach((t,shown)->{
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
    public static List<Animation> select(Scene scene,Map<String,Object> options) {
        var names=scene.clips.keySet();
        String fallback=names.stream().filter(n->n.toLowerCase(Locale.ROOT).matches("(.*\\.)?idle"))
            .findFirst().orElse(names.stream().findFirst().orElse("static"));
        Object choice=options.getOrDefault("animation",fallback);
        String first=choice instanceof List?list(choice).stream().map(Object::toString)
            .filter(n->names.contains(n)||n.equals("static")).findFirst().orElseThrow():choice.toString();
        var order=new LinkedHashSet<String>(); order.add(first);
        if("all".equals(options.get("animations"))) order.addAll(names);
        else for(Object o:rows(options,"animations")) {
            require(o instanceof String,"Expected animation name"); order.add(o.toString());
        }
        require(order.size()<=16,"More than 16 clips");
        var out=new ArrayList<Animation>();
        for(String name:order) {
            if(name.equals("static")) { out.add(new Animation(name,0,"loop")); continue; }
            Animation original=scene.clips.get(name);
            require(original!=null,"Missing clip "+name);
            var clip=new Animation(name,original.length,str(options,"loop_mode",original.mode));
            clip.tracks.putAll(original.tracks);
            out.add(clip);
        }
        return out;
    }
    boolean moves(int bone) { return tracks.keySet().stream().anyMatch(c->c.bone==bone); }
    public int rate() {
        if(length==0) return 0;
        double loops=1200/length;
        if(mode.equals("loop") && loops>=1 && Math.abs(Math.rint(loops)/loops-1)<=.03) loops=Math.rint(loops);
        return Math.min(0xffffff,round(loops*256));
    }
    public double[] knots() {
        return tracks.values().stream().flatMap(m->m.keySet().stream()).mapToDouble(Double::doubleValue).distinct().sorted().toArray();
    }
    private static double sample(NavigableMap<Double,Key> track,double t,int i) {
        var left=track.floorEntry(t);
        if(left==null) return track.firstEntry().getValue().pre[i].at(t);
        var a=left.getValue(); var right=track.higherEntry(t);
        double u=a.post[i].at(t);
        if(right==null || a.mode.equals("step")) return u;
        Key b=right.getValue();
        double f=(t-a.time)/(b.time-a.time),v=b.pre[i].at(t);
        if(!a.mode.equals("catmullrom") && !b.mode.equals("catmullrom")) return u+(v-u)*f;
        var prev=track.lowerEntry(a.time); var next=track.higherEntry(b.time);
        double p=prev==null?u:prev.getValue().post[i].at(t),q=next==null?v:next.getValue().pre[i].at(t);
        return u+.5*f*(v-p+f*(2*p-5*u+4*v-q+f*(3*(u-v)+q-p)));
    }
    public static final class Pose {
        public final double[] matrix;
        public final boolean[] shown;
        private final double[] state,local=new double[12];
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
        for(var track:tracks.entrySet()) {
            Channel c=track.getKey();
            for(int j=0;j<(c.offset==9?1:3);j++) {
                int k=c.bone*10+c.offset+j;
                double value=sample(track.getValue(),t,j);
                require(Double.isFinite(value),"Non-finite animation");
                if(c.offset==0) state[k]+=value; else state[k]=value;
            }
        }
        for(int i=0;i<scene.bones.size();i++) {
            var b=scene.bones.get(i);
            Affine.set(out.local,0,b.pivot(),state,10*i,state);
            if(b.parent()<0) System.arraycopy(out.local,0,out.matrix,12*i,12);
            else Affine.compose(out.matrix,b.parent()*12,out.local,0,out.matrix,i*12);
            out.shown[i]=state[10*i+9]>.5 && (b.parent()<0 || out.shown[b.parent()]);
        }
    }
}
