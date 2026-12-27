package tomato;


import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.io.*;
import com.google.gson.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static tomato.Store.*;

/** Isolated concurrent integration run against the same API handler and worker as Main. */
public class Simulator {
    final Api api;
    JsonObject customer,shop;
    final List<JsonObject> riders=new ArrayList<>();
    final Set<String> pending=ConcurrentHashMap.newKeySet();
    final ExecutorService pool=Executors.newVirtualThreadPerTaskExecutor();
    final String secret=id();
    Simulator(Store db){ api=new Api(db,new Auth(id(),secret),true); }
    static void expect(boolean ok,String label){ if(!ok) throw new AssertionError(label); }

    JsonObject call(String path,JsonObject actor,JsonObject body,int code,String key,String sig){
        var response=api.handle(body==null?"GET":"POST","/api/"+path,"Bearer "+str(actor,"token"),key,sig,
                body==null?new byte[0]:body.toString().getBytes(UTF_8));
        expect(response.code()==code,path+" expected "+code+" received "+response);
        return response.data();
    }
    JsonObject post(String path,JsonObject actor,JsonObject body){ return call(path,actor,body,200,null,null); }
    void status(String x,JsonObject who,String state,int code){
        call("orders/"+x+"/status",who,obj("status",state),code,null,null);
    }
    String ready(boolean checks){
        String key=id();
        var b=obj("restaurant_id",str(shop,"id"),"delivery_location",obj("lat",13,"lng",77.6),"total",250);
        var o=call("orders",customer,b,201,key,null);
        String x=str(o,"id");
        if(checks){
            expect(x.equals(str(call("orders",customer,b,200,key,null),"id")),"idempotency");
            status(x,shop,"ACCEPTED",409);
            call("orders/"+x,riders.getFirst(),null,403,null,null);
            call("orders/"+x,null,null,401,null,null);
        }
        var event=obj("id",id(),"type","payment.succeeded","data",obj("order_id",x,"amount",250));
        String t=String.valueOf(now()/1000);
        String sig="t="+t+",v1="+HexFormat.of().formatHex(Auth.mac(secret,(t+"."+event).getBytes(UTF_8)));
        if(checks) call("payments/webhook",null,event,401,null,sig+"0");
        call("payments/webhook",null,event,200,null,sig);
        if(checks) call("payments/webhook",null,event,409,null,sig);
        status(x,shop,"ACCEPTED",200);
        status(x,shop,"READY",200);
        pending.add(x);
        return x;
    }
    void parallel(int count,IntConsumer task) throws Exception {
        List<Future<?>> futures=new ArrayList<>();
        for(int i=0;i<count;i++){ int index=i; futures.add(pool.submit(()->task.accept(index))); }
        for(var f:futures) f.get();
    }
    void move(int i,double offset){
        var r=riders.get(i);
        post("riders/"+str(r,"id")+"/location",r,obj("lat",12.97+i/10000.0,"lng",77.59+offset));
    }
    void seed(int n) throws Exception {
        var actors=post("eval/actors",null,obj("near",obj("lat",12.97,"lng",77.59),
            "riders",n,"restaurants",1,"customers",1,"rider_capacity",2));
        customer=actors.getAsJsonArray("customers").get(0).getAsJsonObject();
        shop=actors.getAsJsonArray("restaurants").get(0).getAsJsonObject();
        actors.getAsJsonArray("riders").forEach(a->riders.add(a.getAsJsonObject()));
        parallel(n,i->move(i,0));
    }
    void expiry() throws Exception {
        seed(3);
        String x=ready(true);
        var db=api.db;
        db.tx(()->db.run("UPDATE actors SET seen=? WHERE id=?",now()-60001,str(riders.get(0),"id")));
        api.dispatch.tick();
        var f=db.tx(()->db.one("SELECT * FROM offers"));
        expect(str(f,"rider_id").equals(str(riders.get(1),"id")),"nearest online");
        db.tx(()->{
            db.run("UPDATE offers SET expires=?",now()-1);
            return db.run("UPDATE queue SET due=0");
        });
        call("riders/"+str(f,"rider_id")+"/offers/"+str(f,"offer_id")+"/accept",riders.get(1),obj(),409,null,null);
        api.dispatch.tick();
        expect(str(db.tx(()->db.one("SELECT * FROM offers")),"rider_id").equals(str(riders.get(2),"id")),"offer rotation");
        status(x,customer,"CANCELLED",200);
        expect(db.tx(()->db.one("SELECT * FROM offers"))==null,"cancel cleanup");
        pending.clear();
        move(0,0);
        String live=ready(false);
        api.dispatch.tick();
        var active=db.tx(()->db.one("SELECT * FROM offers"));
        race(riders.getFirst(),active);
        var out=new ByteArrayOutputStream();
        var initial=post("orders/"+live+"/track",customer,null);
        var stream=Thread.startVirtualThread(()->{
            try{ new Main(api).stream(out,initial); }
            catch(IOException e){ throw new UncheckedIOException(e); }
        });
        try{
            move(0,0.04);
            status(live,riders.getFirst(),"PICKED_UP",200);
            long deadline=now()+4000;
            while(!out.toString(UTF_8).contains("PICKED_UP")&&now()<deadline) Thread.sleep(25);
            var frames=out.toString(UTF_8).split("\n\n");
            expect(frames.length>=2&&frames[0].startsWith("data: "),"SSE frames");
            var update=JsonParser.parseString(frames[frames.length-1].substring(6)).getAsJsonObject();
            expect(Math.abs(num(update.getAsJsonObject("rider_location"),"lng")-77.63)<0.00001,"movement");
            expect(!initial.get("eta_minutes").equals(update.get("eta_minutes")),"ETA change");
            if(env("OPENAI_API_KEY","").isBlank()){
                var answer=post("support/ask",customer,obj("order_id",live,"question","why is it late?"));
                expect(str(answer,"status").equals("PICKED_UP")&&str(answer,"tool").equals("explain_delay"),"support");
            }
        }finally{ stream.interrupt(); stream.join(); }
        System.out.println("SSE movement, status and ETA passed");
        System.out.println("Auth, payment, idempotency, offline, expiry, rotation and cancellation passed");
    }
    void race(JsonObject r,JsonObject f) {
        String path="/api/riders/"+str(r,"id")+"/offers/"+str(f,"offer_id")+"/accept";
        Supplier<Integer> accept=()->api.handle("POST",path,"Bearer "+str(r,"token"),null,null,new byte[0]).code();
        var first=CompletableFuture.supplyAsync(accept,pool);
        var second=CompletableFuture.supplyAsync(accept,pool);
        expect(Math.min(first.join(),second.join())==200&&Math.max(first.join(),second.join())==409,"double acceptance");
        String x=str(f,"order_id");
        expect(pending.remove(x),"duplicate assignment");
        var tracked=post("orders/"+x+"/track",customer,null);
        expect(str(r,"id").equals(str(tracked,"rider_id"))&&str(tracked,"eta_minutes")!=null,"tracking");
    }
    void run(int count) throws Exception {
        seed(100);
        long start=now();
        var worker=Executors.newSingleThreadScheduledExecutor();
        try{
            var job=worker.scheduleWithFixedDelay(api.dispatch::tick,0,75,TimeUnit.MILLISECONDS);
            parallel(count,i->ready(i==0));
            expect(pending.size()==count,"unique orders");
            int round=0;
            while(!pending.isEmpty()){
                if(job.isDone()) job.get();
                expect(now()-start<120000,"dispatch timeout");
                Thread.sleep(200);
                double offset=++round*0.0001;
                parallel(100,i->move(i,offset));
                var batch=new ConcurrentHashMap<Integer,JsonArray>();
                parallel(100,i->{
                    var r=riders.get(i);
                    var offers=post("riders/"+str(r,"id")+"/offers",r,null).getAsJsonArray("offers");
                    expect(offers.size()<=2,"capacity");
                    if(!offers.isEmpty()) batch.put(i,offers);
                });
                List<Runnable> accepts=new ArrayList<>();
                batch.forEach((i,list)->list.forEach(f->accepts.add(()->race(riders.get(i),f.getAsJsonObject()))));
                parallel(accepts.size(),i->accepts.get(i).run());
                var breach=api.db.tx(()->api.db.one("""
                    SELECT rider_id FROM orders WHERE status IN ('READY','PICKED_UP') AND rider_id IS NOT NULL
                    GROUP BY rider_id HAVING COUNT(*)>2
                    """));
                expect(breach==null,"active load exceeded");
                parallel(100,i->{
                    if(batch.containsKey(i)) for(var f:batch.get(i)){
                        String x=str(f.getAsJsonObject(),"order_id");
                        status(x,riders.get(i),"PICKED_UP",200);
                        status(x,riders.get(i),"DELIVERED",200);
                    }
                });
            }
            System.out.printf("%d delivered, 100 riders, no duplicates or capacity breaches, %d ms%n",count,now()-start);
        }finally{ worker.shutdownNow(); }
    }
    public static void main(String[] args) throws Exception {
        for(int test=0;test<2;test++){
            try(var db=new Store("mem:"+id())){
                var s=new Simulator(db);
                try{
                    if(test==0) s.expiry();
                    else s.run(args.length==0?200:Integer.parseInt(args[0]));
                }finally{ s.pool.close(); }
            }
        }
    }
}


