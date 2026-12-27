package tomato;


import java.util.*;
import java.math.BigDecimal;
import com.google.gson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static tomato.Store.*;

class Api {
    final Store db;
    final Auth auth;
    final Dispatch dispatch;
    final Tracking tracking;
    final boolean eval;
    final Map<String,Integer> counts=new HashMap<>();
    final int limit=Integer.parseInt(env("RATE_LIMIT","3000"));
    long minute;
    Api(Store db,Auth auth,boolean eval){
        this.db=db; this.auth=auth; this.eval=eval;
        dispatch=new Dispatch(db);
        tracking=new Tracking(db);
    }
    static class Failure extends RuntimeException {
        final int code;
        Failure(int code,String message){ super(message); this.code=code; }
    }
    record Reply(int code,JsonObject data){}
    static Reply ok(JsonObject data){ return new Reply(200,data); }
    static void check(boolean pass,int code,String message){ if(!pass) throw new Failure(code,message); }
    static void valid(boolean pass){ check(pass,400,"Invalid input"); }
    static String text(JsonObject o,String k){
        valid(o.has(k)&&o.get(k).isJsonPrimitive()&&o.getAsJsonPrimitive(k).isString());
        String s=str(o,k);
        valid(!s.isBlank()&&s.length()<=500);
        return s;
    }
    static BigDecimal number(JsonObject o,String k){
        valid(o.has(k)&&o.get(k).isJsonPrimitive()&&o.getAsJsonPrimitive(k).isNumber());
        var n=o.get(k).getAsBigDecimal();
        valid(n.precision()<=24 && Math.abs((long)n.scale())<100);
        return n;
    }
    static JsonObject point(JsonObject p){
        valid(p!=null&&Math.abs(number(p,"lat").doubleValue())<=90&&Math.abs(number(p,"lng").doubleValue())<=180);
        return p;
    }
    JsonObject existing(String x){
        var o=db.order(x);
        check(o!=null,404,"Order not found");
        return o;
    }
    JsonObject seed(JsonObject b){
        var p=point(b.getAsJsonObject("near"));
        int cap=b.has("rider_capacity")?number(b,"rider_capacity").intValueExact():2;
        valid(cap>=1&&cap<=10);
        var result=obj();
        for(String role:List.of("rider","restaurant","customer")){
            int n=number(b,role+"s").intValueExact();
            valid(n>=0&&n<=1000);
            var list=new JsonArray();
            for(int i=0;i<n;i++){
                String x=id();
                boolean rider=role.equals("rider");
                db.run("INSERT INTO actors VALUES(?,?,?,?,?,?)",x,role,num(p,"lat"),num(p,"lng"),rider?cap:0,now());
                var a=obj("id",x,"token",auth.token(x,role));
                if(rider) a.addProperty("capacity",cap);
                list.add(a);
            }
            result.add(role+"s",list);
        }
        return result;
    }
    Reply create(String customer,String key,JsonObject b){
        valid(key!=null&&!key.isBlank()&&key.length()<=200);
        var prev=db.one("SELECT * FROM orders WHERE customer_id=? AND ikey=?",customer,key);
        if(prev!=null){
            check(JsonParser.parseString(str(prev,"body")).equals(b),409,"Key reused with different payload");
            return ok(tracking.snapshot(prev));
        }
        var shop=text(b,"restaurant_id");
        valid("restaurant".equals(str(db.actor(shop),"role")));
        var p=point(b.getAsJsonObject(b.has("delivery_location")?"delivery_location":"dropoff"));
        BigDecimal total=BigDecimal.ZERO;
        if(b.has("total")) total=number(b,"total");
        else {
            valid(b.has("items")&&b.get("items").isJsonArray());
            for(var item:b.getAsJsonArray("items")){
                var i=item.getAsJsonObject();
                var price=number(i,i.has("price")?"price":"unit_price");
                int qty=number(i,i.has("quantity")?"quantity":"qty").intValueExact();
                valid(price.signum()>0&&qty>0);
                total=total.add(price.multiply(BigDecimal.valueOf(qty)));
            }
        }
        valid(total.signum()>0&&total.compareTo(BigDecimal.valueOf(1000000000))<=0&&total.stripTrailingZeros().scale()<=4);
        String x=id();
        db.run("""
            INSERT INTO orders(id,customer_id,restaurant_id,total,status,lat,lng,created,changed,ikey,body)
            VALUES(?,?,?,?,'PLACED',?,?,?,?,?,?)
            """,x,customer,shop,total,num(p,"lat"),num(p,"lng"),now(),now(),key,b.toString());
        return new Reply(201,tracking.snapshot(existing(x)));
    }
    Reply payment(JsonObject b){
        String event=text(b,"id");
        valid("payment.succeeded".equals(text(b,"type"))&&b.has("data"));
        var data=b.getAsJsonObject("data");
        String x=text(data,"order_id");
        var o=existing(x);
        check(number(data,"amount").compareTo(number(o,"total"))==0,400,"Amount mismatch");
        check(db.one("SELECT 1 FROM payments WHERE id=?",event)==null &&
              db.run("UPDATE orders SET paid=TRUE,changed=? WHERE id=? AND paid=FALSE AND status='PLACED'",now(),x)==1,
              409,"Duplicate or closed payment");
        db.run("INSERT INTO payments VALUES(?,?)",event,x);
        return ok(obj("received",true));
    }
    void transition(Auth.User u,JsonObject o,String next){
        String x=str(o,"id"),status=str(o,"status"),sub=u.sub();
        boolean restaurant=sub.equals(str(o,"restaurant_id"));
        boolean legal;
        if(next.equals("CANCELLED")){
            u.allow(restaurant||sub.equals(str(o,"customer_id")));
            legal=Set.of("PLACED","ACCEPTED","READY").contains(status);
        }else{
            valid(Set.of("ACCEPTED","READY","PICKED_UP","DELIVERED").contains(next));
            u.allow(Set.of("ACCEPTED","READY").contains(next)?restaurant:sub.equals(str(o,"rider_id")));
            legal=o.get("paid").getAsBoolean()&&next.equals(switch(status){
                case "PLACED" -> "ACCEPTED";
                case "ACCEPTED" -> "READY";
                case "READY" -> str(o,"rider_id")==null?"":"PICKED_UP";
                case "PICKED_UP" -> "DELIVERED";
                default -> "";
            });
        }
        check(legal,409,"Illegal transition or payment pending");
        db.run("UPDATE orders SET status=?,changed=? WHERE id=?",next,now(),x);
        if(next.equals("READY")) db.run("INSERT INTO queue VALUES(?,?)",x,now());
        if(next.equals("CANCELLED")) dispatch.cleanup(x);
    }
    Reply handle(String method,String path,String bearer,String key,String signature,byte[] raw){
        try{
            check(raw.length<=65536,413,"Body too large");
            boolean get=method.equals("GET");
            check(get||method.equals("POST"),405,"Unsupported method");
            boolean webhook=!get&&path.equals("/api/payments/webhook");
            if(webhook) auth.signature(signature,raw);
            JsonObject b=raw.length==0?obj():JsonParser.parseString(new String(raw,UTF_8)).getAsJsonObject();
            if(webhook) return db.tx(()->payment(b));
            if(eval&&!get&&path.equals("/api/eval/actors")) return db.tx(()->ok(seed(b)));
            var user=auth.verify(bearer);
            synchronized(counts){
                if(minute!=now()/60000){ counts.clear(); minute=now()/60000; }
                check(counts.merge(user.sub(),1,Integer::sum)<=limit,429,"Rate limit reached");
            }
            if(!get&&path.equals("/api/support/ask")){
                String x=text(b,"order_id");
                db.tx(()->{user.allow(user.sub().equals(str(existing(x),"customer_id")));return null;});
                return ok(tracking.ask(x,text(b,b.has("question")?"question":"message")));
            }
            return db.tx(()->route(user,get,path,b,key));
        }catch(Failure f){ return new Reply(f.code,obj("error",obj("code",f.code,"message",f.getMessage()))); }
        catch(JsonParseException|ArithmeticException|ClassCastException|IllegalArgumentException ex){
            return badInput();
        }catch(IllegalStateException ex){
            if(ex.getCause() instanceof java.sql.SQLException) throw ex;
            return badInput();
        }
    }
    Reply badInput(){ return new Reply(400,obj("error",obj("code",400,"message","Invalid input"))); }
    Reply route(Auth.User u,boolean get,String path,JsonObject b,String key){
        String sub=u.sub();
        if(!get&&path.equals("/api/orders")){
            check(u.role().equals("customer"),403,"Customer required");
            return create(sub,key,b);
        }
        String[] p=path.split("/",-1);
        check(p.length>=4&&p[1].equals("api"),404,"Route not found");
        String x=p[3];
        if(p[2].equals("riders")&&p.length>=5){
            u.allow(sub.equals(x)&&u.role().equals("rider"));
            check("rider".equals(str(db.actor(x),"role")),404,"Rider not found");
            if(!get&&p.length==5&&p[4].equals("location")){
                point(b);
                db.run("UPDATE actors SET lat=?,lng=?,seen=? WHERE id=?",num(b,"lat"),num(b,"lng"),now(),x);
                return ok(obj("ok",true));
            }
            if(p[4].equals("offers")){
                if(get&&p.length==5) return ok(obj("offers",db.rows(
                    "SELECT offer_id,order_id,expires FROM offers WHERE rider_id=? AND expires>?",x,now())));
                if(!get&&p.length==7&&p[6].equals("accept"))
                    return ok(tracking.snapshot(existing(dispatch.accept(x,p[5]))));
            }
        }
        if(p[2].equals("orders")){
            var o=existing(x);
            u.allow(sub.equals(str(o,"customer_id"))||sub.equals(str(o,"restaurant_id"))||sub.equals(str(o,"rider_id")));
            if(get&&(p.length==4||p.length==5&&p[4].equals("track"))) return ok(tracking.snapshot(o));
            if(!get&&p.length==5&&p[4].equals("status")){
                transition(u,o,text(b,"status"));
                return ok(tracking.snapshot(existing(x)));
            }
        }
        throw new Failure(404,"Route not found");
    }
}
