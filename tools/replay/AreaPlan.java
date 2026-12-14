package local.maimap.engine;

import java.nio.file.*;
import java.io.*;
import java.util.*;
import static local.maimap.engine.WorldSource.*;
import local.maimap.engine.Anvil.Tag;

/** All saved tile entities, including hidden multiblock controllers, plus join-sensitive states. */
public final class AreaPlan {
    static boolean joinSensitive(String registry){
        String name=registry.substring(registry.indexOf(':')+1);
        return name.matches(".*(pane|window|fence|door|iron_bars|railing|handrail|street_?light).*");
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=5)throw new IllegalArgumentException("Expected WORLD X Z RADIUS NEW_QUEUE");
        Path world=Paths.get(args[0]);
        int x=Integer.parseInt(args[1]),z=Integer.parseInt(args[2]),radius=Integer.parseInt(args[3]);
        if(radius<0||radius>4096)throw new IllegalArgumentException("Radius outside 0..4096");
        WorldSource.Legacy source=(WorldSource.Legacy)WorldSource.open(world);
        Set<Integer> joins=new HashSet<>();
        for(Map.Entry<Integer,String> e:source.ids.entrySet()){
            if(joinSensitive(e.getValue()))joins.add(e.getKey());
        }
        int chunks=0,selected=0,count=0;
        try(BufferedWriter out=Files.newBufferedWriter(Paths.get(args[4]),StandardOpenOption.CREATE_NEW)){
            for(int cx=(x-radius)>>4;cx<=(x+radius)>>4;cx++)for(int cz=(z-radius)>>4;cz<=(z+radius)>>4;cz++){
                Tag root=Anvil.chunk(world,cx,cz);
                if(root==null)continue;
                Tag level=root.tag("Level");
                if(level.number("xPos",Integer.MIN_VALUE)!=cx||level.number("zPos",Integer.MIN_VALUE)!=cz)
                    throw new IOException("Mismatched chunk");
                chunks++;
                BitSet set=new BitSet();
                for(Tag t:level.<Tag>list("TileEntities")){
                    int a=t.number("x",Integer.MIN_VALUE),b=t.number("z",Integer.MIN_VALUE),y=t.number("y",-1);
                    if(a>>4==cx&&b>>4==cz&&y>=0&&y<256)set.set((y<<8)|((b&15)<<4)|(a&15));
                }
                for(Tag section:level.<Tag>list("Sections")){
                    byte[] blocks=(byte[])section.get("Blocks"),add=(byte[])section.get("Add"),more=(byte[])section.get("Add2");
                    if(blocks==null)continue;
                    int base=section.number("Y",0)<<12;
                    for(int i=0;i<4096;i++){
                        int id=(blocks[i]&255)+(nibble(add,i)<<8)+(nibble(more,i)<<12);
                        if(joins.contains(id))set.set(base+i);
                    }
                }
                if(set.isEmpty())continue;
                out.write(cx+" "+cz);
                for(int p=set.nextSetBit(0);p>=0;p=set.nextSetBit(p+1))out.write(" "+p);
                count+=set.cardinality();selected++;out.newLine();
            }
        }
        System.out.println(chunks+" saved chunks, "+count+" placements in "+selected+" chunks");
    }
}
