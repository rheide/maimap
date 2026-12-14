package local.maimap.engine;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Compare known positions in the demo or live archive with the Forge reference geometry. */
public final class StructureTest {
    public static void main(String[] args)throws Exception{
        StaticExport crop=new StaticExport(Paths.get(args[0]),null,new String[]{"","","1844","-12854","96"});
        StaticCatalog catalog=new StaticCatalog(crop,crop.map.getAsJsonObject("catalogFiles"));
        Map<Integer,JsonArray> pages=new HashMap<>();
        int beams=0,columns=0,tanks=0,doors=0,windows=0;
        for(JsonElement entry:crop.scene.getAsJsonArray("tiles")){
            JsonObject t=entry.getAsJsonObject();
            byte[] bytes=unzip(crop.asset(t.getAsJsonObject("files").get("1").getAsString()));
            for(int[] r:Detail.read(bytes)){
                int x=num(t,"x")+r[0],y=r[1],z=num(t,"z")+r[2];
                boolean beam=z==-12869&&y==165&&x>=1823&&x<=1826;
                boolean column=z==-12869&&y==164&&(x==1822||x==1827);
                boolean tank=y==235&&(z==-12853&&x==1833||z==-12855&&(x==1836||x==1841));
                boolean door=z==-12891&&(x==1841||x==1842||x==1845||x==1846);
                if(door&&y==71)throw new AssertionError("Door top obscured by a separate block");
                door&=y==70;
                boolean window=x==1849&&z==-12851&&(y==72||y==82);
                if(!beam&&!column&&!tank&&!door&&!window)continue;
                int id=t.getAsJsonArray("palette").get(r[6]).getAsInt();
                JsonObject model=read(catalog,pages,id);
                if(r[3]!=6||!"captured".equals(str(model,"kind","")))
                    throw new AssertionError("Missing position capture at "+x+","+y+","+z);
                if(model.has("geometryRef"))model=read(catalog,pages,num(model,"geometryRef"));
                JsonArray faces=model.getAsJsonObject("variants").getAsJsonArray(""+r[7]);
                double[] min={10,10,10},max={-10,-10,-10};
                for(JsonElement face:faces)for(JsonElement v:face.getAsJsonArray().get(2).getAsJsonArray())
                    for(int axis=0;axis<3;axis++){
                        double a=v.getAsJsonArray().get(axis).getAsDouble();
                        min[axis]=Math.min(min[axis],a);max[axis]=Math.max(max[axis],a);
                    }
                if(door&&min[1]<=0&&max[1]>=2&&max[2]-min[2]<.2){
                    for(JsonElement face:faces)if(face.getAsJsonArray().get(4).getAsBoolean()){
                        doors++;break;
                    }
                }
                if(window&&max[0]-min[0]<.2&&min[2]<=0&&max[2]>=1){
                    for(JsonElement f:faces)if(WindowTest.cutout(catalog,f.getAsJsonArray().get(1).getAsInt())){
                        windows++;break;
                    }
                }
                if(beam&&min[0]<=0&&max[0]>=1)beams++;
                if(column&&min[1]<=0&&max[1]>=1)columns++;
                if(tank&&max[0]-min[0]>2.8&&max[1]-min[1]>=3&&max[2]-min[2]>2.8)tanks++;
            }
        }
        if(windows!=2)throw new AssertionError("Expected two thin, connected windows with cutout glass");
        if(beams!=4||columns!=2||tanks!=3||doors!=4)throw new AssertionError("Connected beams, columns, tanks and doors: "+beams+", "+columns+", "+tanks+", "+doors);
        System.out.println("Verified connected beams, columns, three rooftop tanks, windows and four glass doors");
    }
    static JsonObject read(StaticCatalog catalog,Map<Integer,JsonArray> pages,int id)throws Exception{
        int p=id/catalog.pageSize;
        if(!pages.containsKey(p))pages.put(p,catalog.header(catalog.page("pages",p)));
        return pages.get(p).get(id%catalog.pageSize).getAsJsonObject();
    }
}
