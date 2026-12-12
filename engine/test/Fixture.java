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
        tag(out,9,"palette");out.writeByte(10);out.writeInt(5);
        entry(out,"air");entry(out,"stone");
        entry(out,"oak_stairs","facing","west","half","bottom","shape","straight","waterlogged","true");
        entry(out,"glass_pane","north","false","south","false","east","true","west","false");
        entry(out,"glass_pane","north","false","south","false","east","false","west","true");
        tag(out,12,"data");out.writeInt(256);
        for(int i=0;i<256;i++){
            long row=0;
            if(sy==-4&&i<16)row=0x1111111111111111L;
            if(sy==-4&&i==22)row=0x43200000L;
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
            Tile tile=new Surface(source,m).render(0,0,16,16);
            if(tile.min!=-64||tile.max!=319)throw new AssertionError("Missing height extremes");
            if(m.rows.stream().filter(r->r.has("quads")).count()!=3)throw new AssertionError(m.rows);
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
    }
}
