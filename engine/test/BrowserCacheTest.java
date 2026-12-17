package local.maimap.engine;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static local.maimap.engine.IO.*;

/** Exercise restart, migration, parallel reads and independent eviction
 * with a budget small enough to force turnover in every run. */
public final class BrowserCacheTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static String key(int i){return hex(hash(bytes("key"+i)));}
    static void expect(BrowserCache cache,String name,int part,byte[] expected)throws Exception{
        for(int i=0;i<300;i++){
            byte[] result=cache.get(name,part,1<<20);
            if(result!=null){check(Arrays.equals(expected,result));return;}
            Thread.sleep(10);
        }
        throw new AssertionError("Missing "+name);
    }
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory(Paths.get("."),"cache"),site=Files.createDirectory(dir.resolve("map"));
        Properties options=new Properties(),mirror=new Properties();
        options.setProperty("modelCacheMiB","1");options.setProperty("geometryCacheMiB","1");
        mirror.setProperty("readOnly","true");
        mirror.setProperty("geometryCacheMiB","1");
        String mesh=key(1),name="models-"+key(2)+".bin.gz",parts="parts1-"+key(3)+".bin.gz";
        byte[] model=new byte[600000],geometry=new byte[600000];
        new Random(1).nextBytes(model);new Random(2).nextBytes(geometry);
        try(BrowserCache cache=new BrowserCache(site,options)){
            cache.start();check(cache.put(mesh,geometry,true));expect(cache,mesh,-1,geometry);
            check(!cache.put(mesh,geometry,true));
        }
        // Simulate interruption after commit but before removing the source.
        Path old=Files.createDirectory(site.resolve("browser-geometry-v1"));
        Files.write(old.resolve(mesh+".gz"),geometry);
        Files.write(old.resolve("index.gz"),bytes("obsolete"));
        Path pages=Files.createDirectory(site.resolve("browser-models-v1"));
        Files.write(pages.resolve(name),model);
        Files.write(pages.resolve(parts),groups());
        Path unrelated=Files.write(pages.resolve("notes"),bytes("keep"));
        try(BrowserCache cache=new BrowserCache(site,options);BrowserCache reader=new BrowserCache(site,mirror)){
            reader.start();check(!reader.put(mesh,geometry,true));check(Files.exists(old));
            cache.start();expect(reader,name,0,model);expect(cache,parts,1,bytes("xyz"));expect(reader,mesh,-1,geometry);
            check(reader.get(parts,1,2)==null&&reader.get(parts,2,20)==null);
            ExecutorService pool=Executors.newFixedThreadPool(4);
            try{
                CountDownLatch start=new CountDownLatch(1);
                List<Future<?>> tasks=new ArrayList<>();
                for(int i=0;i<4;i++)tasks.add(pool.submit(()->{
                    start.await();
                    for(int j=0;j<20;j++)check(Arrays.equals(model,reader.get(name,0,model.length)));
                    return null;
                }));
                start.countDown();
                for(int j=4;j<=9;j++){
                    check(cache.put(key(j),geometry,true));expect(reader,key(j),-1,geometry);
                    check(reader.get(mesh,-1,geometry.length)==null);
                }
                for(Future<?> task:tasks)task.get();
            }finally{pool.shutdownNow();}
            check(cache.put("sprites-"+key(10)+".bin.gz",model,false));
        }
        check(!Files.exists(old)&&Files.exists(unrelated)&&!Files.exists(pages.resolve(parts))&&!Files.exists(pages.resolve(name)));
        try(BrowserCache reader=new BrowserCache(site,mirror)){
            expect(reader,key(9),-1,geometry);expect(reader,"sprites-"+key(10)+".bin.gz",0,model);
            check(reader.get(name,0,model.length)==null);
            check(text(unzip(reader.geometryIndex())).equals(JSON.toJson(Collections.singletonList(key(9)))));
        }
        System.out.println("Cache migration, restart, parallel reads and independent eviction passed");
    }
    static byte[] groups(){
        java.nio.ByteBuffer b=buffer(MeshPage.HEADER+5);
        b.putInt(MeshPage.HEADER).putInt(MeshPage.HEADER+2).putInt(MeshPage.HEADER+5);
        b.position(MeshPage.HEADER);
        return b.put(bytes("abxyz")).array();
    }
}
