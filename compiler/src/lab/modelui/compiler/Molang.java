package lab.modelui.compiler;

import java.util.*;
import static lab.modelui.compiler.Data.*;

/** Pure compile-time expression subset. No script engine, reflection or runtime queries. */
final class Molang {
    interface Expr { double at(double t); }
    private final String text;
    private final Map<String,Object> params;
    private int pos,nesting;
    private Molang(String s,Map<String,Object> params) {
        text=s.strip().toLowerCase(Locale.ROOT).replaceFirst("^return\\s+","").replaceFirst(";\\s*$","");
        require(text.length()<=1024,"Molang too long");
        this.params=params;
    }
    static Expr compile(Object value, Map<String,Object> params) {
        if(value instanceof Number) { double n=num(value); return t->n; }
        Molang p=new Molang(value.toString(),params);
        if(p.text.isEmpty()) return t->0;
        Expr result=p.expression(0);
        p.space();
        require(p.pos==p.text.length(),"Unsupported Molang "+p.text);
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
            char op=text.charAt(pos);
            int rank=switch(op) { case '+','-'->1; case '*','/','%'->2; default->0; };
            if(rank<=precedence) break;
            pos++;
            Expr a=result,b=expression(rank);
            result=switch(op) {
                case '+' -> t->a.at(t)+b.at(t);
                case '-' -> t->a.at(t)-b.at(t);
                case '*' -> t->a.at(t)*b.at(t);
                case '/' -> t->a.at(t)/b.at(t);
                default -> t->a.at(t)%b.at(t);
            };
        }
        nesting--;
        return result;
    }
    private Expr atom() {
        if(take('-')) { Expr a=expression(2); return t->-a.at(t); }
        if(take('+')) return expression(2);
        if(take('(')) { Expr a=expression(0); require(take(')'),text); return a; }
        int begin=pos;
        while(pos<text.length() && (Character.isLetterOrDigit(text.charAt(pos)) || "._".indexOf(text.charAt(pos))>=0)) pos++;
        String id=text.substring(begin,pos);
        require(!id.isEmpty(),"Invalid expression "+text);
        if(Character.isDigit(id.charAt(0)) || id.startsWith(".")) { double v=num(id); return t->v; }
        if(id.equals("math.pi")) return t->Math.PI;
        if(Set.of("q.anim_time","query.anim_time","q.life_time","query.life_time").contains(id)) return t->t;
        if(!take('(')) {
            String key=id.replaceFirst("^(query|variable|q|v)\\.","");
            Object value=params.getOrDefault(id,params.get(key));
            require(value!=null,"Unknown compile-time parameter "+id);
            double v=num(value); return t->v;
        }
        Expr a=expression(0),b=take(',')?expression(0):null,c=take(',')?expression(0):null;
        require(take(')'),text);
        if(c!=null && id.equals("math.clamp")) return t->Math.clamp(a.at(t),b.at(t),c.at(t));
        if(c!=null && id.equals("math.lerp")) return t->a.at(t)+(b.at(t)-a.at(t))*c.at(t);
        if(b!=null && c==null) return switch(id) {
            case "math.min" -> t->Math.min(a.at(t),b.at(t));
            case "math.max" -> t->Math.max(a.at(t),b.at(t));
            case "math.pow" -> t->Math.pow(a.at(t),b.at(t));
            case "math.mod" -> t->a.at(t)%b.at(t);
            default -> throw new IllegalArgumentException("Unsupported expression "+text);
        };
        require(b==null,"Invalid arguments "+text);
        return switch(id) {
            case "math.sin" -> t->Math.sin(Math.toRadians(a.at(t)));
            case "math.cos" -> t->Math.cos(Math.toRadians(a.at(t)));
            case "math.sqrt" -> t->Math.sqrt(a.at(t));
            case "math.abs" -> t->Math.abs(a.at(t));
            case "math.floor" -> t->Math.floor(a.at(t));
            case "math.ceil" -> t->Math.ceil(a.at(t));
            default -> throw new IllegalArgumentException("Unsupported expression "+text);
        };
    }
}
