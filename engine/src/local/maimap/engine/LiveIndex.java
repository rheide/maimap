package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import static local.maimap.engine.IO.*;

/** HTTP projection of an atomic publication. The archive, snapshots, exports
 * and screenshot tools keep their complete, self-contained manifest. */
final class LiveIndex {
    private final Path index;
    boolean trackGeometry,serveParts;
    private volatile Set<String> modelPages=Collections.emptySet();
    final GridMaterials grid=new GridMaterials();
    volatile GeometryScene geometry;
    private String stamp;
    private byte[] html;
    private Map<String,byte[]> regions=Collections.emptyMap();
    private final Map<String,byte[]> retired=new LinkedHashMap<>();
    private int retiredBytes;

    LiveIndex(Path site){index=Published.database(site);}

    synchronized byte[] page()throws IOException{
        if(!Files.isRegularFile(index,LinkOption.NOFOLLOW_LINKS))return null;
        try(Connection db=Published.open(index)){
            db.setAutoCommit(false);
            if(!MapStore.initialized(db))return null;
            byte[] publication=MapStore.get(db,"publication");
            if(publication==null)return null;
            String current=text(publication);
            if(current.equals(stamp))return html;
            return project(db,current);
        }catch(SQLException e){throw new IOException(e);}
    }
    private byte[] project(Connection db,String current)throws IOException,SQLException{
        JsonObject data=parse(text(unzip(MapStore.get(db,"header"))));
        JsonObject scene=data.getAsJsonArray("scenes").get(0).getAsJsonObject();
        Map<Long,Integer> ids=new LinkedHashMap<>();
        List<ByteArrayOutputStream> groups=new ArrayList<>();
        JsonArray bounds=new JsonArray();
        MapStore.tiles(db,t->{
            if(bounds.size()==0)data.add("levels",JSON.toJsonTree(t.getAsJsonObject("files").keySet()));
            long id=ArchiveUpdates.key(num(t,"x")>>9,num(t,"z")>>9);
            int region=ids.computeIfAbsent(id,k->{groups.add(new ByteArrayOutputStream());return groups.size()-1;});
            ByteArrayOutputStream group=groups.get(region);
            group.write(group.size()==0?'[':',');
            group.write(bytes(JSON.toJson(t)));
            JsonArray row=new JsonArray();
            for(String field:BOUNDS)row.add(t.has(field)?num(t,field):0);
            row.add(region);
            if(t.has("liveVersion"))row.add(t.get("liveVersion"));
            bounds.add(row);
        });
        scene.add("tiles",bounds);
        Map<String,byte[]> next=new HashMap<>();
        JsonArray names=new JsonArray();
        for(ByteArrayOutputStream group:groups){
            group.write(']');
            byte[] raw=group.toByteArray();
            String name="region-"+hex(hash(raw))+".json.gz";
            byte[] body=regions.get(name);
            if(body==null)body=gzip(raw);
            next.put(name,body);names.add(name);
        }
        if(serveParts){
            JsonObject files=data.getAsJsonObject("catalogFiles");
            if(files.has("pages")&&files.has("pageSize")&&files.get("pageSize").getAsInt()==512){
                Set<String> namesNow=new HashSet<>();
                for(JsonElement e:files.getAsJsonArray("pages"))namesNow.add(e.getAsString());
                modelPages=namesNow;
                data.addProperty("modelParts",true);
            }
        }
        if(!grid.empty())data.addProperty("gridMaterials",true);
        data.add("regions",names);
        data.addProperty("packed",true);
        if(trackGeometry){
            geometry=new GeometryScene(scene,data.getAsJsonObject("catalogFiles"),bounds,names,next);
            data.addProperty("autoGeometry",true);
        }
        // Keep the persisted scene and server geometry ordinals intact. The
        // live viewer opens each 512-block bin only as it approaches the camera.
        scene.add("tiles",new JsonArray());
        data.add("tileBins",tileBins(bounds,groups.size()));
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
    static JsonArray tileBins(JsonArray bounds,int count){
        StringBuilder[] rows=new StringBuilder[count];
        int[] previous=new int[count];
        for(int ordinal=0;ordinal<bounds.size();ordinal++){
            JsonArray row=bounds.get(ordinal).getAsJsonArray();
            int id=row.get(6).getAsInt();
            int x=row.get(0).getAsInt(),z=row.get(1).getAsInt();
            if(rows[id]==null)rows[id]=new StringBuilder().append(x>>9).append(',').append(z>>9);
            else{
                JsonArray last=bounds.get(previous[id]).getAsJsonArray();
                x-=last.get(0).getAsInt();z-=last.get(1).getAsInt();
            }
            StringBuilder out=rows[id];
            out.append(',').append(ordinal-previous[id]).append(',').append(x).append(',').append(z);
            previous[id]=ordinal;
            for(int j=2;j<6;j++)out.append(',').append(row.get(j).getAsInt());
            out.append(',');
            if(row.size()>7)out.append(JSON.toJson(row.get(7)));else out.append('0');
        }
        JsonArray bins=new JsonArray();
        for(StringBuilder row:rows)bins.add(row.toString());
        return bins;
    }
    static final String[] BOUNDS={"x","z","width","depth","ymin","ymax"};

    synchronized byte[] region(String name)throws IOException{
        if(stamp==null)page();
        return regions.getOrDefault(name,retired.get(name));
    }

    // Virtual packs are immutable lists of existing hashes, with one cumulative
    // little-endian end offset per member. No duplicate files or registry needed.
    static byte[] batch(Path site,String route)throws IOException{
        return batch(site,route,null);
    }
    static byte[] batch(Path site,String route,MeshCache cache)throws IOException{
        Batch batch=plan(site,route,cache,null);
        if(batch==null)return null;
        ByteArrayOutputStream out=new ByteArrayOutputStream(batch.length());
        batch.write(out);
        return out.toByteArray();
    }
    static Batch plan(Path site,String route,MeshCache cache,LiveIndex index)throws IOException{
        if(route.startsWith("batch/parts1/")){
            if(index==null||cache==null||route.length()>1100||
                !route.matches("batch/parts1/[a-f0-9]{64}[01][0-9a-f](-[a-f0-9]{64}[01][0-9a-f]){0,15}"))return null;
            String[] keys=route.substring("batch/parts1/".length()).split("-");
            byte[][] parts=new byte[keys.length][];
            int[] ends=new int[keys.length];
            int total=4*keys.length;
            Batch result=new Batch(new Path[keys.length],parts,ends);
            for(int i=0;i<keys.length;i++){
                String name="models-"+keys[i].substring(0,64)+".bin.gz";
                int group=Integer.parseInt(keys[i].substring(64),16);
                if(index.modelPages.contains(name))
                    parts[i]=cache.part(site.resolve(name),group,16777216-total-keys.length);
                // A single byte signals a cold or evicted range. The browser
                // can use the original page while the background writer runs.
                if(parts[i]==null){parts[i]=new byte[1];result.cacheable=false;}
                total+=parts[i].length;ends[i]=total;
            }
            return result;
        }
        boolean cells=route.startsWith("batch/atlas1/");
        if(cells)route="batch/sprites/"+route.substring("batch/atlas1/".length());
        boolean projected=route.startsWith("batch/grid1/");
        if(projected)route="batch/models/"+route.substring("batch/grid1/".length());
        boolean binary=route.startsWith("batch/mesh1/");
        if(binary)route="batch/models/"+route.substring("batch/mesh1/".length());
        if(route.length()>1100||!route.matches("batch/(regions|models|sprites|structure|lod-[0-9]{1,3})/[a-f0-9]{64}(-[a-f0-9]{64}){0,15}"))return null;
        String[] parts=route.split("/"),hashes=parts[2].split("-");
        Path[] paths=new Path[hashes.length];
        byte[][] restored=new byte[paths.length][];
        boolean derived=binary||cells,allCached=true;
        int header=4*hashes.length,length=header;
        int[] ends=new int[hashes.length];
        for(int i=0;i<hashes.length;i++){
            Path path=paths[i]=site.resolve(parts[1]+"-"+hashes[i]+".bin.gz");
            long size;
            if(projected){
                if(index==null)return null;
                restored[i]=index.grid.get(path.getFileName().toString());
                if(restored[i]==null)return null;
                size=restored[i].length;
            }else if(parts[1].equals("regions")){
                if(index==null)return null;
                restored[i]=index.region("region-"+hashes[i]+".json.gz");
                if(restored[i]==null)return null;
                size=restored[i].length;
            }else{
                if(derived&&cache!=null)restored[i]=cache.lookup(path);
                if(restored[i]==null)allCached=false;
                if(restored[i]!=null)size=restored[i].length;
                else if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))size=Files.size(path);
                else{
                    String name=path.getFileName().toString();
                    restored[i]=Published.find(site,name);
                    if(restored[i]==null)restored[i]=HistoryDetail.restore(site.resolve("snapshots"),name);
                    if(restored[i]==null)return null;
                    size=restored[i].length;
                }
            }
            if(size<=0||size>(cells||binary?16:4)*1024*1024-length)return null;
            length+=size;ends[i]=length;
        }
        Batch result=new Batch(paths,restored,ends);
        // A cold derived route can return originals once. Let the next
        // navigation pick up the smaller encoding after the writer finishes.
        if(derived&&cache!=null&&cache.limit>0){
            result.cacheable=allCached;
        }
        return result;
    }
    static final class Batch {
        final Path[] paths;
        final byte[][] memory;
        final int[] ends;
        boolean cacheable=true;
        Batch(Path[] paths,byte[][] memory,int[] ends){
            this.paths=paths;this.memory=memory;this.ends=ends;
        }
        int length(){return ends[ends.length-1];}
        void write(OutputStream out)throws IOException{
            java.nio.ByteBuffer table=buffer(ends.length*4);
            for(int end:ends)table.putInt(end);
            out.write(table.array());
            byte[] block=new byte[65536];
            int start=table.capacity();
            for(int i=0;i<paths.length;i++){
                if(memory[i]!=null)out.write(memory[i]);
                else try(InputStream in=Files.newInputStream(paths[i],LinkOption.NOFOLLOW_LINKS)){
                    for(int left=ends[i]-start;left>0;){
                        int n=in.read(block,0,Math.min(block.length,left));
                        if(n<0)throw new EOFException("Truncated map asset");
                        out.write(block,0,n);left-=n;
                    }
                }
                out.flush();
                start=ends[i];
            }
        }
    }
}
