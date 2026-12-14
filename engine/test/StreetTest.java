package local.maimap.engine;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Saved positions, not camera targets. Thresholds measured in the Forge fixture. */
public final class StreetTest {
    public static void main(String[] args)throws Exception{
        StaticExport crop=new StaticExport(Paths.get(args[0]),null,new String[]{"","","1974","-12955","650"});
        StaticCatalog catalog=new StaticCatalog(crop,crop.map.getAsJsonObject("catalogFiles"));
        Map<Integer,JsonArray> pages=new HashMap<>();
        Set<String> remaining=new LinkedHashSet<>(Arrays.asList(
            "1930,75,-13252","1938,76,-13249","1938,76,-13250","2247,101,-12655",
            "2183,67,-12696","2189,67,-12696","2185,67,-12696","2191,67,-12696",
            "2196,82,-12730","2195,83,-12730","2197,81,-12730"));
        for(JsonElement entry:crop.scene.getAsJsonArray("tiles")){
            JsonObject t=entry.getAsJsonObject();
            byte[] bytes=unzip(crop.asset(t.getAsJsonObject("files").get("1").getAsString()));
            for(int[] r:Detail.read(bytes)){
                if(r[3]!=6)continue;
                int x=num(t,"x")+r[0],y=r[1],z=num(t,"z")+r[2];
                String key=x+","+y+","+z;
                if(!remaining.contains(key))continue;
                int id=t.getAsJsonArray("palette").get(r[6]).getAsInt();
                if(pages.size()>1)pages.clear();
                JsonObject m=StructureTest.read(catalog,pages,id);
                if(!"captured".equals(str(m,"kind","")))continue;
                if(m.has("geometryRef"))m=StructureTest.read(catalog,pages,num(m,"geometryRef"));
                JsonArray faces=m.getAsJsonObject("variants").getAsJsonArray(""+r[7]);
                double[] min={10,10,10},max={-10,-10,-10};
                for(JsonElement f:faces)for(JsonElement vertex:f.getAsJsonArray().get(2).getAsJsonArray())
                    for(int a=0;a<3;a++){
                        double v=vertex.getAsJsonArray().get(a).getAsDouble();
                        min[a]=Math.min(min[a],v);max[a]=Math.max(max[a],v);
                    }
                double h=max[1]-min[1],w=Math.min(max[0]-min[0],max[2]-min[2]);
                int count=faces.size();
                boolean ok;
                switch(x){
                    case 1930:ok=count>=15&&min[2]<=0&&max[2]>=1;break;
                    case 1938:ok=z==-13250?h>1.8:h>1&&count>=12;break;
                    case 2247:ok=h>4&&count>=100;break;
                    case 2183:case 2189:ok=count>=60;break;
                    case 2185:case 2191:ok=count>=24;break;
                    case 2196:ok=count>12&&w<1;break;
                    case 2195:ok=count>=20;break;
                    default:ok=count==6&&w<.2;
                }
                if(ok)remaining.remove(key);
                else System.err.println(key+" faces="+count+" height="+h+" width="+w);
            }
        }
        if(!remaining.isEmpty())throw new AssertionError("Missing or incorrect street models "+remaining);
        System.out.println("Verified connected fence, signs, banner, lamp, fixtures, drawers, pot and waterstone");
    }
}
