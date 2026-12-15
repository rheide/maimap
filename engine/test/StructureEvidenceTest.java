package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.zip.*;
import static local.maimap.engine.Anvil.Tag;
import static local.maimap.engine.Fixture.tag;

/** A real Anvil boundary, a complete portal, and a later save removing a frame. */
public final class StructureEvidenceTest {
    static void write(Path region,int cx,boolean complete)throws IOException{
        byte[] ids=new byte[4096];
        for(int x=-2;x<=2;x++)for(int z=-2;z<=2;z++){
            if((16+x)>>4!=cx||Math.max(Math.abs(x),Math.abs(z))!=2||Math.min(Math.abs(x),Math.abs(z))==2)continue;
            if(complete||x!=2||z!=0)ids[256+(8+z)*16+((16+x)&15)]=1;
        }
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(DataOutputStream out=new DataOutputStream(new DeflaterOutputStream(bytes))){
            tag(out,10,"");tag(out,10,"Level");tag(out,3,"xPos");out.writeInt(cx);tag(out,3,"zPos");out.writeInt(0);
            tag(out,9,"Sections");out.writeByte(10);out.writeInt(1);
            tag(out,1,"Y");out.writeByte(2);tag(out,7,"Blocks");out.writeInt(ids.length);out.write(ids);
            tag(out,7,"Data");out.writeInt(2048);out.write(new byte[2048]);
            out.writeByte(0);out.writeByte(0);out.writeByte(0);
        }
        try(RandomAccessFile file=new RandomAccessFile(region.toFile(),"rw")){
            file.setLength(16384);file.seek(cx*4);file.writeInt((2+cx)*256+1);file.seek((2+cx)*4096);
            file.writeInt(bytes.size()+1);file.writeByte(2);file.write(bytes.toByteArray());
        }
    }
    public static void main(String[] args)throws Exception{
        Path root=Files.createTempDirectory(Paths.get("."),"evidence");
        Path region=Files.createDirectory(root.resolve("region")).resolve("r.0.0.mca");
        Tag data=new Tag(),fml=new Tag(),registries=new Tag(),blocks=new Tag(),frame=new Tag();
        data.put("FML",fml);fml.put("Registries",registries);registries.put("minecraft:blocks",blocks);
        frame.put("K","minecraft:end_portal_frame");frame.put("V",1);blocks.put("ids",Collections.singletonList(frame));
        Structures index=new Structures(root);index.source=new WorldSource.Legacy(root,data);
        Tag start=new Tag(),room=new Tag();
        start.put("ChunkX",0);start.put("ChunkZ",0);start.put("BB",new int[]{0,10,0,60,60,40});
        room.put("id","SHPR");room.put("BB",new int[]{10,28,2,20,38,12});
        start.put("Children",Collections.singletonList(room));
        Structures.Point p=Structures.point("Stronghold",start);
        index.add(p);index.verifyBatch();
        if(p.verified||Files.exists(region))throw new AssertionError("Invented terrain");
        write(region,0,true);write(region,1,true);index.nextRevision=0;index.verifyBatch();
        if(!p.verified||p.x!=16||p.y!=33||p.z!=8)throw new AssertionError("Missed portal across boundary");
        long time=Files.getLastModifiedTime(region).toMillis();
        write(region,1,false);Files.setLastModifiedTime(region,FileTime.fromMillis(time+2000));
        index.nextRevision=0;index.verifyBatch();
        if(p.verified||p.x!=30||p.z!=20)throw new AssertionError("Stale portal after terrain change");
        System.out.println("Saved-only portal evidence and invalidation passed");
    }
}
