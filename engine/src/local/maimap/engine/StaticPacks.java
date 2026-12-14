package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.*;
import java.util.zip.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Group independently compressed members. URL fragments address byte ranges
 * locally, so plain static hosting needs no HTTP range support. */
final class StaticPacks {
    final Path dir;
    final Map<String,String> refs=new HashMap<>();
    final Map<String,Integer> members=new LinkedHashMap<>();
    final ByteArrayOutputStream body=new ByteArrayOutputStream();

    StaticPacks(Path dir){this.dir=dir;}

    void flush()throws IOException{
        if(members.isEmpty())return;
        byte[] bytes=body.toByteArray();
        String name="pack-"+hex(hash(bytes))+".bin";
        Files.write(dir.resolve(name),bytes);
        int offset=0;
        for(Map.Entry<String,Integer> member:members.entrySet()){
            int end=offset+member.getValue();
            refs.put(member.getKey(),name+"#"+offset+"-"+end);
            Files.delete(dir.resolve(member.getKey()));
            offset=end;
        }
        body.reset();members.clear();
    }
    // Only the offline exporter pays for level 9. Preserve a smaller source
    // member, including exports already compressed with another encoder.
    static byte[] compact(byte[] original)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(GZIPOutputStream zip=new GZIPOutputStream(out){{def.setLevel(Deflater.BEST_COMPRESSION);}}){
            zip.write(unzip(original));
        }
        return out.size()<original.length?out.toByteArray():original;
    }
    void add(String file,int limit)throws IOException{
        if(refs.containsKey(file)||members.containsKey(file))return;
        byte[] bytes=compact(Files.readAllBytes(dir.resolve(file)));
        if(body.size()+bytes.length>limit)flush();
        members.put(file,bytes.length);
        body.write(bytes);
    }
    void pack(JsonArray tiles,JsonObject catalog)throws IOException{
        // Order siblings by position so a close zoom doesn't pull in the whole map.
        List<JsonObject> sorted=new ArrayList<>();
        for(JsonElement tile:tiles)sorted.add(tile.getAsJsonObject());
        sorted.sort(Comparator.comparingInt((JsonObject t)->num(t,"z")>>9)
            .thenComparingInt(t->num(t,"x")>>9).thenComparingInt(t->num(t,"z")).thenComparingInt(t->num(t,"x")));
        for(String key:new String[]{"sprites","pages"}){
            JsonArray files=catalog.getAsJsonArray(key);
            for(JsonElement file:files)add(file.getAsString(),key.equals("sprites")?768*1024:256*1024);
            flush();
            for(int i=0;i<files.size();i++)files.set(i,new JsonPrimitive(refs.get(files.get(i).getAsString())));
        }
        Set<String> levels=new TreeSet<>();
        for(JsonObject tile:sorted)levels.addAll(tile.getAsJsonObject("files").keySet());
        for(String level:levels){
            for(JsonObject tile:sorted){
                JsonObject files=tile.getAsJsonObject("files");
                if(files.has(level))add(str(files,level,""),level.equals("1")?128*1024:256*1024);
            }
            flush();
        }
        for(JsonObject tile:sorted)
            for(Map.Entry<String,JsonElement> entry:tile.getAsJsonObject("files").entrySet())
                entry.setValue(new JsonPrimitive(refs.get(entry.getValue().getAsString())));
    }

    // Group models used by distant grid cells ahead of close-only geometry.
    static void prioritize(Path dir,JsonObject tile,Map<Integer,Integer> priorities)throws IOException{
        JsonArray palette=tile.getAsJsonArray("palette");
        for(int step:new int[]{16,8}){
            String name=str(tile.getAsJsonObject("files"),""+step,"");
            if(name.isEmpty())continue;
            ByteBuffer grid=ByteBuffer.wrap(unzip(Files.readAllBytes(dir.resolve(name)))).order(ByteOrder.LITTLE_ENDIAN);
            boolean extended=grid.get(0)=='G';
            int n=((grid.get(1)&255)+step-1)/step;
            int pos=3;
            for(int i=0;i<n*n;i++){
                int id=extended?grid.getInt(pos+4):grid.getShort(pos+1)&65535;
                if(id>0)priorities.merge(palette.get(id-1).getAsInt(),step,Math::max);
                pos+=extended?10:5;
            }
            for(;pos<grid.limit();pos+=9)
                priorities.merge(palette.get(grid.getShort(pos+5)&65535).getAsInt(),step,Math::max);
        }
    }
}
