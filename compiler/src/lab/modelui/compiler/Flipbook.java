package lab.modelui.compiler;

import java.util.*;
import static lab.modelui.compiler.Data.*;

record Flipbook(int[] order,double fps) {
    static Flipbook read(Map<String,Object> t,Map<String,Object> meta,int frames,String kind) {
        if(frames==1) return new Flipbook(null,0);
        require(meta==null?!flag(t,"frame_interpolate",false):!flag(meta,"interpolate",false),
            "Interpolated flipbooks are not supported by v5");
        int base=Math.max(1,integer(meta==null?t.getOrDefault("frame_time",1):meta.getOrDefault("frametime",1)));
        var rows=new ArrayList<int[]>();
        String mode=meta==null?str(t,"frame_order_type","loop"):"loop";
        if(meta!=null && meta.containsKey("frames")) {
            require(rows(meta,"frames").size()<=255,"Too many mcmeta frames");
            for(var f:rows(meta,"frames")) rows.add(f instanceof Map?
                new int[]{integer(obj(f).get("index")),integer(obj(f).getOrDefault("time",base))}:
                new int[]{integer(f),base});
        } else if(mode.equals("custom")) {
            String order=str(t,"frame_order","").strip();
            require(order.length()<=4096,"Frame order too long");
            for(String token:order.split("\\s+")) {
                var pair=token.split(":",2);
                rows.add(new int[]{integer(pair[0]),pair.length==1?base:integer(pair[1])});
            }
        } else {
            require(Set.of("loop","backwards","back_and_forth").contains(mode),"Unsupported flipbook "+mode);
            for(int i=0;i<frames;i++) rows.add(new int[]{mode.equals("backwards")?frames-1-i:i,base});
            if(mode.equals("back_and_forth")) for(int i=frames-2;i>0;i--) rows.add(new int[]{i,base});
        }
        require(!rows.isEmpty(),"Empty flipbook");
        int unit=0;
        for(var row:rows) {
            require(row[0]>=0 && row[0]<frames && row[1]>=1,"Invalid flipbook index or duration");
            int b=row[1];
            while(b!=0) { int r=unit%b; unit=b; b=r; }
        }
        int[] order=new int[255];
        int len=0;
        boolean same=true;
        for(var row:rows) for(int i=0;i<row[1]/unit;i++) {
            require(len<255,"Flipbook exceeds v5 frame limit after duration expansion");
            same&=len==row[0];
            order[len++]=row[0];
        }
        double fps=20./unit;
        if(meta==null && !kind.equals("java_block")) fps=get(t,"fps",t.containsKey("frame_time")?fps:7);
        require(fps>=1./64 && fps<=60,"Unsupported flipbook rate");
        return new Flipbook(same && len==frames?null:Arrays.copyOf(order,len),fps);
    }
}
