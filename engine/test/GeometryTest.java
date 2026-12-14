package local.maimap.engine;

import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

public final class GeometryTest {
    static void check(boolean v){if(!v)throw new AssertionError();}
    static void publish(Path site,int y)throws Exception{
        byte[] model=bytes("[{\"kind\":\"solid\",\"name\":\"test:block\",\"faces\":[0,0,0,0,0,0]}]");
        String page=blob(site,"models",gzip(buffer(4+model.length).putInt(model.length).put(model).array()));
        String grid=blob(site,"lod-2",gzip(new byte[]{76,2,2,(byte)y,1,0,0,0}));
        JsonObject tile=obj("x",8,"z",-10,"width",2,"depth",2,"ymin",0,"ymax",100,"palette",new int[]{0},"files",obj("2",grid));
        JsonObject catalog=obj("pages",new String[]{page},"sprites",new String[0],"pageSize",256,"imageCount",1);
        JsonObject scene=obj("x",0,"z",-100,"tiles",Collections.singletonList(tile));
        publishIndex(site.resolve("index.html"),Engine.template(),obj("scenes",Collections.singletonList(scene),"catalogFiles",catalog));
    }
    static JsonArray waitFor(Path site,int count)throws Exception{
        Path index=site.resolve("browser-geometry-v1/index.gz");
        for(int i=0;i<200;i++){
            if(Files.isRegularFile(index)){
                JsonArray keys=JSON.fromJson(text(unzip(Files.readAllBytes(index))),JsonArray.class);
                if(keys.size()==count)return keys;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Expected "+count+" shared meshes");
    }
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory(Paths.get("."),"geometry");
        Properties p=new Properties();
        p.setProperty("geometryCacheMiB","1");
        publish(dir,12);
        LiveIndex index=new LiveIndex(dir);
        try(GeometryCache cache=new GeometryCache(dir,p,index)){
            cache.start();index.page();
            cache.demand("2a.../foo");cache.demand("9m.0");cache.demand("1a.0");cache.demand("2a.999999999999");
            check(waitFor(dir,0).size()==0);
            cache.demand("2a.0.0");
            String first=waitFor(dir,1).get(0).getAsString();
            Path folder=dir.resolve("browser-geometry-v1");
            check(unzip(Files.readAllBytes(folder.resolve(first+".gz"))).length>32);
            publish(dir,23);cache.changed();
            String second=waitFor(dir,2).get(1).getAsString();
            check(!first.equals(second));
            check(!Arrays.equals(Files.readAllBytes(folder.resolve(first+".gz")),Files.readAllBytes(folder.resolve(second+".gz"))));
        }
        for(String setting:new String[]{"readOnly","geometryCacheMiB"}){
            Properties o=new Properties();
            o.setProperty(setting,setting.equals("readOnly")?"true":"0");
            try(GeometryCache cache=new GeometryCache(dir,o,new LiveIndex(dir))){check(!cache.enabled());}
        }
        System.out.println("Automatic geometry, live invalidation and read-only checks passed");
    }
}
