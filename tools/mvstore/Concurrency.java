package local.maimap.engine;

import java.nio.file.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static local.maimap.engine.MvFormat.*;

public class Concurrency {
    static Process child(String mode,Path base)throws Exception{
        return new ProcessBuilder(Paths.get(System.getProperty("java.home"),"bin","java").toString(),"-Xmx128m",
            "-XX:ActiveProcessorCount=1","-cp",System.getProperty("java.class.path"),Concurrency.class.getName(),mode,base.toString()).inheritIO().start();
    }
    static void check(boolean value){if(!value)throw new AssertionError();}
    static void checkPair(MvFiles.View view,int n)throws Exception{
        check(text(view.get("test","a")).equals(""+n)&&text(view.get("test","b")).equals(""+n));
        check((view.get("test","c")==null)==(n%2==0));
        int[] count={0};
        view.scan("test","",(k,v)->{if(!text(v).equals(""+n))throw new IOException("Torn scan");count[0]++;});
        check(count[0]==2+n%2);
        check(view.get("map_info","header")!=null);
    }
    static MvFiles.Batch batch(int n){
        MvFiles.Batch b=new MvFiles.Batch();
        b.put("test","a",bytes(""+n));b.put("test","b",bytes(""+n));b.put("test","c",n%2==0?null:bytes(""+n));
        return b;
    }
    public static void main(String[] args)throws Exception{
        Path base=Paths.get(args[1]).toAbsolutePath();
        if(!base.getFileName().toString().equals("test.mv"))throw new IllegalArgumentException("Supply a disposable test.mv");
        MvFiles db=MvFiles.at(base);
        if(args[0].equals("crash")){
            try(MvFiles.View v=db.read()){
                MvFiles.Batch b=batch(999);
                byte[] big=new byte[1048576];
                for(int i=0;i<512;i++)b.put("big",""+i,big);
                db.commit(v.version,b);
            }
            throw new AssertionError("missed kill");
        }
        if(args[0].startsWith("reader")){
            int reads=0,changes=0,last=-1;
            try(MvFiles.View first=db.read()){
                checkPair(first,0);
                Files.createFile(db.side("."+args[0]));
                long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(25);
                while(last<64&&System.nanoTime()<end){
                    try(MvFiles.View v=db.read()){
                        int n=Integer.parseInt(text(v.get("test","a")));
                        check(n>=last);checkPair(v,n);reads++;
                        if(n!=last)changes++;last=n;
                    }
                    Thread.sleep(1);
                }
                checkPair(first,0);check(last==64&&changes>1);
            }
            System.out.println(args[0]+" "+reads+" snapshots, "+changes+" revisions");
            db.close();return;
        }
        db.commit("",batch(0));
        Process a=child("reader1",base),b=child("reader2",base);
        for(int i=0;i<1000&&(!Files.exists(db.side(".reader1"))||!Files.exists(db.side(".reader2")));i++)Thread.sleep(10);
        check(a.isAlive()&&b.isAlive());
        long[] times=new long[64];
        String old;
        try(MvFiles.View v=db.read()){old=v.version;}
        for(int i=1;i<=64;i++){
            String id;
            try(MvFiles.View v=db.read()){id=v.version;}
            long start=System.nanoTime();
            db.commit(id,batch(i));times[i-1]=System.nanoTime()-start;
        }
        check(a.waitFor()==0&&b.waitFor()==0);
        try{db.commit(old,batch(999));throw new AssertionError();}catch(IOException expected){check(expected.getMessage().contains("Stale"));}
        Process victim=child("crash",base);
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        boolean killed=false;
        while(!killed&&victim.isAlive()&&System.nanoTime()<end){
            try(DirectoryStream<Path> ds=Files.newDirectoryStream(base.getParent(),"*.run.*")){
                for(Path p:ds)try{
                    if(Files.size(p)>1024*1024){victim.destroyForcibly();killed=true;break;}
                }catch(NoSuchFileException merged){/* A committed input was compacted while enumerating files. */}
            }
            Thread.sleep(2);
        }
        check(killed&&victim.waitFor()!=0);
        db.close();
        try(MvFiles.View v=db.read()){checkPair(v,64);db.commit(v.version,batch(65));checkPair(v,64);}
        db.close();
        try(MvFiles.View v=db.read()){checkPair(v,65);}
        db.drain();
        Arrays.sort(times);
        System.out.printf("Stale writer rejected, killed writer recovered, p50 %.2f p95 %.2f ms%n",times[31]/1e6,times[60]/1e6);
    }
}
