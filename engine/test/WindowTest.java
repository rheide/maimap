package local.maimap.engine;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Both facades of the 1.12.2 archive fixture. Camera target and actual blocks differ in Y. */
public final class WindowTest {
    static boolean cutout(StaticCatalog catalog,int sprite)throws Exception{
        int page=sprite/64;
        boolean rgba=catalog.catalog.has("rgba")&&catalog.catalog.get("rgba").getAsBoolean()&&!catalog.png.contains(page);
        java.nio.ByteBuffer b=catalog.page("sprites",page);
        for(int i=0;i<sprite%64;i++){
            int size=rgba?4096:b.getInt();
            b.position(b.position()+size);
        }
        if(rgba){
            for(int i=0;i<1024;i++)if((b.get(b.position()+4*i+3)&255)<128)return true;
        }else{
            byte[] data=new byte[b.getInt()];b.get(data);
            java.awt.image.BufferedImage image=javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(data));
            for(int y=0;y<image.getHeight();y++)for(int x=0;x<image.getWidth();x++)
                if((image.getRGB(x,y)>>>24)<128)return true;
        }
        return false;
    }
    public static void main(String[] args)throws Exception{
        StaticExport crop=new StaticExport(Paths.get(args[0]),null,new String[]{"","","5184","-13828","64"});
        StaticCatalog catalog=new StaticCatalog(crop,crop.map.getAsJsonObject("catalogFiles"));
        Map<Integer,JsonArray> pages=new HashMap<>();
        Set<String> seen=new HashSet<>();
        for(JsonElement entry:crop.scene.getAsJsonArray("tiles")){
            JsonObject t=entry.getAsJsonObject();
            byte[] bytes=unzip(crop.asset(t.getAsJsonObject("files").get("1").getAsString()));
            for(int[] r:Detail.read(bytes)){
                int x=num(t,"x")+r[0],y=r[1],z=num(t,"z")+r[2];
                if(y!=71&&y!=72&&y!=76&&y!=77)continue;
                boolean east=x==5188&&z>=-13828&&z<=-13826;
                boolean south=z==-13824&&x>=5184&&x<=5186;
                if(!east&&!south)continue;
                String pos=x+" "+y+" "+z;
                int id=t.getAsJsonArray("palette").get(r[6]).getAsInt();
                JsonObject model=StructureTest.read(catalog,pages,id);
                if(r[3]!=6||!"captured".equals(str(model,"kind","")))
                    throw new AssertionError("Window replaced by "+str(model,"source","unknown")+" at "+pos);
                if(model.has("geometryRef"))model=StructureTest.read(catalog,pages,num(model,"geometryRef"));
                JsonArray faces=model.getAsJsonObject("variants").getAsJsonArray(""+r[7]);
                Set<Integer> sprites=new HashSet<>();
                for(JsonElement f:faces)sprites.add(f.getAsJsonArray().get(1).getAsInt());
                boolean clear=false;
                for(int sprite:sprites)clear|=cutout(catalog,sprite);
                if(!clear||sprites.size()<2)throw new AssertionError("Lost glass or frame at "+pos);
                double lo=1,hi=0,start=1,end=0;
                for(JsonElement f:faces)for(JsonElement v:f.getAsJsonArray().get(2).getAsJsonArray()){
                    double q=v.getAsJsonArray().get(east?0:2).getAsDouble();
                    lo=Math.min(lo,q);hi=Math.max(hi,q);
                    double span=v.getAsJsonArray().get(east?2:0).getAsDouble();
                    start=Math.min(start,span);end=Math.max(end,span);
                }
                if(start>.001||end<.999)throw new AssertionError("Detached window at "+pos);
                if(hi-lo>=.99||faces.size()==0)throw new AssertionError("Window depth at "+pos+": "+(hi-lo));
                seen.add(pos);
            }
        }
        if(seen.size()!=24)throw new AssertionError("Expected 24 window positions, saw "+seen.size());
        System.out.println("Verified window geometry on both floors and facades");
    }
}
