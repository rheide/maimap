package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static local.maimap.engine.IO.*;

/** A single low-priority writer owns the disposable cache. Read-only mirrors
 * may consume it. Every miss can be served immediately from the original. */
final class MeshCache implements AutoCloseable {
    final Path dir;
    final long limit;
    private final ExecutorService writer;
    private final Set<Path> pending=ConcurrentHashMap.newKeySet();
    private final LinkedHashMap<Path,Long> sizes=new LinkedHashMap<>();
    private long total;
    private boolean initialized;

    MeshCache(Path site,Properties config){
        dir=site.resolve("browser-models-v1");
        limit=Long.parseLong(config.getProperty("modelCacheMiB","128").trim())*1048576L;
        writer=limit<=0||Boolean.parseBoolean(config.getProperty("readOnly","false"))?null:
            Executors.newSingleThreadExecutor(job->{
                Thread t=new Thread(job,"MaiMap browser models");
                t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;
            });
    }
    Path lookup(Path original){
        if(limit<=0||Files.isSymbolicLink(dir))return original;
        Path cached=dir.resolve(original.getFileName());
        if(Files.isRegularFile(cached,LinkOption.NOFOLLOW_LINKS))return cached;
        if(writer!=null&&pending.size()<512&&pending.add(original)){
            try{writer.execute(()->{
                try{generate(original);}
                catch(IOException|RuntimeException ex){System.err.println("[MaiMap] Using original model page: "+ex);}
                finally{pending.remove(original);}
            });}catch(RejectedExecutionException ex){pending.remove(original);}
        }
        return original;
    }
    void generate(Path original)throws IOException{
        if(!Files.isRegularFile(original,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(dir))return;
        if(!initialized){
            Files.createDirectories(dir);
            try(DirectoryStream<Path> entries=Files.newDirectoryStream(dir)){
                for(Path p:entries)if(p.getFileName().toString().matches("models-[0-9a-f]{64}\\.bin\\.gz")&&Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)){
                    long size=Files.size(p);
                    if(sizes.put(p,size)==null)total+=size;
                }
            }
            initialized=true;
            trim(0);
        }
        Path cached=dir.resolve(original.getFileName());
        if(sizes.containsKey(cached)&&Files.isRegularFile(cached,LinkOption.NOFOLLOW_LINKS))return;
        if(Files.size(original)>4194304)return;
        byte[] source=Files.readAllBytes(original);
        if(!original.getFileName().toString().equals("models-"+hex(hash(source))+".bin.gz"))return;
        long expanded=Integer.toUnsignedLong(bufferSize(source));
        Runtime vm=Runtime.getRuntime();
        long free=vm.maxMemory()-vm.totalMemory()+vm.freeMemory();
        if(expanded>24L*1024*1024||free<expanded*18+Math.min(96L*1024*1024,vm.maxMemory()/4))return;
        byte[] page=MeshPage.encode(source);
        if(page.length>limit||page.length>4194304||Thread.currentThread().isInterrupted())return;
        Long prior=sizes.remove(cached);
        if(prior!=null)total-=prior;
        trim(page.length);
        atomic(cached,page);
        sizes.put(cached,(long)page.length);total+=page.length;
    }
    private static int bufferSize(byte[] bytes){
        return java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(bytes.length-4);
    }
    private void trim(long incoming)throws IOException{
        Iterator<Map.Entry<Path,Long>> it=sizes.entrySet().iterator();
        while(total+incoming>limit&&it.hasNext()){
            Map.Entry<Path,Long> e=it.next();
            Files.deleteIfExists(e.getKey());total-=e.getValue();it.remove();
        }
    }
    public void close(){if(writer!=null)writer.shutdownNow();}
}
