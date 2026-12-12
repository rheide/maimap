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
    public static void main(String[] args)throws Exception{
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
            System.out.println("Renderer sample checks passed");
        }
    }
}
