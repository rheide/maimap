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
    static Connection open(Path dir,boolean write)throws SQLException,IOException{
        Path file=path(dir);
        try{Class.forName("org.sqlite.JDBC");}catch(ClassNotFoundException e){throw new IOException(e);}
        if(Files.isSymbolicLink(file))throw new IOException("Invalid timeline path");
        return DriverManager.getConnection("jdbc:sqlite:"+file.toUri().toASCIIString()+(write?"?mode=rwc":"?mode=ro"));
    }
    static void upgrade(Path dir)throws IOException{
        if(!Files.isRegularFile(path(dir)))return;
        try(Connection c=open(dir,true)){
            HistoryRow.prepare(c,dir.getParent());
        }catch(SQLException e){throw new IOException(e);}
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
        final Connection db;
        final Path site;
        Changes(Connection c,Path dir,String stamp)throws SQLException{
            db=c;site=dir.getParent();
            this.stamp=stamp;
            get=c.prepareStatement("SELECT body"+LIVE+" AND k=?");
            end=c.prepareStatement("UPDATE versions SET until=? WHERE until IS NULL AND k=?");
            put=c.prepareStatement(HistoryRow.INSERT);
        }
        void apply(String key,JsonObject value)throws SQLException,IOException{
            String body=value==null?null:JSON.toJson(value);
            String previous=null;
            get.setString(1,key);
            try(ResultSet row=get.executeQuery()){
                if(row.next()){
                    previous=HistoryRow.decode(row.getBytes(1));
                    if(previous.equals(body))return;
                }else if(body==null)return;
            }
            end.setString(1,stamp);end.setString(2,key);end.executeUpdate();
            if(body!=null){
                HistoryRow.insert(put,key,stamp,null,body,value);
                if(previous!=null&&key.startsWith("0:"))HistoryDetail.record(db,site,key,stamp,parse(previous),value);
            }
            changed=true;
        }
        public void close()throws SQLException{get.close();end.close();put.close();}
    }
    private void baseline(Connection c,Changes changes)throws SQLException,IOException{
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
            HistoryRow.prepare(c,dir.getParent());
            HistoryDetail.schema(s);
            c.setAutoCommit(false);
            try(ResultSet latest=s.executeQuery("SELECT max(stamp) FROM frames")){
                if(latest.next()&&latest.getString(1)!=null&&stamp.compareTo(latest.getString(1))<=0)return false;
            }
            try(Changes changes=new Changes(c,dir,stamp)){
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
            HistoryDetail.prune(s);
            c.commit();
        }catch(SQLException e){throw new IOException(e);}
    }
    static void excludeHistory(Path dir,Set<String> unused)throws IOException{
        if(!Files.isRegularFile(path(dir)))return;
        Set<String> packed=new HashSet<>();
        try(Connection c=open(dir,false);Statement s=c.createStatement()){
            c.setAutoCommit(false);
            if(HistoryRow.modern(c)){
                try(ResultSet r=s.executeQuery("SELECT name,base FROM details")){
                    while(r.next()){
                        String name=r.getString(1);
                        unused.remove(r.getString(2));
                        if(unused.contains(name)&&HistoryDetail.restore(dir,name)!=null)packed.add(name);
                    }
                }
            }
            try(ResultSet rows=s.executeQuery("SELECT body FROM versions")){
                while(rows.next()){
                    if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                    JsonObject row=parse(HistoryRow.decode(rows.getBytes(1)));
                    if(row.has("catalogFiles")){
                        Set<String> catalog=new HashSet<>();
                        Engine.retainCatalog(row,catalog);
                        unused.removeAll(catalog);
                    }else for(Map.Entry<String,JsonElement> e:row.getAsJsonObject("files").entrySet()){
                        String name=e.getValue().getAsString();
                        if(!packed.contains(name))unused.remove(name);
                    }
                }
            }
        }catch(SQLException e){throw new IOException(e);}
    }
    static void retain(Path dir,Set<String> keep)throws IOException{
        if(!Files.isRegularFile(path(dir)))return;
        try(Connection c=open(dir,false);Statement s=c.createStatement();
            ResultSet rows=s.executeQuery("SELECT body FROM versions")){
            while(rows.next()){
                JsonObject row=parse(HistoryRow.decode(rows.getBytes(1)));
                if(row.has("catalogFiles"))Engine.retainCatalog(row,keep);
                else row.getAsJsonObject("files").entrySet().forEach(e->keep.add(e.getValue().getAsString()));
            }
        }catch(SQLException e){throw new IOException(e);}
    }
    private static void array(JsonWriter out,PreparedStatement tiles,String level)throws SQLException,IOException{
        out.beginArray();
        tiles.setString(3,level+":*");
        try(ResultSet rows=tiles.executeQuery()){
            while(rows.next())out.jsonValue(HistoryRow.decode(rows.getBytes(1)));
        }
        out.endArray();
    }
    static void stream(Connection c,String stamp,OutputStream target)throws SQLException,IOException{
        stream(c,stamp,target,false);
    }
    static void stream(Connection c,String stamp,OutputStream target,boolean packed)throws SQLException,IOException{
        try(PreparedStatement meta=c.prepareStatement("SELECT body"+AT+" AND k='header'");
            PreparedStatement tiles=c.prepareStatement("SELECT body"+AT+" AND k GLOB ?");
            JsonWriter out=new JsonWriter(new BufferedWriter(new OutputStreamWriter(target,"UTF-8")))){
            meta.setString(1,stamp);meta.setString(2,stamp);tiles.setString(1,stamp);tiles.setString(2,stamp);
            JsonObject header;
            try(ResultSet row=meta.executeQuery()){
                if(!row.next())throw new IOException("Missing timeline header");
                header=parse(HistoryRow.decode(row.getBytes(1)));
            }
            JsonObject scene=header.remove("scenes").getAsJsonArray().get(0).getAsJsonObject();
            JsonElement wide=scene.remove("wide");
            out.beginObject();
            for(Map.Entry<String,JsonElement> e:header.entrySet())JSON.toJson(e.getValue(),out.name(e.getKey()));
            Map<Long,Integer> regions=new LinkedHashMap<>();
            if(packed){
                try(PreparedStatement first=c.prepareStatement("SELECT body"+AT+" AND region IS NOT NULL LIMIT 1")){
                    first.setString(1,stamp);first.setString(2,stamp);
                    try(ResultSet r=first.executeQuery()){
                        if(!r.next())packed=false;
                        else{
                            JsonObject files=parse(HistoryRow.decode(r.getBytes(1))).getAsJsonObject("files");
                            out.name("packed").value(true);
                            out.name("levels");JSON.toJson(files.keySet(),Set.class,out);
                        }
                    }
                }
            }
            out.name("scenes").beginArray().beginObject();
            for(Map.Entry<String,JsonElement> e:scene.entrySet())JSON.toJson(e.getValue(),out.name(e.getKey()));
            if(!packed)array(out.name("tiles"),tiles,"0");
            else{
                out.name("tiles").beginArray();
                try(PreparedStatement boxes=c.prepareStatement("SELECT region,bounds"+AT+" AND region IS NOT NULL ORDER BY rowid")){
                    boxes.setString(1,stamp);boxes.setString(2,stamp);
                    try(ResultSet r=boxes.executeQuery()){
                        while(r.next()){
                            int id=regions.computeIfAbsent(r.getLong(1),k->regions.size());
                            java.nio.ByteBuffer box=java.nio.ByteBuffer.wrap(r.getBytes(2)).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                            out.beginArray();
                            while(box.hasRemaining())out.value(box.getInt());
                            out.value(id).endArray();
                        }
                    }
                }
                out.endArray();
            }
            if(wide!=null){
                out.name("wide").beginObject();
                for(String level:wide.getAsJsonObject().keySet())array(out.name(level),tiles,level);
                out.endObject();
            }
            out.endObject().endArray();
            if(packed){
                out.name("regions").beginArray();
                for(long id:regions.keySet())out.value("history-region/"+stamp+"/"+id);
                out.endArray();
            }
            out.endObject();
        }
    }
    static byte[] region(Path directory,String stamp,String key)throws IOException{
        long id;
        try{id=Long.parseLong(key);}catch(NumberFormatException e){return null;}
        if(!Files.isRegularFile(path(directory)))return null;
        try(Connection c=open(directory,false);PreparedStatement p=c.prepareStatement("SELECT body"+AT+
            " AND region=? AND EXISTS(SELECT 1 FROM frames WHERE stamp=?) ORDER BY rowid")){
            p.setString(1,stamp);p.setString(2,stamp);p.setLong(3,id);p.setString(4,stamp);
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            try(ResultSet r=p.executeQuery();JsonWriter out=new JsonWriter(new OutputStreamWriter(new GZIPOutputStream(bytes),"UTF-8"))){
                if(!r.next())return null;
                out.beginArray();
                do{out.jsonValue(HistoryRow.decode(r.getBytes(1)));}while(r.next());
                out.endArray();
            }
            return bytes.toByteArray();
        }catch(SQLException e){throw new IOException(e);}
    }
    static boolean serve(Path directory,String stamp,HttpExchange req,boolean head)throws IOException{
        if(!Files.isRegularFile(path(directory)))return false;
        try(Connection c=open(directory,false);PreparedStatement find=c.prepareStatement("SELECT 1 FROM frames WHERE stamp=?")){
            c.setAutoCommit(false);
            find.setString(1,stamp);
            try(ResultSet rows=find.executeQuery()){if(!rows.next())return false;}
            req.getResponseHeaders().set("Content-Type","application/json");
            req.sendResponseHeaders(200,head?-1:0);
            if(!head)stream(c,stamp,new GZIPOutputStream(req.getResponseBody(),32768),
                "packed=1".equals(req.getRequestURI().getRawQuery())&&HistoryRow.modern(c));
            return true;
        }catch(SQLException e){throw new IOException(e);}
    }
}
