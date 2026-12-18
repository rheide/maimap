package local.maimap.engine;
import java.util.*;
import java.util.concurrent.*;
import java.nio.file.*;
import java.sql.*;
import java.security.MessageDigest;
import static local.maimap.engine.IO.*;

/** Run with both reader JARs separately, using the identical list from an offline SQLite copy. */
public class LookupBench {
    public static void main(String[] args)throws Exception{
        Path site=Paths.get(args[0]);
        List<String> names=new ArrayList<>();
        Class.forName("org.sqlite.JDBC");
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+Paths.get(args[1]).toUri()+"?mode=ro");
            Statement s=c.createStatement();ResultSet rows=s.executeQuery("SELECT name FROM published ORDER BY name")){
            while(rows.next())names.add(rows.getString(1));
        }
        Collections.shuffle(names,new Random(1000));
        int count=32768;
        for(int threads:new int[]{1,4}){
            ExecutorService pool=Executors.newFixedThreadPool(threads);
            for(int round=-1;round<3;round++){
                int offset=round<0?3*count:round*count;
                int hot=Integer.getInteger("hot",0);
                long[] times=new long[count];
                long start=System.nanoTime();
                List<Future<Long>> jobs=new ArrayList<>();
                for(int i=0;i<threads;i++){
                    final int worker=i;
                    jobs.add(pool.submit(()->{
                        long total=0;
                        MessageDigest digest=MessageDigest.getInstance("SHA-256");
                        for(int j=worker;j<count;j+=threads){
                            String name=names.get(hot==0?offset+j:j%hot);
                            long before=System.nanoTime();
                            byte[] value=Published.find(site,name);
                            times[j]=System.nanoTime()-before;
                            if(value==null||!name.contains(hex(digest.digest(value))))throw new AssertionError(name);
                            total+=value.length;
                        }
                        return total;
                    }));
                }
                long total=0;
                try{for(Future<Long> job:jobs)total+=job.get();}
                catch(Exception e){pool.shutdownNow();throw e;}
                double sec=(System.nanoTime()-start)/1e9;
                Arrays.sort(times);
                System.out.printf("%s readers=%d round=%d bytes=%d reads/s=%.0f median=%.1f p95=%.1f p99=%.1f us%n",site,threads,round,total,count/sec,times[count/2]/1e3,times[count*95/100]/1e3,times[count*99/100]/1e3);
            }
            pool.shutdown();
            Published.close(site);
        }
    }
}
