package local.maimap.engine;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Check the straight and curved path, including cells that deliberately draw nothing. */
public final class TrackTest {
    public static void main(String[] args)throws Exception{
        StaticExport crop=new StaticExport(Paths.get(args[0]),null,new String[]{"","","1852","-13388","64"});
        StaticCatalog catalog=new StaticCatalog(crop,crop.map.getAsJsonObject("catalogFiles"));
        Map<Integer,JsonArray> pages=new HashMap<>();
        int cells=0,segments=0,curved=0;
        for(JsonElement e:crop.scene.getAsJsonArray("tiles")){
            JsonObject t=e.getAsJsonObject();
            if(!t.has("rails"))continue;
            Set<Integer> positions=new HashSet<>();
            int[] palette=ArchiveUpdates.palette(t);
            for(JsonElement a:t.getAsJsonArray("rails")){
                int[] r=JSON.fromJson(a,int[].class);
                int x=num(t,"x")+r[0],z=num(t,"z")+r[2];
                if(x<1820||x>=1884||z< -13420||z>= -13356||r[1]!=80)continue;
                if(!positions.add(r[0]+128*r[2]))throw new AssertionError("Duplicate track");
                cells++;
                JsonObject model=StructureTest.read(catalog,pages,palette[r[3]]);
                if(!"rail".equals(str(model,"kind","")))throw new AssertionError("Track fallback");
                JsonObject source=model.has("geometryRef")?StructureTest.read(catalog,pages,num(model,"geometryRef")):model;
                for(JsonElement part:model.getAsJsonArray("railParts")){
                    JsonArray values=part.getAsJsonArray();
                    if(source.getAsJsonObject("variants").getAsJsonArray(values.get(0).getAsString()).size()==0)
                        throw new AssertionError("Missing track faces");
                    segments++;
                    if(values.get(4).getAsDouble()%90!=0)curved++;
                }
            }
            byte[] body=unzip(crop.asset(str(t.getAsJsonObject("files"),"1","")));
            Tile tile=new Tile(0,0,128,128);
            Detail.expand(Detail.read(body),tile,0,0,palette);
            for(int[] r:tile.rows)if(r[1]==80&&positions.contains(r[0]+128*r[2])&&r[3]!=6)
                throw new AssertionError("Track obscured by cube faces");
        }
        if(cells!=402||segments!=205||curved!=75)
            throw new AssertionError("Track cells, segments, angled parts: "+cells+", "+segments+", "+curved);
        System.out.println("Verified 402 track cells and 205 segments including 75 angled parts");
    }
}
