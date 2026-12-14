package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.zip.GZIPInputStream;
import com.google.gson.stream.JsonReader;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Private, per-save renderer output. Only a matching saved position can use a sample. */
final class RenderSamples {
    final Path folder;
    int pendingFaces;
    private static final java.util.regex.Pattern SPRITE=java.util.regex.Pattern.compile("[a-f0-9-]{32,64}(?:-[0-9]+x[0-9]+)?[.]png");
    final Models models;
    static final Models.Material EMPTY=new Models.Material(-1,"empty");
    final Map<String,Models.Material> shapes=new HashMap<>();
    final Map<Long,Page> pages=new LinkedHashMap<Long,Page>(64,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<Long,Page> e){return size()>512;}
    };
    static final class Page {
        final Map<Integer,Entry> entries=new HashMap<>();
        java.nio.file.attribute.FileTime time;
    }
    static final class Entry {
        String name;
        int meta;
        Models.Material material;
    }
    RenderSamples(Path bridge,Models models){
        this.folder=bridge.resolve("rendered");this.models=models;
    }
    // Explicit renderer notifications override coarse filesystem timestamps.
    synchronized void invalidate(int x,int z){pages.remove(ArchiveUpdates.key(x,z));}
    // The model resolver normalizes legacy names (for instance, by adding
    // a color). Forge captures always use the original registry identifier.
    static boolean matches(Entry entry,WorldSource.State state,WorldSource world){
        if(state==null)return false;
        String name=world instanceof WorldSource.Legacy?
            ((WorldSource.Legacy)world).registryNames.getOrDefault(state,state.name):state.name;
        return entry.name.equals(name)&&state.prop("meta").equals(Integer.toString(entry.meta));
    }
    Map<Integer,Models.Material> resolve(int x,int z,WorldSource.Chunk chunk){
        return resolve(x,z,chunk,null);
    }
    synchronized Map<Integer,Models.Material> resolve(int x,int z,WorldSource.Chunk chunk,WorldSource world){
        Path file=folder.resolve(x+"_"+z+".json.gz");
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return Collections.emptyMap();
        try{
            long key=ArchiveUpdates.key(x,z);
            Page page=pages.get(key);
            java.nio.file.attribute.FileTime time=Files.getLastModifiedTime(file);
            if(page==null||!time.equals(page.time)){
                page=new Page();page.time=time;
                try(InputStream in=Files.newInputStream(file);
                    JsonReader stream=new JsonReader(new InputStreamReader(new GZIPInputStream(in),"UTF-8"))){
                    stream.beginArray();
                    while(stream.hasNext()){
                        JsonArray row=JsonParser.parseReader(stream).getAsJsonArray();
                        int p=row.get(0).getAsInt();
                        Entry e=new Entry();
                        e.name=row.get(1).getAsString();e.meta=row.get(2).getAsInt();
                        if(p<0||p>=65536)continue;
                        e.material=material(e.name,e.meta,row.get(3).getAsJsonArray());
                        if(e.material!=null)page.entries.put(p,e);
                    }
                    stream.endArray();
                }
                pages.put(key,page);
            }
            Map<Integer,Models.Material> matches=new HashMap<>();
            page.entries.forEach((p,e)->{
                WorldSource.Section section=chunk.sections.get(p>>12);
                WorldSource.State state=section==null?null:section.blocks[p&4095];
                if(matches(e,state,world))
                    matches.put(p,e.material);
            });
            return matches;
        }catch(IOException|RuntimeException e){
            System.err.println("[MaiMap] Skipping unreadable render sample "+file+": "+e);
            return Collections.emptyMap();
        }
    }
    Map<String,Models.Material> defaults()throws IOException{
        Map<String,Models.Material> result=new HashMap<>();
        Path file=folder.resolve("defaults.json.gz");
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return result;
        try(JsonReader reader=new JsonReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(file)),"UTF-8"))){
            reader.beginArray();
            while(reader.hasNext()){
                JsonArray row=JsonParser.parseReader(reader).getAsJsonArray();
                String name=row.get(1).getAsString();int meta=row.get(2).getAsInt();
                Models.Material model=material(name,meta,row.get(3).getAsJsonArray());
                if(model!=null&&model!=EMPTY)result.put(name+"#"+meta,model);
            }
            reader.endArray();
        }
        return result;
    }
    Models.Material material(String name,int meta,JsonArray quads)throws IOException{
        if(quads.size()==0)return EMPTY;
        if(quads.size()>4096)return null;
        String key=name+"#"+meta+":"+hex(hash(bytes(JSON.toJson(quads))));
        if(shapes.containsKey(key))return shapes.get(key);
        int[] faces={-1,-1,-1,-1,-1,-1};
        int first=-1;
        synchronized(models){
            ByteArrayOutputStream colors=new ByteArrayOutputStream();
            for(JsonElement el:quads){
                JsonArray q=el.getAsJsonArray();
                int side=q.get(0).getAsInt();String file=q.get(1).getAsString();
                if(side<0||side>5||!SPRITE.matcher(file).matches())return null;
                String id="rendered/"+file;
                Integer texture=models.textures.get(id);
                if(texture==null){
                    Path png=folder.resolve(file);
                    if(!Files.isRegularFile(png,LinkOption.NOFOLLOW_LINKS))return null;
                    texture=models.addImage(id,Files.readAllBytes(png));
                }
                q.set(1,new JsonPrimitive(texture));
                // Reuse the viewer's RGBA8 vertex stream instead of retaining arrays of floats.
                if(q.size()>6&&q.get(6).isJsonArray()){
                    for(JsonElement vertex:q.get(6).getAsJsonArray()){
                        JsonArray components=vertex.getAsJsonArray();
                        for(int i=0;i<4;i++){
                            double v=i<components.size()?components.get(i).getAsDouble():1;
                            colors.write((int)Math.round(Math.max(0,Math.min(1,v))*255));
                        }
                    }
                    q.remove(6);
                }
                if(first<0)first=texture;
                if(faces[side]<0)faces[side]=texture;
            }
            for(int i=0;i<6;i++)if(faces[i]<0)faces[i]=first;
            JsonObject row=obj("name",name,"meta",meta,"kind","captured","source","forge","faces",faces,"variants",obj("0",quads));
            if(colors.size()==quads.size()*16)row.addProperty("packedColors",Base64.getEncoder().encodeToString(colors.toByteArray()));
            String digest=hex(hash(bytes(JSON.toJson(row))));
            Integer id=models.materialIds.get(digest);
            if(id==null){
                pendingFaces+=quads.size();id=models.rows.size();models.rows.add(row);models.materialIds.put(digest,id);
            }
            Models.Material material=new Models.Material(id,"captured");
            shapes.put(key,material);
            return material;
        }
    }
}
