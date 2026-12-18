package local.maimap.engine;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Run against two throwaway database clones only. 128 commits, 8 new objects per commit. */
public class WriteBench {
    // Keep the 1.1.5 comparison isolated from the runtime.
    static void insertSqlite(Connection db,byte[] body)throws SQLException{
        byte[] digest=hash(body);
        try(PreparedStatement blob=db.prepareStatement("INSERT OR IGNORE INTO blobs VALUES(?,?)");
            PreparedStatement name=db.prepareStatement("INSERT OR IGNORE INTO published VALUES(?,?)")){
            blob.setBytes(1,digest);blob.setBytes(2,body);blob.executeUpdate();
            name.setString(1,"lod-1-"+hex(digest)+".bin.gz");name.setBytes(2,digest);name.executeUpdate();
        }
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("Scratch directory required");
        Path root=Paths.get(args[0]).toRealPath();
        Path sql=root.resolve("throwaway.sqlite"),file=root.resolve("throwaway.mv");
        if(!Files.isRegularFile(sql)||!Files.isRegularFile(file))throw new IllegalArgumentException("Missing throwaway databases");
        Class.forName("org.sqlite.JDBC");
        byte[][] sample=new byte[1024][];
        long input=0;
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+sql);Statement s=c.createStatement()){
            try(ResultSet rows=s.executeQuery("SELECT body FROM blobs ORDER BY hash LIMIT 1024")){
                for(int i=0;i<sample.length;i++){
                    rows.next();byte[] body=rows.getBytes(1);
                    sample[i]=Arrays.copyOf(body,body.length+4);
                    java.nio.ByteBuffer.wrap(sample[i]).putInt(body.length,i);
                    input+=sample[i].length;
                }
            }
            System.out.println("Input "+input);
            s.executeQuery("PRAGMA journal_mode=WAL").close();
            s.execute("PRAGMA synchronous=FULL");
            c.setAutoCommit(false);
            MvFiles store=MvFiles.at(file);
            long[] sqlite=new long[128],mv=new long[128];
            try(MvFiles.View v=store.read()){if(!v.version.isEmpty())throw new IllegalStateException();}
            for(int i=0;i<128;i++){
                for(int pass=0;pass<2;pass++){
                    long start=System.nanoTime();
                    if((pass+i)%2==0){
                        for(int j=0;j<8;j++)insertSqlite(c,sample[i*8+j]);
                        c.commit();sqlite[i]=System.nanoTime()-start;
                    }else{
                        MvFiles.Batch batch=new MvFiles.Batch();
                        for(int j=0;j<8;j++){
                            byte[] val=sample[i*8+j],digest=hash(val);
                            batch.put("blobs",hex(digest),val);
                            batch.put("published",Storage.name(1,digest),digest);
                        }
                        String id;
                        try(MvFiles.View v=store.read()){id=v.version;}
                        store.commit(id,batch);mv[i]=System.nanoTime()-start;
                    }
                }
            }
            report("sqlite",sqlite);report("mv",mv);
            long drain=System.nanoTime();store.drain();System.out.printf("drain %.1f ms%n",(System.nanoTime()-drain)/1e6);
            store.close();
            try(MvFiles.View v=store.read()){
                for(byte[] val:sample){
                    byte[] digest=hash(val);
                    if(!Arrays.equals(digest,v.get("published",Storage.name(1,digest)))||!Arrays.equals(val,v.get("blobs",hex(digest))))throw new AssertionError();
                }
            }
            store.close();
        }
    }
    static void report(String tag,long[] x){
        Arrays.sort(x);
        System.out.printf("%s total %.1f p50 %.1f p95 %.1f p99 %.1f max %.1f ms%n",tag,Arrays.stream(x).sum()/1e6,x[63]/1e6,x[121]/1e6,x[126]/1e6,x[127]/1e6);
    }
}
