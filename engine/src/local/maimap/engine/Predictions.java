package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** The only exchange between isolated worldgen and the map writer is encoded
 * surface geometry with a local block-state palette. No chunks or NBT. */
final class Predictions {
    static String identity(Anvil.Tag root)throws IOException{
        Anvil.Tag data=root.tag("Data");
        if(data.number("DataVersion",-1)!=1343||!(data.get("RandomSeed") instanceof Number))
            throw new IOException("pregen requires a Forge 1.12.2 save");
        StringBuilder id=new StringBuilder("surface-v1:").append(data.get("RandomSeed"));
        for(String key:new String[]{"generatorName","generatorVersion","generatorOptions","MapFeatures"})
            id.append('|').append(data.str(key));
        for(String kind:new String[]{"minecraft:blocks","minecraft:biomes"}){
            Map<String,Integer> registry=new TreeMap<>();
            for(Anvil.Tag item:root.tag("FML").tag("Registries").tag(kind).<Anvil.Tag>list("ids"))
                registry.put(item.str("K"),item.number("V",-1));
            if(registry.isEmpty())throw new IOException("Missing "+kind+" registry");
            id.append('|').append(registry);
        }
        return hex(hash(bytes(id.toString())));
    }
    static Path queue(Path site,String identity){
        return site.resolveSibling(site.getFileName()+".pregen").resolve(identity);
    }
    static void write(Pregen job,Pregen.Area area,WorldSource.Legacy world,Models models,Path temp)throws Exception{
        Surface surface=new Surface(world,models);
        Map<Integer,Integer> codes=new HashMap<>();
        try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))){
            out.writeUTF(job.identity);
            for(int z=area.z;z<area.z+area.d;z+=128)for(int x=area.x;x<area.x+area.w;x+=128){
                job.check();
                Tile t=surface.render(x,z,Math.min(128,area.x+area.w-x),Math.min(128,area.z+area.d-z));
                if(t==null)continue;
                if(!codes.keySet().containsAll(t.palette.keySet())){
                    world.states.forEach((code,state)->{
                        Models.Material mat=models.states.get(state.key);
                        if(mat!=null)codes.putIfAbsent(mat.id,code);
                    });
                }
                out.writeByte(1);out.writeInt(x);out.writeInt(z);out.writeInt(t.width);out.writeInt(t.depth);
                out.writeInt(t.palette.size());
                for(int id:t.palette.keySet()){
                    if(!codes.containsKey(id))throw new IOException("No Forge state for material "+id);
                    out.writeInt(codes.get(id));
                }
                out.writeInt(t.spans.size());
                for(Map.Entry<Integer,Integer> e:t.spans.entrySet()){out.writeInt(e.getKey());out.writeInt(e.getValue());}
                byte[] detail=t.levels.get(1);
                out.writeInt(detail.length);out.write(detail);
            }
            out.writeByte(0);
            if(Boolean.parseBoolean(job.app.options.getProperty("structureLayers","false")))
                writeStructures(out,world.path,area);
        }
        Files.move(temp,area.ready(),StandardCopyOption.ATOMIC_MOVE);
    }

    // Keep starts discovered in the isolated generator before its world is
    // removed. Only starts within the exported rectangle belong to this job.
    static void writeStructures(DataOutputStream out,Path save,Pregen.Area area)throws IOException{
        List<Structures.Point> found=new ArrayList<>();
        for(String type:Structures.LEGACY){
            Path file=save.resolve("data/"+type+".dat");
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))continue;
            for(Structures.Point p:Structures.legacy(file,type)){
                if(p.x<area.x||p.z<area.z||p.x>=area.x+area.w||p.z>=area.z+area.d)continue;
                p.predicted=true;
                found.add(p);
            }
        }
        if(!found.isEmpty()){
            byte[] body=bytes(JSON.toJson(found));
            out.writeByte(2);out.writeInt(body.length);out.write(body);
        }
    }
    static void readStructures(DataInputStream in,Structures index)throws IOException{
        int tag=in.read();
        if(tag==-1)return;
        if(tag!=2)throw new IOException("Trailing data in prediction");
        int n=in.readInt();
        if(n<2||n>4*1024*1024)throw new IOException("Invalid structure index size");
        byte[] body=new byte[n];in.readFully(body);
        if(in.read()!=-1)throw new IOException("Trailing structure data");
        Structures.Point[] points=JSON.fromJson(text(body),Structures.Point[].class);
        for(Structures.Point p:points)
            if(!p.valid()||!p.predicted||!Structures.LEGACY.contains(p.type))throw new IOException("Invalid structure start");
        if(index!=null)for(Structures.Point p:points)index.add(p);
    }

    final Path queue;
    final String identity;
    final WorldSource.Legacy world;
    final Engine app;
    Predictions(Engine app,WorldSource.Legacy world)throws IOException{
        this.app=app;this.world=world;
        identity=identity(Anvil.level(world.path));queue=queue(app.site,identity);
    }
    interface Consumer { void accept(Tile tile)throws Exception; }
    void read(Path file,Models models,Consumer consumer)throws Exception{
        try(DataInputStream in=new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))){
            if(!identity.equals(in.readUTF()))throw new IOException("Prediction is for a different world");
            int count=0;
            while(in.readUnsignedByte()!=0){
                int x=in.readInt(),z=in.readInt(),w=in.readInt(),d=in.readInt(),n=in.readInt();
                if(++count>64||Math.abs((long)x)>30000000||Math.abs((long)z)>30000000||w<=0||w>128||d<=0||d>128||n<1||n>65536)
                    throw new IOException("Invalid prediction tile");
                Tile t=new Tile(x,z,w,d);int[] palette=new int[n];
                for(int i=0;i<n;i++){
                    int code=in.readInt();
                    if(!world.ids.containsKey(code>>4))throw new IOException("Unknown predicted block");
                    palette[i]=models.resolve(world.resolve(code)).id;
                }
                int spans=in.readInt();
                if(spans<0||spans>64)throw new IOException("Bad span count");
                for(int i=0;i<spans;i++)t.spans.put(in.readInt(),in.readInt());
                int len=in.readInt();
                if(len<=0||len>32*1024*1024)throw new IOException("Invalid prediction size");
                byte[] body=new byte[len];in.readFully(body);
                Detail.expand(Detail.read(unzip(body)),t,0,0,palette);
                Arrays.fill(t.covered,true);
                consumer.accept(t);
            }
            readStructures(in,app.structures);
        }
    }
    Path next()throws IOException{
        if(Files.isSymbolicLink(queue.getParent()))return null;
        if(!Files.isDirectory(queue,LinkOption.NOFOLLOW_LINKS))return null;
        try(DirectoryStream<Path> entries=Files.newDirectoryStream(queue,"*.ready")){
            for(Path p:entries)if(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))return p;
        }
        return null;
    }
    static void finish(Path file)throws IOException{
        atomic(file.resolveSibling(file.getFileName().toString().replace(".ready",".done")),bytes("published\n"));
        Files.delete(file);
        System.out.println("[MaiMap] Published pregen area "+file.getFileName());
    }
    // Copy only the columns not supplied by a higher-priority source.
    static void fill(Tile dest,Tile src){
        int dx=src.x-dest.x,dz=src.z-dest.z;
        int[] ids=src.palette.keySet().stream().mapToInt(Integer::intValue).toArray();
        for(int[] r:src.rows){
            int x=r[0]+dx,z=r[2]+dz;
            if(x>=0&&z>=0&&x<dest.width&&z<dest.depth&&!dest.covered[z*128+x]&&src.covered[r[2]*128+r[0]])
                dest.face(x,r[1],z,r[3],ids[r[6]],r[7]);
        }
        for(int z=Math.max(0,dz);z<Math.min(dest.depth,dz+src.depth);z++)
            for(int x=Math.max(0,dx);x<Math.min(dest.width,dx+src.width);x++){
                int col=z*128+x;
                if(dest.covered[col]||!src.covered[(z-dz)*128+x-dx])continue;
                dest.covered[col]=true;
                Integer gap=src.spans.get(((z-dz)>>4)*8+((x-dx)>>4));
                if(gap!=null)dest.spans.merge((z>>4)*8+(x>>4),gap,Math::max);
            }
    }
    static long key(int x,int z){return ArchiveUpdates.key(x,z);}
    Tile saved(int x,int z,int w,int d)throws IOException{
        Tile t=app.surface.extract(x,z,w,d);
        return t!=null?t:new Tile(x,z,w,d);
    }
    Tile previous(JsonObject old)throws IOException{
        Tile t=new Tile(num(old,"x"),num(old,"z"),num(old,"width"),num(old,"depth"));
        String file=str(old.getAsJsonObject("files"),"1","");
        Detail.expand(Detail.read(unzip(Published.read(app.store.db,app.site,file))),t,0,0,ArchiveUpdates.palette(old));
        String coverage=str(old,"coverage","");
        if(coverage.equals("full")){
            for(int j=0;j<t.depth;j++)Arrays.fill(t.covered,j*128,j*128+t.width,true);
        }else{
            BitSet mask=BitSet.valueOf(Base64.getDecoder().decode(coverage));
            for(int i=0;i<t.covered.length;i++)t.covered[i]=mask.get(i);
        }
        if(old.has("openSpans"))for(JsonElement entry:old.getAsJsonArray("openSpans")){
            JsonArray r=entry.getAsJsonArray();
            t.spans.put(r.get(0).getAsInt()/16+r.get(1).getAsInt()/16*8,r.get(2).getAsInt());
        }
        return t;
    }
    Tile combine(int id,int x,int z,int w,int d,Tile input)throws IOException{
        JsonObject old=app.store.tiles.get(id);
        if(old!=null){w=Math.max(w,num(old,"width"));d=Math.max(d,num(old,"depth"));}
        Tile t=saved(x,z,w,d);
        if(old!=null&&old.has("coverage"))fill(t,previous(old));
        if(input!=null)fill(t,input);
        if(t.rows.isEmpty())return null;
        t.predicted=true;t.encode();return t;
    }
    boolean consume()throws Exception{
        Path file=next();if(file==null)return false;
        read(file,app.surface.models,t->{
            for(int j=(t.z-app.z)>>7;j<=(t.z+t.depth-1-app.z)>>7;j++)
                for(int i=(t.x-app.x)>>7;i<=(t.x+t.width-1-app.x)>>7;i++){
                    int id=app.nearby.id(i,j,true),x=app.x+128*i,z=app.z+128*j;
                    int w=Math.min(128,t.x+t.width-x),d=Math.min(128,t.z+t.depth-z);
                    if(id>=0){w=Math.max(w,Math.min(128,app.size-128*i));d=Math.max(d,Math.min(128,app.size-128*j));}
                    app.store.save(id,combine(id,x,z,w,d,t));
                }
        });
        app.publish();finish(file);return true;
    }
}
