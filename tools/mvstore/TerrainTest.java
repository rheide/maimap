package local.maimap.engine;

import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Exercise encoded terrain and the real browser publication path without JDBC. */
public class TerrainTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory(Paths.get("."),"mvterrain-");
        Path site=Files.createDirectory(root.resolve("world")),file=MvFiles.live(site);
        MvFormat.open(file,true,2).close();
        MvFiles store=MvFiles.at(file);
        LiveIndex index=new LiveIndex(site);
        byte[] old=null;
        for(int i=0;i<64;i++){
            Tile tile=new Tile(-128,0,128,128);
            Arrays.fill(tile.covered,true);
            for(int z=0;z<128;z++)for(int x=0;x<128;x++)tile.face(x,64+(i+x+z)%7,z,2,0,0);
            tile.encode();
            if(i%3==1)tile.levels.remove(16);
            boolean remove=i%5==4;
            try(MvDatabase tx=new MvDatabase(file)){
                byte[] model=bytes("[{\"kind\":\"solid\",\"name\":\"test:block\",\"faces\":[0,0,0,0,0,0]}]");
                String name=Published.put(tx,"models",gzip(buffer(4+model.length).putInt(model.length).put(model).array()));
                JsonObject catalog=obj("pages",new String[]{name},"sprites",new String[0],"pageSize",512,"imageCount",0);
                JsonObject meta=Storage.replace(tx,7,remove?null:tile);
                JsonArray tiles=new JsonArray();JsonObject update=obj();
                if(!remove){tiles.add(meta);update.add("-128,0",meta);}
                JsonObject scene=obj("x",-128,"z",0,"size",128,"tiles",tiles);
                JsonObject data=obj("catalogFiles",catalog,"scenes",Collections.singletonList(scene),"liveUpdates",true);
                if(old!=null)check(index.page()==old);
                byte[] patch=gzip(bytes(JSON.toJson(obj("tiles",update,"catalogFiles",catalog,"complete",true))));
                String revision="live-"+hex(hash(patch))+".json.gz";
                Published.revision(tx,revision,patch);
                data.addProperty("liveRevision",revision);
                MapStore.publish(tx,data);
                tx.commit();
            }
            byte[] page=index.page();check(page!=null&&page!=old);old=page;
            JsonArray tiles=MapStore.readMap(site,0,0,0).getAsJsonArray("scenes").get(0).getAsJsonObject().getAsJsonArray("tiles");
            check(tiles.size()==(remove?0:1));
            if(!remove){
                JsonObject files=tiles.get(0).getAsJsonObject().getAsJsonObject("files");
                check(files.size()==tile.levels.size());
                for(int step:tile.levels.keySet())
                    check(Arrays.equals(tile.levels.get(step),Published.find(site,files.get(""+step).getAsString())));
            }
            String rev=parse(text(MapStore.read(site,"revision"))).get("revision").getAsString();
            JsonObject patch=parse(text(unzip(Published.find(site,rev))));
            check(patch.getAsJsonObject("tiles").size()==tiles.size());
            if(i%8==7){
                store.drain();store.close();
                try(MvFiles.View v=store.read()){
                    int[] n={0};v.scan("revisions","",(k,b)->n[0]++);check(n[0]<=4);
                }
            }
        }
        store.close();
        try(DirectoryStream<Path> ds=Files.newDirectoryStream(root)){for(Path p:ds)Files.delete(p);}
        Files.delete(root);
        System.out.println("64 native terrain updates, revision rotation, index invalidation, LOD removal and tile deletion passed");
    }
}
