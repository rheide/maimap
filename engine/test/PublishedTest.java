package local.maimap.engine;

import java.nio.file.*;
import java.util.*;
import java.io.*;
import static local.maimap.engine.IO.*;

public final class PublishedTest {
    static void check(boolean result){if(!result)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        Path site=Files.createTempDirectory(Paths.get("."),"sql-assets");
        byte[] a=gzip(bytes("one")), b=gzip(bytes("two"));
        try(MvDatabase db=new MvDatabase(MvFiles.live(site))){
            String first=Published.put(db,"lod-1",a),second=Published.put(db,"lod-1",b);
            check(Arrays.equals(a,Published.read(db,site,first)));
            check(Published.find(site,first)==null);
            db.rollback();
            check(Published.find(site,first)==null);
            Published.put(db,"lod-1",a);Published.put(db,"lod-1",b);
            Published.put(db,"structure",a);
            for(int i=0;i<7;i++){
                byte[] payload=gzip(bytes("revision "+i));
                Published.revision(db,"live-"+hex(hash(payload))+".json.gz",payload);
            }
            db.commit();
            int[] counts={0,0,0};
            db.scan("blobs","",(k,v)->counts[0]++);
            db.scan("published","",(k,v)->counts[1]++);
            db.scan("revisions","",(k,v)->counts[2]++);
            check(Arrays.equals(counts,new int[]{2,3,4}));
            check(!Files.exists(site.resolve(first)));
            check(Arrays.equals(a,Published.find(site,first)));
            check(Published.find(site,"sprites-"+hex(hash(a))+".bin.gz")==null);
            check(Published.find(site,"../"+first)==null);
            LiveIndex.Batch batch=LiveIndex.plan(site,"batch/lod-1/"+hex(hash(a))+"-"+hex(hash(b)),null,null);
            ByteArrayOutputStream output=new ByteArrayOutputStream();
            batch.write(output);
            check(Arrays.equals(output.toByteArray(),buffer(8+a.length+b.length)
                .putInt(8+a.length).putInt(8+a.length+b.length).put(a).put(b).array()));
            check(Arrays.equals(b,Published.read(site.resolve(second))));
        }finally{Published.close(site);}
        System.out.println("MVStore publication, isolation, deduplication, batches and revision limit passed");
    }
}
