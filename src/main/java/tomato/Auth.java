package tomato;


import java.util.*;
import java.security.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static java.nio.charset.StandardCharsets.UTF_8;
import static tomato.Store.*;
import static tomato.Api.*;
import com.google.gson.JsonParser;

class Auth {
    final String secret,webhook;
    Auth(String secret,String webhook){
        if(secret.length()<32||webhook.isBlank()) throw new IllegalArgumentException("Set JWT_SECRET (32+ characters) and WEBHOOK_SECRET");
        this.secret=secret;
        this.webhook=webhook;
    }
    static byte[] mac(String key,byte[]... parts){
        try{
            var h=Mac.getInstance("HmacSHA256");
            h.init(new SecretKeySpec(key.getBytes(UTF_8),"HmacSHA256"));
            for(var part:parts) h.update(part);
            return h.doFinal();
        } catch(GeneralSecurityException ex){ throw new IllegalStateException(ex); }
    }
    static String encode(byte[] b){ return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
    String token(String sub,String role){
        String s=encode(obj("alg","HS256","typ","JWT").toString().getBytes(UTF_8))+"."
                +encode(obj("sub",sub,"role",role,"exp",now()/1000+86400).toString().getBytes(UTF_8));
        return s+"."+encode(mac(secret,s.getBytes(UTF_8)));
    }
    record User(String sub,String role){
        void allow(boolean condition){
            check(condition||role.equals("admin"),403,"Forbidden");
        }
    }
    User verify(String header){
        try{
            if(header!=null&&header.startsWith("Bearer ")){
                String[] p=header.substring(7).split("[.]",-1);
                if(p.length==3 && MessageDigest.isEqual(mac(secret,(p[0]+"."+p[1]).getBytes(UTF_8)),Base64.getUrlDecoder().decode(p[2]))){
                    var o=JsonParser.parseString(new String(Base64.getUrlDecoder().decode(p[1]),UTF_8)).getAsJsonObject();
                    if(time(o,"exp")>now()/1000) return new User(str(o,"sub"),str(o,"role"));
                }
            }
        } catch(RuntimeException ignored){}
        throw new Failure(401,"Invalid or expired token");
    }
    void signature(String header,byte[] raw){
        if(header!=null&&header.matches("t=[0-9]{1,12},v1=[a-f0-9]{64}")){
            String[] p=header.substring(2).split(",v1=");
            if(Math.abs(now()/1000-Long.parseLong(p[0]))<=300 &&
                MessageDigest.isEqual(mac(webhook,(p[0]+".").getBytes(UTF_8),raw),HexFormat.of().parseHex(p[1]))) return;
        }
        throw new Failure(401,"Invalid signature or timestamp");
    }
}
