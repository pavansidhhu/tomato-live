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
                boolean docs=path.equals("/")||path.equals("/docs")||path.equals("/docs/");
                if(docs||path.equals("/openapi.json")){
                    try(var in=Main.class.getResourceAsStream(docs?"/docs.html":"/openapi.json")){
                        send(e,200,docs?"text/html; charset=utf-8":"application/json",in.readAllBytes());
                    }
                    return;
                }
            }
            var h=e.getRequestHeaders();
            Api.Reply reply;
            try{
                reply=api.handle(method,path,h.getFirst("Authorization"),h.getFirst("Idempotency-Key"),
                    h.getFirst("X-Signature"),e.getRequestBody().readNBytes(65537));
            }catch(RuntimeException ex){
                ex.printStackTrace();
                reply=new Api.Reply(500,obj("error",obj("code",500,"message","Internal error")));
            }
            if(reply.code()==200&&path.endsWith("/track")&&method.equals("GET")){
                e.getResponseHeaders().set("Content-Type","text/event-stream");
                e.getResponseHeaders().set("X-Accel-Buffering","no");
                e.sendResponseHeaders(200,0);
                stream(e.getResponseBody(),reply.data());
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
        server.createContext("/",new Main(api)::serve);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        var worker=Executors.newSingleThreadScheduledExecutor();
        worker.scheduleWithFixedDelay(()->{
            try{ api.dispatch.tick(); }catch(RuntimeException ex){ ex.printStackTrace(); }
        },0,75,TimeUnit.MILLISECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(()->{
            worker.shutdownNow(); server.stop(1);
            try{ db.close(); }catch(Exception e){ e.printStackTrace(); }
        }));
        server.start();
        System.out.println("Tomato listening on "+server.getAddress());
    }
}

