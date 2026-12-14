package local.maimap.engine;
import java.io.*;
import java.nio.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

public final class CatalogTest {
    static byte[] catalog(List<JsonObject> rows,byte[] light){
        byte[] json=bytes(JSON.toJson(Arrays.asList(rows,new int[][]{{2,4},{3,6}})));
        return ByteBuffer.allocate(8+json.length+light.length).order(ByteOrder.LITTLE_ENDIAN)
                .put(bytes("MC01")).putInt(json.length).put(json).put(light).array();
    }
    public static void main(String[] args)throws Exception{
        Anvil.Tag root=new Anvil.Tag(),fml=new Anvil.Tag(),registries=new Anvil.Tag(),registry=new Anvil.Tag();
        root.put("FML",fml);fml.put("Registries",registries);registries.put("minecraft:blocks",registry);
        Anvil.Tag valid=new Anvil.Tag(),removed=new Anvil.Tag();
        valid.put("K","example:no_texture");valid.put("V",1);
        removed.put("K","example:old");removed.put("V",2);
        Anvil.Tag pane=new Anvil.Tag();pane.put("K","minecraft:stained_glass_pane");pane.put("V",3);
        registry.put("ids",Arrays.asList(valid,removed,pane));registry.put("dummied",Arrays.asList("example:old"));
        WorldSource.Legacy source=new WorldSource.Legacy(java.nio.file.Paths.get("."),root);
        if(source.resolve(16)==null||source.resolve(32)!=null||source.resolve(0xfffff)!=null)
            throw new AssertionError("Forge dummy or unregistered state did not match air");
        RenderSamples.Entry entry=new RenderSamples.Entry();
        entry.name="minecraft:stained_glass_pane";entry.meta=11;
        if(!RenderSamples.matches(entry,source.resolve(3*16+11),source)||
           RenderSamples.matches(entry,source.resolve(3*16+12),source)||
           RenderSamples.matches(entry,source.resolve(16+11),source))
            throw new AssertionError("Saved registry name and metadata must select the captured pane");
        if(!ArchiveUpdates.unregistered("unknown:id_65535",source.ids)||
           ArchiveUpdates.unregistered("unknown:block_1",source.ids)||
           ArchiveUpdates.unregistered("example:no_texture",source.ids))
            throw new AssertionError("Archive placeholder removal must respect the saved registry");
        byte[] grid={'L',8,4,64,2,0,24,0,68,3,0,21,0,63,1,0,12,0,0,0,0,0,0,
                     0,0,1,3,4,1,0,0,0, 0,0,2,4,5,2,0,6,0};
        if(!Arrays.equals(ArchiveUpdates.remapGrid(grid,new int[]{0,-1,1}),
            new byte[]{'L',8,4,0,0,0,0,0,68,2,0,21,0,63,1,0,12,0,0,0,0,0,0, 0,0,2,4,5,1,0,6,0}))
            throw new AssertionError("Overview must use the repaired palette");
        byte[] light=new byte[190000];new Random(17).nextBytes(light);
        List<JsonObject> rows=new ArrayList<>();
        rows.add(obj("name","brackets ][] and "+(char)34+" and "+(char)92+" ]","geometry",new int[]{1,2}));
        byte[] original=gzip(catalog(rows,light)),current=original;
        ArchiveCatalog.Splice splice=new ArchiveCatalog.Splice();
        for(int i=0;i<24;i++){
            if(i==9)splice=new ArchiveCatalog.Splice();
            if(i==15){current=original;rows.subList(1,rows.size()).clear();}
            JsonObject row=obj("name","state "+i,"variants",new int[][]{{0,1},{4,5}});
            rows.add(row);
            current=splice.append(current,Collections.singletonList(row));
            if(!Arrays.equals(unzip(current),catalog(rows,light)))throw new AssertionError("Invalid append "+i);
        }
        System.out.println("Verified incremental model catalog, reload and rollback");
    }
}
