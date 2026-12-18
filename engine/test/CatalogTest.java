package local.maimap.engine;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

public final class CatalogTest {
    static void numericSharing()throws Exception{
        String json="[[0,0,0.0,-0,1e-12,1.2345678901234567,9007199254740993,true,null,\"0\",{\"v\":[0,1]}],[8]]";
        byte[] raw=bytes(json);
        ByteBuffer buf=buffer(raw.length+4);
        buf.putInt(raw.length).put(raw).rewind();
        JsonArray rows=StaticCatalog.header(buf,0,2,null,false);
        JsonArray values=rows.get(0).getAsJsonArray();
        if(!JSON.toJson(rows).equals(JSON.toJson(JsonParser.parseString(json)))||
           values.get(0)!=values.get(1)||values.get(0)==values.get(2)||
           values.get(0)!=values.get(10).getAsJsonObject().getAsJsonArray("v").get(0))
            throw new AssertionError("Numeric sharing changed model metadata");
    }
    static void startupIndex()throws Exception{
        Path dir=Files.createTempDirectory(Paths.get("."),"maimap-index"),file=dir.resolveSibling(dir.getFileName()+"-cache.mv");
        try{
            String a="models-"+hex(hash(bytes("a")))+".bin.gz",b="models-"+hex(hash(bytes("b")))+".bin.gz";
            JsonArray keys=new JsonArray();keys.add(a);keys.add(b);
            JsonObject model=obj("name","example:panel","source","forge","kind","captured","meta",3,
                "variants",obj("0",new int[][]{{1},{2}}));
            JsonArray full=new JsonArray();full.add(model);
            JsonArray rows=ArchiveCatalog.lookupRows(full);
            JsonObject row=rows.get(0).getAsJsonObject();
            if(row.has("variants")||!hex(hash(bytes(JSON.toJson(model)))).equals(str(row,"digest","")))
                throw new AssertionError("Geometry must be hashed before projection");
            byte[] projection=gzip(bytes("grid"));
            GridMaterials grid=new GridMaterials();
            ArchiveIndex index=new ArchiveIndex(dir,keys);
            index.put(a,rows,projection);index.save();
            index=new ArchiveIndex(dir,keys);
            if(!rows.equals(index.get(a,grid))||!Arrays.equals(projection,grid.get(a))||index.get(b,grid)!=null)
                throw new AssertionError("Wrong projection after restart or page change");
            index.put(b,rows,projection);index.save();
            byte[] data=MapStore.readFile(file,"projections");data[0]^=1;MapStore.writeFile(file,"projections",data);
            index=new ArchiveIndex(dir,keys);
            if(index.get(a,grid)!=null||!rows.equals(index.get(b,grid)))throw new AssertionError("Corruption isolation");
            index.put(a,rows,projection);index.save();
            keys.remove(1);
            index=new ArchiveIndex(dir,keys);
            if(!rows.equals(index.get(a,grid))||index.get(b,grid)!=null)throw new AssertionError("Repair or pruning");
        }finally{Files.deleteIfExists(file);Files.delete(dir);}
    }
    public static void main(String[] args)throws Exception{
        numericSharing();
        startupIndex();
        Tile tile=new Tile(0,0,32,16);
        for(int z=0;z<16;z++)for(int x=0;x<32;x++){
            tile.covered[z*128+x]=true;
            tile.face(x,62,z,2,0,90);
            if(x>=16)tile.face(x,63,z,6,1,7);
            if(x==0&&z==0)tile.face(x,63,z,2,2,13);
        }
        tile.encode();
        for(int step:new int[]{2,4,8,16}){
            ByteBuffer grid=ByteBuffer.wrap(unzip(tile.levels.get(step))).order(ByteOrder.LITTLE_ENDIAN);
            if(grid.getShort(11)!=90||grid.getShort(11+10*(16/step))!=0)
                throw new AssertionError("Grid must retain the winning top tint and ignore placement masks");
        }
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
        System.out.println("Verified indexed model projections and registry states");
    }
}
