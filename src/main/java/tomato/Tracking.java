package tomato;


import com.google.gson.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import static tomato.Store.*;

class Tracking {
    final Store db;
    Tracking(Store db){ this.db=db; }
    JsonObject snapshot(JsonObject o){
        String status=str(o,"status"),rider=str(o,"rider_id");
        boolean done=Set.of("DELIVERED","CANCELLED").contains(status);
        boolean paid=o.get("paid").getAsBoolean();
        var r=done||rider==null?null:db.actor(rider);
        var shop=db.actor(str(o,"restaurant_id"));
        boolean online=r!=null&&time(r,"seen")>now()-60000;
        double distance=status.equals("PICKED_UP")?Dispatch.km(r,o):
            Dispatch.km(shop,o)+(r==null?0:Dispatch.km(r,shop));
        double age=(now()-time(o,"changed"))/60000.0;
        double prep=Set.of("ACCEPTED","PLACED").contains(status)?Math.max(1,15-age):0;
        Integer eta=done||!paid||r!=null&&!online?null:(int)Math.ceil(prep+distance*3.75+(r==null?4:1));
        String reason=done?"NONE":!paid?"PAYMENT_PENDING":r!=null&&!online?"RIDER_OFFLINE":
            switch(status){
                case "PLACED" -> "AWAITING_RESTAURANT";
                case "ACCEPTED" -> age>15?"KITCHEN_DELAY":"PREPARING";
                case "READY" -> r!=null?"AWAITING_PICKUP":
                    db.one("SELECT 1 FROM offers WHERE order_id=? AND expires>?",str(o,"id"),now())!=null?
                        "AWAITING_RIDER":"SEARCHING_FOR_RIDER";
                default -> age>30?"LONG_TRANSIT":"IN_TRANSIT";
            };
        var result=o.deepCopy();
        result.remove("body"); result.remove("ikey");
        result.add("delivery_location",obj("lat",result.remove("lat"),"lng",result.remove("lng")));
        result.add("rider_location",r==null?JsonNull.INSTANCE:
            obj("lat",num(r,"lat"),"lng",num(r,"lng"),"seen",time(r,"seen"),"online",online));
        result.addProperty("eta_minutes",eta);
        result.addProperty("delay_reason",reason);
        return result;
    }
    private String choose(String question){
        String fallback=question.toLowerCase(Locale.ROOT).matches("(?s).*(why|late|delay|slow|taking).*")?
            "explain_delay":"locate_order";
        String key=env("OPENAI_API_KEY","");
        if(key.isBlank()) return fallback;
        var tools=new JsonArray();
        for(String name:List.of("locate_order","explain_delay"))
            tools.add(obj("type","function","function",obj("name",name,"parameters",obj("type","object","properties",obj()))));
        var body=obj("model",env("MODEL","gpt-4o-mini"),"messages",List.of(obj("role","user","content",question)),
            "tools",tools,"tool_choice","required");
        try(var client=HttpClient.newHttpClient()){
            var request=HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/chat/completions"))
                .timeout(Duration.ofSeconds(4)).header("Authorization","Bearer "+key).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            var function=JsonParser.parseString(response.body()).getAsJsonObject().getAsJsonArray("choices")
                .get(0).getAsJsonObject().getAsJsonObject("message").getAsJsonArray("tool_calls")
                .get(0).getAsJsonObject().getAsJsonObject("function");
            String name=str(function,"name");
            if(Set.of("locate_order","explain_delay").contains(name)) return name;
        }catch(InterruptedException e){ Thread.currentThread().interrupt(); }
        catch(Exception ignored){}
        return fallback;
    }
    JsonObject ask(String x,String question){
        String tool=choose(question);
        // The server binds the authorized order. No model-supplied arguments or prose are trusted.
        var o=db.tx(()->snapshot(db.order(x)));
        String reason=str(o,"delay_reason").toLowerCase(Locale.ROOT).replace('_',' ');
        String answer="Order status is "+str(o,"status")+". Recorded stage is "+reason+".";
        if(tool.equals("explain_delay")) answer+=" No additional cause is confirmed.";
        else if(!o.get("rider_location").isJsonNull()){
            var p=o.getAsJsonObject("rider_location");
            answer+=" Last rider position was "+num(p,"lat")+", "+num(p,"lng")+".";
        }
        if(str(o,"eta_minutes")!=null) answer+=" Estimated arrival in "+str(o,"eta_minutes")+" minutes.";
        return obj("answer",answer,"tool",tool,"order_id",x,"status",o.get("status"),
            "delay_reason",o.get("delay_reason"),"eta_minutes",o.get("eta_minutes"));
    }
}
