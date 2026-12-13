package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import com.google.gson.*;
import com.google.gson.stream.JsonWriter;
import com.sun.net.httpserver.HttpExchange;
import static local.maimap.engine.IO.*;

/** One version per changed map tile. Half-open intervals let old dates expire independently. */
final class Timeline {
    private static Path path(Path directory){return directory.resolve("timeline.sqlite");}
    private static Connection open(Path dir,boolean write)throws SQLException,IOException{
        Path file=path(dir);
        try{Class.forName("org.sqlite.JDBC");}catch(ClassNotFoundException e){throw new IOException(e);}
        if(Files.isSymbolicLink(file))throw new IOException("Invalid timeline path");
        return DriverManager.getConnection("jdbc:sqlite:"+file.toUri().toASCIIString()+(write?"?mode=rwc":"?mode=ro"));
    }
    static void dates(Path directory,List<String> dates)throws IOException{
        if(!Files.isRegularFile(path(directory)))return;
        try(Connection c=open(directory,false);Statement s=c.createStatement();
            ResultSet rows=s.executeQuery("SELECT stamp FROM frames")){
            while(rows.next())dates.add(rows.getString(1));
        }catch(SQLException e){throw new IOException(e);}
    }
    private final Map<String,JsonObject> pending=new LinkedHashMap<>();
    private boolean reconcile=true;
    private JsonObject header;
    private Collection<JsonObject> current;
    private JsonObject wide;
    private boolean published;

