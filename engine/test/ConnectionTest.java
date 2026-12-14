package local.maimap.engine;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** A named model can still be disconnected. Check actual extents along each run. */
public final class ConnectionTest {
    public static void main(String[] args)throws Exception{
        StaticExport crop=new StaticExport(Paths.get(args[0]),null,new String[]{"","","2690","-13155","64"});
        StaticCatalog catalog=new StaticCatalog(crop,crop.map.getAsJsonObject("catalogFiles"));
        Set<String> seen=new HashSet<>();
        for(JsonElement entry:crop.scene.getAsJsonArray("tiles")){
            JsonObject t=entry.getAsJsonObject();
            byte[] bytes=unzip(crop.asset(t.getAsJsonObject("files").get("1").getAsString()));
            for(int[] r:Detail.read(bytes)){
                int x=num(t,"x")+r[0],y=r[1],z=num(t,"z")+r[2];
                boolean fluid=x==2687&&y==91&&z>=-13168&&z<=-13165;
                boolean energy=x>=2700&&x<=2702&&y==73&&z==-13143;
                if(!fluid&&!energy)continue;
                int id=t.getAsJsonArray("palette").get(r[6]).getAsInt();
                JsonObject model=AssemblyTest.row(catalog,id);
                if(model.has("geometryRef"))model=AssemblyTest.row(catalog,num(model,"geometryRef"));
                JsonArray faces=model.getAsJsonObject("variants").getAsJsonArray(""+r[7]);
                double lo=1,hi=0;
                for(JsonElement f:faces)for(JsonElement v:f.getAsJsonArray().get(2).getAsJsonArray()){
                    double q=v.getAsJsonArray().get(fluid?2:0).getAsDouble();
                    lo=Math.min(lo,q);hi=Math.max(hi,q);
                }
                String key=x+" "+y+" "+z;
                if(lo>.001||hi<.999)throw new AssertionError("Disconnected at "+key);
                seen.add(key);
            }
        }
        if(seen.size()!=7)throw new AssertionError("Incomplete runs "+seen);
        System.out.println("Verified both connected runs across seven placements");
    }
}
