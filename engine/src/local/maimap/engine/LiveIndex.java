package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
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
        // The writer emits a compact JSON array. Keep the original UTF-8 slices
        // for each region instead of rebuilding every palette and face descriptor.
        byte[] source=Files.readAllBytes(index);
        String tag="<script id=\"data\" type=\"application/json\">";
        int start=find(source,0,tag);
        if(start<0)return null;
        start+=tag.length();
        int end=find(source,start,"</script>");
        if(end<0)return null;
        String arrayKey="\"tiles\":[";
        int tiles=find(source,start,arrayKey);
        if(tiles<0||tiles>=end)return null;
        tiles+=arrayKey.length();
        if(source[tiles]!='{')return null;
        int stop=arrayEnd(source,tiles,end);
        if(stop<0)return null;
        JsonObject data=parse(new String(source,start,tiles-start,"UTF-8")+new String(source,stop,end-stop,"UTF-8"));
        if(data.has("staticDemo")||!data.has("catalogFiles")||data.getAsJsonArray("scenes").size()!=1)return null;
        JsonObject scene=data.getAsJsonArray("scenes").get(0).getAsJsonObject();
        if(!scene.has("tiles")||scene.getAsJsonArray("tiles").size()!=0)return null;
        Map<Long,Integer> ids=new LinkedHashMap<>();
        List<List<int[]>> groups=new ArrayList<>();
        JsonArray bounds=new JsonArray();
        try(JsonReader in=new JsonReader(new InputStreamReader(new ByteArrayInputStream(source,tiles-1,stop-tiles+2),"UTF-8"))){
            in.beginArray();
            int from=tiles;
            while(in.hasNext()){
                int to=objectEnd(source,from,stop);
                int[] values=new int[BOUNDS.length];
                String version=null;
                in.beginObject();
                while(in.hasNext()){
                    String field=in.nextName();
                    int i=0;
                    while(i<BOUNDS.length&&!BOUNDS[i].equals(field))i++;
                    if(i<BOUNDS.length)values[i]=in.nextInt();
                    else if(field.equals("liveVersion"))version=in.nextString();
                    else if(field.equals("files")&&bounds.size()==0){
                        JsonArray levels=new JsonArray();
                        in.beginObject();
                        while(in.hasNext()){levels.add(in.nextName());in.skipValue();}
                        in.endObject();data.add("levels",levels);
                    }else in.skipValue();
                }
                in.endObject();
                long id=ArchiveUpdates.key(values[0]>>9,values[1]>>9);
                int region=ids.computeIfAbsent(id,k->{groups.add(new ArrayList<>());return groups.size()-1;});
                groups.get(region).add(new int[]{from,to});
                from=to+1;
                JsonArray row=new JsonArray();
                for(int value:values)row.add(value);
                row.add(region);
                if(version!=null)row.add(version);
                bounds.add(row);
            }
            in.endArray();
        }
        if(!data.has("levels"))return null;
        scene.add("tiles",bounds);
        Map<String,byte[]> next=new HashMap<>();
        JsonArray names=new JsonArray();
        for(List<int[]> group:groups){
            int length=1;
            for(int[] slice:group)length+=1+slice[1]-slice[0];
            byte[] raw=new byte[length];
            int pos=0;
            for(int[] slice:group){
                raw[pos]=(byte)(pos==0?'[':',');
                int size=slice[1]-slice[0];
                System.arraycopy(source,slice[0],raw,pos+1,size);
                pos+=size+1;
            }
            raw[pos]=']';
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
        scene.remove("predictedChunks");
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
    private static int find(byte[] src,int start,String token){
        outer:for(int i=start;i<=src.length-token.length();i++){
            for(int j=0;j<token.length();j++)if(src[i+j]!=token.charAt(j))continue outer;
            return i;
        }
        return -1;
    }
    private static int arrayEnd(byte[] src,int from,int end)throws IOException{
        for(int i=from;i<end;){
            i=objectEnd(src,i,end);
            if(i<end&&src[i]==']')return i;
            if(i>=end||src[i]!=',')break;
            i++;
        }
        return -1;
    }
    private static int objectEnd(byte[] src,int from,int end)throws IOException{
        boolean quoted=false;
        int depth=0;
        for(int i=from;i<end;i++){
            int c=src[i];
            if(c=='"')quoted=!quoted;
            else if(quoted){if(c=='\\')i++;}
            else if(c=='{')depth++;
            else if(c=='}'&&--depth==0)return i+1;
        }
        throw new IOException("Truncated tile descriptor");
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
