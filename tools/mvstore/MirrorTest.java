package local.maimap.engine;

import java.nio.file.*;
import java.io.*;
import java.net.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Two actual HTTP servers in independent JVMs. Never modify the input map. */
public final class MirrorTest {
    static class Mirror implements AutoCloseable {
        final Process child;
        URL url;
        Mirror(String jvm,String jar,Path root)throws Exception{
            child=new ProcessBuilder(jvm,"-Xmx192m","-XX:ActiveProcessorCount=1","-jar",jar,root.toString(),"0")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try{
                BufferedReader log=new BufferedReader(new InputStreamReader(child.getInputStream(),"UTF-8"));
                String line;
                while((line=log.readLine())!=null)if(line.contains("Listening on http://")){
                    url=new URL(line.substring(line.indexOf("http://")));return;
                }
                throw new IOException("No listener");
            }catch(Exception e){close();throw e;}
        }
        void expect(String name,byte[] expected)throws IOException{
            URLConnection con=new URL(url,name).openConnection();
            con.setReadTimeout(10000);con.setConnectTimeout(3000);con.setUseCaches(false);
            try(InputStream in=con.getInputStream()){
                if(!Arrays.equals(read(in),expected))throw new IOException("Stale "+name);
            }
        }
        public void close(){
            child.destroy();
            try{if(!child.waitFor(5,java.util.concurrent.TimeUnit.SECONDS))child.destroyForcibly();}
            catch(InterruptedException e){child.destroyForcibly();Thread.currentThread().interrupt();}
        }
    }
    public static void main(String[] args)throws Exception{
        Path base=Paths.get(args[0]).toRealPath();
        if(!base.getFileName().toString().equals("throwaway.mv"))throw new IllegalArgumentException("Supply a throwaway copy");
        Path site=Files.createDirectory(base.resolveSibling("throwaway"));
        MvFiles store=MvFiles.at(base);
        try(Mirror a=new Mirror(args[1],args[3],site);Mirror b=new Mirror(args[2],args[3],site)){
            byte[] previous=MvRead.info(base,"places.json");
            a.expect("places.json",previous);b.expect("places.json",previous);
            for(int i=1;i<=32;i++){
                byte[] places=bytes("[{\"name\":\"test\",\"x\":"+i+",\"z\":0}]");
                byte[] body=gzip(bytes("test "+i)),digest=hash(body);
                String name=Storage.name(1,digest);
                MvFiles.Batch batch=new MvFiles.Batch();
                batch.put("map_info","places.json",places);
                batch.put("published",name,digest);batch.put("blobs",hex(digest),body);
                try(MvFiles.View v=store.read()){
                    store.commit(v.version,batch);
                    if(!Arrays.equals(previous,v.get("map_info","places.json")))throw new AssertionError();
                }
                for(Mirror mirror:new Mirror[]{a,b}){
                    mirror.expect("places.json",places);
                    mirror.expect(name,body);
                }
                previous=places;
            }
            store.drain();store.close();
            a.expect("places.json",previous);b.expect("places.json",previous);
        }
        System.out.println("Two JVM HTTP mirrors saw all 32 commits and survived writer close");
    }
}
