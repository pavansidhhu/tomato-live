package tomato;


import com.google.gson.JsonObject;
import static tomato.Store.*;
import static java.lang.Math.*;

class Dispatch {
    private final Store db;
    private final double radius=Double.parseDouble(env("RADIUS_KM","5"));
    Dispatch(Store db){ this.db=db; }

    static double km(JsonObject a,JsonObject b){
        double lat=toRadians(num(a,"lat")), other=toRadians(num(b,"lat"));
        double h=pow(sin((lat-other)/2),2)+cos(lat)*cos(other)*
                pow(sin(toRadians(num(a,"lng")-num(b,"lng"))/2),2);
        return 12742*asin(sqrt(min(1,h)));
    }
    void cleanup(String x){
        for(String t:new String[]{"queue","offers","skipped"}) db.run("DELETE FROM "+t+" WHERE order_id=?",x);
    }
    void tick(){
        db.tx(()->{
            for(var job:db.rows("SELECT order_id FROM queue WHERE due<=? ORDER BY due LIMIT 20",now()))
                offer(str(job,"order_id"));
            return null;
        });
    }
    private void offer(String x){
        long t=now();
        var old=db.one("SELECT * FROM offers WHERE order_id=?",x);
        if(old!=null){
            if(time(old,"expires")>t) return;
            db.run("MERGE INTO skipped KEY(order_id,rider_id) VALUES(?,?,?)",x,str(old,"rider_id"),t+30000);
            db.run("DELETE FROM offers WHERE order_id=?",x);
        }
        var shop=db.actor(str(db.order(x),"restaurant_id"));
        double lat=num(shop,"lat"),lng=num(shop,"lng"),dy=radius/110;
        double dx=dy/max(0.00001,cos(toRadians(min(90,abs(lat)+dy))));
        if(abs(lng)+dx>=180) dx=360;
        String winner=null;
        double best=Double.POSITIVE_INFINITY;
        for(var r:db.rows("""
            SELECT a.id,a.lat,a.lng FROM actors a WHERE role='rider'
            AND lat BETWEEN ? AND ? AND lng BETWEEN ? AND ? AND seen>?
            AND NOT EXISTS (SELECT 1 FROM skipped WHERE order_id=? AND rider_id=a.id AND until_ms>?)
            AND capacity > (SELECT COUNT(*) FROM offers WHERE rider_id=a.id AND expires>?)
                         + (SELECT COUNT(*) FROM orders WHERE rider_id=a.id AND status IN ('READY','PICKED_UP'))
            """,lat-dy,lat+dy,lng-dx,lng+dx,t-60000,x,t,t)){
            double distance=km(r,shop);
            if(distance<=radius && distance<best){ best=distance; winner=str(r,"id"); }
        }
        long due=now()+(winner==null?1000:30000);
        if(winner!=null) db.run("INSERT INTO offers VALUES(?,?,?,?)",id(),x,winner,due);
        db.run("UPDATE queue SET due=? WHERE order_id=?",due,x);
    }
    String accept(String rider,String offer){
        var row=db.one("""
            SELECT f.order_id FROM offers f JOIN actors a ON a.id=f.rider_id
            WHERE f.offer_id=? AND a.id=? AND expires>? AND seen>?
            AND capacity > (SELECT COUNT(*) FROM orders WHERE rider_id=a.id AND status IN ('READY','PICKED_UP'))
            """,offer,rider,now(),now()-60000);
        String x=str(row,"order_id");
        if(x==null || db.run("""
            UPDATE orders SET rider_id=?,changed=? WHERE id=? AND status='READY' AND rider_id IS NULL
            """,rider,now(),x)!=1) throw new Api.Failure(409,"Offer unavailable");
        cleanup(x);
        return x;
    }
}
