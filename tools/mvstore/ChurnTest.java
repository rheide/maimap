package local.maimap.engine;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static local.maimap.engine.MvFormat.*;

/** Repeat edits, tombstones, duplicate writes and reopens with a pinned old snapshot. */
public final class ChurnTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static void verify(MvFiles.View v,Map<String,byte[]> expected)throws Exception{
        TreeMap<String,byte[]> seen=new TreeMap<>();
        v.scan("churn","",(k,b)->{check(seen.put(k,b)==null);});
        check(seen.keySet().equals(expected.keySet()));
        for(Map.Entry<String,byte[]> e:expected.entrySet()){
            check(Arrays.equals(e.getValue(),seen.get(e.getKey())));
            check(Arrays.equals(e.getValue(),v.get("churn",e.getKey())));
        }
    }
    static long size(Path file)throws Exception{
        long n=0;
        try(DirectoryStream<Path> ds=Files.newDirectoryStream(file.getParent(),"*.mv.run.*")){
            for(Path p:ds)try{n+=Files.size(p);}catch(NoSuchFileException retired){}
        }
        return n;
    }
    public static void main(String[] args)throws Exception{
        Path file=Paths.get(args[0]).toAbsolutePath();
        if(!file.getFileName().toString().equals("churn.mv")||!Files.isRegularFile(file))throw new IllegalArgumentException("Use a disposable churn.mv");
        MvFiles db=MvFiles.at(file);
        int commits=Integer.parseInt(args[1]);
        long[] times=new long[commits];int throttles=0;
        Random rng=new Random(7622);
        TreeMap<String,byte[]> expected=new TreeMap<>();
        AtomicBoolean stop=new AtomicBoolean();
        AtomicLong reads=new AtomicLong();
        AtomicReference<Throwable> error=new AtomicReference<>();
        Thread reader=new Thread(()->{
            try{
                while(!stop.get())try(MvFiles.View v=db.read()){
                    check(Arrays.equals(v.get("epoch","a"),v.get("epoch","b")));
                    check(v.get("map_info","header")!=null);
                    reads.incrementAndGet();
                    Thread.sleep(2);
                }
            }catch(Throwable bad){error.set(bad);}
        });
        MvFiles.Batch init=new MvFiles.Batch();
        init.put("churn","held",bytes("original"));
        db.commit("",init);
        reader.start();
        try(MvFiles.View held=db.read()){
            for(int i=1;i<=commits;i++){
                MvFiles.Batch batch=new MvFiles.Batch();
                batch.put("epoch","a",bytes(""+i));batch.put("epoch","b",bytes(""+i));
                if(i==1)batch.put("churn","held",null);
                for(int j=0;j<12;j++){
                    String key="tile"+rng.nextInt(512);
                    byte[] value=null;
                    if(rng.nextInt(5)!=0){
                        value=new byte[4096];rng.nextBytes(value);expected.put(key,value);
                    }else expected.remove(key);
                    batch.put("churn",key,value);
                }
                String version;
                try(MvFiles.View v=db.read()){version=v.version;}
                if(version.length()>=32+48*33)throttles++;
                long start=System.nanoTime();
                db.commit(version,batch);
                times[i-1]=System.nanoTime()-start;
                if(i%256==0||i==commits){
                    try(MvFiles.View v=db.read()){verify(v,expected);}
                    check(text(held.get("churn","held")).equals("original"));
                    check(error.get()==null);
                    System.out.println(i+" commits, "+size(file)+" bytes before drain");
                }
                if(i%1024==0){db.drain();db.close();try(MvFiles.View v=db.read()){verify(v,expected);}}
            }
        }finally{stop.set(true);reader.join();}
        if(error.get()!=null)throw new AssertionError(error.get());
        db.drain();db.close();
        try(MvFiles.View v=db.read()){verify(v,expected);check(text(v.get("epoch","a")).equals(""+commits));}
        db.close();
        Arrays.sort(times);
        System.out.println("At backlog threshold: "+throttles);
        System.out.printf("PASS %d commits %d reads %d remaining keys %d bytes p50 %.2f p95 %.2f p99 %.2f max %.2f ms%n",
            commits,reads.get(),expected.size(),size(file),times[commits/2]/1e6,times[commits*95/100]/1e6,times[commits*99/100]/1e6,times[commits-1]/1e6);
    }
}
