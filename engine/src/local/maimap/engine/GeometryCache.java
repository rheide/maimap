package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import com.google.gson.JsonArray;
import static local.maimap.engine.IO.*;

/** Demand is a list of ordinals into our own current manifest. No remote
 * hashes, paths, asset data, programs, world reads or chunk generation. */
final class GeometryCache implements AutoCloseable {
    private static final int MAX=4096, QUEUE=2048;
    private final Path site,dir;
    private final long limit;
    private final LiveIndex index;
    private final LinkedHashMap<String,Long> sizes=new LinkedHashMap<>(128,.75f,true);
    private final LinkedHashMap<String,Task> recent=new LinkedHashMap<>(256,.75f,true);
    private final Map<byte[],JsonArray> decoded=new LinkedHashMap<byte[],JsonArray>(16,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<byte[],JsonArray> e){return size()>8;}
    };
    private volatile boolean stopped;
    private volatile Process process;
    private DataInputStream in;
    private DataOutputStream out;
    private volatile long deadline;
    private long used,lastSave,refresh,lastVisit,lastRefresh,retry;
    private int failures;
    private int credits;
    private long refill;
    private boolean dirty;
    private String catalog,catalogHash;
    private final ScheduledExecutorService runner;
    private final ScheduledExecutorService watchdog;
    private static ScheduledExecutorService thread(String name){
        return Executors.newSingleThreadScheduledExecutor(r->{
            Thread t=new Thread(r,name);t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;
        });
    }
    static final class Task {
        final int x,z,step;
        final boolean auto;
        int score=1;
        long visit;
        boolean pending=true;
        Task(int x,int z,int step,boolean auto){this.x=x;this.z=z;this.step=step;this.auto=auto;}
    }
    GeometryCache(Path site,Properties p,LiveIndex index){
        this.site=site;dir=site.resolve("browser-geometry-v1");this.index=index;
        limit=1048576L*Math.max(0,Math.min(4096,Integer.parseInt(p.getProperty("geometryCacheMiB","128").trim())));
        boolean enabled=limit>0&&!Boolean.parseBoolean(p.getProperty("readOnly","false"))&&Boolean.parseBoolean(p.getProperty("webEnabled","true"));
        runner=enabled?thread("MaiMap geometry"):null;
        watchdog=enabled?thread("MaiMap geometry timeout"):null;
        index.trackGeometry=enabled;
    }
    boolean enabled(){return runner!=null;}
    void start(){
        if(!enabled())return;
        runner.execute(()->{
            try{
                if(Files.isSymbolicLink(dir))throw new IOException("Invalid geometry directory");
                Files.createDirectories(dir);
                List<Path> files=new ArrayList<>();
                try(DirectoryStream<Path> ds=Files.newDirectoryStream(dir,"*.gz")){
                    for(Path f:ds)if(f.getFileName().toString().matches("[a-f0-9]{64}\\.gz")&&Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS))files.add(f);
                }
                files.sort(Comparator.comparingLong(f->f.toFile().lastModified()));
                for(Path f:files){
                    long n=Files.size(f);
                    used+=n;sizes.put(f.getFileName().toString().substring(0,64),n);
                }
                trim();dirty=true;save();
                runner.scheduleWithFixedDelay(this::pump,100,40,TimeUnit.MILLISECONDS);
            }catch(Exception e){System.err.println("[MaiMap] Shared geometry disabled: "+e);}
        });
        watchdog.scheduleWithFixedDelay(()->{
            Process p=process;
            if(p!=null&&p.isAlive()&&System.nanoTime()-deadline>0)p.destroyForcibly();
        },5,5,TimeUnit.SECONDS);
    }
    synchronized void demand(String query){
        GeometryScene scene=index.geometry;
        if(!enabled()||scene==null||query==null||query.length()>7600||!query.matches("[124][am]\\.[0-9.]+"))return;
        long now=System.nanoTime();
        if(now-refill>1000000000L||refill==0){refill=now;credits=4096;}
        int step=query.charAt(0)-'0';
        boolean auto=query.charAt(1)=='a';
        if(step==1&&auto)return;
        Set<Integer> seen=new HashSet<>();
        for(String id:query.substring(3).split("\\.")){
            if(credits<=0||seen.size()>=1024)break;
            if(id.length()>8||id.isEmpty())continue;
            int i=Integer.parseInt(id);
            if(i>=scene.count||!seen.add(i))continue;
            credits--;
            int x=scene.left(i),z=scene.top(i);
            String name=x+","+z+","+step+auto;
            Task task=recent.get(name);
            if(task==null){
                task=new Task(x,z,step,auto);
                recent.put(name,task);
                if(recent.size()>QUEUE)recent.remove(recent.keySet().iterator().next());
            }else{task.score=Math.min(16,task.score+1);task.pending=true;}
            task.visit=now;lastVisit=now;
        }
    }
    synchronized void changed(){
        if(enabled()&&!recent.isEmpty()&&System.nanoTime()-lastVisit<600000000000L&&refresh==0)
            refresh=Math.max(System.nanoTime()+3000000000L,lastRefresh+30000000000L);
    }
    private synchronized boolean refreshDue(){
        if(refresh==0||System.nanoTime()<refresh)return false;
        lastRefresh=System.nanoTime();refresh=0;return true;
    }
    private synchronized Task next(){
        Task best=null;
        for(Task t:recent.values())if(t.pending&&(best==null||t.score>best.score||(t.score==best.score&&t.visit>best.visit)))best=t;
        if(best!=null){best.pending=false;best.score=1;}
        return best;
    }
    private void trim()throws IOException{
        while(used>limit||sizes.size()>MAX){
            String key=sizes.keySet().iterator().next();
            Files.deleteIfExists(dir.resolve(key+".gz"));used-=sizes.remove(key);dirty=true;
        }
    }
    private void save()throws IOException{
        if(!dirty)return;
        atomic(dir.resolve("index.gz"),gzip(bytes(JSON.toJson(sizes.keySet()))));
        dirty=false;lastSave=System.nanoTime();
    }
    private void pump(){
        if(stopped||System.nanoTime()<retry)return;
        try{
            if(refreshDue()){
                index.page();
                synchronized(this){for(Task t:recent.values())t.pending=true;}
            }
            if(dirty&&System.nanoTime()-lastSave>1500000000L)save();
            GeometryScene scene=index.geometry;
            if(scene==null)return;
            // Hits are cheap. Yield after at most one generated tile per pass.
            for(int i=0;i<64;i++){
                Task t=next();
                if(t==null){save();return;}
                int id=scene.find(t.x,t.z);
                if(id<0)continue;
                if(!scene.catalog.equals(catalog)){
                    String version=text(call(0,bytes(scene.catalog)));
                    if(!version.matches("[a-f0-9]{64}"))throw new IOException("No catalog digest");
                    catalogHash=version;catalog=scene.catalog;
                }
                List<Integer> ids=scene.inputs(id,t.step);
                String key=scene.key(catalogHash,ids,t.step,t.auto);
                Path file=dir.resolve(key+".gz");
                if(sizes.get(key)!=null&&Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))continue;
                byte[] job=scene.job(ids,t.step,t.auto,decoded);
                byte[] result=call(1,job);
                failures=0;
                if(stopped||result.length==0||result.length>limit||scene!=index.geometry)return;
                atomic(file,result);
                Long previous=sizes.put(key,(long)result.length);
                used+=result.length-(previous==null?0:previous);dirty=true;
                trim();return;
            }
        }catch(Exception error){
            if(!stopped){
                int delay=Math.min(60,1<<Math.min(6,++failures));
                retry=System.nanoTime()+TimeUnit.SECONDS.toNanos(delay);
                System.err.println("[MaiMap] Shared geometry unavailable ("+error.getClass().getSimpleName()+"), retry in "+delay+"s");
            }
            terminate();
        }
    }
    private byte[] call(int type,byte[] payload)throws Exception{
        if(payload.length>16777216)throw new IOException("Geometry input too large");
        if(process==null||!process.isAlive()){
            if(stopped)throw new InterruptedIOException();
            String java=Paths.get(System.getProperty("java.home"),"bin",File.separatorChar=='\\'?"java.exe":"java").toString();
            ProcessBuilder pb=new ProcessBuilder(java,"-Xmx320m","-XX:+IgnoreUnrecognizedVMOptions","-XX:+ExitOnOutOfMemoryError",
                "-XX:ActiveProcessorCount=1","-XX:+UseSerialGC","-Djava.awt.headless=true","-cp",System.getProperty("java.class.path"),
                "local.maimap.engine.GeometryWorker",site.toString());
            pb.redirectError(ProcessBuilder.Redirect.INHERIT);
            deadline=System.nanoTime()+60000000000L;
            Process p=pb.start();process=p;
            if(stopped){p.destroyForcibly();throw new InterruptedIOException();}
            in=new DataInputStream(new BufferedInputStream(p.getInputStream()));
            out=new DataOutputStream(new BufferedOutputStream(p.getOutputStream()));
            if(type!=0)call(0,bytes(catalog));
        }
        deadline=System.nanoTime()+60000000000L;
        out.write(type);out.writeInt(payload.length);out.write(payload);out.flush();
        int n=in.readInt();
        if(n<0||n>8388608)throw new IOException("Invalid geometry response");
        byte[] result=new byte[n];in.readFully(result);return result;
    }
    private void terminate(){
        Process p=process;if(p!=null)p.destroyForcibly();process=null;
    }
    public void close(){
        if(!enabled())return;
        stopped=true;watchdog.shutdownNow();runner.shutdownNow();terminate();
        try{
            if(runner.awaitTermination(2,TimeUnit.SECONDS))save();
        }catch(InterruptedException e){Thread.currentThread().interrupt();}
        catch(IOException e){System.err.println("[MaiMap] Geometry index will be rebuilt on startup");}
    }
}
