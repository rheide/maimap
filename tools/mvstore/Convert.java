package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.h2.mvstore.*;
import static local.maimap.engine.MvFormat.*;

/** Import an offline 1.1.5 dataset into a new directory. Never write the source.
 * Ordered append keeps the bulk load sequential. Reopen and compare every field. */
public class Convert {
    static final Map<String,String> queries=new LinkedHashMap<>();
    static {
        queries.put("blobs","lower(hex(hash)),body FROM blobs ORDER BY hash");
        queries.put("published","name,hash FROM published ORDER BY name");
        queries.put("revisions","name,body,rowid FROM revisions ORDER BY name");
        queries.put("map_info","name,body FROM map_info ORDER BY name");
        queries.put("scenes","printf('%016x',id),meta,hash FROM scenes ORDER BY 1");
        queries.put("lods","printf('%016x:%08x',scene,step),hash FROM lods ORDER BY 1");
        queries.put("catalog","id,materials,images FROM catalog ORDER BY id");
        queries.put("map_state","rowid,settings FROM map_state ORDER BY rowid");
        queries.put("map_journal","id,source,position FROM map_journal ORDER BY id");
        queries.put("live_retired","name,stamp FROM live_retired ORDER BY name");
        queries.put("frames","stamp,stamp FROM frames ORDER BY stamp");
        queries.put("details","name,base,patch,digest FROM details ORDER BY name");
        queries.put("detail_refs","k||'/'||since||'/'||name,name FROM detail_refs ORDER BY 1");
        queries.put("versions","coalesce(region,'_')||'/'||printf('%016x',rowid),k,since,until,body,bounds FROM versions ORDER BY 1");
        queries.put("payload","name||'/'||part,body,rowid FROM payload ORDER BY 1");
    }
    static long written,checked,rows,writeNanos,verifyNanos;
    static void transfer(Connection db,Path file,boolean load)throws Exception{
        long start=System.nanoTime(),pending=0;
        Set<String> names=new TreeSet<>();
        try(Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")){
            while(r.next())names.add(r.getString(1));
        }
        try(MVStore store=open(file,load,32);Statement s=db.createStatement()){
            if(!load&&!store.getMapNames().equals(names))throw new IOException("Unexpected tables");
            for(String name:names){
                String query=queries.get(name);
                if(query==null)throw new IOException("Unknown table "+name);
                MVMap<String,byte[]> map=table(store,name);
                long count=0;
                Cursor<String,byte[]> cursor=load?null:map.cursor(null);
                try(ResultSet r=s.executeQuery("SELECT "+query)){
                    int n=r.getMetaData().getColumnCount()-1;
                    byte[][] fields=new byte[n][];
                    while(r.next()){
                        String key=r.getString(1);
                        for(int i=0;i<n;i++)fields[i]=r.getBytes(i+2);
                        byte[] v=n==1?fields[0]:pack(fields);
                        if(v==null||key==null)throw new IOException("Null key or value "+name);
                        if(load){
                            map.append(key,v);
                            pending+=v.length+key.length()*2L+96;
                            if(pending>=16*1024*1024){store.commit();pending=0;}
                            written+=v.length;
                        }else{
                            if(!cursor.hasNext()||!key.equals(cursor.next())||!Arrays.equals(v,cursor.getValue()))
                                throw new IOException("Mismatch "+file+" "+name+" "+count);
                            checked+=v.length;
                        }
                        count++;
                    }
                }
                if(count!=map.sizeAsLong())throw new IOException("Count mismatch "+name);
                if(load){rows+=count;System.out.println(name+" "+count);}
            }
            if(load){store.commit();store.sync();}
        }
        long elapsed=System.nanoTime()-start;
        if(load)writeNanos+=elapsed;else verifyNanos+=elapsed;
        System.out.printf("%s %s %.3fs %d bytes%n",load?"Loaded":"Verified",file,elapsed/1e9,Files.size(file));
    }
    public static void main(String[] args)throws Exception{
        Class.forName("org.sqlite.JDBC");
        Path root=Paths.get(args[0]).toRealPath(),out=Paths.get(args[1]).toAbsolutePath().normalize();
        if(out.startsWith(root)||Files.exists(out))throw new IOException("Choose a new output directory outside the source");
        Path stage=Files.createTempDirectory(out.getParent(),"mv-import-");
        List<Path> files=new ArrayList<>();
        try(java.util.stream.Stream<Path> paths=Files.walk(root)){
            paths.filter(p->Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)&&p.toString().endsWith(".sqlite")).sorted().forEach(files::add);
        }
        if(!files.contains(root.resolve("overworld.sqlite")))throw new IOException("Missing overworld");
        for(Path src:files){
            Path dst=stage.resolve(root.relativize(src).toString().replaceFirst("[.]sqlite$",".mv"));
            Files.createDirectories(dst.getParent());
            if(!dst.endsWith("timeline.mv")&&!dst.toString().endsWith("-cache.mv"))
                Files.createDirectories(Paths.get(dst.toString().replaceFirst("[.]mv$","")));
            try(Connection db=DriverManager.getConnection("jdbc:sqlite:"+src.toUri().toASCIIString()+"?mode=ro")){
                db.setAutoCommit(false);
                transfer(db,dst,true);
                transfer(db,dst,false);
            }
        }
        if(written!=checked)throw new IOException("Verification failed");
        Files.move(stage,out,StandardCopyOption.ATOMIC_MOVE);
        System.out.printf("Verified %d stores %d rows %d payload bytes load %.3fs verify %.3fs%n",files.size(),rows,written,writeNanos/1e9,verifyNanos/1e9);
    }
}
