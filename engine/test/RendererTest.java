package local.maimap.engine;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static local.maimap.engine.IO.*;

public class RendererTest {
    static void entry(ZipOutputStream zip,String file,String value)throws Exception{
        zip.putNextEntry(new ZipEntry("assets/example/"+file));
        zip.write(bytes(value));zip.closeEntry();
    }
    static void registry(Path root,Path jar)throws Exception{
        String id="01234567-89ab-cdef-0123-456789abcdef";
        Object[] quad={-1,id,new int[][]{{0,1,0},{1,1,0},{1,1,1},{0,1,1}},
            new int[][]{{0,0},{1,0},{1,1},{0,1}},true,0x0080ff};
        try(ZipOutputStream zip=new ZipOutputStream(Files.newOutputStream(root.resolve("maimap-models.zip")))){
            zip.putNextEntry(new ZipEntry("format"));zip.write(bytes("maimap-forge-1.12.2-v1"));zip.closeEntry();
            zip.putNextEntry(new ZipEntry("sprites/"+id+".png"));zip.write(bytes("sprite"));zip.closeEntry();
            ModelPacks.put(zip,"mods.tsv",bytes("example\t1.0\texample.jar\nother\t2.0\tother.jar\n"));
            ModelPacks.put(zip,"sprites/unused.png",bytes("unused"));
            ModelPacks.put(zip,"models/other/block/1.json",bytes(JSON.toJson(obj("name","other:block","meta",1,"solid",false,"quads",new Object[]{quad}))));
            ModelPacks.put(zip,"models/minecraft/tallgrass/1.json",bytes(JSON.toJson(obj("name","minecraft:tallgrass",
                "meta",1,"solid",false,"quads",new Object[]{quad,quad,quad,quad}))));
            zip.putNextEntry(new ZipEntry("models/example/frame/5.json"));
            zip.write(bytes(JSON.toJson(obj("name","example:frame","meta",5,"solid",false,"quads",new Object[]{quad}))));
            zip.closeEntry();
        }
        try(Models m=new Models(root,jar.toString(),"1.12.2")){
            SortedMap<String,String> props=new TreeMap<>();props.put("meta","5");
            Models.Material material=m.resolve(new WorldSource.State("example:frame",props));
            JsonObject row=m.rows.get(material.id);
            if(!"forge-registry".equals(str(row,"source",""))||material.solid||!"captured".equals(material.kind))
                throw new AssertionError("Forge precedence and opacity");
            JsonArray q=row.getAsJsonObject("variants").getAsJsonArray("0").get(0).getAsJsonArray();
            if(q.get(0).getAsInt()!=3||q.get(1).getAsInt()!=0||q.get(5).getAsJsonArray().get(2).getAsDouble()!=1)
                throw new AssertionError("Sprite and tint mapping");
            SortedMap<String,String> grass=new TreeMap<>();grass.put("meta","1");
            Models.Material plant=m.resolve(new WorldSource.State("minecraft:tallgrass",grass));
            if(plant.solid||!plant.model||m.rows.get(plant.id).getAsJsonObject("variants").getAsJsonArray("0").size()!=4)
                throw new AssertionError("Vanilla fallback must keep the baked plant geometry");
            if(m.registry.find("example:frame",6)!=null||m.registry.find("example:other",5)!=null)
                throw new AssertionError("Unrelated state matched");
        }
        Path base=root.resolve("maimap-models.zip"),packs=root.resolve("maimap-models");
        ModelPacks.export(base,packs,"example");
        try(ZipFile zip=new ZipFile(packs.resolve("example.zip").toFile())){
            if(zip.size()!=4||zip.getEntry("models/example/frame/5.json")==null||
               zip.getEntry("sprites/"+id+".png")==null||!text(ModelPacks.read(zip,"pack.json",4096)).contains("1.0"))
                throw new AssertionError("Unexpected registry pack contents");
        }
        try(Models m=new Models(root,jar.toString(),"1.12.2")){
            if(m.registry.find("other:block",1)==null||m.registry.find("example:frame",5)==null)
                throw new AssertionError("Exporting changed the active registry");
        }
        Files.delete(base);
        try(Models m=new Models(root,jar.toString(),"1.12.2")){
            if(m.registry!=null)throw new AssertionError("An offline export was loaded automatically");
        }
        Files.copy(packs.resolve("example.zip"),base);
        try(Models m=new Models(root,jar.toString(),"1.12.2")){
            if(m.registry.find("other:block",1)!=null||m.registry.find("example:frame",5)==null)
                throw new AssertionError("Namespace pack did not stand alone");
        }
        List<int[]> faces=new ArrayList<>();
        faces.add(new int[]{4,70,4,2,3,1,0,0});
        faces.add(new int[]{4,70,4,5,3,1,0,0});
        faces.add(new int[]{4,69,4,6,1,1,1,19});
        BitSet models=new BitSet();models.set(0);
        ArchiveUpdates.convertInstances(faces,models);
        List<int[]> rows=Detail.read(unzip(ArchiveUpdates.legacyRows(Tile.rawDetail(faces))));
        if(rows.size()!=4||rows.get(0)[7]!=19||rows.get(3)[0]!=6||rows.get(3)[3]!=6)
            throw new AssertionError("Archive instances or existing capture changed");
    }
    static void tracks()throws Exception{
        TrackPlacements tracks=new TrackPlacements();
        Tile t=new Tile(-16,-128,128,128);
        WorldSource.State state=new WorldSource.State("example:path",new TreeMap<>());
        for(int x=0;x<128;x++){
            tracks.put(x,80,127,42,state.name);
            if(!tracks.emit(t,x,80,127,state,null))throw new AssertionError("Lost track instance");
            t.face(x,60,127,2,93,7);
        }
        if(tracks.emit(t,0,80,127,new WorldSource.State("example:replacement",new TreeMap<>()),null)
            ||tracks.emit(t,0,79,127,state,null))throw new AssertionError("Ghost track");
        t.resampleTops(i->i==0);
        if(t.observed.size()!=128||t.tops[16383]!=2||t.heights[16383]!=60)
            throw new AssertionError("Track became solid terrain");
        List<int[]> rows=Detail.read(unzip(ArchiveUpdates.legacyRows(Tile.rawDetail(t.rectangles()))));
        if(rows.stream().filter(r->r[3]==6).count()!=128)throw new AssertionError("Track instances merged");
    }
    public static void main(String[] args)throws Exception{
        tracks();
        Object[] planeA={0,0,new int[][]{{0,0,0},{0,1,0},{1,1,1},{1,0,1}}};
        Object[] planeB={0,0,new int[][]{{1,0,0},{1,1,0},{0,1,1},{0,0,1}}};
        if(!Models.crossed(obj("quads",new Object[]{planeA,planeA,planeB,planeB}))||
            Models.crossed(obj("quads",new Object[]{planeA,planeA,planeA,planeA})))
            throw new AssertionError("Only crossed vertical sprites should yield to the ground in grids");
        Path root=Files.createTempDirectory(Paths.get("."),"model-test"),folder=Files.createDirectory(root.resolve("rendered"));
        Path jar=root.resolve("pack.jar");
        try(ZipOutputStream zip=new ZipOutputStream(Files.newOutputStream(jar))){
            entry(zip,"blockstates/frame.json","{\"variants\":{\"normal\":{\"model\":\"example:parts/frame\"}}}");
            entry(zip,"models/block/parts/frame.json","{\"textures\":{\"particle\":\"example:blocks/a\"},\"elements\":[]}");
            entry(zip,"textures/blocks/a.png","test");
        }
        try(Models m=new Models(root,jar.toString(),"1.12.2")){
            WorldSource.Chunk c=new WorldSource.Chunk(null,Collections.emptyList());
            WorldSource.Section section=new WorldSource.Section(new Anvil.Tag());
            SortedMap<String,String> props=new TreeMap<>();props.put("meta","5");
            WorldSource.State state=new WorldSource.State("example:frame",props);
            for(int i=0;i<4;i++)section.blocks[i]=state;
            c.sections.put(4,section);
            if(!"particle".equals(str(m.rows.get(m.resolve(state).id),"source","")))throw new AssertionError("Nested model path");
            RenderSamples samples=new RenderSamples(root,m);
            String file="0123456789abcdef0123456789abcdef.png";
            Files.write(folder.resolve(file),bytes("texture"));
            JsonArray quads=JsonParser.parseString("[[2,\""+file+"\",[[0,1,0],[1,1,0],[1,1,1],[0,1,1]],[[0,0],[1,0],[1,1],[0,1]],false]]").getAsJsonArray();
            Object[] rows={
                new Object[]{16384,"example:frame",5,quads},
                new Object[]{16385,"example:frame",5,new JsonArray()},
                new Object[]{16386,"example:frame",6,quads},
                new Object[]{16387,"example:other",5,quads},
                new Object[]{16388,"example:frame",5,quads}
            };
            Files.write(folder.resolve("-1_2.json.gz"),gzip(bytes(JSON.toJson(rows))));
            Map<Integer,Models.Material> result=samples.resolve(-1,2,c);
            if(result.size()!=2||!"captured".equals(result.get(16384).kind)||result.get(16385)!=RenderSamples.EMPTY)
                throw new AssertionError("Position, metadata or empty-model handling");
            if(!samples.resolve(1,2,c).isEmpty())throw new AssertionError("Unexpected sample");
            // Same saved block, different texture after a client-side configuration update.
            Path page=folder.resolve("-1_2.json.gz");
            java.nio.file.attribute.FileTime previous=Files.getLastModifiedTime(page);
            String other="ffffffffffffffffffffffffffffffff.png";
            Files.write(folder.resolve(other),bytes("other"));
            Files.write(page,gzip(bytes(JSON.toJson(rows).replace(file,other))));
            Files.setLastModifiedTime(page,previous);
            samples.invalidate(-1,2);
            int oldId=result.get(16384).id;
            result=samples.resolve(-1,2,c);
            if(result.get(16384).id==oldId||result.get(16385)!=RenderSamples.EMPTY)
                throw new AssertionError("Stale texture after recapture at unchanged metadata");
            // Place a fake chunk at the left edge of a tile with an unaligned origin.
            Files.createDirectories(root.resolve("region"));
            try(java.io.RandomAccessFile f=new java.io.RandomAccessFile(Anvil.region(root,-1,2).toFile(),"rw")){
                f.seek(4*(31+2*32));f.writeInt(513);
                f.seek(8192);f.writeInt(27);f.writeByte(3);
                f.writeByte(10);f.writeUTF("");
                f.writeByte(3);f.writeUTF("xPos");f.writeInt(-1);
                f.writeByte(3);f.writeUTF("zPos");f.writeInt(2);
                f.writeByte(0);
            }
            WorldSource world=new WorldSource(root,new Anvil.Tag(),"1.12.2",0,256){
                Chunk decode(Anvil.Tag ignored){return c;}
            };
            Surface surface=new Surface(world,m);surface.samples=samples;
            Tile tile=surface.extract(-17,31,4,4);
            int pos=64*16384+128+1;
            if(tile.observed.size()!=2||!Objects.equals(tile.observed.get(pos),result.get(16384).id)
                    ||!Objects.equals(tile.observed.get(pos+1),-1))throw new AssertionError("Sample position shifted by terrain border");
        }
        JsonObject sprite=parse("{\"variants\":{\"0\":[[4,1,[],[],true,null,null,[[0.5,0.5,0.5],[[0,0],[1,0],[1,1],[0,1]]]] ]}}");
        if(!ArchiveCatalog.isBillboard(sprite))throw new AssertionError("Centered sprite not recognized");
        JsonArray face=sprite.getAsJsonObject("variants").getAsJsonArray("0").get(0).getAsJsonArray();
        JsonArray frozen=JsonParser.parseString("[4,2,[[0,0,0.5],[1,0,0.5],[1,1,0.5],[0,1,0.5]],[]]").getAsJsonArray();
        if(!ArchiveCatalog.sameSprite(face,frozen))throw new AssertionError("Lost camera-facing sprite");
        frozen.get(2).getAsJsonArray().get(1).getAsJsonArray().set(0,new JsonPrimitive(2));
        if(ArchiveCatalog.sameSprite(face,frozen))throw new AssertionError("Incompatible geometry merged");
        face.get(7).getAsJsonArray().get(0).getAsJsonArray().set(0,new JsonPrimitive(3));
        if(ArchiveCatalog.isBillboard(sprite))throw new AssertionError("Position-specific sprite generalized");
        face.remove(7);
        if(ArchiveCatalog.isBillboard(sprite))throw new AssertionError("Ordinary quad generalized");
        registry(root,jar);
        System.out.println("Renderer sample and registry checks passed");
    }
}
