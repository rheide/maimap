package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** The coordinator owns the only publication transaction. Terrain and published names commit together. */
final class Storage implements AutoCloseable {
    final Path site;
    Timeline timeline;
    final MvDatabase db;
    final Models models;
    final TreeMap<Integer,JsonObject> tiles=new TreeMap<>();
    JsonObject settings;
    Storage(Path site,Models models,JsonObject defaults)throws Exception{
        this.site=site;this.models=models;
        db=new MvDatabase(MvFiles.live(site));
        try{
            byte[] state=db.get("map_state","1");
            if(state==null){
                if(db.get("map_info","publication")!=null)throw new IOException("Missing map settings");
                settings=defaults;
            }else{
                settings=parse(text(state));
                if(!settings.get("world").equals(defaults.get("world")))throw new IOException("Different save. Use a fresh dataDir.");
                restore();
            }
        }finally{db.rollback();}
    }
    void restore()throws Exception{
        MvRead.tiles(db.view(),(id,t)->tiles.put(id,t));
        byte[] catalog=db.get("catalog","1");
        if(catalog!=null){
            byte[][] fields=MvFormat.unpack(catalog,2);
            for(JsonElement row:JsonParser.parseString(text(fields[0])).getAsJsonArray()){
                String key=JSON.toJson(row);
                if(str(row.getAsJsonObject(),"source","").startsWith("forge"))key=hex(hash(bytes(key)));
                models.materialIds.put(key,models.rows.size());
                models.rows.add(row.getAsJsonObject());
            }
            for(JsonElement item:JsonParser.parseString(text(fields[1])).getAsJsonArray()){
                JsonArray ref=item.getAsJsonArray();
                String key=ref.get(1).getAsString();
                byte[] png=db.get("blobs",key);
                if(png==null)throw new IOException("Missing sprite");
                models.spriteIds.put(key,models.images.size());
                models.names.add(ref.get(0).getAsString());models.images.add(png);
            }
        }
    }
    static String name(int step,byte[] hash){return "lod-"+step+"-"+hex(hash)+".bin.gz";}
    byte[] put(byte[] body)throws IOException{
        byte[] key=hash(body);
        if(db.get("blobs",hex(key))==null)db.put("blobs",hex(key),body);
        return key;
    }
    void save(int id,Tile t)throws Exception{
        if(timeline!=null&&tiles.containsKey(id))timeline.edited(0,tiles.get(id),true);
        JsonObject meta=replace(db,id,t);
        if(meta==null){tiles.remove(id);return;}
        tiles.put(id,meta);
        if(timeline!=null)timeline.edited(0,meta,false);
    }
    static JsonObject replace(MvDatabase db,int id,Tile t)throws IOException{
        if(t==null){MapStore.metadata(db,id,null);return null;}
        JsonObject meta=t.metadata(),files=obj();
        for(Map.Entry<Integer,byte[]> level:t.levels.entrySet()){
            int step=level.getKey();
            byte[] key=hash(level.getValue());
            files.addProperty(""+step,Published.put(db,"lod-"+step,level.getValue(),key));
        }
        meta.add("files",files);
        meta.addProperty("liveVersion",hex(hash(bytes(JSON.toJson(meta)))));
        MapStore.metadata(db,id,meta);
        return meta;
    }
    JsonObject commit()throws Exception{
        JsonObject files=catalog();db.commit();return files;
    }
    JsonObject catalog()throws Exception{
        List<String> pages=new ArrayList<>(),sprites=new ArrayList<>();
        List<String[]> refs=new ArrayList<>();
        for(int i=0;i<models.rows.size();i+=512){
            byte[] json=bytes(JSON.toJson(models.rows.subList(i,Math.min(i+512,models.rows.size()))));
            pages.add(Published.put(db,"models",gzip(buffer(4+json.length).putInt(json.length).put(json).array())));
        }
        for(int i=0;i<models.images.size();i+=64){
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            for(int j=i;j<Math.min(i+64,models.images.size());j++){
                byte[] png=models.images.get(j);
                out.write(buffer(4).putInt(png.length).array());out.write(png);
                refs.add(new String[]{models.names.get(j),hex(put(png))});
            }
            sprites.add(Published.put(db,"sprites",gzip(out.toByteArray())));
        }
        db.put("catalog","1",MvFormat.pack(bytes(JSON.toJson(models.rows)),bytes(JSON.toJson(refs))));
        db.put("map_state","1",bytes(JSON.toJson(settings)));
        return obj("pageSize",512,"pages",pages,"sprites",sprites,"imageCount",models.images.size(),"rgba",false);
    }
    public void close(){db.close();}
}
