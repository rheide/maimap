package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;
import static local.maimap.engine.ArchiveUpdates.key;

/** Independent comparison of published placements with the trusted Forge samples.
 * Only positions with a published surface are checked. Unexposed blocks need no model. */
public final class VerifyReplay {
    final Map<Long,Map<Integer,Models.Material>> captures=new HashMap<>();
    final List<String> names=new ArrayList<>();
    final Map<String,Integer> errors=new TreeMap<>();
    final SortedMap<Long,Set<Integer>> repair=new TreeMap<>();
    final Map<Integer,String> unresolved=new HashMap<>();
    final Map<String,Long> missing=new TreeMap<>();
    final Map<Integer,String> substitutes=new HashMap<>();
    final Map<String,Long> substitutedFaces=new TreeMap<>();
    final Set<String> multipart=new HashSet<>();
    long verified,scenes;
    void catalog(Connection db,Models models,Path site,WorldSource.Legacy world)throws Exception{
        // Compare the exact JSON and texture indices delivered to the browser.
        // MC01 can use a different representation for the same geometry.
        JsonObject manifest;
        try(Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT revision FROM live_publication WHERE id=1")){
            if(r.next()){
                Path file=site.resolve(r.getString(1)).normalize();
                if(!file.startsWith(site))throw new IOException("Invalid publication");
                manifest=parse(text(unzip(Published.read(db,site,r.getString(1))))).getAsJsonObject();
            }else manifest=manifest(site.resolve("index.html"));
        }
        ArchiveCatalog published=new ArchiveCatalog(site,manifest.getAsJsonObject("catalogFiles"),world,models,db);
        names.addAll(published.names);
        JsonObject aliases=published.catalog.getAsJsonObject("billboards");
        for(int id=0;id<names.size();id++){
            if(aliases!=null&&aliases.has(""+id))continue;
            if(published.unresolved.contains(id)||names.get(id).startsWith("unknown:"))
                unresolved.put(id,names.get(id)+"#"+published.metadata.get(id));
        }
    }
    void load(Path bridge,WorldSource.Legacy world,Models models)throws Exception{
        RenderSamples samples=new RenderSamples(bridge,models);
        try(DirectoryStream<Path> pages=Files.newDirectoryStream(samples.folder,"*.json.gz")){
            for(Path page:pages){
                String file=page.getFileName().toString();
                if(!file.matches("-?[0-9]+_-?[0-9]+[.]json[.]gz"))continue;
                String[] parts=file.substring(0,file.length()-8).split("_");
                int cx=Integer.parseInt(parts[0]),cz=Integer.parseInt(parts[1]);
                WorldSource.Chunk chunk=world.read(cx,cz);
                if(chunk==null)continue;
                int start=models.rows.size();
                Map<Integer,Models.Material> observed=samples.resolve(cx,cz,chunk,world);
                if(!observed.isEmpty())captures.put(key(cx,cz),observed);
                // An as-yet unpublished model only needs its new ID for comparison.
                for(int i=start;i<models.rows.size();i++)models.rows.set(i,null);
            }
        }
        System.err.println("Checking samples in "+captures.size()+" saved chunks");
    }
    void tile(JsonObject t,PreparedStatement blob,byte[] digest)throws Exception{
        int x=num(t,"x"),z=num(t,"z");
        boolean found=false;
        for(int a=x>>4;a<=(x+num(t,"width")-1)>>4&&!found;a++)
            for(int b=z>>4;b<=(z+num(t,"depth")-1)>>4;b++)if(captures.containsKey(key(a,b))){found=true;break;}
        scenes++;
        int[] palette=JSON.fromJson(t.get("palette"),int[].class);
        boolean hasSamples=found;
        if(!found)for(int id:palette)if(unresolved.containsKey(id)||substitutes.containsKey(id)){found=true;break;}
        if(!found)return;
        blob.setBytes(1,digest);
        byte[] bytes;
        try(ResultSet r=blob.executeQuery()){
            if(!r.next())throw new IOException("Missing detail payload");
            bytes=unzip(r.getBytes(1));
        }
        for(int[] row:Detail.read(bytes)){
            int f=row[3],id=palette[row[6]];
            if(substitutes.containsKey(id))substitutedFaces.merge(substitutes.get(id),(long)row[4]*row[5],Long::sum);
            if(unresolved.containsKey(id))missing.merge(unresolved.get(id),(long)row[4]*row[5],Long::sum);
            if(!hasSamples)continue;
            for(int j=0;j<row[5];j++)for(int i=0;i<row[4];i++){
                int a=x+row[0]+(f<2?0:i),b=row[1]+(f==2||f==3?0:j),c=z+row[2]+(f<2?i:f<4?j:0);
                long k=key(a>>4,c>>4);
                Map<Integer,Models.Material> samples=captures.get(k);
                if(samples==null)continue;
                int p=b*256+(c&15)*16+(a&15);
                Models.Material expected=samples.get(p);
                if(expected==null)continue;
                if(f==6&&id==expected.id)verified++;
                else if(repair.computeIfAbsent(k,q->new TreeSet<>()).add(p)){
                    String name=id<names.size()?names.get(id):"newer catalog";
                    errors.merge(name+(expected.id<0?" (expected empty)":""),1,Integer::sum);
                }
            }
        }
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=4)throw new IllegalArgumentException("Expected DATABASE WORLD BRIDGE NEW_QUEUE");
        VerifyReplay check=new VerifyReplay();
        WorldSource.Legacy world=(WorldSource.Legacy)WorldSource.open(Paths.get(args[1]));
        Path bridge=Paths.get(args[2]).toRealPath();
        Models models=new Models(bridge,"",world.version);
        Class.forName("org.sqlite.JDBC");
        try(Connection db=DriverManager.getConnection("jdbc:sqlite:"+Paths.get(args[0]).toRealPath().toUri()+"?mode=ro&busy_timeout=180000")){
            Path site=Paths.get(args[0]).toRealPath();
            // Keep the manifest, compressed catalog and sprite count on one
            // SQLite snapshot while a live importer is still publishing.
            db.setAutoCommit(false);
            check.catalog(db,models,site.resolveSibling(site.getFileName().toString().replaceFirst("[.]sqlite$","")),world);
            RepairPlan audit=new RepairPlan(world);
            try(Statement q=db.createStatement();ResultSet r=q.executeQuery("SELECT materials FROM catalog WHERE id=1")){
                if(!r.next())throw new IOException("Missing archive catalog");
                audit.catalog(r.getBinaryStream(1));
            }
            db.commit();
            db.setAutoCommit(true);
            for(int id=audit.substitutes.nextSetBit(0);id>=0;id=audit.substitutes.nextSetBit(id+1))
                check.substitutes.put(id,audit.names.get(id));
            Path mods=Paths.get(args[1]).toRealPath().resolveSibling("mods");
            if(!Files.isDirectory(mods))System.err.println("No adjacent mods directory. Multipart check skipped.");
            check.multipart.addAll(RepairPlan.multipart(mods,new HashSet<>(check.substitutes.values())));
            check.load(bridge,world,models);
            try(PreparedStatement page=db.prepareStatement("SELECT id,meta,hash FROM scenes WHERE id>? ORDER BY id LIMIT 128");
                PreparedStatement blob=db.prepareStatement("SELECT body FROM blobs WHERE hash=?")){
                long last=Long.MIN_VALUE;
                while(true){
                    long start=last;
                    page.setLong(1,last);
                    try(ResultSet r=page.executeQuery()){
                        while(r.next()){last=r.getLong(1);check.tile(parse(r.getString(2)),blob,r.getBytes(3));}
                    }
                    if(start==last)break;
                }
            }
        }
        try(BufferedWriter out=Files.newBufferedWriter(Paths.get(args[3]),StandardOpenOption.CREATE_NEW)){
            for(Map.Entry<Long,Set<Integer>> e:check.repair.entrySet()){
                long k=e.getKey();out.write((int)(k>>32)+" "+(int)k);
                for(int p:e.getValue())out.write(" "+p);
                out.newLine();
            }
        }
        check.substitutedFaces.forEach((name,n)->System.out.println(n+" unverified cube faces "+name+
                (check.multipart.contains(name)?" (multipart blockstate)":"")));
        check.missing.forEach((name,n)->System.out.println(n+" unresolved faces "+name));
        System.out.println(check.scenes+" scenes checked, "+check.missing.size()+" unresolved states");
        check.errors.forEach((name,n)->System.out.println(n+" "+name));
        System.out.println(check.verified+" visible matches, "+check.repair.size()+" chunks with mismatches");
        if(!check.repair.isEmpty()||!check.missing.isEmpty()||!Collections.disjoint(check.multipart,check.substitutedFaces.keySet()))System.exit(1);
    }
}
