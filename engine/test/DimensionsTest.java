package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.net.*;
import static local.maimap.engine.IO.*;

/** Uses the modern fixture's one saved chunk in several different dimensions. */
public class DimensionsTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static byte[] get(String path,int status)throws Exception{
        HttpURLConnection c=(HttpURLConnection)new URL("http://127.0.0.1:"+port+path).openConnection();
        try{check(c.getResponseCode()==status);return status==200?read(c.getInputStream()):new byte[0];}
        finally{c.disconnect();}
    }
    static int port;
    static Path copy(Path save,String path)throws IOException{
        Path dir=Files.createDirectories(save.resolve(path).resolve("region"));
        return Files.copy(save.resolve("region/r.0.0.mca"),dir.resolve("r.0.0.mca"));
    }
    static void border()throws Exception{
        // Removing the last chunk at negative X must invalidate its positive neighbor.
        Path west=Paths.get("r.-1.0.mca"),east=Paths.get("r.0.0.mca");
        List<Path> files=Arrays.asList(west,east);
        for(Path p:files)try(RandomAccessFile f=new RandomAccessFile(p.toFile(),"rw")){
            f.setLength(12288);f.seek(p==west?31*4:0);f.writeInt(513);
        }
        List<Dimensions.Cell> both=Dimensions.cells(files);
        check(both.size()==2&&both.get(0).x==0&&both.get(1).x==-128);
        List<Dimensions.Cell> alone=Dimensions.cells(Collections.singletonList(east));
        check(alone.size()==1&&alone.get(0).digest!=both.get(0).digest);
    }
    public static void main(String[] args)throws Exception{
        border();
        Path save=Paths.get("world");
        for(String skip:new String[]{"DIM-1","dimensions/minecraft/the_nether","dimensions/minecraft/overworld"})copy(save,skip);
        Path end=copy(save,"DIM1");
        String custom="dimensions/example/outer/moon";
        copy(save,custom);
        copy(save,"DIM-27");
        copy(save,"DIM_STATION3");
        check(Dimensions.discover(save).size()==4);
        check(Dimensions.identify("dimensions/../escape")==null);
        check(!Dimensions.identify("dimensions/a/b_c").key.equals(Dimensions.identify("dimensions/a_b/c").key));
        check(num(Dimensions.home(Arrays.asList(obj("x",0,"z",0,"columns",256),
            obj("x",1024,"z",0,"columns",16384),obj("x",1152,"z",0,"columns",16384))),"x")==1024);
        try(ServerSocket s=new ServerSocket(0)){port=s.getLocalPort();}
        Engine root=new Engine(new String[]{"dataDir=multitest","geometryCacheMiB=0","modelCacheMiB=0","clientJar="+args[0],"port="+port});
        Dimensions maps=new Dimensions(root);
        try{
            root.web.dimensions=maps;
            root.web.start();maps.refresh();
            check(maps.jobs.size()==4);
            get("/d/dim-1/",404);get("/d/dim1/",404);
            String key=Dimensions.identify(custom).key;
            Dimensions.Job a=maps.jobs.get("dim1"),b=maps.jobs.get(key);
            a.step();b.step();
            check(a.visible()&&b.visible());
            check(text(get("/dimensions.json",200)).contains("example:outer/moon"));
            check(text(get("/d/dim1/",200)).contains("The End"));
            get("/d/dim1/../index.html",404);
            get("/d/dim1/d/dim1/",404);
            check(text(get("/d/"+key+"/biomes/0/0",200)).contains("minecraft:plains"));
            check(text(get("/d/dim1/timeline.json",200)).length()>4);
            String other=text(get("/d/"+key+"/live-revision.json",200));
            try(RandomAccessFile f=new RandomAccessFile(end.toFile(),"rw")){f.writeInt(0);}
            a.step();b.step();
            get("/d/dim1/",404);
            check(other.equals(text(get("/d/"+key+"/live-revision.json",200))));
            check(Files.isRegularFile(maps.base.resolve(key+".sqlite")));
            root.options.setProperty("readOnly","true");
            try(Dimensions reader=new Dimensions(root)){
                reader.refresh();check(reader.lookup(key)!=null&&reader.lookup("dim1")==null);
            }
            System.out.println("Dimension discovery, saved-only rendering, scoped HTTP, history, isolation and read-only mirror passed");
        }finally{
            root.stop.countDown();maps.close();root.web.close();root.pool.shutdownNow();
        }
    }
}