    void edited(int level,JsonObject tile,boolean remove){
        if(!reconcile)pending.put(level+":"+ArchiveUpdates.key(tile),remove?null:tile);
    }
    void publish(JsonObject data,Collection<JsonObject> tiles){
        // Shallow copies only. Never serialize or clone the whole tile array.
        header=new JsonObject();
        data.entrySet().forEach(e->{
            String k=e.getKey();
            if(!k.equals("scenes")&&!k.equals("liveUpdates")&&!k.equals("liveRevision"))header.add(k,e.getValue());
        });
        JsonObject scene=data.getAsJsonArray("scenes").get(0).getAsJsonObject();
        JsonObject view=new JsonObject();
        scene.entrySet().forEach(e->{if(!e.getKey().equals("tiles")&&!e.getKey().equals("wide"))view.add(e.getKey(),e.getValue());});
        wide=scene.getAsJsonObject("wide");
        if(wide!=null){
            JsonObject levels=new JsonObject();
            wide.entrySet().forEach(e->levels.add(e.getKey(),new JsonArray()));
            view.add("wide",levels);
        }
        JsonArray scenes=new JsonArray();scenes.add(view);header.add("scenes",scenes);
        current=tiles;published=true;
    }
    private static final String LIVE=" FROM versions WHERE until IS NULL";
    private static final String AT=" FROM versions WHERE since<=? AND (until IS NULL OR until>?)";
    private static final class Changes implements AutoCloseable{
        final PreparedStatement get,end,put;
        final String stamp;
        boolean changed;
        Changes(Connection c,String stamp)throws SQLException{
            this.stamp=stamp;
            get=c.prepareStatement("SELECT body"+LIVE+" AND k=?");
            end=c.prepareStatement("UPDATE versions SET until=? WHERE until IS NULL AND k=?");
            put=c.prepareStatement("INSERT INTO versions(k,since,body) VALUES(?,?,?)");
        }
        void apply(String key,JsonObject value)throws SQLException{
            String body=value==null?null:JSON.toJson(value);
            get.setString(1,key);
            try(ResultSet row=get.executeQuery()){
                if(row.next()){
                    if(row.getString(1).equals(body))return;
                }else if(body==null)return;
            }
            end.setString(1,stamp);end.setString(2,key);end.executeUpdate();
            if(body!=null){
                put.setString(1,key);put.setString(2,stamp);put.setString(3,body);put.executeUpdate();
            }
            changed=true;
        }
        public void close()throws SQLException{get.close();end.close();put.close();}
    }
    private void baseline(Connection c,Changes changes)throws SQLException{
        // Reconcile only at startup, including changes published before an unclean exit.
        Set<String> missing=new HashSet<>();
        try(Statement s=c.createStatement();ResultSet rows=s.executeQuery("SELECT k"+LIVE+" AND k!='header'")){
            while(rows.next())missing.add(rows.getString(1));
        }
        for(JsonObject tile:current){
            String k="0:"+ArchiveUpdates.key(tile);missing.remove(k);changes.apply(k,tile);
        }
        if(wide!=null)for(Map.Entry<String,JsonElement> level:wide.entrySet())
            for(JsonElement entry:level.getValue().getAsJsonArray()){
                JsonObject tile=entry.getAsJsonObject();
                String k=level.getKey()+":"+ArchiveUpdates.key(tile);missing.remove(k);changes.apply(k,tile);
            }
        for(String k:missing)changes.apply(k,null);
    }
    boolean capture(Path dir,String stamp)throws IOException{
        if(!published)return false;
        boolean changed;
        try(Connection c=open(dir,true);Statement s=c.createStatement()){
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("CREATE TABLE IF NOT EXISTS frames(stamp TEXT PRIMARY KEY)");
            s.execute("CREATE TABLE IF NOT EXISTS versions(k TEXT,since TEXT,until TEXT,body TEXT NOT NULL,PRIMARY KEY(k,since))");
            s.execute("CREATE UNIQUE INDEX IF NOT EXISTS active ON versions(k) WHERE until IS NULL");
            c.setAutoCommit(false);
            try(ResultSet latest=s.executeQuery("SELECT max(stamp) FROM frames")){
                if(latest.next()&&latest.getString(1)!=null&&stamp.compareTo(latest.getString(1))<=0)return false;
            }
            try(Changes changes=new Changes(c,stamp)){
                changes.apply("header",header);
                if(reconcile)baseline(c,changes);
                else for(Map.Entry<String,JsonObject> e:pending.entrySet())changes.apply(e.getKey(),e.getValue());
                changed=changes.changed;
            }
            if(changed)try(PreparedStatement insert=c.prepareStatement("INSERT INTO frames VALUES(?)")){
                insert.setString(1,stamp);insert.executeUpdate();
            }
            c.commit();
        }catch(SQLException e){throw new IOException(e);}
        pending.clear();reconcile=false;published=false;
        return changed;
    }
    static void prune(Path dir,List<String> expired)throws IOException{
        if(expired.isEmpty()||!Files.isRegularFile(path(dir)))return;
        try(Connection c=open(dir,true);Statement s=c.createStatement();
            PreparedStatement drop=c.prepareStatement("DELETE FROM frames WHERE stamp=?")){
            c.setAutoCommit(false);
            for(String stamp:expired){drop.setString(1,stamp);drop.executeUpdate();}
            s.executeUpdate("DELETE FROM versions WHERE until IS NOT NULL AND NOT EXISTS "+
                "(SELECT 1 FROM frames WHERE stamp>=since AND stamp<until)");
            c.commit();
        }catch(SQLException e){throw new IOException(e);}
    }
    static void retain(Path dir,Set<String> keep)throws IOException{
        if(!Files.isRegularFile(path(dir)))return;
        try(Connection c=open(dir,false);Statement s=c.createStatement();
            ResultSet rows=s.executeQuery("SELECT body FROM versions")){
            while(rows.next()){
                JsonObject row=parse(rows.getString(1));
                if(row.has("catalogFiles"))Engine.retainCatalog(row,keep);
                else row.getAsJsonObject("files").entrySet().forEach(e->keep.add(e.getValue().getAsString()));
            }
        }catch(SQLException e){throw new IOException(e);}
    }
    private static void array(JsonWriter out,PreparedStatement tiles,String level)throws SQLException,IOException{
        out.beginArray();
        tiles.setString(3,level+":*");
        try(ResultSet rows=tiles.executeQuery()){
            while(rows.next())out.jsonValue(rows.getString(1));
        }
        out.endArray();
    }
    static void stream(Connection c,String stamp,OutputStream target)throws SQLException,IOException{
        try(PreparedStatement meta=c.prepareStatement("SELECT body"+AT+" AND k='header'");
            PreparedStatement tiles=c.prepareStatement("SELECT body"+AT+" AND k GLOB ?");
            JsonWriter out=new JsonWriter(new BufferedWriter(new OutputStreamWriter(target,"UTF-8")))){
            meta.setString(1,stamp);meta.setString(2,stamp);tiles.setString(1,stamp);tiles.setString(2,stamp);
            JsonObject header;
            try(ResultSet row=meta.executeQuery()){
                if(!row.next())throw new IOException("Missing timeline header");
                header=parse(row.getString(1));
            }
            JsonObject scene=header.remove("scenes").getAsJsonArray().get(0).getAsJsonObject();
            JsonElement wide=scene.remove("wide");
            out.beginObject();
            for(Map.Entry<String,JsonElement> e:header.entrySet())JSON.toJson(e.getValue(),out.name(e.getKey()));
            out.name("scenes").beginArray().beginObject();
            for(Map.Entry<String,JsonElement> e:scene.entrySet())JSON.toJson(e.getValue(),out.name(e.getKey()));
            array(out.name("tiles"),tiles,"0");
            if(wide!=null){
                out.name("wide").beginObject();
                for(String level:wide.getAsJsonObject().keySet())array(out.name(level),tiles,level);
                out.endObject();
            }
            out.endObject().endArray().endObject();
        }
    }
    static boolean serve(Path directory,String stamp,HttpExchange req,boolean head)throws IOException{
        if(!Files.isRegularFile(path(directory)))return false;
        try(Connection c=open(directory,false);PreparedStatement find=c.prepareStatement("SELECT 1 FROM frames WHERE stamp=?")){
            c.setAutoCommit(false);
            find.setString(1,stamp);
            try(ResultSet rows=find.executeQuery()){if(!rows.next())return false;}
            req.getResponseHeaders().set("Content-Type","application/json");
            req.sendResponseHeaders(200,head?-1:0);
            if(!head)stream(c,stamp,new GZIPOutputStream(req.getResponseBody(),32768));
            return true;
        }catch(SQLException e){throw new IOException(e);}
    }
}
