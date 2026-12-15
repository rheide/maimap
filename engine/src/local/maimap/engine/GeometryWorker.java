package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import static local.maimap.engine.IO.*;

/** Single isolated, demand-driven cache worker. Only accepts published map inputs. */
public final class GeometryWorker {
    private final Path site;
    private MeshCatalog catalog;

    GeometryWorker(Path site){this.site=site;}

    String configure(String json){
        catalog=new MeshCatalog(site,parse(json));
        return catalog.digest();
    }

    byte[] generate(String job)throws IOException{
        MeshTerrain tile=new MeshTerrain(catalog,parse(job));
        return new MeshBuilder(catalog).build(tile);
    }

    public static void main(String[] args)throws Exception{
        Thread.currentThread().setPriority(Thread.MIN_PRIORITY);
        GeometryWorker worker=new GeometryWorker(Paths.get(args[0]));
        DataInputStream in=new DataInputStream(new BufferedInputStream(System.in));
        DataOutputStream out=new DataOutputStream(new BufferedOutputStream(System.out));
        for(int type;(type=in.read())!=-1;){
            int n=in.readInt();
            if(n<0||n>16777216)return;
            byte[] input=new byte[n];in.readFully(input);
            byte[] payload;
            try{
                payload=type==0?bytes(worker.configure(text(input))):worker.generate(text(input));
            }catch(Exception e){
                System.err.println("[MaiMap] Geometry skipped: "+e.getClass().getSimpleName());
                payload=new byte[0];
            }
            out.writeInt(payload.length);out.write(payload);out.flush();
        }
    }
}
