package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Snapshot-consistent views over the writer's own scenes and LOD references. */
final class MapStore {
    static void metadata(Connection db,int id,JsonObject tile)throws SQLException{
        try(PreparedStatement update=db.prepareStatement("UPDATE scenes SET meta=? WHERE id=?")){
            update.setString(1,metadata(tile));update.setInt(2,id);
            if(update.executeUpdate()!=1)throw new SQLException("Missing map tile "+id);
        }
    }
    static String metadata(JsonObject tile){
        JsonObject meta=new JsonObject();
        for(Map.Entry<String,JsonElement> e:tile.entrySet())if(!e.getKey().equals("files"))meta.add(e.getKey(),e.getValue());
        JsonObject extras=new JsonObject();
        for(Map.Entry<String,JsonElement> e:tile.getAsJsonObject("files").entrySet())
            if(!e.getKey().matches("[0-9]+"))extras.add(e.getKey(),e.getValue());
        if(extras.size()>0)meta.add("files",extras);
        return JSON.toJson(meta);
    }
    static void init(Connection c)throws SQLException{
        try(Statement s=c.createStatement()){
            s.execute("CREATE TABLE IF NOT EXISTS map_info(name TEXT PRIMARY KEY,body BLOB NOT NULL)");
        }
    }
    static byte[] get(Connection c,String key)throws SQLException{
        try(PreparedStatement p=c.prepareStatement("SELECT body FROM map_info WHERE name=?")){
            p.setString(1,key);
            try(ResultSet r=p.executeQuery()){return r.next()?r.getBytes(1):null;}
        }
    }
    static void put(Connection c,String key,byte[] value)throws SQLException{
        try(PreparedStatement p=c.prepareStatement("INSERT OR REPLACE INTO map_info VALUES(?,?)")){
            p.setString(1,key);p.setBytes(2,value);p.executeUpdate();
        }
    }
    static boolean initialized(Connection c)throws SQLException{
        try(Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='map_info'")){
            return r.next();
        }
    }
    static byte[] read(Path site,String key)throws IOException{return readFile(Published.database(site),key);}
    static byte[] readFile(Path file,String key)throws IOException{
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return null;
        try(Connection c=Published.open(file)){return initialized(c)?get(c,key):null;}
        catch(SQLException e){throw new IOException(file.toString(),e);}
    }
    static void write(Path site,String key,byte[] v)throws IOException{writeFile(Published.database(site),key,v);}
    static void writeFile(Path file,String key,byte[] v)throws IOException{
        if(Files.isSymbolicLink(file))throw new IOException("Invalid database path");
        try{
            Class.forName("org.sqlite.JDBC");
            try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+file)){
                if(file.toString().endsWith("-cache.sqlite"))init(c);else Published.init(c);
                put(c,key,v);
            }
        }catch(SQLException|ClassNotFoundException e){throw new IOException(file.toString(),e);}
    }
    static boolean visible(Path site){
        try{return read(site,"publication")!=null;}
        catch(IOException e){throw new UncheckedIOException(e);}
    }
    static JsonObject header(JsonObject data){
        JsonObject result=new JsonObject(),scene=new JsonObject();
        data.entrySet().forEach(e->{if(!e.getKey().equals("scenes"))result.add(e.getKey(),e.getValue());});
        data.getAsJsonArray("scenes").get(0).getAsJsonObject().entrySet().forEach(e->{
            if(!e.getKey().equals("tiles"))scene.add(e.getKey(),e.getValue());
        });
        JsonArray scenes=new JsonArray();scenes.add(scene);result.add("scenes",scenes);
        return result;
    }
    static void publish(Connection c,JsonObject data)throws SQLException,IOException{
        if(data==null){
            try(Statement s=c.createStatement()){s.executeUpdate("DELETE FROM map_info WHERE name IN ('publication','header','revision')");}
            return;
        }
        put(c,"header",gzip(bytes(JSON.toJson(header(data)))));
        put(c,"revision",bytes(JSON.toJson(obj("revision",str(data,"liveRevision","")))));
        put(c,"publication",bytes(UUID.randomUUID().toString()));
    }
    interface Visitor {void tile(JsonObject t)throws IOException;}
    static void tiles(Connection c,Visitor visitor)throws SQLException,IOException{
        try(Statement a=c.createStatement();Statement b=c.createStatement();
            ResultSet rows=a.executeQuery("SELECT id,meta,hash FROM scenes ORDER BY id");
            ResultSet levels=b.executeQuery("SELECT scene,step,hash FROM lods ORDER BY scene,step")){
            boolean more=levels.next();
            while(rows.next()){
                int id=rows.getInt(1);
                JsonObject t=parse(rows.getString(2));
                JsonObject files=t.has("files")?t.getAsJsonObject("files"):new JsonObject();
                byte[] hash=rows.getBytes(3);
                if(hash!=null)files.addProperty("1",Storage.name(1,hash));
                while(more&&levels.getInt(1)==id){
                    int step=levels.getInt(2);
                    files.addProperty(""+step,Storage.name(step,levels.getBytes(3)));
                    more=levels.next();
                }
                t.add("files",files);
                visitor.tile(t);
            }
            if(more)throw new IOException("Orphaned LOD row");
        }
    }
    static JsonObject readMap(Path site,int x,int z,int width)throws IOException{
        try(Connection c=Published.open(Published.database(site))){
            c.setAutoCommit(false);
            JsonObject data=parse(text(unzip(get(c,"header"))));
            JsonObject scene=data.getAsJsonArray("scenes").get(0).getAsJsonObject();
            if(width>0)scene.remove("wide");
            JsonArray keep=new JsonArray();scene.add("tiles",keep);
            tiles(c,t->{
                int a=num(t,"x"),b=num(t,"z");
                if(width<=0||a<(long)x+width&&b<(long)z+width&&(long)a+num(t,"width")>x&&(long)b+num(t,"depth")>z)keep.add(t);
            });
            return data;
        }catch(SQLException e){throw new IOException(e);}
    }
}
