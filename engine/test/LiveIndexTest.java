package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

public final class LiveIndexTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static byte[] waitFor(BrowserCache store,String key,int part)throws Exception{
        for(int i=0;i<300;i++){
            byte[] data=store.get(key,part,8388608);
            if(data!=null)return data;
            Thread.sleep(10);
        }
        throw new AssertionError(key+" not in cache");
    }
    static JsonObject tile(int x,String file){
        return obj("note","} \" ü ],{","nested",new Object[]{obj("key","[{}]")},"x",x,"z",-1,"width",128,"depth",128,"ymin",0,"ymax",80,
            "files",obj("8",file),"palette",new int[]{1,2,3});
    }
    static void publishDb(Path dir,JsonObject data)throws Exception{
        try(MvDatabase c=new MvDatabase(MvFiles.live(dir))){
            c.scan("scenes","",(k,v)->c.put("scenes",k,null));
            int id=0;
            for(JsonElement t:data.getAsJsonArray("scenes").get(0).getAsJsonObject().getAsJsonArray("tiles"))
                c.put("scenes",String.format("%016x",++id),MvFormat.pack(bytes(JSON.toJson(t)),null));
            MapStore.publish(c,data);c.commit();
        }
    }
    static JsonObject publish(LiveIndex live,Path dir,String first,String second)throws Exception{
        JsonObject scene=obj("tiles",Arrays.asList(tile(-1,first),tile(0,second),tile(128,second)));
        JsonObject data=obj("scenes",Collections.singletonList(scene),"catalogFiles",obj());
        publishDb(dir,data);
        byte[] page=live.page();
        check(page==live.page());
        Files.write(dir.resolve("page"),unzip(page));
        return manifest(dir.resolve("page"));
    }
    static void directoryChecks(Path dir)throws Exception{
        LiveIndex live=new LiveIndex(dir);
        List<JsonObject> tiles=new ArrayList<>();
        for(int i=-32;i<=32;i++)tiles.add(tile(i*512,"a"));
        JsonObject data=obj("scenes",Collections.singletonList(obj("tiles",tiles)),"catalogFiles",obj());
        String old=null;
        byte[] untouched=null;
        for(int pass=0;pass<2;pass++){
            if(pass==0)publishDb(dir,data);
            else try(MvDatabase db=new MvDatabase(MvFiles.live(dir))){
                db.put("scenes","0000000000000020",MvFormat.pack(bytes(JSON.toJson(tile(-512,"b"))),null));
                MapStore.put(db,"publication",bytes("one-edit"));db.commit();
            }
            Files.write(dir.resolve("page"),unzip(live.page()));
            JsonObject page=manifest(dir.resolve("page"));
            check(!page.has("tileBins")&&page.getAsJsonArray("regions").size()==0);
            JsonObject pages=page.getAsJsonObject("directory");
            check(pages.size()==17);
            String name=pages.get("-1,-1").getAsString();
            byte[] first=live.region(pages.get("0,-1").getAsString());
            if(pass>0)check(!name.equals(old)&&live.region(old)!=null&&untouched==first);
            old=name;untouched=first;
            BitSet seen=new BitSet();
            for(Map.Entry<String,JsonElement> e:pages.entrySet()){
                byte[] raw=unzip(live.region(e.getValue().getAsString()));
                for(JsonElement entry:JsonParser.parseString(text(raw)).getAsJsonArray()){
                    JsonArray row=entry.getAsJsonArray();
                    int id=row.get(0).getAsInt();
                    check(!seen.get(id)&&live.region(row.get(1).getAsString())!=null);
                    seen.set(id);
                    String[] fields=row.get(2).getAsString().split(",");
                    check(Integer.parseInt(fields[2])==id);
                    check(e.getKey().equals((Integer.parseInt(fields[0])>>2)+",-1"));
                }
            }
            check(seen.cardinality()==tiles.size());
        }
    }
    static void incremental()throws Exception{
        Path dir=Files.createTempDirectory(Paths.get("."),"edits");
        LiveIndex live=new LiveIndex(dir);
        JsonObject manifest=publish(live,dir,"a","b");
        String first=manifest.getAsJsonArray("regions").get(0).getAsString();
        byte[] original=live.region(first);
        // Model a projection in progress. Existing tabs must still get immutable regions.
        java.util.concurrent.FutureTask<byte[]> request=new java.util.concurrent.FutureTask<>(()->live.region(first));
        synchronized(live){
            new Thread(request).start();
            check(request.get(2,java.util.concurrent.TimeUnit.SECONDS)==original);
        }
        try(MvDatabase db=new MvDatabase(MvFiles.live(dir))){
            for(int i=0;i<20;i++){
                JsonObject t=tile(128,"v"+i);
                t.addProperty("liveVersion","v"+i);
                db.put("scenes","0000000000000003",MvFormat.pack(bytes(JSON.toJson(t)),null));
                MapStore.put(db,"publication",bytes("update"+i));db.commit();
                if(i%5==0)db.store.drain();
                LiveIndex rebuilt=new LiveIndex(dir);
                check(Arrays.equals(live.page(),rebuilt.page()));
                check(Arrays.equals(original,live.region(first)));
            }
        }
        Published.close(dir);
    }
    public static void main(String[] args)throws Exception{
        if(args.length==1&&!args[0].equals("--incremental")){
            Path dir=Files.createDirectories(Paths.get(args[0]));
            publish(new LiveIndex(dir),dir,"a","b");
            return;
        }
        if(args.length==1&&args[0].equals("--incremental")){incremental();return;}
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
        try(BrowserCache store=new BrowserCache(dir,new Properties());MeshCache cache=new MeshCache(store,new Properties())){
            store.start();
            cache.generate(source);
            byte[] cached=waitFor(store,source.getFileName().toString(),0);
            ByteBuffer binary=ByteBuffer.wrap(unzip(cached)).order(ByteOrder.LITTLE_ENDIAN);
            check(binary.getInt()==MeshPage.MAGIC&&binary.getInt()==1);
            check(binary.getShort(binary.getInt(12))==2&&binary.getShort(binary.getInt(12)+2)==8);
            check(binary.get(binary.getInt(16))==91);
            String hash=source.getFileName().toString().substring(7,71);
            byte[] mesh=LiveIndex.batch(dir,"batch/mesh1/"+hash+"-"+hash,cache);
            check(mesh!=null&&mesh.length==8+2*cached.length);
            // A range crossing a 16-record boundary must rebase its light
            // bytes, retain global model references and exclude unused data.
            JsonArray split=new JsonArray();
            for(int i=0;i<16;i++)split.add(obj("kind","cube","name","unused"));
            split.add(obj("kind","captured","geometryRef",7,"lightRange",new int[]{2,2}));
            split.add(obj("kind","captured","geometryRef",8,"lightRange",new int[]{2,2}));
            byte[] header=bytes(JSON.toJson(split));
            byte[] body=gzip(buffer(4+header.length+5).putInt(header.length).put(header).put(new byte[]{1,2,3,4,5}).array());
            String pageName=blob(dir,"models",body);
            Path file=dir.resolve(pageName);
            String prefix="batch/parts1/"+pageName.substring(7,71);
            LiveIndex parts=new LiveIndex(dir);
            parts.serveParts=true;
            JsonObject scene=obj("tiles",Collections.singletonList(tile(0,a)));
            publishDb(dir,obj("scenes",Collections.singletonList(scene),
                "catalogFiles",obj("pageSize",512,"pages",new String[]{pageName})));
            parts.page();
            check(LiveIndex.plan(dir,prefix+"20",cache,parts)==null);
            check(LiveIndex.plan(dir,prefix+"../",cache,parts)==null);
            check(!LiveIndex.plan(dir,"batch/parts1/"+hash+"00",cache,parts).cacheable);
            cache.generate(file,true);
            waitFor(store,"parts1-"+file.getFileName().toString().substring(7),1);
            LiveIndex.Batch batch=LiveIndex.plan(dir,prefix+"01",cache,parts);
            check(batch.cacheable);
            ByteBuffer group=ByteBuffer.wrap(unzip(batch.memory[0])).order(ByteOrder.LITTLE_ENDIAN);
            check(group.getInt()==MeshPage.MAGIC&&group.getInt()==2);
            check(group.getInt(16)==group.capacity()-2&&group.get(group.capacity()-2)==3&&group.get(group.capacity()-1)==4);
            JsonObject row=parse(new String(group.array(),28,group.getInt(20),"UTF-8"));
            check(row.get("geometryRef").getAsInt()==7&&row.getAsJsonArray("lightRange").get(0).getAsInt()==0);
            check(!LiveIndex.plan(dir,prefix+"02",cache,parts).cacheable);
            check(LiveIndex.plan(dir,"batch/mesh1/"+hash,cache,parts)!=null);
            LiveIndex index=new LiveIndex(dir);
            String name=source.getFileName().toString(),route="batch/grid1/"+hash+"-"+hash;
            check(LiveIndex.plan(dir,route,null,index)==null);
            rows.get(0).getAsJsonObject().add("faces",JSON.toJsonTree(new int[]{-1,-1,-1,-1,-1,-1}));
            rows.add(obj("kind","captured","faces",new int[]{-1},"geometryRef",13));
            index.grid.add(name,rows,new byte[0],0);
            check(LiveIndex.plan(dir,route,null,index)!=null);
            byte[] raw=unzip(index.grid.get(name));
            JsonArray grid=JsonParser.parseString(new String(raw,4,raw.length-4,"UTF-8")).getAsJsonArray();
            check(grid.get(1).isJsonNull()&&!grid.get(0).getAsJsonObject().has("variants"));
            JsonArray faces=grid.get(0).getAsJsonObject().getAsJsonArray("overviewFaces");
            check(faces.size()==6);
            for(JsonElement face:faces)check(face.getAsJsonArray().get(0).getAsInt()==7);
        }
        // Mixed sprite pages preserve PNGs that require browser color management.
        ByteArrayOutputStream pageSprites=new ByteArrayOutputStream();
        byte[] gray=null;
        for(int kind:new int[]{java.awt.image.BufferedImage.TYPE_INT_ARGB,java.awt.image.BufferedImage.TYPE_BYTE_GRAY}){
            java.awt.image.BufferedImage image=new java.awt.image.BufferedImage(16,32,kind);
            image.setRGB(0,0,0xff123456);image.setRGB(0,16,0xffff0000);
            ByteArrayOutputStream png=new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(image,"png",png);
            gray=png.toByteArray();
            pageSprites.write(buffer(4).putInt(gray.length).array());pageSprites.write(gray);
        }
        byte[] pngs=gzip(pageSprites.toByteArray());
        Path sprite=dir.resolve(blob(dir,"sprites",pngs));
        String id=sprite.getFileName().toString().substring(8,72);
        String atlas="batch/atlas1/"+id+"-"+id;
        try(BrowserCache store=new BrowserCache(dir,new Properties());MeshCache cache=new MeshCache(store,new Properties())){
            store.start();
            cache.generate(sprite);
            ByteBuffer raw=ByteBuffer.wrap(unzip(waitFor(store,sprite.getFileName().toString(),0))).order(ByteOrder.LITTLE_ENDIAN);
            check(raw.getInt()==-4096&&raw.getInt()==0xff563412&&raw.getInt()==0xff563412);
            check(raw.getInt(4096)==0&&raw.getInt(4100)==gray.length);
            check(Arrays.equals(gray,Arrays.copyOfRange(raw.array(),4104,raw.capacity())));
            check(LiveIndex.plan(dir,atlas,cache,null).cacheable);
            check(Arrays.equals(pngs,Files.readAllBytes(sprite)));
        }
        Properties disabled=new Properties();disabled.setProperty("modelCacheMiB","0");
        try(BrowserCache store=new BrowserCache(dir,disabled);MeshCache off=new MeshCache(store,disabled)){check(off.lookup(source)==null);
            check(LiveIndex.batch(dir,atlas,off).length==8+2*pngs.length);}
        LiveIndex live=new LiveIndex(dir);
        JsonObject page=publish(live,dir,a,b);
        check(page.get("packed").getAsBoolean());
        check(!JSON.toJson(page).contains("palette"));
        JsonObject scene=page.getAsJsonArray("scenes").get(0).getAsJsonObject();
        check(!scene.has("predictedChunks")&&scene.getAsJsonArray("tiles").size()==0);
        JsonArray bins=page.getAsJsonArray("tileBins");
        check(bins.size()==2);
        check(bins.get(0).getAsString().equals("-1,-1,0,-1,-1,128,128,0,80,0"));
        check(bins.get(1).getAsString().equals("0,-1,1,0,-1,128,128,0,80,0,1,128,0,128,128,0,80,0"));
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
        Properties options=new Properties();
        Properties writerOptions=new Properties();
        writerOptions.setProperty("geometryCacheMiB","1");
        options.setProperty("geometryCacheMiB","1");
        options.setProperty("readOnly","true");
        try(Web web=new Web(dir,dir,options)){
            String key=a.substring(6,70);
            check(web.geometryBatch(key)==null);
            try(BrowserCache writer=new BrowserCache(dir,writerOptions)){
                writer.start();
                check(writer.put(key,original,true));
                check(Arrays.equals(original,waitFor(web.browserCache,key,-1)));
                check(!web.browserCache.put(key,original,true));
            }
            check(web.geometryBatch("../"+key)==null);
            check(web.geometryBatch(key+"-"+b.substring(6,70))==null);
            check(web.geometryBatch(String.join("-",Collections.nCopies(17,key)))==null);
            ByteArrayOutputStream payload=new ByteArrayOutputStream();
            web.geometryBatch(key).write(payload);
            check(Arrays.equals(original,Arrays.copyOfRange(payload.toByteArray(),4,payload.size())));
        }
        directoryChecks(Files.createTempDirectory(Paths.get("."),"directory"));
        System.out.println("Live region and pack checks passed");
    }
}
