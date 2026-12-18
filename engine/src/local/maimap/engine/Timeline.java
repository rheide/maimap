package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import com.google.gson.*;
import com.google.gson.stream.JsonWriter;
import com.sun.net.httpserver.HttpExchange;
import static local.maimap.engine.IO.*;

/** One version per changed map tile. Half-open intervals let old dates expire independently. */
final class Timeline {
    private final Map<String,String> active=new HashMap<>();
    static void dates(Path directory,List<String> dates)throws IOException{
        if(MvFiles.exists(MvFiles.history(directory)))try(MvFiles.View v=MvFiles.at(MvFiles.history(directory)).read()){
            v.scan("frames","",(date,body)->dates.add(date));return;
        }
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
    private final class Changes {
        final String stamp;
        boolean changed;
        final MvDatabase db;
        final Path site;
        Changes(MvDatabase db,Path dir,String stamp){
            this.db=db;site=dir.getParent();this.stamp=stamp;
        }
        void apply(String key,JsonObject value)throws IOException{
            String body=value==null?null:JSON.toJson(value);
            String previous=null,id=active.get(key);
            if(id!=null){
                byte[][] fields=MvFormat.unpack(db.get("versions",id),5);
                previous=HistoryRow.decode(fields[3]);
                if(previous.equals(body))return;
                fields[2]=bytes(stamp);
                db.put("versions",id,MvFormat.pack(fields));
                active.remove(key);
            }else if(body==null)return;
            if(body!=null){
                active.put(key,HistoryRow.insert(db,key,stamp,body,value));
                if(previous!=null&&key.startsWith("0:"))HistoryDetail.record(db,site,key,stamp,parse(previous),value);
            }
            changed=true;
        }
    }
    private void baseline(Changes changes)throws IOException{
        Set<String> missing=new HashSet<>(active.keySet());
        missing.remove("header");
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
        try(MvDatabase db=new MvDatabase(MvFiles.history(dir))){
            List<String> dates=new ArrayList<>();
            db.scan("frames","",(k,v)->dates.add(k));
            if(!dates.isEmpty()&&stamp.compareTo(Collections.max(dates))<=0)return false;
            if(reconcile){
                active.clear();
                db.scan("versions","",(k,v)->{
                    byte[][] f=MvFormat.unpack(v,5);
                    if(f[2]==null)active.put(text(f[0]),k);
                });
            }
            Changes changes=new Changes(db,dir,stamp);
            changes.apply("header",header);
            if(reconcile)baseline(changes);
            else for(Map.Entry<String,JsonObject> e:pending.entrySet())changes.apply(e.getKey(),e.getValue());
            changed=changes.changed;
            if(changed)db.put("frames",stamp,bytes(stamp));
            db.commit();
        }catch(IOException|RuntimeException e){reconcile=true;throw e;}
        pending.clear();reconcile=false;published=false;
        return changed;
    }
    static void prune(Path dir,List<String> expired)throws IOException{
        if(expired.isEmpty()||!MvFiles.exists(MvFiles.history(dir)))return;
        try(MvDatabase db=new MvDatabase(MvFiles.history(dir))){
            TreeSet<String> frames=new TreeSet<>();
            for(String k:expired)db.put("frames",k,null);
            db.scan("frames","",(k,v)->frames.add(k));
            Set<String> removed=new HashSet<>(),keep=new HashSet<>();
            db.scan("versions","",(k,v)->{
                byte[][] f=MvFormat.unpack(v,5);
                String next=frames.ceiling(text(f[1]));
                if(next==null||f[2]!=null&&next.compareTo(text(f[2]))>=0){
                    db.put("versions",k,null);
                    removed.add(text(f[0])+"/"+text(f[1]));
                }
            });
            db.scan("detail_refs","",(k,v)->{
                if(removed.contains(k.substring(0,k.lastIndexOf('/'))))db.put("detail_refs",k,null);
                else keep.add(text(v));
            });
            db.scan("details","",(k,v)->{if(!keep.contains(k))db.put("details",k,null);});
            db.commit();
        }
    }
    static void excludeHistory(Path dir,Set<String> unused)throws IOException{
        if(!MvFiles.exists(MvFiles.history(dir)))return;
        Set<String> packed=new HashSet<>();
        try(MvFiles.View view=MvFiles.at(MvFiles.history(dir)).read()){
            view.scan("details","",(name,v)->{
                unused.remove(text(MvFormat.unpack(v,3)[0]));
                if(unused.contains(name)&&HistoryDetail.restore(dir,name)!=null)packed.add(name);
            });
            view.scan("versions","",(k,v)->{
                    if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                    JsonObject row=parse(HistoryRow.decode(MvFormat.unpack(v,5)[3]));
                    if(row.has("catalogFiles")){
                        Set<String> catalog=new HashSet<>();
                        Engine.retainCatalog(row,catalog);
                        unused.removeAll(catalog);
                    }else for(Map.Entry<String,JsonElement> e:row.getAsJsonObject("files").entrySet()){
                        String name=e.getValue().getAsString();
                        if(!packed.contains(name))unused.remove(name);
                    }
            });
        }
    }
    static void retain(Path dir,Set<String> keep)throws IOException{
        if(!MvFiles.exists(MvFiles.history(dir)))return;
        try(MvFiles.View view=MvFiles.at(MvFiles.history(dir)).read()){
            view.scan("versions","",(k,v)->{
                JsonObject row=parse(HistoryRow.decode(MvFormat.unpack(v,5)[3]));
                if(row.has("catalogFiles"))Engine.retainCatalog(row,keep);
                else row.getAsJsonObject("files").entrySet().forEach(e->keep.add(e.getValue().getAsString()));
            });
        }
    }
    static byte[] region(Path directory,String stamp,String key)throws IOException{
        long id;
        try{id=Long.parseLong(key);}catch(NumberFormatException e){return null;}
        if(MvFiles.exists(MvFiles.history(directory)))return MvRead.region(MvFiles.history(directory),stamp,id);
        return null;
    }
    static boolean serve(Path directory,String stamp,HttpExchange req,boolean head)throws IOException{
        if(MvFiles.exists(MvFiles.history(directory)))return MvRead.serve(MvFiles.history(directory),stamp,req,head);
        return false;
    }
}
