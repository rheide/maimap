package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Grid faces use the atlas and tint only. Cache a projection while the
 * archive reader already has the models decoded. Never use for placements. */
final class GridMaterials {
    private final LinkedHashMap<String,byte[]> cache=new LinkedHashMap<>();
    private int size;
    synchronized boolean empty(){return cache.isEmpty();}
    synchronized byte[] get(String name){return cache.get(name);}
    void add(String name,JsonArray rows,byte[] raw,int lights)throws IOException{
        JsonArray result=new JsonArray();
        for(JsonElement element:rows){
            JsonObject m=element.getAsJsonObject(),r=obj();
            for(String key:new String[]{"name","kind","meta","faces","faceTints","biomeColors","textureVariants","overviewFaces","ctm","lightmap"})
                if(m.has(key))r.add(key,m.get(key));
            if("captured".equals(str(m,"kind",""))&&!m.has("overviewFaces")){
                boolean project=false;
                for(JsonElement tex:m.getAsJsonArray("faces"))if(tex.getAsInt()<0)project=true;
                if(project){
                    // References to other pages must use the ordinary resolver.
                    if(!m.has("variants")||!m.getAsJsonObject("variants").has("0")){result.add(JsonNull.INSTANCE);continue;}
                    r.add("overviewFaces",project(m,raw,lights));
                }
            }
            result.add(r);
        }
        byte[] bytes=bytes(JSON.toJson(result)),body=gzip(buffer(bytes.length+4).putInt(bytes.length).put(bytes).array());
        remember(name,body);
    }
    void remember(String name,byte[] body){
        synchronized(this){
            if(cache.containsKey(name)||body.length>1048576)return;
            cache.put(name,body);size+=body.length;
            Iterator<byte[]> entries=cache.values().iterator();
            while(size>16*1024*1024){size-=entries.next().length;entries.remove();}
        }
    }
    // Match appearance() in viewer.js, including area weighting and per-vertex lighting.
    static JsonArray project(JsonObject m,byte[] raw,int base){
        List<Map<Integer,double[]>> sides=new ArrayList<>();
        for(int i=0;i<6;i++)sides.add(new LinkedHashMap<>());
        byte[] colors=null;int at=0;
        if(m.has("lightRange")){colors=raw;at=base+m.getAsJsonArray("lightRange").get(0).getAsInt();}
        else if(m.has("packedColors"))colors=Base64.getDecoder().decode(m.get("packedColors").getAsString());
        int index=-1;
        for(JsonElement e:m.getAsJsonObject("variants").getAsJsonArray("0")){
            index++;
            JsonArray q=e.getAsJsonArray(),points=q.get(2).getAsJsonArray();
            int face=q.get(0).getAsInt(),tex=q.get(1).getAsInt(),a=(face/2+1)%3,b=(a+1)%3;
            if(tex<0)continue;
            double area=0;
            for(int i=0;i<4;i++){
                JsonArray p=points.get(i).getAsJsonArray(),n=points.get((i+1)%4).getAsJsonArray();
                area+=p.get(a).getAsDouble()*n.get(b).getAsDouble()-p.get(b).getAsDouble()*n.get(a).getAsDouble();
            }
            area=Math.abs(area);
            if(area==0)continue;
            double[] sum=sides.get(face).computeIfAbsent(tex,k->new double[4]);
            sum[0]+=area;
            for(int c=0;c<3;c++){
                double value=0;
                for(int j=0;j<4;j++){
                    if(colors!=null)value+=(colors[at+index*16+j*4+c]&255)/1020.;
                    else if(q.size()>6&&!q.get(6).isJsonNull())value+=q.get(6).getAsJsonArray().get(j).getAsJsonArray().get(c).getAsDouble()/4;
                    else value+=q.size()>5&&!q.get(5).isJsonNull()?q.get(5).getAsJsonArray().get(c).getAsDouble()/4:.25;
                }
                sum[c+1]+=area*value;
            }
        }
        JsonArray result=new JsonArray();JsonElement fallback=JsonNull.INSTANCE;double max=0;
        for(Map<Integer,double[]> side:sides){
            JsonElement face=JsonNull.INSTANCE;double best=0;
            for(Map.Entry<Integer,double[]> e:side.entrySet()){
                double[] v=e.getValue();
                if(v[0]<=best)continue;
                best=v[0];face=JSON.toJsonTree(new Object[]{e.getKey(),new double[]{v[1]/best,v[2]/best,v[3]/best},1});
                if(best>max){max=best;fallback=face;}
            }
            result.add(face);
        }
        for(int i=0;i<6;i++)if(result.get(i).isJsonNull())result.set(i,fallback);
        return result;
    }
}
