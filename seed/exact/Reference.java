package local.maimap.engine;

import java.io.*;
import java.nio.file.*;

/** Dump one bedrock mask per column in chunk, then block order. Saved chunks only. */
public final class Reference {
    public static void main(String[] args)throws Exception{
        WorldSource world=WorldSource.open(Paths.get(args[0]));
        if(!"1.21.1".equals(world.version))throw new IOException("Expected Java 1.21.1");
        int x=Integer.parseInt(args[1]),z=Integer.parseInt(args[2]),size=Integer.parseInt(args[3]);
        try(OutputStream out=new BufferedOutputStream(System.out)){
            for(int j=z;j<z+size;j++)for(int i=x;i<x+size;i++){
                WorldSource.Chunk chunk=world.read(i,j);
                if(chunk==null)throw new IOException("Missing chunk "+i+","+j);
                WorldSource.Section section=chunk.sections.get(-4);
                for(int col=0;col<256;col++){
                    int mask=0;
                    for(int y=0;y<5;y++){
                        WorldSource.State state=section.blocks[col+256*y];
                        if(state!=null&&"minecraft:bedrock".equals(state.name))mask|=1<<y;
                    }
                    out.write(mask);
                }
            }
        }
    }
}
