package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.sql.*;
import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import static local.maimap.engine.IO.*;

/** Read-only audit for a Forge archive. The queue contains coordinates, never tile NBT. */
public final class RepairPlan {
    final List<String> names=new ArrayList<>();
    final BitSet suspect=new BitSet();
    final BitSet substitutes=new BitSet();
    Path multipartMods;
    // Registry IDs map to blockstate resources by default. A custom mapper
    // can redirect them, so use this filter only for a targeted pass.
    static Set<String> multipart(Path mods,Set<String> candidates)throws IOException{
        Set<String> result=new HashSet<>();
        if(!Files.isDirectory(mods))return result;
        try(DirectoryStream<Path> jars=Files.newDirectoryStream(mods,"*.jar")){
            for(Path jar:jars)try(java.util.zip.ZipFile file=new java.util.zip.ZipFile(jar.toFile())){
                for(String name:candidates){
                    String entry="assets/"+name.replace(":","/blockstates/")+".json";
                    java.util.zip.ZipEntry e=file.getEntry(entry);
                    if(e==null||e.getSize()>2*1024*1024)continue;
                    try(InputStream in=file.getInputStream(e)){
                        JsonElement state=JsonParser.parseReader(new InputStreamReader(in,"UTF-8"));
                        if(state.isJsonObject()&&state.getAsJsonObject().has("multipart"))result.add(name);
                    }catch(JsonParseException ex){System.err.println("Invalid blockstate "+entry);}
                }
            }
        }
        return result;
    }
    final Set<String> observed=new HashSet<>();
    final SortedMap<Long,StringBuilder> queue=new TreeMap<>();
    final Map<String,Long> counts=new TreeMap<>();
    final Map<Long,WorldSource.Chunk> chunks=new LinkedHashMap<Long,WorldSource.Chunk>(128,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<Long,WorldSource.Chunk> e){return size()>128;}
    };
    final WorldSource.Legacy world;
    RepairPlan(WorldSource.Legacy world){this.world=world;}
    // A connection component entirely inside its cell cannot touch a neighbor.
    // Only flag it for Forge replay. Never infer which sides should be open.
    static boolean inset(JsonObject variants){
        boolean seen=false;
        for(Map.Entry<String,JsonElement> entry:variants.entrySet()){
            for(JsonElement face:entry.getValue().getAsJsonArray()){
                for(JsonElement point:face.getAsJsonArray().get(2).getAsJsonArray()){
                    for(int i=0;i<3;i++){
                        double v=point.getAsJsonArray().get(i).getAsDouble();
                        if(v<=.001||v>=.999)return false;
                        seen=true;
                    }
                }
            }
        }
        return seen;
    }
    void catalog(InputStream input)throws IOException{
        try(InputStream gz=new GZIPInputStream(input)){
            byte[] head=new byte[8];new DataInputStream(gz).readFully(head);
            if(!text(head).startsWith("MC01"))throw new IOException("Expected a Forge archive catalog");
            JsonReader reader=new JsonReader(new InputStreamReader(gz,"UTF-8"));
            reader.beginArray();reader.beginArray();
            BitSet fallback=new BitSet();
            while(reader.hasNext()){
                String name="",kind="",source="";
                boolean inside=false;
                reader.beginObject();
                while(reader.hasNext()){
                    switch(reader.nextName()){
                        case "name": name=reader.nextString();break;
                        case "kind": kind=reader.nextString();break;
                        case "source": source=reader.nextString();break;
                        case "variants":
                            // A custom registry name says nothing about connectivity.
                            // Check actual geometry and let Forge decide which sides join.
                            if(kind.isEmpty()||kind.equals("captured"))inside=inset(JSON.fromJson(reader,JsonObject.class));
                            else reader.skipValue();
                            break;
                        default: reader.skipValue();
                    }
                }
                reader.endObject();
                int id=names.size();names.add(name);
                if(inside&&kind.equals("captured"))suspect.set(id);
                if(name.startsWith("unknown:"))suspect.set(id);
                if((!kind.equals("captured")||source.equals("forge-registry"))&&AreaPlan.joinSensitive(name))suspect.set(id);
                if(kind.equals("captured")&&!source.equals("forge-registry"))observed.add(name);
                else if(source.equals("unresolved")||source.equals("native representative")||source.equals("texture filename"))suspect.set(id);
                // A substituted cube may be the only model ever seen for this state.
                else if(source.equals("compatibility")&&kind.equals("cube")){
                    substitutes.set(id);suspect.set(id);
                }
                else if((source.equals("compatibility")&&!kind.equals("water")&&!kind.equals("plant"))||source.equals("forge-registry"))fallback.set(id);
            }
            reader.endArray();
            for(int i=fallback.nextSetBit(0);i>=0;i=fallback.nextSetBit(i+1))if(observed.contains(names.get(i)))suspect.set(i);
        }
    }
    void block(int x,int y,int z,String name)throws IOException{
        if(y<0||y>255)return;
        long key=ArchiveUpdates.key(x>>4,z>>4);
        if(!chunks.containsKey(key))chunks.put(key,world.read(x>>4,z>>4));
        WorldSource.Chunk c=chunks.get(key);
        if(c==null)return;
        WorldSource.Section section=c.sections.get(y>>4);
        if(section==null)return;
        int p=y*256+((z&15)<<4)+(x&15);
        WorldSource.State state=section.blocks[p&4095];
        if(state==null)return;
        String saved=world.registryNames.get(state);
        if(!name.startsWith("unknown:")&&!name.equals(saved))return;
        name=saved;
        StringBuilder set=queue.computeIfAbsent(key,k->new StringBuilder());
        for(int i=0;i<set.length();i++)if(set.charAt(i)==p)return;
        counts.merge(name,1L,Long::sum);set.append((char)p);
    }
    // A formerly opaque wall can expose more parts when the first sample
    // makes it transparent. Include the same states behind it and across seams.
    void includeHidden()throws IOException{
        Set<String> affected=new HashSet<>(counts.keySet());
        Set<Long> neighborhood=new TreeSet<>();
        for(long k:queue.keySet()){
            int cx=(int)(k>>32),cz=(int)k;
            for(int z=cz-1;z<=cz+1;z++)for(int x=cx-1;x<=cx+1;x++)
                neighborhood.add(ArchiveUpdates.key(x,z));
        }
        for(long k:neighborhood){
            int x=(int)(k>>32),z=(int)k;
            WorldSource.Chunk c=world.read(x,z);
            if(c==null)continue;
            BitSet seen=new BitSet();
            StringBuilder set=queue.get(k);
            if(set!=null)for(int i=0;i<set.length();i++)seen.set(set.charAt(i));
            for(Map.Entry<Integer,WorldSource.Section> section:c.sections.entrySet()){
                int y=section.getKey();
                if(y<0||y>=16)continue;
                WorldSource.State[] blocks=section.getValue().blocks;
                for(int i=0;i<blocks.length;i++){
                    if(blocks[i]==null)continue;
                    int p=(y<<12)|i;
                    String name=world.registryNames.get(blocks[i]);
                    if(!affected.contains(name)||seen.get(p))continue;
                    if(set==null){set=new StringBuilder();queue.put(k,set);}
                    set.append((char)p);
                    counts.merge(name,1L,Long::sum);
                }
            }
        }
    }
    void tile(JsonObject tile,PreparedStatement blob,byte[] hash)throws Exception{
        int[] palette=JSON.fromJson(tile.get("palette"),int[].class);
        boolean use=false;
        for(int id:palette)if(suspect.get(id)){use=true;break;}
        if(!use)return;
        int x=num(tile,"x"),z=num(tile,"z");
        blob.setBytes(1,hash);
        byte[] bytes;
        try(ResultSet r=blob.executeQuery()){
            if(!r.next())throw new IOException("Missing detail payload");
            bytes=unzip(r.getBytes(1));
        }
        for(int[] row:Detail.read(bytes)){
            int id=palette[row[6]];
            if(!suspect.get(id))continue;
            int f=row[3];
            for(int j=0;j<row[5];j++)for(int i=0;i<row[4];i++)
                block(x+row[0]+(f<2?0:i),row[1]+(f==2||f==3?0:j),z+row[2]+(f<2?i:f<4?j:0),names.get(id));
        }
    }
    void scan(Connection db,Path site)throws Exception{
        try(Statement query=db.createStatement();ResultSet catalog=query.executeQuery("SELECT materials FROM catalog WHERE id=1")){
            if(!catalog.next())throw new IOException("No archive catalog");
            catalog(catalog.getBinaryStream(1));
        }
        try(Statement q=db.createStatement();ResultSet r=q.executeQuery("SELECT revision FROM live_publication WHERE id=1")){
            if(r.next()){
                Path rev=site.resolve(r.getString(1)).normalize();
                if(!rev.startsWith(site))throw new IOException("Invalid revision");
                JsonObject files=parse(text(unzip(Published.read(db,site,r.getString(1))))).getAsJsonObject("catalogFiles");
                if(files.has("billboards"))for(String key:files.getAsJsonObject("billboards").keySet())suspect.clear(Integer.parseInt(key));
            }
        }
        if(multipartMods!=null){
            Set<String> candidates=new HashSet<>();
            for(int id=suspect.nextSetBit(0);id>=0;id=suspect.nextSetBit(id+1))candidates.add(names.get(id));
            Set<String> selected=multipart(multipartMods,candidates);
            for(int id=suspect.nextSetBit(0);id>=0;id=suspect.nextSetBit(id+1))
                if(!selected.contains(names.get(id)))suspect.clear(id);
        }
        // Short read transactions allow the live writer to publish between pages.
        try(PreparedStatement page=db.prepareStatement("SELECT id,meta,hash FROM scenes WHERE id>? ORDER BY id LIMIT 128");
            PreparedStatement blob=db.prepareStatement("SELECT body FROM blobs WHERE hash=?")){
            long last=Long.MIN_VALUE;
            while(true){
                long start=last;
                page.setLong(1,last);
                try(ResultSet r=page.executeQuery()){
                    while(r.next()){last=r.getLong(1);tile(parse(r.getString(2)),blob,r.getBytes(3));}
                }
                if(start==last)break;
                if(last%2048==0)System.err.println("Scene "+last+", candidate chunks "+queue.size());
            }
        }
    }
    public static void main(String[] args)throws Exception{
        if(args.length<3||args.length>4)throw new IllegalArgumentException("Expected DATABASE WORLD NEW_QUEUE [MULTIPART_MODS_DIR]");
        Path db=Paths.get(args[0]).toRealPath(),save=Paths.get(args[1]).toRealPath();
        RepairPlan audit=new RepairPlan((WorldSource.Legacy)WorldSource.open(save));
        if(args.length==4)audit.multipartMods=Paths.get(args[3]).toRealPath();
        Class.forName("org.sqlite.JDBC");
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+db.toUri()+"?mode=ro&busy_timeout=30000")){audit.scan(c,Paths.get(db.toString().replaceFirst("[.]sqlite$","")));}
        if(audit.multipartMods!=null)audit.includeHidden();
        try(BufferedWriter out=Files.newBufferedWriter(Paths.get(args[2]),StandardOpenOption.CREATE_NEW)){
            for(Map.Entry<Long,StringBuilder> e:audit.queue.entrySet()){
                long k=e.getKey();out.write((int)(k>>32)+" "+(int)k);
                for(int i=0;i<e.getValue().length();i++)out.write(" "+(int)e.getValue().charAt(i));
                out.newLine();
            }
        }
        audit.counts.forEach((name,n)->System.out.println(n+" "+name));
    }
}
