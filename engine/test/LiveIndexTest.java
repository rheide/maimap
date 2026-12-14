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
        JsonObject escaped=obj("name","</script> ü \n <= >","large",String.join("",Collections.nCopies(80000,"<")));
        String template=Engine.template();
        publishIndex(dir.resolve("stream.html"),template,escaped);
        check(text(Files.readAllBytes(dir.resolve("stream.html"))).equals(template.replace("/*DATASET*/",JSON.toJson(escaped).replace("<","\\u003c"))));
        JsonArray rows=JsonParser.parseString("[{\"kind\":\"captured\",\"variants\":{\"0\":[[2,7,[[0,1,0],[1,1,0],[1,1,1],[0,1,1]],[[0,0],[1,0],[1,1],[0,1]],false]]}}]").getAsJsonArray();
        byte[] meta=bytes(JSON.toJson(rows));
        byte[] pageData=gzip(buffer(4+meta.length+1).putInt(meta.length).put(meta).put((byte)91).array());
        Path source=dir.resolve(blob(dir,"models",pageData));
        try(MeshCache cache=new MeshCache(dir,new Properties())){
            cache.generate(source);
            Path cached=cache.lookup(source);
            check(!source.equals(cached));
            ByteBuffer binary=ByteBuffer.wrap(unzip(Files.readAllBytes(cached))).order(ByteOrder.LITTLE_ENDIAN);
            check(binary.getInt()==MeshPage.MAGIC&&binary.getInt()==1);
            check(binary.getShort(binary.getInt(12))==2&&binary.getShort(binary.getInt(12)+2)==8);
            check(binary.get(binary.getInt(16))==91);
            String hash=source.getFileName().toString().substring(7,71);
            byte[] mesh=LiveIndex.batch(dir,"batch/mesh1/"+hash+"-"+hash,cache);
            check(mesh!=null&&mesh.length==8+2*Files.size(cached));
        }
        Properties disabled=new Properties();disabled.setProperty("modelCacheMiB","0");
        try(MeshCache off=new MeshCache(dir,disabled)){check(off.lookup(source).equals(source));}
        LiveIndex live=new LiveIndex(dir);
        JsonObject page=publish(live,dir,a,b);
        check(page.get("packed").getAsBoolean());
        check(!JSON.toJson(page).contains("palette"));
        JsonArray names=page.getAsJsonArray("regions");
        check(names.size()==2);
        String previous=names.get(0).getAsString();
        byte[] original=live.region(previous);
        String regions="batch/regions/"+previous.substring(7,71)+"-"+names.get(1).getAsString().substring(7,71);
        LiveIndex.Batch batch=LiveIndex.plan(dir,regions,null,live);
        List<Integer> boundaries=new ArrayList<>();
        ByteArrayOutputStream out=new ByteArrayOutputStream(){
            public void flush(){boundaries.add(size());}
        };
        batch.write(out);
        check(boundaries.equals(Arrays.asList(8+original.length,batch.length())));
        check(Arrays.equals(Arrays.copyOfRange(out.toByteArray(),8,boundaries.get(0)),original));
        check(LiveIndex.plan(dir,regions+"!",null,live)==null);
        check(text(unzip(original)).contains(a));
        check(Arrays.equals(unzip(original),bytes(JSON.toJson(Collections.singletonList(tile(-1,a))))));
        JsonArray next=publish(live,dir,b,b).getAsJsonArray("regions");
        check(!names.get(0).equals(next.get(0))&&names.get(1).equals(next.get(1)));
        check(live.region(previous)==original);
        check(text(unzip(live.region(next.get(0).getAsString()))).contains(b));
        System.out.println("Live region and pack checks passed");
    }
}
