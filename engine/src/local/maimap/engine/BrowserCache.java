package local.maimap.engine;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static local.maimap.engine.IO.*;

/** Disposable browser payloads only. No transaction or connection is shared
 * with the map writer. A miss always permits rendering from published data. */
final class BrowserCache implements AutoCloseable {
    final Path site,file;
    final long models,geometry;
    private final boolean writable;
    private final LinkedHashMap<String,Integer> meshes=new LinkedHashMap<>(128,.75f,true),pages=new LinkedHashMap<>();
    private final BlockingQueue<Item> queue=new ArrayBlockingQueue<>(64);
    private final Set<String> pending=new HashSet<>();
    private int queuedBytes;
    private volatile boolean stopped,failed;
    private Thread writer;
    private long meshBytes,pageBytes,indexUntil;
    private final Object indexLock=new Object();
    private long sequence;
    private String mvGeneration;
    private byte[] index;
    private static final int BATCH=32,MAX_BYTES=8<<20;

    BrowserCache(Path site,Properties p){
        this.site=site;
        file=MvFiles.cache(site);
        models=budget(p,"modelCacheMiB");
        geometry=budget(p,"geometryCacheMiB");
        writable=(models>0||geometry>0)&&Boolean.parseBoolean(p.getProperty("webEnabled","true"))
            &&!Boolean.parseBoolean(p.getProperty("readOnly","false"));
    }
    private static long budget(Properties p,String key){
        return 1048576L*Math.max(0,Math.min(4096,Integer.parseInt(p.getProperty(key,key.equals("modelCacheMiB")?"32":"0").trim())));
    }
    byte[] get(String name,int part,int max){
        if(stopped||max<=0)return null;
        if(MvFiles.exists(MvFiles.cache(site)))try(MvFiles.View v=MvFiles.at(MvFiles.cache(site)).read()){
            byte[] row=v.get("payload",name+"/"+part);
            if(row==null)return null;
            byte[] data=MvFormat.unpack(row,2)[0];
            return data.length>max?null:data;
        }catch(IOException miss){return null;}
        return null;
    }
    // Read-only mirrors also see new entries. Avoid polling or writing an index file.
    byte[] geometryIndex(){
        synchronized(indexLock){
            if(stopped)return null;
            if(index!=null&&System.nanoTime()<indexUntil)return index;
            if(MvFiles.exists(MvFiles.cache(site)))try(MvFiles.View v=MvFiles.at(MvFiles.cache(site)).read()){
                indexUntil=System.nanoTime()+1500000000L;
                if(index!=null&&v.version.equals(mvGeneration))return index;
                byte[] stored=v.get("map_info","geometryIndex");
                if(stored!=null){mvGeneration=v.version;return index=stored;}
                List<String> names=new ArrayList<>();
                v.scan("payload","",(key,value)->{if(key.endsWith("/-1")&&names.size()<4096)names.add(key.substring(0,key.length()-3));});
                index=gzip(bytes(JSON.toJson(names)));mvGeneration=v.version;return index;
            }catch(IOException e){return null;}
            return null;
        }
    }
    boolean available(){return writable&&!failed&&!stopped;}
    synchronized boolean contains(String name,boolean mesh){
        return pending.contains(name)||(mesh?meshes:pages).get(name)!=null;
    }
    // Start only after acquiring the map host lock.
    synchronized void start(){
        if(!writable||writer!=null||stopped)return;
        writer=new Thread(this::run,"MaiMap browser cache");
        writer.setDaemon(true);writer.setPriority(Thread.MIN_PRIORITY);writer.start();
    }
    private static final class Item {
        final String name;
        final byte[] bytes;
        final boolean mesh;
        Item(String name,byte[] bytes,boolean mesh){this.name=name;this.bytes=bytes;this.mesh=mesh;}
    }
    synchronized boolean put(String name,byte[] data,boolean mesh){
        if(!available()||data.length==0||data.length>(mesh?geometry:models)||
           queuedBytes+data.length>MAX_BYTES||contains(name,mesh))return false;
        if(!queue.offer(new Item(name,data,mesh)))return false;
        pending.add(name);queuedBytes+=data.length;return true;
    }
    private void run(){
        try{
            try(MvDatabase db=new MvDatabase(file)){
                Map<String,Integer> sizes=new HashMap<>();
                Set<String> meshes=new HashSet<>();
                TreeMap<Long,String> order=new TreeMap<>();
                db.scan("payload","",(key,v)->{
                    byte[][] fields=MvFormat.unpack(v,2);
                    long id=Long.parseLong(text(fields[1]));
                    sequence=Math.max(sequence,id);
                    String name=key.substring(0,key.lastIndexOf('/'));
                    if(key.endsWith("/-1"))meshes.add(name);
                    if(!sizes.containsKey(name))order.put(id,name);
                    sizes.merge(name,fields[0].length,Integer::sum);
                });
                for(String name:order.values())remember(name,sizes.get(name),meshes.contains(name));
                write(db,Collections.emptyList());
                List<Item> batch=new ArrayList<>();
                while(!stopped||!queue.isEmpty()){
                    Item first=queue.poll(200,TimeUnit.MILLISECONDS);
                    if(first==null)continue;
                    batch.add(first);queue.drainTo(batch,BATCH-1);
                    write(db,batch);
                    synchronized(this){
                        for(Item i:batch){pending.remove(i.name);queuedBytes-=i.bytes.length;}
                    }
                    batch.clear();
                }
            }
        }catch(Exception error){
            System.err.println("[MaiMap] Browser cache writes disabled, using original map data: "+error);
            synchronized(this){failed=true;pending.clear();queue.clear();meshes.clear();pages.clear();}
        }
    }
    private synchronized void remember(String name,int size,boolean mesh){
        if(mesh){meshes.put(name,size);meshBytes+=size;}
        else{pages.put(name,size);pageBytes+=size;}
    }
    private synchronized String evict(){
        if(geometry>0&&(meshBytes>geometry||meshes.size()>4096)){
            String name=meshes.keySet().iterator().next();meshBytes-=meshes.remove(name);return name;
        }
        if(models>0&&pageBytes>models){
            String name=pages.keySet().iterator().next();pageBytes-=pages.remove(name);return name;
        }
        return null;
    }
    private void insert(MvDatabase db,String name,int part,byte[] data)throws IOException{
        db.put("payload",name+"/"+part,MvFormat.pack(data,bytes(Long.toString(++sequence))));
    }
    private void write(MvDatabase db,List<Item> batch)throws IOException{
            boolean changed=batch.isEmpty();
        for(Item i:batch){
            synchronized(this){if((i.mesh?meshes:pages).containsKey(i.name))continue;}
            if(i.name.startsWith("parts1-")){
                // Keep a 16-model read independent of the rest of the page.
                ByteBuffer b=ByteBuffer.wrap(i.bytes).order(ByteOrder.LITTLE_ENDIAN);
                for(int group=0;group<32;group++){
                    int a=b.getInt(group*4),end=b.getInt(group*4+4);
                    if(end==0)break;
                    insert(db,i.name,group,Arrays.copyOfRange(i.bytes,a,end));
                }
                remember(i.name,i.bytes.length-MeshPage.HEADER,false);
            }else{
                insert(db,i.name,i.mesh?-1:0,i.bytes);
                remember(i.name,i.bytes.length,i.mesh);
                changed|=i.mesh;
            }
        }
        for(String key;(key=evict())!=null;){
            db.scan("payload",key+"/",(k,v)->db.put("payload",k,null));
            changed=true;
        }
        if(changed){
            List<String> names;
            synchronized(this){names=new ArrayList<>(meshes.keySet());}
            byte[] body=gzip(bytes(JSON.toJson(names)));
            if(!Arrays.equals(body,db.get("map_info","geometryIndex")))db.put("map_info","geometryIndex",body);
        }
        db.commit();
    }
    public void close(){
        Thread t;
        synchronized(this){stopped=true;t=writer;}
        if(t!=null)try{t.join(3000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
}
