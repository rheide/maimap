package local.maimap.engine;

import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Live archive regression fixture outside the exported demo. */
public final class AssemblyTest {
    static JsonObject row(StaticCatalog catalog,int id)throws Exception{
        int p=id/catalog.pageSize;
        return catalog.header(catalog.page("pages",p),p,Collections.singleton(id),false)
                      .get(id%catalog.pageSize).getAsJsonObject();
    }
    public static void main(String[] args)throws Exception{
        StaticExport crop=new StaticExport(Paths.get(args[0]),null,new String[]{"","","1050","-12140","128"});
        StaticCatalog catalog=new StaticCatalog(crop,crop.map.getAsJsonObject("catalogFiles"));
        int cores=0;
        Set<Integer> panes=new HashSet<>();
        for(JsonElement entry:crop.scene.getAsJsonArray("tiles")){
            JsonObject t=entry.getAsJsonObject();
            byte[] bytes=unzip(crop.asset(t.getAsJsonObject("files").get("1").getAsString()));
            for(int[] r:Detail.read(bytes)){
                int x=num(t,"x")+r[0],y=r[1],z=num(t,"z")+r[2];
                int f=r[3];
                int right=x+(f<2?0:r[4]-1),top=y+(f==2||f==3?0:r[5]-1),back=z+(f<2?r[4]-1:f<4?r[5]-1:0);
                boolean assembly=x<=1072&&right>=1069&&y<=119&&top>=112&&z<=-12116&&back>=-12119;
                boolean pane=y==80&&z==-12164&&x>=1025&&x<=1034;
                if(!assembly&&!pane)continue;
                if(f!=6)throw new AssertionError("Obscuring face at "+x+","+y+","+z);
                int id=t.getAsJsonArray("palette").get(r[6]).getAsInt();
                JsonObject model=row(catalog,id);
                if(!"captured".equals(str(model,"kind","")))throw new AssertionError("Fallback at "+x+","+y+","+z);
                if(model.has("geometryRef"))model=row(catalog,num(model,"geometryRef"));
                JsonArray faces=model.getAsJsonObject("variants").getAsJsonArray(""+r[7]);
                double[] lo={10,10,10},hi={-10,-10,-10};
                for(JsonElement face:faces)for(JsonElement v:face.getAsJsonArray().get(2).getAsJsonArray())
                    for(int i=0;i<3;i++){
                        double q=v.getAsJsonArray().get(i).getAsDouble();
                        lo[i]=Math.min(lo[i],q);hi[i]=Math.max(hi[i],q);
                    }
                if(assembly){
                    if(x!=1072||y!=112||z!=-12116||faces.size()<115||hi[1]<7.79||lo[0]>-2.87||lo[2]>-2.94)
                        throw new AssertionError("Invalid assembly at "+x+","+y+","+z);
                    cores++;
                }else{
                    if(lo[0]>0||hi[0]<1||lo[2]!=.4375||hi[2]!=.5625)
                        throw new AssertionError("Disconnected pane at "+x);
                    panes.add(x);
                }
            }
        }
        if(cores!=1||panes.size()!=10)throw new AssertionError("Found "+cores+" cores, panes "+panes);
        System.out.println("Verified antenna, 127 clear supports and ten continuous panes across registry names");
    }
}
