package local.maimap.engine;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import static local.maimap.engine.IO.*;

/** Disposable browser payloads only. No transaction or connection is shared
 * with the map writer. A miss always permits rendering from published data. */
final class BrowserCache implements AutoCloseable {
    final Path site,file;
    final long models,geometry;
    private final boolean writable;
    private final ArrayBlockingQueue<Reader> readers=new ArrayBlockingQueue<>(6);
    private final LinkedHashMap<String,Integer> meshes=new LinkedHashMap<>(128,.75f,true),pages=new LinkedHashMap<>();
    private final BlockingQueue<Item> queue=new ArrayBlockingQueue<>(64);
    private final Set<String> pending=new HashSet<>();
    private int queuedBytes;
    private volatile boolean stopped,failed;
    private Thread writer;
    private long meshBytes,pageBytes,indexUntil;
    private final Object indexLock=new Object();
    private Connection indexReader;
    private long version=-1;
    private byte[] index;
    private static final int BATCH=32,MAX_BYTES=8<<20;

    BrowserCache(Path site,Properties p){
        this.site=site;
        file=site.resolveSibling(site.getFileName()+"-cache.sqlite");
        models=budget(p,"modelCacheMiB");
        geometry=budget(p,"geometryCacheMiB");
        writable=(models>0||geometry>0)&&Boolean.parseBoolean(p.getProperty("webEnabled","true"))
            &&!Boolean.parseBoolean(p.getProperty("readOnly","false"));
    }
    private static long budget(Properties p,String key){
        return 1048576L*Math.max(0,Math.min(4096,Integer.parseInt(p.getProperty(key,key.equals("modelCacheMiB")?"32":"0").trim())));
    }
    private static class Reader implements AutoCloseable {
        final Connection db;
        final PreparedStatement get;
        Reader(Path file)throws SQLException{
            db=Published.open(file);
            try(Statement s=db.createStatement()){
                s.execute("PRAGMA busy_timeout=100");
                s.execute("PRAGMA cache_size=-1024");
                get=db.prepareStatement("SELECT body FROM payload WHERE name=? AND part=? AND length(body)<=?");
            }catch(SQLException e){close();throw e;}
        }
        public void close(){try{db.close();}catch(SQLException ignored){}}
    }
    byte[] get(String name,int part,int max){
        if(stopped||max<=0)return null;
        Reader r=readers.poll();
        try{
            if(r==null){
                if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return null;
                r=new Reader(file);
            }
            r.get.setString(1,name);r.get.setInt(2,part);r.get.setInt(3,max);
            try(ResultSet rs=r.get.executeQuery()){return rs.next()?rs.getBytes(1):null;}
        }catch(SQLException miss){
            if(r!=null)r.close();
            r=null;return null;
        }finally{
            if(r!=null){
                if(!readers.offer(r))r.close();
                else if(stopped&&readers.remove(r))r.close();
            }
        }
    }
    // Read-only mirrors also see new entries. Avoid polling or writing an index file.
    byte[] geometryIndex(){
        synchronized(indexLock){
            if(stopped)return null;
            if(index!=null&&System.nanoTime()<indexUntil)return index;
            if(indexReader==null&&!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return null;
            try{
                if(indexReader==null)indexReader=Published.open(file);
                try(Statement s=indexReader.createStatement()){
                    s.execute("PRAGMA busy_timeout=100");
                    long current;
                    try(ResultSet rs=s.executeQuery("PRAGMA data_version")){rs.next();current=rs.getLong(1);}
                    if(current!=version){
                        List<String> names=new ArrayList<>();
                        try(ResultSet rs=s.executeQuery("SELECT name FROM payload WHERE part=-1 ORDER BY rowid LIMIT 4096")){
                            while(rs.next())names.add(rs.getString(1));
                        }
                        index=gzip(bytes(JSON.toJson(names)));version=current;
                    }
                    indexUntil=System.nanoTime()+1500000000L;
                    return index;
                }
            }catch(IOException|SQLException miss){closeIndex();return null;}
        }
    }
    private void closeIndex(){
        if(indexReader!=null)try{indexReader.close();}catch(SQLException ignored){}
        indexReader=null;version=-1;index=null;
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
            for(Path p:new Path[]{file,file.resolveSibling(file.getFileName()+"-wal"),file.resolveSibling(file.getFileName()+"-shm")})
                if(Files.isSymbolicLink(p))throw new IOException("Unsafe cache path");
            Class.forName("org.sqlite.JDBC");
            try(Connection db=DriverManager.getConnection("jdbc:sqlite:"+file.toAbsolutePath().toUri());Statement s=db.createStatement()){
                s.execute("PRAGMA journal_mode=WAL");
                s.execute("PRAGMA synchronous=NORMAL");
                s.execute("PRAGMA journal_size_limit=8388608");
                s.execute("CREATE TABLE IF NOT EXISTS payload(name TEXT NOT NULL,part INTEGER NOT NULL,body BLOB NOT NULL,UNIQUE(name,part))");
                try(ResultSet rs=s.executeQuery("SELECT name,part,sum(length(body)) FROM payload GROUP BY name ORDER BY min(rowid)")){
                    while(rs.next())remember(rs.getString(1),rs.getInt(3),rs.getInt(2)==-1);
                }
                db.setAutoCommit(false);
                write(db,Collections.emptyList());
                if(geometry>0)migrate(db,true);
                if(models>0)migrate(db,false);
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
    private void write(Connection db,List<Item> batch)throws SQLException{
        try(PreparedStatement insert=db.prepareStatement("INSERT INTO payload VALUES(?,?,?)");
            PreparedStatement remove=db.prepareStatement("DELETE FROM payload WHERE name=?")){
            for(Item i:batch){
                synchronized(this){if((i.mesh?meshes:pages).containsKey(i.name))continue;}
                insert.setString(1,i.name);
                if(i.name.startsWith("parts1-")){
                    // Keep a 16-model read independent of the rest of the page.
                    ByteBuffer b=ByteBuffer.wrap(i.bytes).order(ByteOrder.LITTLE_ENDIAN);
                    for(int group=0;group<32;group++){
                        int a=b.getInt(group*4),end=b.getInt(group*4+4);
                        if(end==0)break;
                        insert.setInt(2,group);insert.setBytes(3,Arrays.copyOfRange(i.bytes,a,end));insert.executeUpdate();
                    }
                    remember(i.name,i.bytes.length-MeshPage.HEADER,false);
                }else{
                    insert.setInt(2,i.mesh?-1:0);insert.setBytes(3,i.bytes);insert.executeUpdate();
                    remember(i.name,i.bytes.length,i.mesh);
                }
            }
            for(String key;(key=evict())!=null;){remove.setString(1,key);remove.executeUpdate();}
            db.commit();
        }
    }
    private static boolean validParts(byte[] data){
        if(data.length<=MeshPage.HEADER)return false;
        ByteBuffer b=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int prev=b.getInt();
        if(prev!=MeshPage.HEADER)return false;
        while(b.position()<MeshPage.HEADER){
            int end=b.getInt();
            if(end==0)break;
            if(end<=prev||end>data.length)return false;
            prev=end;
        }
        return prev==data.length;
    }
    // A failed or interrupted migration leaves uncommitted input on disk.
    private void migrate(Connection db,boolean mesh)throws SQLException{
        Path dir=site.resolve(mesh?"browser-geometry-v1":"browser-models-v1");
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))return;
        try{
            List<Path> paths=new ArrayList<>();
            try(DirectoryStream<Path> stream=Files.newDirectoryStream(dir,"*.gz")){
                for(Path p:stream)if(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)&&p.getFileName().toString().matches(
                    mesh?"[0-9a-f]{64}[.]gz":"(parts1|models|sprites)-[0-9a-f]{64}[.]bin[.]gz"))paths.add(p);
            }
            paths.sort(Comparator.comparingLong(p->p.toFile().lastModified()));
            List<Item> batch=new ArrayList<>();
            List<Path> done=new ArrayList<>();
            for(int j=0;j<paths.size()&&!stopped;){
                int size=0;
                while(j<paths.size()&&batch.size()<BATCH&&size<MAX_BYTES/2){
                    Path path=paths.get(j++);
                    String name=path.getFileName().toString();
                    long n=Files.size(path);
                    if(n==0||n>Math.min(mesh?geometry:models,mesh?MAX_BYTES:MAX_BYTES/2))continue;
                    byte[] data=Files.readAllBytes(path);
                    if(name.startsWith("parts1-")&&!validParts(data))continue;
                    batch.add(new Item(mesh?name.substring(0,64):name,data,mesh));done.add(path);size+=data.length;
                }
                write(db,batch);
                for(Path p:done)Files.deleteIfExists(p);
                batch.clear();done.clear();
            }
            if(stopped)return;
            if(mesh&&Files.isRegularFile(dir.resolve("index.gz"),LinkOption.NOFOLLOW_LINKS))Files.deleteIfExists(dir.resolve("index.gz"));
            try{Files.delete(dir);}catch(DirectoryNotEmptyException keepOtherFiles){}
        }catch(IOException e){System.err.println("[MaiMap] Some old cache files left in "+dir+": "+e);}
    }
    public void close(){
        Thread t;
        synchronized(this){stopped=true;t=writer;}
        if(t!=null)try{t.join(3000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
        synchronized(indexLock){closeIndex();}
        for(Reader r;(r=readers.poll())!=null;)r.close();
    }
}
