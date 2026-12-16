package local.maimap.engine;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** A named model can still be disconnected. Check actual extents along each run. */
public final class ConnectionTest {
    public static void main(String[] args)throws Exception{
        check(Paths.get(args[0]),2690,-13155,7);
        check(Paths.get(args[0]),2650,-13540,43);
    }
    static void check(Path site,int centerX,int centerZ,int expected)throws Exception{
        StaticExport crop=new StaticExport(site,null,new String[]{"","",String.valueOf(centerX),String.valueOf(centerZ),"96"});
        StaticCatalog catalog=new StaticCatalog(crop,crop.map.getAsJsonObject("catalogFiles"));
        Set<String> seen=new HashSet<>();
        for(JsonElement entry:crop.scene.getAsJsonArray("tiles")){
            JsonObject t=entry.getAsJsonObject();
            byte[] bytes=unzip(crop.asset(t.getAsJsonObject("files").get("1").getAsString()));
            for(int[] r:Detail.read(bytes)){
                int x=num(t,"x")+r[0],y=r[1],z=num(t,"z")+r[2];
                boolean fluid=x==2687&&y==91&&z>=-13168&&z<=-13165;
                boolean energy=x>=2700&&x<=2702&&y==73&&z==-13143;
                boolean roof=x==2638&&y==71&&z>=-13514&&z<=-13505;
                boolean panels=x>=2665&&x<=2675&&y==72&&(z==-13571||z==-13569||z==-13567);
                if(!fluid&&!energy&&!roof&&!panels)continue;
                int id=t.getAsJsonArray("palette").get(r[6]).getAsInt();
                JsonObject model=AssemblyTest.row(catalog,id);
                if(model.has("geometryRef"))model=AssemblyTest.row(catalog,num(model,"geometryRef"));
                JsonArray faces=model.getAsJsonObject("variants").getAsJsonArray(""+r[7]);
                double lo=1,hi=0;
                for(JsonElement f:faces)for(JsonElement v:f.getAsJsonArray().get(2).getAsJsonArray()){
                    double q=v.getAsJsonArray().get(fluid||roof?2:0).getAsDouble();
                    lo=Math.min(lo,q);hi=Math.max(hi,q);
                }
                String key=x+" "+y+" "+z;
                if(lo>.001||hi<.999)throw new AssertionError("Disconnected at "+key);
                seen.add(key);
            }
        }
        if(seen.size()!=expected)throw new AssertionError("Incomplete runs "+seen);
        System.out.println("Verified connected runs across "+expected+" placements");
    }
}
