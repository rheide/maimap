package local.maimap.engine;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import static local.maimap.engine.IO.*;

/** Project an old gzip index on demand without building a second full tile DOM.
 * Only the most recently requested legacy frame is cached. */
final class LegacyRegions {
    private Path cached;
    private byte[] index;
    private final Map<Long,byte[]> pages=new HashMap<>();
    synchronized byte[] get(Path path,String stamp,String region)throws IOException{
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return null;
        if(!path.equals(cached)){
            cached=null;pages.clear();
            try(JsonReader r=new JsonReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(path),65536),"UTF-8"))){
                JsonObject data=new JsonObject(),scene=new JsonObject();
                JsonArray bounds=new JsonArray(),names=new JsonArray();
                Map<Long,Integer> ids=new HashMap<>();
                Map<Long,ByteArrayOutputStream> groups=new LinkedHashMap<>();
                r.beginObject();
                while(r.hasNext()){
                    String key=r.nextName();
                    if(!key.equals("scenes")){data.add(key,JsonParser.parseReader(r));continue;}
                    r.beginArray();
                    if(!r.hasNext())return null;
                    r.beginObject();
                    while(r.hasNext()){
                        String field=r.nextName();
                        if(!field.equals("tiles")){scene.add(field,JsonParser.parseReader(r));continue;}
                        r.beginArray();
                        while(r.hasNext()){
                            JsonObject tile=JsonParser.parseReader(r).getAsJsonObject();
                            if(!tile.has("files"))return null;
                            if(bounds.size()==0)data.add("levels",JSON.toJsonTree(tile.getAsJsonObject("files").keySet()));
                            long id=ArchiveUpdates.key(num(tile,"x")>>9,num(tile,"z")>>9);
                            int group=ids.computeIfAbsent(id,k->ids.size());
                            JsonArray box=new JsonArray();
                            for(String f:LiveIndex.BOUNDS)box.add(tile.get(f));
                            box.add(group);bounds.add(box);
                            ByteArrayOutputStream out=groups.computeIfAbsent(id,k->new ByteArrayOutputStream());
                            out.write(out.size()==0?'[':',');out.write(bytes(JSON.toJson(tile)));
                        }
                        r.endArray();
                    }
                    r.endObject();if(r.hasNext())return null;
                    r.endArray();
                }
                r.endObject();
                if(bounds.size()==0||!data.has("catalogFiles"))return null;
                for(Map.Entry<Long,ByteArrayOutputStream> e:groups.entrySet()){
                    e.getValue().write(']');
                    pages.put(e.getKey(),gzip(e.getValue().toByteArray()));
                    names.add("history-region/"+stamp+"/"+e.getKey());
                }
                scene.add("tiles",bounds);
                data.add("scenes",JSON.toJsonTree(Collections.singletonList(scene)));
                data.add("regions",names);data.addProperty("packed",true);
                data.remove("liveRevision");data.remove("liveUpdates");
                index=gzip(bytes(JSON.toJson(data)));
                cached=path;
            }
        }
        if(region==null)return index;
        try{return pages.get(Long.parseLong(region));}catch(NumberFormatException e){return null;}
    }
}
