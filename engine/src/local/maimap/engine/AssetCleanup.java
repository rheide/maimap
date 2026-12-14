package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import com.google.gson.*;
import com.google.gson.stream.*;
import static local.maimap.engine.IO.*;

/** Only discover candidates off-thread. The sole publisher rechecks its current
 * roots and removes files between publications, under the map writer lock. */
final class AssetCleanup {
    static final long DAY=86400000L;
    static final Pattern ASSET=Pattern.compile(Web.ASSET);
    final Path site,history;
    final List<String> dates;
    final Set<String> unused=new HashSet<>();
    final Map<String,Long> previous=new HashMap<>();

    AssetCleanup(Path site,List<String> dates){
        this.site=site;history=site.resolve("snapshots");this.dates=dates;
    }
    void scan()throws IOException{
        Path ledger=site.resolve("unused.tsv");
        if(Files.isRegularFile(ledger,LinkOption.NOFOLLOW_LINKS))try(BufferedReader r=Files.newBufferedReader(ledger)){
            for(String line;(line=r.readLine())!=null;){
                String[] fields=line.split("\t");
                if(fields.length==2&&ASSET.matcher(fields[0]).matches())previous.put(fields[0],Long.parseLong(fields[1]));
            }
        }
        try(DirectoryStream<Path> files=Files.newDirectoryStream(site,"*.gz")){
            for(Path p:files){
                String name=p.getFileName().toString();
                if(ASSET.matcher(name).matches())unused.add(name);
            }
        }
        Published.inventory(site,unused);
        if(!Files.isDirectory(history))return;
        Timeline.excludeHistory(history,unused);
        Set<Object> scanned=new HashSet<>();
        try(DirectoryStream<Path> files=Files.newDirectoryStream(history,"*.json.gz")){
            for(Path p:files){
                if(!p.getFileName().toString().matches(Web.DATE+"[.]json[.]gz"))continue;
                Object id=Files.readAttributes(p,BasicFileAttributes.class).fileKey();
                if(id!=null&&!scanned.add(id))continue;
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                try(JsonReader reader=new JsonReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(p),65536),"UTF-8"))){
                    if(reader.peek()!=JsonToken.BEGIN_OBJECT)throw new IOException("Invalid snapshot "+p);
                    scanJson(reader);
                    if(reader.peek()!=JsonToken.END_DOCUMENT)throw new IOException("Trailing data in "+p);
                }
            }
        }
    }
    private void scanJson(JsonReader r)throws IOException{
        switch(r.peek()){
            case BEGIN_OBJECT:
                r.beginObject();
                while(r.hasNext()){
                    String key=r.nextName();
                    if(key.equals("palette")||key.equals("openSpans")||key.equals("rails"))r.skipValue();
                    else scanJson(r);
                }
                r.endObject();break;
            case BEGIN_ARRAY:
                r.beginArray();while(r.hasNext())scanJson(r);r.endArray();break;
            case STRING:unused.remove(r.nextString());break;
            default:r.skipValue();
        }
    }
    void active(JsonObject data){
        unused.remove(str(data,"liveRevision",""));
        unused.remove(str(data,"catalog",""));
        for(String key:new String[]{"pages","sprites"})
            for(JsonElement name:data.getAsJsonObject("catalogFiles").getAsJsonArray(key))unused.remove(name.getAsString());
        for(JsonElement scene:data.getAsJsonArray("scenes")){
            JsonObject map=scene.getAsJsonObject();
            active(map.getAsJsonArray("tiles"));
            if(map.has("wide"))for(Map.Entry<String,JsonElement> e:map.getAsJsonObject("wide").entrySet())
                active(e.getValue().getAsJsonArray());
        }
    }
    void active(JsonArray tiles){
        for(JsonElement tile:tiles)for(Map.Entry<String,JsonElement> f:tile.getAsJsonObject().getAsJsonObject("files").entrySet())
            unused.remove(f.getValue().getAsString());
    }
    int finish(JsonObject data,long now,Connection archive)throws IOException,SQLException{
        active(data);
        StringBuilder ledger=new StringBuilder();
        List<String> expired=new ArrayList<>();
        for(String name:unused){
            long since=previous.getOrDefault(name,now);
            Path path=site.resolve(name);
            boolean loose=Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS);
            if(!loose&&archive==null)continue;
            if(since<=now-DAY&&(!loose||Files.getLastModifiedTime(path).toMillis()<=now-DAY)&&expired.size()<2048)
                expired.add(name);
            else ledger.append(name).append('\t').append(since).append('\n');
        }
        if(archive!=null&&!expired.isEmpty())retire(archive,expired);
        for(String name:expired)Files.deleteIfExists(site.resolve(name));
        atomic(site.resolve("unused.tsv"),bytes(ledger.toString()));
        return expired.size();
    }
    // Only retire known terrain hashes. Protect every scene, LOD and sprite.
    private static void retire(Connection db,List<String> expired)throws SQLException{
        try(Statement s=db.createStatement()){
            s.execute("CREATE TEMP TABLE IF NOT EXISTS obsolete(hash BLOB PRIMARY KEY) WITHOUT ROWID");
            s.execute("DELETE FROM obsolete");
            try(PreparedStatement delete=db.prepareStatement("DELETE FROM published WHERE name=?")){
                for(String name:expired){delete.setString(1,name);delete.addBatch();}
                delete.executeBatch();
            }
            for(String name:expired)if(name.endsWith(".bin.gz")){
                String h=name.substring(name.lastIndexOf('-')+1,name.length()-7);
                if(h.matches("[a-f0-9]{64}"))s.execute("INSERT OR IGNORE INTO obsolete VALUES(x'"+h+"')");
            }
            s.execute("DELETE FROM obsolete WHERE hash IN (SELECT hash FROM published) OR hash IN (SELECT hash FROM scenes) OR hash IN (SELECT hash FROM lods)");
            s.execute("DELETE FROM obsolete WHERE lower(hex(hash)) IN (SELECT json_extract(j.value,'$[1]') FROM catalog c,json_each(c.images) j)");
            s.execute("DELETE FROM blobs WHERE hash IN (SELECT hash FROM obsolete)");
            db.commit();
        }catch(SQLException e){db.rollback();throw e;}
    }
}
