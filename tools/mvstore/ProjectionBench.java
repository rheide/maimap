package local.maimap.engine;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;
public class ProjectionBench {
    public static void main(String[] args)throws Exception{
        for(String folder:args){
            Path site=Paths.get(folder);
            LiveIndex index=new LiveIndex(site);
            long start=System.nanoTime();
            byte[] bytes=index.page();
            long elapsed=System.nanoTime()-start;
            start=System.nanoTime();
            for(int i=0;i<50;i++)if(bytes!=index.page())throw new AssertionError();
            System.out.printf("%s projection %.1f ms cached %.3f ms %s%n",folder,elapsed/1e6,(System.nanoTime()-start)/5e7,hex(hash(bytes)));
            Published.close(site);
        }
    }
}
