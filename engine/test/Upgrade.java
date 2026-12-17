package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Exercise two save adapters on one archive and verify it survives a JVM change. */
public class Upgrade {
    static final Path save=Paths.get("world"),site=Paths.get("site");
    static final JsonObject settings=obj("world","fixture","x",0,"z",0,"size",128);

    static void legacy()throws Exception{
        // Minimal Forge registry and one block in a legacy section.
        Files.createDirectory(site);
        Anvil.Tag root=new Anvil.Tag(),fml=new Anvil.Tag(),registries=new Anvil.Tag();
        Anvil.Tag registry=new Anvil.Tag(),entry=new Anvil.Tag();
        root.put("FML",fml);fml.put("Registries",registries);registries.put("minecraft:blocks",registry);
        Anvil.Tag plant=new Anvil.Tag();plant.put("K","minecraft:double_plant");plant.put("V",2);
        registry.put("ids",Arrays.asList(entry,plant));
        entry.put("K","minecraft:stone");entry.put("V",1);
        WorldSource.Legacy source=new WorldSource.Legacy(save,root);
        Anvil.Tag chunk=new Anvil.Tag(),section=new Anvil.Tag();
        chunk.put("Sections",Collections.singletonList(section));
        byte[] blocks=new byte[4096];blocks[0]=1;
        section.put("Blocks",blocks);section.put("Y",4);
        WorldSource.State stone=source.decode(chunk).sections.get(4).blocks[0];
        Anvil.Tag top=new Anvil.Tag();byte[] upper=new byte[4096],a=new byte[2048],b=new byte[2048];
        blocks[3840]=2;upper[0]=2;a[1920]=2;b[0]=11;
        section.put("Data",a);top.put("Y",5);top.put("Blocks",upper);top.put("Data",b);
        chunk.put("Sections",Arrays.asList(top,section));
        if(!"2".equals(source.decode(chunk).sections.get(5).blocks[0].prop("lower")))
            throw new AssertionError("Plant species lost at section boundary");
        WorldSource.State actual=source.decode(chunk).sections.get(5).blocks[0];
        int code=source.states.entrySet().stream().filter(e->e.getValue()==actual)
            .findFirst().orElseThrow(AssertionError::new).getKey();
        WorldSource.Legacy receiver=new WorldSource.Legacy(save,root);
        if(code>=0||!receiver.predictedState(code).key.equals(actual.key)||
            !receiver.predictedState(16).key.equals(stone.key))throw new AssertionError("Prediction state lost");
        try{receiver.predictedState(Integer.MIN_VALUE);throw new AssertionError("Bad palette code");}
        catch(IOException expected){}
        try(Models models=new Models(Paths.get("."),"",source.version);
            Storage store=new Storage(site,models,settings)){
            Tile tile=new Tile(0,0,128,128);
            tile.face(0,64,0,2,models.resolve(stone).id,0);
            tile.encode();store.save(0,tile);store.commit();
            Files.write(Paths.get("first.json"),bytes(JSON.toJson(store.tiles.get(0))));
        }
    }
    static void modern(String client)throws Exception{
        WorldSource source=WorldSource.open(save);
        JsonObject original=parse(text(Files.readAllBytes(Paths.get("first.json"))));
        try(Models models=new Models(Paths.get("."),client,source.version);
            Storage store=new Storage(site,models,settings)){
            if(!original.equals(store.tiles.get(0)))throw new AssertionError("Legacy metadata changed");
            Tile tile=new Surface(source,models).render(0,0,128,128);
            store.save(0,tile);store.commit();
            for(Map.Entry<String,JsonElement> e:original.getAsJsonObject("files").entrySet())
                if(Published.read(site.resolve(e.getValue().getAsString())).length==0)
                    throw new AssertionError("Lost snapshot file");
        }
        try(Models models=new Models(Paths.get("."),client,source.version);
            Storage store=new Storage(site,models,settings)){
            JsonObject old=store.tiles.get(0);
            if(old.get("ymin").getAsInt()!=-64||old.get("ymax").getAsInt()!=320)
                throw new AssertionError("Signed heights lost on reopen");
            int count=models.rows.size();
            Tile tile=new Surface(source,models).render(0,0,128,128);
            store.save(0,tile);store.commit();
            if(!old.equals(store.tiles.get(0))||count!=models.rows.size())
                throw new AssertionError("Rebuild changed the tile or duplicated materials");
        }
        System.out.println("Upgrade and repeat render passed");
    }
    public static void main(String[] args)throws Exception{
        if(args.length==0)legacy();else modern(args[0]);
    }
}
