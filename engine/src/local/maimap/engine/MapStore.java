package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Snapshot-consistent views over the writer's own scenes and LOD references. */
final class MapStore {
    static void metadata(MvDatabase db,int id,JsonObject tile)throws IOException{
        String key=String.format(Locale.ROOT,"%016x",(long)id);
        db.scan("lods",key+":",(k,v)->db.put("lods",k,null));
        if(tile==null){db.put("scenes",key,null);return;}
        byte[] detail=null;
        for(Map.Entry<String,JsonElement> e:tile.getAsJsonObject("files").entrySet()){
            if(!e.getKey().matches("[0-9]+"))continue;
            int step=Integer.parseInt(e.getKey());
            String name=e.getValue().getAsString();
            byte[] hash=db.get("published",name);
            if(hash==null||!Storage.name(step,hash).equals(name))throw new IOException("Unpublished layer "+name);
            if(step==1)detail=hash;
            else db.put("lods",String.format(Locale.ROOT,"%s:%08x",key,step),hash);
        }
        db.put("scenes",key,MvFormat.pack(bytes(metadata(tile)),detail));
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
    static void put(MvDatabase db,String key,byte[] value)throws IOException{db.put("map_info",key,value);}
    static byte[] read(Path site,String key)throws IOException{return readFile(MvFiles.live(site),key);}
    static byte[] readFile(Path file,String key)throws IOException{return MvFiles.exists(file)?MvRead.info(file,key):null;}
    static void write(Path site,String key,byte[] v)throws IOException{writeFile(MvFiles.live(site),key,v);}
    static void writeFile(Path file,String key,byte[] v)throws IOException{
        try(MvDatabase db=new MvDatabase(file)){put(db,key,v);db.commit();}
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
    static void publish(MvDatabase c,JsonObject data)throws IOException{
        if(data==null){
            for(String k:new String[]{"publication","header","revision"})put(c,k,null);
            return;
        }
        put(c,"header",gzip(bytes(JSON.toJson(header(data)))));
        put(c,"revision",bytes(JSON.toJson(obj("revision",str(data,"liveRevision","")))));
        put(c,"publication",bytes(UUID.randomUUID().toString()));
    }
    interface Visitor {void tile(JsonObject t)throws IOException;}
    interface Tiles {void each(Visitor visit)throws IOException;}
    static JsonObject readMap(Path site,int x,int z,int width)throws IOException{
        Path mv=MvFiles.live(site);
        if(MvFiles.exists(mv))try(MvFiles.View v=MvFiles.at(mv).read()){
            return select(v.get("map_info","header"),visit->MvRead.tiles(v,visit),x,z,width);
        }else throw new FileNotFoundException(mv.toString());
    }
    static JsonObject select(byte[] header,Tiles source,int x,int z,int width)throws IOException{
            JsonObject data=parse(text(unzip(header)));
            JsonObject scene=data.getAsJsonArray("scenes").get(0).getAsJsonObject();
            if(width>0)scene.remove("wide");
            JsonArray keep=new JsonArray();scene.add("tiles",keep);
            source.each(t->{
                int a=num(t,"x"),b=num(t,"z");
                if(width<=0||a<(long)x+width&&b<(long)z+width&&(long)a+num(t,"width")>x&&(long)b+num(t,"depth")>z)keep.add(t);
            });
            return data;
    }
}
