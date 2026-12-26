package lab.modelui.compiler;

import java.util.*;
import static lab.modelui.compiler.Data.*;

/** Pure compile-time expression subset. No script engine, reflection or runtime queries. */
final class Molang {
    interface Expr {
        double at(double t,double life);
        default double at(double t) { return at(t,t); }
    }
    private final String text;
    private final Map<String,Object> params;
    private static final java.util.regex.Pattern ASSIGN=java.util.regex.Pattern.compile(
        "((?:t|temp|v|variable)\\.\\w+)\\s*=(?!=)");
    record Binding(Expr value, int cost) {}
    private final Map<String,Binding> locals=new HashMap<>();
    private int pos,nesting,cost;
    private static String canonical(String id) {
        if(id.startsWith("v.")) return "variable"+id.substring(1);
        if(id.startsWith("t.")) return "temp"+id.substring(1);
        if(id.startsWith("c.")) return "context"+id.substring(1);
        if(id.startsWith("q.")) return "query"+id.substring(1);
        return id;
    }
    private Molang(String s,Map<String,Object> params) {
        text=s.strip().toLowerCase(Locale.ROOT);
        require(text.length()<=1024,"Molang too long");
        this.params=params;
    }
    static Expr compile(Object value, Map<String,Object> params) {
        return compile(value,params,new HashMap<>());
    }
    static Expr compile(Object value,Map<String,Object> params,Map<String,Binding> shared) {
        if(value instanceof Number) { double n=num(value); return (t,life)->n; }
        Molang p=new Molang(value.toString(),params);
        if(p.text.isEmpty()) return (t,life)->0;
        return p.parse(shared);
    }
    private Expr parse(Map<String,Binding> shared) {
        locals.putAll(shared);
        var assign=ASSIGN.matcher(text);
        while(assign.region(pos,text.length()).lookingAt()) {
            String name=canonical(assign.group(1));
            pos=assign.end();
            cost=0;
            Expr value=expression(0);
            // Capture expressions by value and bound the expanded tree, including repeated references.
            var binding=new Binding(value,cost);
            locals.put(name,binding);
            if(name.startsWith("variable.")) {
                shared.put(name,binding);
                require(shared.size()<=256,"Too many shared Molang variables");
            }
            space();
            if(pos==text.length()) return value;
            require(take(';'),"Missing semicolon after Molang assignment");
            space();
            if(pos==text.length()) return (t,life)->0;
        }
        if(text.startsWith("return",pos) && pos+6<text.length() &&
                !Character.isJavaIdentifierPart(text.charAt(pos+6))) pos+=6;
        cost=0;
        Expr result=expression(0);
        take(';');
        space();
        require(pos==text.length(),"Unsupported Molang "+text);
        return result;
    }
    private void space() { while(pos<text.length() && Character.isWhitespace(text.charAt(pos))) pos++; }
    private boolean take(char c) {
        space();
        if(pos==text.length() || text.charAt(pos)!=c) return false;
        pos++;
        return true;
    }
    private Expr expression(int precedence) {
        require(++nesting<64,"Molang nesting limit");
        Expr result=atom();
        while(true) {
            space();
            if(pos==text.length()) break;
            String op=text.substring(pos,Math.min(pos+2,text.length()));
            if(!List.of("||","&&","==","!=","<=",">=").contains(op)) op=text.substring(pos,pos+1);
            int rank=switch(op) {
                case "||"->1; case "&&"->2; case "==","!="->3;
                case "<",">","<=",">="->4; case "+","-"->5; case "*","/","%"->6; default->0;
            };
            if(rank<=precedence) break;
            pos+=op.length();
            Expr a=result,b=expression(rank);
            result=switch(op) {
                case "||" -> (t,life)->a.at(t,life)!=0 || b.at(t,life)!=0?1:0;
                case "&&" -> (t,life)->a.at(t,life)!=0 && b.at(t,life)!=0?1:0;
                case "==" -> (t,life)->a.at(t,life)==b.at(t,life)?1:0;
                case "!=" -> (t,life)->a.at(t,life)!=b.at(t,life)?1:0;
                case "<" -> (t,life)->a.at(t,life)<b.at(t,life)?1:0;
                case ">" -> (t,life)->a.at(t,life)>b.at(t,life)?1:0;
                case "<=" -> (t,life)->a.at(t,life)<=b.at(t,life)?1:0;
                case ">=" -> (t,life)->a.at(t,life)>=b.at(t,life)?1:0;
                case "+" -> (t,life)->a.at(t,life)+b.at(t,life);
                case "-" -> (t,life)->a.at(t,life)-b.at(t,life);
                case "*" -> (t,life)->a.at(t,life)*b.at(t,life);
                case "/" -> (t,life)->a.at(t,life)/b.at(t,life);
                default -> (t,life)->a.at(t,life)%b.at(t,life);
            };
        }
        if(precedence==0 && take('?')) {
            Expr condition=result,yes=expression(0);
            require(take(':'),"Missing Molang conditional branch");
            Expr no=expression(0);
            result=(t,life)->condition.at(t,life)!=0?yes.at(t,life):no.at(t,life);
        }
        nesting--;
        return result;
    }
    private Expr atom() {
        require(++cost<=512,"Molang expression expansion limit");
        if(take('!')) { Expr a=expression(6); return (t,life)->a.at(t,life)==0?1:0; }
        if(take('-')) { Expr a=expression(6); return (t,life)->-a.at(t,life); }
        if(take('+')) return expression(6);
        if(take('(')) { Expr a=expression(0); require(take(')'),text); return a; }
        int begin=pos;
        while(pos<text.length() && (Character.isLetterOrDigit(text.charAt(pos)) || "._".indexOf(text.charAt(pos))>=0)) pos++;
        if(pos>begin && text.charAt(pos-1)=='e' && Character.isDigit(text.charAt(begin))
                && pos<text.length() && "+-".indexOf(text.charAt(pos))>=0) {
            pos++;
            while(pos<text.length() && Character.isDigit(text.charAt(pos))) pos++;
        }
        String id=text.substring(begin,pos);
        require(!id.isEmpty(),"Invalid expression "+text);
        if(Character.isDigit(id.charAt(0)) || id.startsWith(".")) { double v=num(id); return (t,life)->v; }
        if(id.equals("true")) return (t,life)->1;
        if(id.equals("false")) return (t,life)->0;
        if(id.equals("q.delta_time") || id.equals("query.delta_time")) return (t,life)->.05;
        if(id.equals("math.pi")) return (t,life)->Math.PI;
        if(id.equals("q.anim_time") || id.equals("query.anim_time")) return (t,life)->t;
        if(id.equals("q.life_time") || id.equals("query.life_time")) return (t,life)->life;
        if(id.equals("q.time_stamp") || id.equals("query.time_stamp")) return (t,life)->Math.floor(life*20+1e-6);
        if(!take('(')) {
            var binding=locals.get(canonical(id));
            if(binding!=null) {
                cost+=binding.cost;
                require(cost<=512,"Molang expression expansion limit");
                return binding.value;
            }
            String key=id.replaceFirst("^(query|variable|q|v)\\.","");
            Object value=params.getOrDefault(id,params.get(key));
            if(value==null) value=params.get(canonical(id));
            require(value!=null,"Unknown compile-time parameter "+id);
            double v=num(value); return (t,life)->v;
        }
        Expr a=expression(0),b=take(',')?expression(0):null,c=take(',')?expression(0):null;
        require(take(')'),text);
        if(c!=null && id.startsWith("math.ease_")) {
            String name=id.substring(10).replace("_","");
            var easing=Easing.read(map("easing","ease"+name));
            return (t,life)->{
                double from=a.at(t,life);
                return from+(b.at(t,life)-from)*easing.molang(c.at(t,life));
            };
        }
        if(c!=null && id.equals("math.inverse_lerp")) return (t,life)->{
            double from=a.at(t,life);
            return (c.at(t,life)-from)/(b.at(t,life)-from);
        };
        if(c!=null && id.equals("math.lerprotate")) return (t,life)->{
            double from=a.at(t,life);
            return from+angle(b.at(t,life)-from)*c.at(t,life);
        };
        if(c!=null && id.equals("math.clamp")) return (t,life)->Math.max(b.at(t,life),Math.min(a.at(t,life),c.at(t,life)));
        if(c!=null && id.equals("math.lerp")) return (t,life)->{
            double from=a.at(t,life);
            return from+(b.at(t,life)-from)*c.at(t,life);
        };
        if(b!=null && c==null) return switch(id) {
            case "math.min" -> (t,life)->Math.min(a.at(t,life),b.at(t,life));
            case "math.max" -> (t,life)->Math.max(a.at(t,life),b.at(t,life));
            case "math.atan2" -> (t,life)->Math.toDegrees(Math.atan2(a.at(t,life),b.at(t,life)));
            case "math.copy_sign" -> (t,life)->Math.abs(a.at(t,life))*Math.signum(b.at(t,life));
            case "math.pow" -> (t,life)->Math.pow(a.at(t,life),b.at(t,life));
            case "math.mod" -> (t,life)->a.at(t,life)%b.at(t,life);
            default -> throw new IllegalArgumentException("Unsupported expression "+text);
        };
        require(b==null,"Invalid arguments "+text);
        return switch(id) {
            case "math.sin" -> (t,life)->Math.sin(Math.toRadians(a.at(t,life)));
            case "math.cos" -> (t,life)->Math.cos(Math.toRadians(a.at(t,life)));
            case "math.asin" -> (t,life)->Math.toDegrees(Math.asin(a.at(t,life)));
            case "math.acos" -> (t,life)->Math.toDegrees(Math.acos(a.at(t,life)));
            case "math.atan" -> (t,life)->Math.toDegrees(Math.atan(a.at(t,life)));
            case "math.ln" -> (t,life)->Math.log(a.at(t,life));
            case "math.exp" -> (t,life)->Math.exp(a.at(t,life));
            case "math.round" -> (t,life)->Math.floor(a.at(t,life)+.5);
            case "math.sign" -> (t,life)->Math.signum(a.at(t,life));
            case "math.min_angle" -> (t,life)->angle(a.at(t,life));
            case "math.trunc" -> (t,life)->{ double x=a.at(t,life); return x<0?Math.ceil(x):Math.floor(x); };
            case "math.hermite_blend" -> (t,life)->{ double x=a.at(t,life); return (3-2*x)*x*x; };
            case "math.sqrt" -> (t,life)->Math.sqrt(a.at(t,life));
            case "math.abs" -> (t,life)->Math.abs(a.at(t,life));
            case "math.floor" -> (t,life)->Math.floor(a.at(t,life));
            case "math.ceil" -> (t,life)->Math.ceil(a.at(t,life));
            default -> throw new IllegalArgumentException("Unsupported expression "+text);
        };
    }
    private static double angle(double x) { return x-360*Math.floor((x+180)/360); }
}
