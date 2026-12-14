package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

public final class LiveIndexTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static JsonObject tile(int x,String file){
        return obj("note","} \" ü ],{","nested",new Object[]{obj("key","[{}]")},"x",x,"z",-1,"width",128,"depth",128,"ymin",0,"ymax",80,
            "files",obj("8",file),"palette",new int[]{1,2,3});
    }
    static JsonObject publish(LiveIndex live,Path dir,String first,String second)throws Exception{
        JsonObject scene=obj("tiles",Arrays.asList(tile(-1,first),tile(0,second),tile(128,second)));
        JsonObject data=obj("scenes",Collections.singletonList(scene),"catalogFiles",obj());
        atomic(dir.resolve("index.html"),bytes(Engine.template().replace("/*DATASET*/",JSON.toJson(data))));
        byte[] page=live.page();
        check(page==live.page());
        Files.write(dir.resolve("page"),unzip(page));
        return manifest(dir.resolve("page"));
    }
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory(Paths.get("."),"projection");
        String a=blob(dir,"lod-8",gzip(bytes("one"))),b=blob(dir,"lod-8",gzip(bytes("two")));
        String path="batch/lod-8/"+a.substring(6,70)+"-"+b.substring(6,70);
        byte[] packed=LiveIndex.batch(dir,path);
        ByteBuffer table=ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN);
        int end=table.getInt();
        check(table.getInt()==packed.length);
        check(text(unzip(Arrays.copyOfRange(packed,8,end))).equals("one"));
        check(text(unzip(Arrays.copyOfRange(packed,end,packed.length))).equals("two"));
        check(LiveIndex.batch(dir,path.replace("lod-8","../"))==null);
        check(LiveIndex.batch(dir,path.replace("lod-8","lod-4"))==null);
        LiveIndex live=new LiveIndex(dir);
        JsonObject page=publish(live,dir,a,b);
        check(page.get("packed").getAsBoolean());
        check(!JSON.toJson(page).contains("palette"));
        JsonArray names=page.getAsJsonArray("regions");
        check(names.size()==2);
        String previous=names.get(0).getAsString();
        byte[] original=live.region(previous);
        check(text(unzip(original)).contains(a));
        check(Arrays.equals(unzip(original),bytes(JSON.toJson(Collections.singletonList(tile(-1,a))))));
        JsonArray next=publish(live,dir,b,b).getAsJsonArray("regions");
        check(!names.get(0).equals(next.get(0))&&names.get(1).equals(next.get(1)));
        check(live.region(previous)==original);
        check(text(unzip(live.region(next.get(0).getAsString()))).contains(b));
        System.out.println("Live region and pack checks passed");
    }
}
