package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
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
        byte[] ledger=MapStore.read(site,"unused.tsv");
        if(ledger!=null)try(BufferedReader r=new BufferedReader(new StringReader(text(ledger)))){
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
    int finish(JsonObject data,long now,MvDatabase archive)throws IOException{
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
        if(archive==null)MapStore.write(site,"unused.tsv",ledger.length()==0?null:bytes(ledger.toString()));
        else{MapStore.put(archive,"unused.tsv",ledger.length()==0?null:bytes(ledger.toString()));archive.commit();}
        return expired.size();
    }
    // Only retire known terrain hashes. Protect every scene, LOD and sprite.
    private static void retire(MvDatabase db,List<String> expired)throws IOException{
        Set<String> obsolete=new HashSet<>();
        try{
            for(String name:expired){
                byte[] digest=db.get("published",name);
                if(digest!=null){obsolete.add(IO.hex(digest));db.put("published",name,null);}
            }
            if(obsolete.isEmpty())return;
            for(String t:new String[]{"published","lods"})db.scan(t,"",(k,v)->obsolete.remove(IO.hex(v)));
            db.scan("scenes","",(k,v)->{
                byte[] h=MvFormat.unpack(v,2)[1];
                if(h!=null)obsolete.remove(IO.hex(h));
            });
            byte[] catalog=db.get("catalog","1");
            if(catalog!=null)for(JsonElement e:JsonParser.parseString(IO.text(MvFormat.unpack(catalog,2)[1])).getAsJsonArray())
                obsolete.remove(e.getAsJsonArray().get(1).getAsString());
            for(String k:obsolete)db.put("blobs",k,null);
            db.commit();
        }finally{db.rollback();}
    }
}
