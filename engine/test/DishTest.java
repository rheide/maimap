package local.maimap.engine;

import java.nio.file.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Cross-chunk 15^3 assembly. Inspect merged rectangles, not just block origins. */
public final class DishTest {
    public static void main(String[] args)throws Exception{
        StaticExport crop=new StaticExport(Paths.get(args[0]),null,new String[]{"","","5847","-14106","64"});
        StaticCatalog catalog=new StaticCatalog(crop,crop.map.getAsJsonObject("catalogFiles"));
        int cores=0;
        for(JsonElement entry:crop.scene.getAsJsonArray("tiles")){
            JsonObject t=entry.getAsJsonObject();
            byte[] bytes=unzip(crop.asset(t.getAsJsonObject("files").get("1").getAsString()));
            for(int[] r:Detail.read(bytes)){
                int x=num(t,"x")+r[0],y=r[1],z=num(t,"z")+r[2],f=r[3];
                int right=x+(f<2?0:r[4]-1),top=y+(f==2||f==3?0:r[5]-1),back=z+(f<2?r[4]-1:f<4?r[5]-1:0);
                if(x>5854||right<5840||y>102||top<88||z> -14099||back< -14113)continue;
                if(f!=6||x!=5840||y!=88||z!= -14113)
                    throw new AssertionError("Obscuring geometry at "+x+","+y+","+z);
                int id=t.getAsJsonArray("palette").get(r[6]).getAsInt();
                JsonObject model=AssemblyTest.row(catalog,id);
                if(!"captured".equals(str(model,"kind","")))throw new AssertionError("Fallback controller");
                if(model.has("geometryRef"))model=AssemblyTest.row(catalog,num(model,"geometryRef"));
                JsonArray faces=model.getAsJsonObject("variants").getAsJsonArray(""+r[7]);
                double[] lo={100,100,100},hi={-100,-100,-100};
                for(JsonElement face:faces)for(JsonElement v:face.getAsJsonArray().get(2).getAsJsonArray())
                    for(int i=0;i<3;i++){
                        double q=v.getAsJsonArray().get(i).getAsDouble();
                        lo[i]=Math.min(lo[i],q);hi[i]=Math.max(hi[i],q);
                    }
                if(faces.size()<50||hi[0]-lo[0]<10||hi[1]-lo[1]<8||hi[2]-lo[2]<10)
                    throw new AssertionError("Missing dish geometry: "+faces.size());
                cores++;
            }
        }
        if(cores!=1)throw new AssertionError("Expected one dish, found "+cores);
        System.out.println("Verified dish and 3374 clear supports across two chunks");
    }
}
