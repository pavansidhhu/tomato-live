package tomato;


import com.sun.net.httpserver.*;
import java.net.*;
import java.io.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static tomato.Store.*;

public class Main {
    final Api api;
    Main(Api api){ this.api=api; }

    // Only requests carrying a demo capability use an isolated, temporary store.
    static class Workspace {
        final Api service;
        volatile long last=now();
        Workspace() throws java.sql.SQLException {
            service=new Api(new Store("mem:"+id()),new Auth(id(),id()),true);
        }
    }
    final ConcurrentMap<String,Workspace> demos=new ConcurrentHashMap<>();
    synchronized String startDemo() throws IOException {
        if(demos.size()>=16) return null;
        String key=id();
        try { demos.put(key,new Workspace()); }
        catch(java.sql.SQLException ex){ throw new IOException(ex); }
        return key;
    }
    void tick(){
        api.dispatch.tick();
        demos.forEach((key,w)->{
            try{
                if(now()-w.last>1800000 && demos.remove(key,w)) w.service.db.close();
                else w.service.dispatch.tick();
            } catch(Exception ex){ ex.printStackTrace(); }
        });
    }
    static void error(HttpExchange e,int code,String msg) throws IOException {
        send(e,code,"application/json",obj("error",obj("code",code,"message",msg)).toString().getBytes(UTF_8));
    }

    static void send(HttpExchange e,int code,String type,byte[] bytes) throws IOException {
        e.getResponseHeaders().set("Content-Type",type);
        e.sendResponseHeaders(code,bytes.length);
        e.getResponseBody().write(bytes);
    }
    void serve(HttpExchange e) throws IOException {
        try(e){
            String path=e.getRequestURI().getPath(),method=e.getRequestMethod();
            e.getResponseHeaders().set("Cache-Control","no-store");
            if(method.equals("GET")){
                if(path.equals("/health")){
                    send(e,200,"application/json",obj("ok",true).toString().getBytes(UTF_8));
                    return;
                }
                if(path.equals("/")){
                    try(var in=Main.class.getResourceAsStream("/index.html")){
                        send(e,200,"text/html; charset=utf-8",in.readAllBytes());
                    }
                    return;
                }
                boolean docs=path.equals("/docs")||path.equals("/docs/");
                if(docs||path.equals("/openapi.json")){
                    try(var in=Main.class.getResourceAsStream(docs?"/docs.html":"/openapi.json")){
                        send(e,200,docs?"text/html; charset=utf-8":"application/json",in.readAllBytes());
                    }
                    return;
                }
            }
            var h=e.getRequestHeaders();
            if(api.eval && method.equals("POST") && path.equals("/demo/session") && "start".equals(h.getFirst("X-Tomato-Demo"))){
                String key=startDemo();
                if(key==null) error(e,503,"All demo seats are in use. Please try again later.");
                else send(e,201,"application/json",obj("key",key).toString().getBytes(UTF_8));
                return;
            }
            String key=h.getFirst("X-Tomato-Demo");
            Workspace room=key==null?null:demos.get(key);
            if(key!=null && room==null){error(e,410,"Demo expired. Reset the workspace to start again.");return;}
            if(room!=null) room.last=now();
            Api service=room==null?api:room.service;
            if(room!=null && method.equals("POST") && path.equals("/demo/end")){
                room.last=0;
                send(e,200,"application/json","{}".getBytes(UTF_8));return;
            }
            Api.Reply reply;
            try{
                byte[] raw=e.getRequestBody().readNBytes(65537);
                String sig=h.getFirst("X-Signature");
                if(room!=null && method.equals("POST") && path.equals("/demo/pay")){
                    var user=service.auth.verify(h.getFirst("Authorization"));
                    String orderId=new String(raw,UTF_8);
                    var order=service.db.tx(()->service.db.order(orderId));
                    if(order==null||!user.sub().equals(str(order,"customer_id"))){error(e,403,"Forbidden");return;}
                    raw=obj("id",id(),"type","payment.succeeded","data",obj("order_id",orderId,"amount",order.get("total"))).toString().getBytes(UTF_8);
                    String t=String.valueOf(now()/1000);
                    sig="t="+t+",v1="+java.util.HexFormat.of().formatHex(Auth.mac(service.auth.webhook,(t+".").getBytes(UTF_8),raw));
                    path="/api/payments/webhook";
                }
                reply=service.handle(method,path,h.getFirst("Authorization"),h.getFirst("Idempotency-Key"),sig,raw);
            }catch(Api.Failure f){
                error(e,f.code,f.getMessage());return;
            }catch(RuntimeException ex){
                ex.printStackTrace();
                reply=new Api.Reply(500,obj("error",obj("code",500,"message","Internal error")));
            }
            if(reply.code()==200&&path.endsWith("/track")&&method.equals("GET")){
                e.getResponseHeaders().set("Content-Type","text/event-stream");
                e.getResponseHeaders().set("X-Accel-Buffering","no");
                e.sendResponseHeaders(200,0);
                new Main(service).stream(e.getResponseBody(),reply.data());
            }else send(e,reply.code(),"application/json",reply.data().toString().getBytes(UTF_8));
        }
    }
    void stream(OutputStream out,com.google.gson.JsonObject snapshot) throws IOException {
        String x=str(snapshot,"id"),last="";
        long sent=0;
        while(true){
            String data=snapshot.toString();
            if(!last.equals(data)||now()-sent>=10000){
                out.write(("data: "+data+"\n\n").getBytes(UTF_8));
                out.flush();
                last=data; sent=now();
            }
            try{ Thread.sleep(500); }catch(InterruptedException ex){ Thread.currentThread().interrupt(); return; }
            snapshot=api.db.tx(()->api.tracking.snapshot(api.existing(x)));
        }
    }
    public static void main(String[] args) throws Exception {
        boolean eval=env("ENABLE_EVAL","0").equals("1");
        var auth=new Auth(env("JWT_SECRET",""),env("WEBHOOK_SECRET",""));
        if(args.length>0&&args[0].equals("--admin")){
            System.out.println(auth.token("ops","admin")); return;
        }
        var db=new Store(env("DB","./tomato"));
        var api=new Api(db,auth,eval);
        var server=HttpServer.create(new InetSocketAddress(env("HOST","127.0.0.1"),Integer.parseInt(env("PORT","3000"))),256);
        var app=new Main(api);
        server.createContext("/",app::serve);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        var worker=Executors.newSingleThreadScheduledExecutor();
        worker.scheduleWithFixedDelay(()->{
            try{ app.tick(); }catch(RuntimeException ex){ ex.printStackTrace(); }
        },0,75,TimeUnit.MILLISECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(()->{
            worker.shutdownNow(); server.stop(1);
            try{ db.close(); }catch(Exception e){ e.printStackTrace(); }
        }));
        server.start();
        System.out.println("Tomato listening on "+server.getAddress());
    }
}

