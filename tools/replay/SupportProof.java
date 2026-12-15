package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import com.google.gson.stream.JsonReader;
import com.google.gson.*;
import static local.maimap.engine.Anvil.Tag;

/** Recognize invisible multiblock supports by evidence in both the save and the renderer. */
final class SupportProof {
    final WorldSource.Legacy world;
    final Path stage;
    final Set<String> invisible=new HashSet<>(),observedEmpty=new HashSet<>();
    // Require a positive renderer observation for this exact staged row.
    // A failed renderer or an ordinary empty model is insufficient.
    void observations(Path log)throws IOException{
        try(BufferedReader in=Files.newBufferedReader(log)){
            for(String line;(line=in.readLine())!=null;){
                if(!line.startsWith("empty "))continue;
                String[] parts=line.split(" ");
                if(parts.length!=6)continue;
                String key=parts[1]+" "+parts[2]+" "+parts[3];
                String row=in.readLine();
                if(row!=null&&row.startsWith(key+" ")&&row.endsWith(" 0")){
                    String id=row.substring(0,row.length()-2);
                    if(line.endsWith(" INVISIBLE false"))invisible.add(id);
                    else observedEmpty.add(id);
                }
            }
        }
    }
    boolean invisible(int cx,int cz,int p,JsonArray row){
        return invisible.contains(cx+" "+cz+" "+p+" "+row.get(1).getAsString()+" "+row.get(2).getAsInt());
    }
    final Map<Long,Map<Integer,Bounds>> models=new LinkedHashMap<Long,Map<Integer,Bounds>>(8,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<Long,Map<Integer,Bounds>> e){return size()>8;}
    };
    final Map<Integer,Tag> tiles=new HashMap<>();
    final Map<Long,WorldSource.Chunk> chunks=new LinkedHashMap<Long,WorldSource.Chunk>(8,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<Long,WorldSource.Chunk> e){return size()>4;}
    };
    Map<Integer,JsonArray> current;
    long last=Long.MIN_VALUE;
    SupportProof(WorldSource.Legacy world,Path stage){this.world=world;this.stage=stage;}
    boolean linked(int cx,int cz,int p,String name)throws IOException{
        long key=ArchiveUpdates.key(cx,cz);
        if(key!=last){
            tiles.clear();
            Tag chunk=Anvil.chunk(world.path,cx,cz);
            if(chunk==null)return false;
            for(Tag t:chunk.tag("Level").<Tag>list("TileEntities")){
                int x=t.number("x",Integer.MIN_VALUE),y=t.number("y",-1),z=t.number("z",Integer.MIN_VALUE);
                if(x>>4==cx&&z>>4==cz&&y>=0&&y<=255)tiles.put(y<<8|(z&15)<<4|(x&15),t);
            }
            last=key;
        }
        Tag t=tiles.get(p);
        if(t==null)return false;
        int x=cx*16+(p&15),y=p>>8,z=cz*16+((p>>4)&15);
        for(Map.Entry<String,Object> field:t.entrySet())if(field.getValue() instanceof Long){
            Object value=field.getValue();
            // 1.12 BlockPos packs signed X/Y/Z into 26/12/26 bits.
            long packed=(Long)value;
            int a=(int)(packed>>38),b=(int)(packed<<26>>52),c=(int)(packed<<38>>38);
            if(covers(x,y,z,x+a,y+b,z+c,null)||covers(x,y,z,a,b,c,null))return true;
            // A rotating or retracting renderer need not fill its reserved
            // volume. Require another independently linked, empty tile and
            // a matching, multi-block owner before extending beyond the mesh.
            if(packed!=0&&(assembly(cx,cz,p,field.getKey(),x+a,y+b,z+c,true)||
                assembly(cx,cz,p,field.getKey(),a,b,c,false)))return true;
        }
        // Paired blocks can use a single renderer without storing a partner position.
        for(int axis=0;axis<3;axis++)for(int dir=-1;dir<=1;dir+=2)
            if(covers(x,y,z,x+(axis==0?dir:0),y+(axis==1?dir:0),z+(axis==2?dir:0),name))return true;
        return false;
    }
    boolean observed(int cx,int cz,int p,JsonArray row){
        return row!=null&&row.get(3).getAsJsonArray().size()==0&&
            observedEmpty.contains(cx+" "+cz+" "+p+" "+row.get(1).getAsString()+" "+row.get(2).getAsInt());
    }
    boolean assembly(int cx,int cz,int p,String field,int a,int b,int c,boolean relative)throws IOException{
        JsonArray row=current.get(p);
        if(!observed(cx,cz,p,row)||b<0||b>255)return false;
        int x=cx*16+(p&15),y=p>>8,z=cz*16+((p>>4)&15);
        int distance=Math.max(Math.abs(x-a),Math.max(Math.abs(y-b),Math.abs(z-c)));
        if(distance==0||distance>64)return false;
        Bounds owner=owner(a,b,c,null);
        if(owner==null||!owner.reserves(distance))return false;
        WorldSource.Chunk chunk=chunks.get(ArchiveUpdates.key(cx,cz));
        if(chunk==null){chunk=world.read(cx,cz);chunks.put(ArchiveUpdates.key(cx,cz),chunk);}
        for(Map.Entry<Integer,Tag> e:tiles.entrySet()){
            int q=e.getKey();
            if(q==p)continue;
            Object v=e.getValue().get(field);
            if(!(v instanceof Long)||(Long)v==0)continue;
            long packed=(Long)v;
            if((int)(packed>>38)+(relative?cx*16+(q&15):0)!=a||
               (int)(packed<<26>>52)+(relative?q>>8:0)!=b||
               (int)(packed<<38>>38)+(relative?cz*16+((q>>4)&15):0)!=c)continue;
            JsonArray sibling=current.get(q);
            if(observed(cx,cz,q,sibling)&&row.get(1).equals(sibling.get(1))&&
                PublishReplay.matches(world,chunk,q,sibling))return true;
        }
        return false;
    }
    boolean covers(int x,int y,int z,int a,int b,int c,String required)throws IOException{
        if(b<0||b>255||x==a&&y==b&&z==c||Math.max(Math.abs(x-a),Math.max(Math.abs(y-b),Math.abs(z-c)))>64)return false;
        Bounds model=owner(a,b,c,required);
        if(model==null)return false;
        double[] offset={x-a+.5,y-b+.5,z-c+.5};
        for(int i=0;i<3;i++)if(!(offset[i]>=model.low[i]&&offset[i]<=model.high[i]))return false;
        return true;
    }
    Bounds owner(int a,int b,int c,String required)throws IOException{
        long key=ArchiveUpdates.key(a>>4,c>>4);
        int p=b<<8|(c&15)<<4|(a&15);
        if(!chunks.containsKey(key))chunks.put(key,world.read(a>>4,c>>4));
        WorldSource.Chunk chunk=chunks.get(key);
        if(chunk==null)return null;
        WorldSource.Section section=chunk.sections.get(p>>12);
        if(section==null||section.blocks[p&4095]==null)return null;
        if(required!=null&&!required.equals(world.registryNames.get(section.blocks[p&4095])))return null;
        Bounds model;
        if(key==last)model=bounds(current.get(p),chunk,p);
        else{
            Map<Integer,Bounds> page=models.get(key);
            if(page==null){
                page=new HashMap<>();
                Path file=stage.resolve((a>>4)+"_"+(c>>4)+".json.gz");
                if(Files.exists(file))try(JsonReader reader=new JsonReader(new InputStreamReader(
                        new GZIPInputStream(Files.newInputStream(file)),"UTF-8"))){
                    reader.beginArray();
                    while(reader.hasNext()){
                        JsonArray row=JsonParser.parseReader(reader).getAsJsonArray();
                        int position=row.get(0).getAsInt();
                        page.put(position,bounds(row,chunk,position));
                    }
                    reader.endArray();
                }
                models.put(key,page);
            }
            model=page.get(p);
        }
        return model;
    }
    static final class Bounds{
        boolean reserves(int distance){
            double extent=0;
            for(int i=0;i<3;i++)extent=Math.max(extent,high[i]-low[i]);
            return extent>=1.5&&distance<=Math.ceil(extent);
        }
        final double[] low={0,0,0},high={1,1,1};
    }
    Bounds bounds(JsonArray owner,WorldSource.Chunk chunk,int p){
        if(!PublishReplay.matches(world,chunk,p,owner))return null;
        JsonArray faces=owner.get(3).getAsJsonArray();
        if(faces.size()==0||faces.size()>4096)return null;
        Bounds result=new Bounds();
        for(JsonElement f:faces)for(JsonElement v:f.getAsJsonArray().get(2).getAsJsonArray())
            for(int i=0;i<3;i++){
                double q=v.getAsJsonArray().get(i).getAsDouble();
                result.low[i]=Math.min(result.low[i],q);result.high[i]=Math.max(result.high[i],q);
            }
        return result;
    }
}
