package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static local.maimap.engine.IO.*;

/** Small on-disk 1.21.1 save. Use a new directory, never an existing Minecraft save. */
public class Fixture {
    static void tag(DataOutputStream out,int type,String name)throws IOException{
        out.writeByte(type);out.writeUTF(name);
    }
    static void string(DataOutputStream out,String name,String value)throws IOException{
        tag(out,8,name);out.writeUTF(value);
    }
    static void entry(DataOutputStream out,String name,String... props)throws IOException{
        string(out,"Name","minecraft:"+name);
        tag(out,10,"Properties");
        for(int i=0;i<props.length;i+=2)string(out,props[i],props[i+1]);
        out.writeByte(0);out.writeByte(0);
    }
    static void section(DataOutputStream out,int sy)throws IOException{
        tag(out,1,"Y");out.writeByte(sy);
        tag(out,10,"block_states");
        tag(out,9,"palette");out.writeByte(10);out.writeInt(7);
        entry(out,"air");entry(out,"stone");
        entry(out,"oak_stairs","facing","west","half","bottom","shape","straight","waterlogged","true");
        entry(out,"glass_pane","north","false","south","false","east","true","west","false");
        entry(out,"glass_pane","north","false","south","false","east","false","west","true");
        entry(out,"water","level","0");entry(out,"kelp_plant");
        tag(out,12,"data");out.writeInt(256);
        for(int i=0;i<256;i++){
            long row=0;
            if(sy==-4&&i<16)row=0x1111111111111111L;
            if(sy==-4&&i==22)row=0x43200000L;
            if(sy==-4&&i==25)row=0x5650000L;
            if(sy==-4&&i==26)row=0x5550000L;
            if(sy==-4&&i==41)row=0x5550000L;
            if(sy==-4&&i==23)row=0x500000L;
            if(sy==-4&&i==80)row=0x100000L;
            if(sy==19&&i>=240&&i<244)row=0x1111L;
            out.writeLong(row);
        }
        out.writeByte(0);
        tag(out,10,"biomes");
        tag(out,9,"palette");out.writeByte(8);out.writeInt(2);
        out.writeUTF("minecraft:plains");out.writeUTF("minecraft:swamp");
        tag(out,12,"data");out.writeInt(1);out.writeLong(0xccccccccccccccccL);
        out.writeByte(0);out.writeByte(0);
    }
    public static void main(String[] args)throws Exception{
        Path world=Files.createDirectory(Paths.get("world"));
        Files.createDirectory(world.resolve("region"));
        try(DataOutputStream out=new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(world.resolve("level.dat"))))){
            tag(out,10,"");tag(out,10,"Data");tag(out,3,"DataVersion");out.writeInt(3955);
            tag(out,10,"WorldGenSettings");tag(out,4,"seed");out.writeLong(42);out.writeByte(0);
            out.writeByte(0);out.writeByte(0);
        }
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(DataOutputStream out=new DataOutputStream(new DeflaterOutputStream(bytes))){
            tag(out,10,"");tag(out,3,"xPos");out.writeInt(0);tag(out,3,"zPos");out.writeInt(0);
            string(out,"Status","minecraft:full");
            tag(out,9,"sections");out.writeByte(10);out.writeInt(2);
            section(out,-4);section(out,19);out.writeByte(0);
        }
        try(RandomAccessFile file=new RandomAccessFile(world.resolve("region/r.0.0.mca").toFile(),"rw")){
            file.setLength(12288);file.writeInt(513);file.seek(8192);
            file.writeInt(bytes.size()+1);file.writeByte(2);file.write(bytes.toByteArray());
        }
        WorldSource source=WorldSource.open(world);
        if(source.read(1,0)!=null)throw new AssertionError("Invented an absent chunk");
        if(!"minecraft:swamp".equals(source.read(0,0).sections.get(-4).biomes[2]))throw new AssertionError("Bad biome");
        try(Models m=new Models(Paths.get("."),args[0],source.version)){
            Tile tile=new Surface(source,m).extract(0,0,16,16);
            if(!tile.spans.containsKey(0))throw new AssertionError("Missing short overhang");
            boolean plant=false;
            for(int[] r:tile.rows){
                if(r[0]==5&&r[1]==-63&&r[2]==9&&r[3]==6)plant=true;
                if(r[0]==4&&r[1]==-63&&r[2]==9&&r[3]==0||
                   r[0]==6&&r[1]==-63&&r[2]==9&&r[3]==1||
                   r[0]==5&&r[1]==-62&&r[2]==9&&r[3]==3||
                   r[0]==5&&r[1]==-63&&r[2]==9&&r[3]==2||
                   r[0]==5&&r[1]==-63&&r[2]==7&&r[3]==5)
                    throw new AssertionError("Internal water face "+Arrays.toString(r));
            }
            if(!plant)throw new AssertionError("Missing plant");
            tile.encode();
            if(tile.min!=-64||tile.max!=319)throw new AssertionError("Missing height extremes");
            if(m.rows.stream().filter(r->r.has("quads")).count()!=4)throw new AssertionError(m.rows);
            for(com.google.gson.JsonObject row:m.rows)
                if(row.getAsJsonArray("faces").get(2).getAsInt()<0)throw new AssertionError(row);
            for(int step:new int[]{2,4}){
                byte[] grid=unzip(tile.levels.get(step));
                java.nio.ByteBuffer b=java.nio.ByteBuffer.wrap(grid).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                if(grid[0]!='G'||b.getInt(3)!=319||b.getInt(3+10*(12/step))!=-64)throw new AssertionError("LOD");
            }
            if(unzip(tile.levels.get(1))[0]!='J')throw new AssertionError("Detail");
            System.out.println("Fixture passed with "+m.images.size()+" sprites and "+m.rows.size()+" models");
        }
        checkNearby(source,args[0]);
    }
    static void checkNearby(WorldSource source,String client)throws Exception{
        Engine app=new Engine(new String[]{"dataDir=nearby-test","playerRadius=8","webEnabled=false","historyEnabled=false"});
        Files.createDirectories(app.site);
        Files.createDirectories(app.bridge);
        try(Models m=new Models(Paths.get("."),client,source.version);
            Storage db=new Storage(app.site,m,obj("world","test"))){
            app.surface=new Surface(source,m);
            app.store=db;
            // One saved chunk straddles four map tiles outside the initial bounds.
            app.x=app.z=4104;app.size=128;app.cols=1;
            Files.write(app.nearby.signal,bytes("-1000\t-1000\n"));
            app.nearby.expand();
            if(!db.tiles.isEmpty())throw new AssertionError("Rendered nonexistent chunks");
            Files.write(app.nearby.signal,bytes("0\t0\n0\t0\n-1000\t-1000\n"));
            app.nearby.expand();
            int columns=db.tiles.values().stream().mapToInt(t->num(t,"columns")).sum();
            if(columns!=256||db.tiles.size()!=4)throw new AssertionError("Expected one full chunk, got "+columns);
            for(com.google.gson.JsonObject t:db.tiles.values())
                if(app.nearby.missing(t,num(t,"x"),num(t,"z")))throw new AssertionError("Repeated complete chunk");
            Set<Integer> dirty=new HashSet<>();
            app.nearby.dirty(-app.x,-app.z,dirty);
            if(!dirty.equals(db.tiles.keySet()))throw new AssertionError("Save missed expanded tiles");
            app.areas.request("render 8 8 4097");
            if(app.areas.pending())throw new AssertionError("Unbounded area");
            app.areas.request("render 8 8 10");
            app.areas.request("fill 8 8 4096");
            app.areas.batch(app,null);
            if(app.areas.pending()||db.tiles.size()!=4)throw new AssertionError("Second job replaced the first");
            app.areas.request("fill 200000 200000 0");
            app.areas.batch(app,null);
            if(db.tiles.size()!=4||Files.exists(Anvil.region(app.save,12500,12500)))throw new AssertionError("Generated missing terrain");
            app.areas.request("render 0 0 4096");
            app.areas.request("cancel");
            app.areas.batch(app,null);
            if(app.areas.pending())throw new AssertionError("Cancellation failed");
            int replaced=dirty.iterator().next();
            db.save(replaced,null);
            app.areas.request("fill 8 8 16");
            app.areas.batch(app,null);
            if(!db.tiles.keySet().equals(dirty))throw new AssertionError("Fill did not restore missing tile");
            app.render(dirty);
            app.publish();
            System.out.println("Nearby saved-only coverage and update checks passed");
        }finally{app.pool.shutdownNow();app.web.close();}
    }
}
