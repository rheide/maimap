package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** HTTP projection of an atomic publication. The archive, snapshots, exports
 * and screenshot tools keep their complete, self-contained manifest. */
final class LiveIndex {
    private final Path index;
    private BasicFileAttributes stamp;
    private byte[] html;
    private Map<String,byte[]> regions=Collections.emptyMap();
    private final Map<String,byte[]> retired=new LinkedHashMap<>();
    private int retiredBytes;

    LiveIndex(Path site){index=site.resolve("index.html");}

    synchronized byte[] page()throws IOException{
        BasicFileAttributes current=Files.readAttributes(index,BasicFileAttributes.class);
        if(stamp!=null&&current.size()==stamp.size()&&current.lastModifiedTime().equals(stamp.lastModifiedTime())
            &&Objects.equals(current.fileKey(),stamp.fileKey()))return html;
        JsonObject data=manifest(index);
        if(data.has("staticDemo")||!data.has("catalogFiles")||data.getAsJsonArray("scenes").size()!=1)return null;
        JsonObject scene=data.getAsJsonArray("scenes").get(0).getAsJsonObject();
        JsonArray tiles=scene.getAsJsonArray("tiles");
        if(tiles==null||tiles.size()==0)return null;

        Map<Long,Integer> ids=new LinkedHashMap<>();
        List<JsonArray> groups=new ArrayList<>();
        JsonArray bounds=new JsonArray();
        for(JsonElement e:tiles){
            JsonObject t=e.getAsJsonObject();
            int x=num(t,"x"),z=num(t,"z");
            long key=((long)(x>>9)<<32)|((z>>9)&0xffffffffL);
            int region=ids.computeIfAbsent(key,k->{groups.add(new JsonArray());return groups.size()-1;});
            groups.get(region).add(t);
            JsonArray row=new JsonArray();
            for(String field:BOUNDS)row.add(t.get(field));
            row.add(region);
            if(t.has("liveVersion"))row.add(t.get("liveVersion"));
            bounds.add(row);
        }
        scene.add("tiles",bounds);
        data.add("levels",JSON.toJsonTree(tiles.get(0).getAsJsonObject().getAsJsonObject("files").keySet()));
        Map<String,byte[]> next=new HashMap<>();
        JsonArray names=new JsonArray();
        for(JsonArray group:groups){
            byte[] raw=bytes(JSON.toJson(group));
            String name="region-"+hex(hash(raw))+".json.gz";
            byte[] body=regions.get(name);
            if(body==null)body=gzip(raw);
            next.put(name,body);names.add(name);
        }
        data.add("regions",names);
        data.addProperty("packed",true);
        byte[] result=gzip(bytes(Engine.template().replace("/*DATASET*/",JSON.toJson(data).replace("<","\\u003c"))));
        // Allow tabs that opened before an edit to finish fetching the old regions.
        regions.forEach((key,value)->{
            if(!next.containsKey(key)&&retired.putIfAbsent(key,value)==null)retiredBytes+=value.length;
        });
        Iterator<byte[]> it=retired.values().iterator();
        while(retiredBytes>8*1024*1024){retiredBytes-=it.next().length;it.remove();}
        regions=next;html=result;stamp=current;
        return html;
    }
    static final String[] BOUNDS={"x","z","width","depth","ymin","ymax"};

    synchronized byte[] region(String name)throws IOException{
        if(stamp==null)page();
        return regions.getOrDefault(name,retired.get(name));
    }

    // Virtual packs are immutable lists of existing hashes, with one cumulative
    // little-endian end offset per member. No duplicate files or registry needed.
    static byte[] batch(Path site,String route)throws IOException{
        if(route.length()>1100||!route.matches("batch/(models|sprites|structure|lod-[0-9]{1,3})/[a-f0-9]{64}(-[a-f0-9]{64}){1,15}"))return null;
        String[] parts=route.split("/"),hashes=parts[2].split("-");
        Path[] paths=new Path[hashes.length];
        byte[][] restored=new byte[paths.length][];
        int header=4*hashes.length,length=header;
        int[] ends=new int[hashes.length];
        for(int i=0;i<hashes.length;i++){
            Path path=paths[i]=site.resolve(parts[1]+"-"+hashes[i]+".bin.gz");
            long size;
            if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))size=Files.size(path);
            else{
                restored[i]=HistoryDetail.restore(site.resolve("snapshots"),path.getFileName().toString());
                if(restored[i]==null)return null;
                size=restored[i].length;
            }
            if(size<=0||size>4*1024*1024-length)return null;
            length+=size;ends[i]=length;
        }
        byte[] result=new byte[length];
        java.nio.ByteBuffer table=java.nio.ByteBuffer.wrap(result).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int start=header;
        for(int i=0;i<paths.length;i++){
            table.putInt(ends[i]);
            if(restored[i]!=null)System.arraycopy(restored[i],0,result,start,restored[i].length);
            else try(DataInputStream in=new DataInputStream(Files.newInputStream(paths[i]))){
                in.readFully(result,start,ends[i]-start);
            }
            start=ends[i];
        }
        return result;
    }
}
