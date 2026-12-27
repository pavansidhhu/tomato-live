package tomato;


import java.sql.*;
import java.util.*;
import java.util.function.Supplier;
import com.google.gson.*;

class Store implements AutoCloseable {
    private final Connection db;
    static final Gson JSON = new GsonBuilder().serializeNulls().create();
    static String id() { return UUID.randomUUID().toString(); }
    static long now() { return System.currentTimeMillis(); }
    static String env(String name,String fallback) { return System.getenv().getOrDefault(name,fallback); }
    static JsonObject obj(Object... pairs) {
        var out=new JsonObject();
        for(int i=0;i<pairs.length;i+=2) out.add((String)pairs[i],JSON.toJsonTree(pairs[i+1]));
        return out;
    }
    Store(String path) throws SQLException {
        db=DriverManager.getConnection("jdbc:h2:"+path+";DATABASE_TO_LOWER=TRUE;WRITE_DELAY=0");
        try(var st=db.createStatement()){
            st.execute("""
                CREATE TABLE IF NOT EXISTS actors(id VARCHAR PRIMARY KEY, role VARCHAR, lat DOUBLE, lng DOUBLE, capacity INT, seen BIGINT);
                CREATE INDEX IF NOT EXISTS geo ON actors(role,lat,lng,seen);
                CREATE TABLE IF NOT EXISTS orders(id VARCHAR PRIMARY KEY, customer_id VARCHAR, restaurant_id VARCHAR,
                  total DECIMAL(22,4), status VARCHAR, paid BOOLEAN DEFAULT FALSE, rider_id VARCHAR,
                  lat DOUBLE,lng DOUBLE,created BIGINT,changed BIGINT,ikey VARCHAR,body VARCHAR, UNIQUE(customer_id,ikey));
                CREATE INDEX IF NOT EXISTS active_load ON orders(rider_id,status);
                CREATE TABLE IF NOT EXISTS payments(id VARCHAR PRIMARY KEY,order_id VARCHAR UNIQUE);
                CREATE TABLE IF NOT EXISTS queue(order_id VARCHAR PRIMARY KEY,due BIGINT);
                CREATE INDEX IF NOT EXISTS schedule ON queue(due);
                CREATE TABLE IF NOT EXISTS offers(offer_id VARCHAR PRIMARY KEY,order_id VARCHAR UNIQUE,rider_id VARCHAR,expires BIGINT);
                CREATE INDEX IF NOT EXISTS reservations ON offers(rider_id,expires);
                CREATE TABLE IF NOT EXISTS skipped(order_id VARCHAR,rider_id VARCHAR,until_ms BIGINT,PRIMARY KEY(order_id,rider_id))
                """);
        }
        db.setAutoCommit(false);
    }

    // Single owner of the embedded database. Keep every read/check/write under the same monitor.
    synchronized <T> T tx(Supplier<T> task) {
        try {
            T result=task.get();
            db.commit();
            return result;
        } catch(Exception ex) {
            try { db.rollback(); } catch(SQLException rollback) { ex.addSuppressed(rollback); }
            if(ex instanceof RuntimeException r) throw r;
            throw new IllegalStateException(ex);
        }
    }
    private PreparedStatement prepare(String sql,Object... args) throws SQLException {
        var stmt=db.prepareStatement(sql);
        for(int i=0;i<args.length;i++) stmt.setObject(i+1,args[i]);
        return stmt;
    }
    int run(String sql,Object... args) {
        try(var stmt=prepare(sql,args)){ return stmt.executeUpdate(); }
        catch(SQLException ex){ throw new IllegalStateException(ex); }
    }
    List<JsonObject> rows(String sql,Object... args) {
        try(var stmt=prepare(sql,args);var rs=stmt.executeQuery()){
            var meta=rs.getMetaData();
            var results=new ArrayList<JsonObject>();
            while(rs.next()){
                var row=new JsonObject();
                for(int i=1;i<=meta.getColumnCount();i++)
                    row.add(meta.getColumnLabel(i),JSON.toJsonTree(rs.getObject(i)));
                results.add(row);
            }
            return results;
        } catch(SQLException ex){ throw new IllegalStateException(ex); }
    }
    JsonObject one(String sql,Object... args) {
        var list=rows(sql,args);
        return list.isEmpty()?null:list.getFirst();
    }
    JsonObject actor(String x){ return one("SELECT * FROM actors WHERE id=?",x); }
    JsonObject order(String x){ return one("SELECT * FROM orders WHERE id=?",x); }
    static String str(JsonObject o,String key){
        return o==null||!o.has(key)||o.get(key).isJsonNull()?null:o.get(key).getAsString();
    }
    static double num(JsonObject o,String key){ return o.get(key).getAsDouble(); }
    static long time(JsonObject o,String key){ return o.get(key).getAsLong(); }
    @Override public synchronized void close() throws SQLException { db.close(); }
}
