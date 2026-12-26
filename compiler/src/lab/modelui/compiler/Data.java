package lab.modelui.compiler;

import lab.modelui.composer.Json;
import java.util.*;

public final class Data {
    private Data() {}
    public static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }
    public static Map<String,Object> map(Object... pairs) {
        var out = new LinkedHashMap<String,Object>();
        for (int i=0;i<pairs.length;i+=2) out.put((String)pairs[i], pairs[i+1]);
        return out;
    }
    public static Map<String,Object> obj(Object o) { return Json.object(o,"object"); }
    public static Map<String,Object> sub(Map<String,Object> m,String k) { return obj(m.getOrDefault(k,Map.of())); }
    public static List<Object> list(Object o) { return Json.list(o,"array"); }
    public static List<Object> rows(Map<String,Object> m,String k) { return list(m.getOrDefault(k,List.of())); }
    public static double num(Object o) {
        double value = o instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(o));
        require(Math.abs(value)<1e6,"Invalid number " + o);
        return value;
    }
    public static double get(Map<String,Object> m,String k,double d) { return num(m.getOrDefault(k,d)); }
    public static int integer(Object o) {
        double x=num(o);
        require(x==Math.rint(x),"Expected integer");
        return (int)x;
    }
    public static double[] vec(Object o,int n) {
        List<Object> a=list(o);
        require(a.size()==n,"Expected "+n+" coordinates");
        double[] out=new double[n];
        for(int i=0;i<n;i++) out[i]=num(a.get(i));
        return out;
    }
    public static double[] xyz(Map<String,Object> m,String k) {
        return m.containsKey(k)?vec(m.get(k),3):new double[3];
    }
    public static List<Double> values(double[] a) { return Arrays.stream(a).boxed().toList(); }
    public static String str(Map<String,Object> m,String key,String fallback) {
        return Objects.toString(m.get(key),fallback);
    }
    public static boolean flag(Map<String,Object> m,String key,boolean fallback) {
        Object v=m.getOrDefault(key,fallback);
        require(v instanceof Boolean,"Expected boolean: "+key);
        return (boolean)v;
    }
    public static int round(double v) { return (int)Math.rint(v); }
    public static String json(Object o) { return Json.write(stable(o)); }
    private static Object stable(Object o) {
        if (o instanceof Map<?,?> m) {
            var copy=new TreeMap<String,Object>();
            m.forEach((k,v)->copy.put(k.toString(),stable(v)));
            return copy;
        }
        if(o instanceof List<?> l) return l.stream().map(Data::stable).toList();
        if(o instanceof Double d) {
            require(Double.isFinite(d),"Non-finite JSON value");
            // Match the decimal spelling after a cache round trip, including signed zero.
            return java.math.BigDecimal.valueOf(d);
        }
        return o;
    }
}
