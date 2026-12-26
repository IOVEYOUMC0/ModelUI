package lab.modelui.compiler;

import java.util.*;
import static lab.modelui.compiler.Data.*;

/** GeckoLib specifies easing on the destination key. */
record Easing(String curve,String direction,double argument) {
    static Easing read(Map<String,Object> key) {
        String name=str(key,"easing","").toLowerCase(Locale.ROOT);
        if(name.isEmpty()) return null;
        Object arg=key.get("easingArgs");
        if(arg instanceof List<?> l) arg=l.isEmpty()?null:l.getFirst();
        double n=arg==null?(name.endsWith("bounce")?.5:name.equals("step")?2:1):num(arg);
        if(name.equals("step")) {
            require(n>=2 && n<=1000 && n==Math.rint(n),"Gecko step count");
            return new Easing("step","in",n);
        }
        if(Set.of("linear","none","catmullrom").contains(name)) return new Easing(name,"in",n);
        require(name.matches("ease(inout|in|out)(sine|circ|expo|quad|cubic|quart|quint|back|elastic|bounce)"),
            "Unsupported GeckoLib easing "+name);
        String dir=name.startsWith("easeinout")?"inout":name.startsWith("easeout")?"out":"in";
        return new Easing(name.substring(4+dir.length()),dir,n);
    }
    double at(double t) {
        return switch(direction) {
            case "out" -> 1-base(1-t);
            case "inout" -> t<.5?base(2*t)/2:1-base(2-2*t)/2;
            default -> base(t);
        };
    }
    // Bedrock math.ease_* and GeckoLib use different bounce, elastic and back curves.
    double molang(double t) {
        return switch(direction) {
            case "out" -> 1-bedrock(1-t);
            case "inout" -> t<.5?bedrock(2*t)/2:1-bedrock(2-2*t)/2;
            default -> bedrock(t);
        };
    }
    private double bedrock(double t) {
        return switch(curve) {
            case "bounce" -> {
                double x=1-t;
                if(x<1/2.75) yield 1-7.5625*x*x;
                if(x<2/2.75) yield .25-7.5625*Math.pow(x-1.5/2.75,2);
                if(x<2.5/2.75) yield .0625-7.5625*Math.pow(x-2.25/2.75,2);
                yield .015625-7.5625*Math.pow(x-2.625/2.75,2);
            }
            case "back" -> {
                double k=1.70158*(direction.equals("inout")?1.525:1);
                yield t*t*((1+k)*t-k);
            }
            case "elastic" -> t==0 || t==1?t:-Math.pow(2,10*t-10)*Math.sin((10*t-10.75)*2*Math.PI/3);
            default -> base(t);
        };
    }
    private double base(double t) {
        double n=argument;
        return switch(curve) {
            case "sine" -> 1-Math.cos(Math.PI*t/2);
            case "circ" -> 1-Math.sqrt(Math.max(0,1-t*t));
            case "expo" -> t<=0?0:Math.pow(2,10*(t-1));
            case "quad" -> t*t;
            case "cubic" -> t*t*t;
            case "quart" -> t*t*t*t;
            case "quint" -> t*t*t*t*t;
            case "back" -> t*t*((1.70158*n+1)*t-1.70158*n);
            case "elastic" -> 1-Math.pow(Math.cos(t*Math.PI/2),3)*Math.cos(t*n*Math.PI);
            case "bounce" -> Math.min(Math.min(7.5625*t*t,30.25*n*Math.pow(t-6./11,2)+1-n),
                Math.min(121*n*n*Math.pow(t-9./11,2)+1-n*n,484*n*n*n*Math.pow(t-10.5/11,2)+1-n*n*n));
            case "step" -> Math.min(Math.floor(t*n),n-1)/n;
            default -> t;
        };
    }
}
