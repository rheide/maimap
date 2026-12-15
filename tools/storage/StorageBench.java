import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.h2.mvstore.*;
import org.h2.mvstore.type.*;

/** Developer-only benchmark. The input is opened read-only. All writes go to new stores. */
public final class StorageBench {
    record Asset(String name, byte[] hash, byte[] data) {}
    static final List<Asset> assets=new ArrayList<>();
    static final int UPDATES=128, BATCH=8;
    static int base;
    static String sqlite(Path file, boolean reader) {
        return "jdbc:sqlite:"+file.toAbsolutePath().toUri()+(reader?"?mode=ro":"");
    }
    static void sample(Path file)throws Exception {
        long total=0;
        try(Connection c=DriverManager.getConnection(sqlite(file,true));
            Statement s=c.createStatement();
            ResultSet r=s.executeQuery("SELECT name,hash,body FROM published JOIN blobs USING(hash) "+
                "WHERE hash<x'04' AND name NOT LIKE 'catalog%' ORDER BY name")){
            while(r.next()){
                Asset a=new Asset(r.getString(1),r.getBytes(2),r.getBytes(3));
                total+=a.data.length;
                if(total>160L*1024*1024)throw new IOException("Sample exceeds 160 MiB");
                assets.add(a);
            }
        }
        base=assets.size()-UPDATES*BATCH;
        if(base<1000)throw new IOException("Sample too small");
        Collections.shuffle(assets,new Random(777));
        System.out.println("assets="+assets.size()+" bytes="+total+" initial="+base);
    }
    interface Store extends AutoCloseable {
        void write(int from,int to)throws Exception;
        Reader reader(int count)throws Exception;
    }
    interface Reader extends AutoCloseable {
        byte[] read(String key)throws Exception;
    }
    static final class SQL implements Store {
        final Path file;
        final Connection db;
        final PreparedStatement blob,publish;
        SQL(Path file)throws Exception{
            this.file=file;
            db=DriverManager.getConnection(sqlite(file,false));
            try(Statement s=db.createStatement()){
                s.execute("pragma journal_mode=WAL");
                s.execute("pragma synchronous=FULL");
                s.execute("pragma cache_size=-32768");
                s.execute("CREATE TABLE IF NOT EXISTS blobs(hash BLOB PRIMARY KEY, body BLOB NOT NULL) WITHOUT ROWID");
                s.execute("CREATE TABLE IF NOT EXISTS published(name TEXT PRIMARY KEY,hash BLOB NOT NULL REFERENCES blobs) WITHOUT ROWID");
            }
            db.setAutoCommit(false);
            blob=db.prepareStatement("INSERT OR IGNORE INTO blobs VALUES(?,?)");
            publish=db.prepareStatement("INSERT INTO published VALUES(?,?)");
        }
        public void write(int from,int to)throws Exception{
            for(int i=from;i<to;i++){
                Asset a=assets.get(i);
                blob.setBytes(1,a.hash);blob.setBytes(2,a.data);blob.executeUpdate();
                publish.setString(1,a.name);publish.setBytes(2,a.hash);publish.executeUpdate();
            }
            db.commit();
        }
        public Reader reader(int count)throws Exception{
            Connection c=DriverManager.getConnection(sqlite(file,true));
            try(Statement s=c.createStatement()){s.execute("pragma cache_size=-"+(32768/count));}
            PreparedStatement p=c.prepareStatement("SELECT body FROM published JOIN blobs USING(hash) WHERE name=?");
            return new Reader(){
                public byte[] read(String key)throws Exception{
                    p.setString(1,key);
                    try(ResultSet r=p.executeQuery()){return r.next()?r.getBytes(1):null;}
                }
                public void close()throws Exception{p.close();c.close();}
            };
        }
        public void close()throws Exception{blob.close();publish.close();db.close();}
    }
    static final class MV implements Store {
        final MVStore db;
        final MVMap<String,byte[]> published;
        final MVMap<byte[],byte[]> blobs;
        MV(Path file,String kind){
            MVStore.Builder b=new MVStore.Builder().fileName(file.toString()).autoCommitDisabled().cacheSize(32);
            if(kind.equals("mv-lzf"))b.compress();
            if(kind.equals("mv-small"))b.keysPerPage(8);
            db=b.open();
            published=db.openMap("published",new MVMap.Builder<String,byte[]>().keyType(StringDataType.INSTANCE)
                .valueType(ByteArrayDataType.INSTANCE));
            blobs=db.openMap("blobs",new MVMap.Builder<byte[],byte[]>().valueType(ByteArrayDataType.INSTANCE));
        }
        public void write(int from,int to){
            for(int i=from;i<to;i++){
                Asset a=assets.get(i);
                blobs.putIfAbsent(a.hash,a.data);published.put(a.name,a.hash);
            }
            db.commit();db.sync();
        }
        public Reader reader(int count){
            return new Reader(){
                public byte[] read(String key){
                    byte[] hash=published.get(key);
                    return hash==null?null:blobs.get(hash);
                }
                public void close(){}
            };
        }
        public void close(){db.close();}
    }
    static Store open(Path file,String kind)throws Exception{
        return kind.equals("sqlite")?new SQL(file):new MV(file,kind);
    }
    static void verify(Reader reader,Asset a)throws Exception{
        if(!Arrays.equals(reader.read(a.name),a.data))throw new AssertionError(a.name);
    }
    static double millis(long t){return (System.nanoTime()-t)/1e6;}
    static double reads(Store db,int threads)throws Exception{
        ExecutorService pool=Executors.newFixedThreadPool(threads);
        List<Future<?>> tasks=new ArrayList<>();
        CountDownLatch go=new CountDownLatch(1);
        Reader[] readers=new Reader[threads];
        try{
            for(int i=0;i<threads;i++){
                int start=i;
                Reader reader=readers[i]=db.reader(threads);
                tasks.add(pool.submit(()->{
                    go.await();
                    for(int j=start;j<base;j+=threads)verify(reader,assets.get(j));
                    return null;
                }));
            }
            long t=System.nanoTime();go.countDown();
            for(Future<?> f:tasks)f.get();
            return base*1000/millis(t);
        }finally{
            pool.shutdownNow();
            for(Reader reader:readers)if(reader!=null)reader.close();
        }
    }
    static void probe(Path file,String kind)throws Exception{
        if(kind.equals("sqlite")){
            try(Connection db=DriverManager.getConnection(sqlite(file,true));Statement s=db.createStatement();
                ResultSet r=s.executeQuery("select count(*) from published")){r.next();System.out.println(r.getInt(1));}
        }else{
            try(MVStore db=new MVStore.Builder().fileName(file.toString()).readOnly().open()){
                System.out.println(db.openMap("published").size());
            }catch(MVStoreException e){
                if(e.getErrorCode()!=DataUtils.ERROR_FILE_LOCKED)throw e;
                System.out.println("locked");
            }
        }
    }
    static String separateProcess(Path file,String kind)throws Exception{
        Process child=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
            "-Xmx96m","-cp",System.getProperty("java.class.path"),"StorageBench","probe",file.toString(),kind)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String result=new String(child.getInputStream().readAllBytes()).trim();
        if(child.waitFor()!=0)throw new IOException("Reader probe failed");
        return result;
    }
    static void run(Path file,String kind,int round)throws Exception{
        if(Files.exists(file))throw new IOException("Expected a new store");
        long t=System.nanoTime();
        try(Store db=open(file,kind)){
            for(int i=0;i<base;i+=1024)db.write(i,Math.min(i+1024,base));
        }
        double bulk=millis(t),initial=Files.size(file)/1048576.;
        double single,parallel;
        long pageReads=-1;
        double[] times=new double[UPDATES];
        String other;
        try(Store db=open(file,kind)){

            if(db instanceof MV m)pageReads=m.db.getFileStore().getReadCount();
            single=reads(db,1);
            if(db instanceof MV m)pageReads=m.db.getFileStore().getReadCount()-pageReads;
        }
        try(Store db=open(file,kind)){
            parallel=reads(db,4);
        }
        try(Store db=open(file,kind)){
            try(Reader r=db.reader(1)){
                for(int i=0;i<UPDATES;i++){
                    int start=base+i*BATCH;
                    t=System.nanoTime();db.write(start,start+BATCH);times[i]=millis(t);
                    verify(r,assets.get(start));
                }
            }
            other=separateProcess(file,kind);
        }
        double size=Files.size(file)/1048576.;
        try(Store db=open(file,kind);Reader reader=db.reader(1)){
            for(Asset a:assets)verify(reader,a);
        }
        t=System.nanoTime();
        if(kind.equals("sqlite")){
            try(Connection db=DriverManager.getConnection(sqlite(file,false));Statement s=db.createStatement()){
                s.execute("VACUUM");
            }
        }else{
            MVStoreTool.compact(file.toString(),kind.equals("mv-lzf"));
        }
        double compactMs=millis(t),compactSize=Files.size(file)/1048576.;
        try(Store db=open(file,kind);Reader reader=db.reader(1)){
            for(Asset a:assets)verify(reader,a);
        }
        Arrays.sort(times);
        System.out.printf(Locale.ROOT,"%d %s %.2f %.2f %.0f %.0f %.0f %.3f %.3f %s %.2f %.0f %d%n",
            round,kind,initial,size,bulk,single,parallel,times[64],times[121],other,compactSize,compactMs,pageReads);
        Files.delete(file);
    }
    public static void main(String[] args)throws Exception{
        Class.forName("org.sqlite.JDBC");
        if(args[0].equals("probe")){probe(Path.of(args[1]),args[2]);return;}
        sample(Path.of(args[0]));
        System.out.println("round engine initialMiB finalMiB loadMs oneOps fourOps commitP50ms commitP95ms otherJVM compactMiB compactMs mvPageReads");
        String[] engines={"sqlite","mv","mv-lzf","mv-small"};
        for(int i=0;i<engines.length;i++)for(int j=0;j<engines.length;j++){
            String name=engines[(i+j)%engines.length];
            run(Path.of(args[1],name+i+".db"),name,i+1);
        }
    }
}
