package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Immutable view of the same publication used by the viewer. Keep compact
 * bounds and references to existing compressed regions, not a second world. */
final class GeometryScene {
    final int x,z;
    final String catalog;
    final int[] bounds;
    final String[] versions;
    final byte[][] blobs;
    final Map<Long,List<Integer>> bins=new HashMap<>();
    final int count;

    GeometryScene(JsonObject scene,JsonObject files,JsonArray rows,JsonArray names,Map<String,byte[]> regions){
        x=num(scene,"x");z=num(scene,"z");catalog=JSON.toJson(files);
        count=rows.size();bounds=new int[count*6];versions=new String[count];
        blobs=new byte[names.size()][];
        int[] ordinal=new int[names.size()];
        for(int i=0;i<count;i++){
            JsonArray row=rows.get(i).getAsJsonArray();
            int group=row.get(6).getAsInt();
            String name=names.get(group).getAsString();
            blobs[group]=regions.get(name);
            versions[i]=row.size()>7?row.get(7).getAsString():name;
            for(int j=0;j<4;j++)bounds[6*i+j]=row.get(j).getAsInt();
            bounds[6*i+4]=group;bounds[6*i+5]=ordinal[group]++;
            bins.computeIfAbsent(bin(left(i),top(i)),k->new ArrayList<>()).add(i);
        }
    }
    static long bin(int x,int z){return ArchiveUpdates.key(x>>9,z>>9);}
    int left(int i){return bounds[i*6];}
    int top(int i){return bounds[i*6+1];}
    int width(int i){return bounds[i*6+2];}
    int depth(int i){return bounds[i*6+3];}
    int find(int x,int z){
        List<Integer> ids=bins.get(bin(x,z));
        if(ids!=null)for(int id:ids)if(left(id)==x&&top(id)==z)return id;
        return -1;
    }
    // Match tilesNear and tileNeighbors, including the order used by meshKey.
    List<Integer> inputs(int i,int step){
        List<Integer> ids=new ArrayList<>();ids.add(i);
        if(step==1)return ids;
        int a=left(i),b=top(i),c=a+width(i),d=b+depth(i);
        for(int u=(a-256)>>9;u<=(a+128)>>9;u++)for(int v=(b-256)>>9;v<=(b+128)>>9;v++){
            List<Integer> near=bins.get(ArchiveUpdates.key(u,v));
            if(near==null)continue;
            for(int j:near){
                int X=left(j),Z=top(j),R=X+width(j),B=Z+depth(j);
                if((X<c&&a<R&&(B==b||d==Z))||(Z<d&&b<B&&(R==a||c==X)))ids.add(j);
            }
        }
        if(count<2000)Collections.sort(ids.subList(1,ids.size()));
        return ids;
    }
    String key(String catalogHash,List<Integer> ids,int step,boolean auto){
        JsonArray inputs=new JsonArray();
        for(int j:ids)inputs.add(JSON.toJsonTree(new Object[]{left(j),top(j),width(j),depth(j),versions[j]}));
        return hex(hash(bytes(JSON.toJson(new Object[]{step==4?15:step==2?13:3,catalogHash,x,z,step,auto,inputs}))));
    }
    JsonObject tile(int i,Map<byte[],JsonArray> decoded)throws IOException{
        byte[] blob=blobs[bounds[i*6+4]];
        JsonArray rows=decoded.get(blob);
        if(rows==null){rows=JSON.fromJson(text(unzip(blob)),JsonArray.class);decoded.put(blob,rows);}
        return rows.get(bounds[i*6+5]).getAsJsonObject();
    }
    byte[] job(List<Integer> ids,int step,boolean auto,Map<byte[],JsonArray> decoded)throws IOException{
        int i=ids.get(0);
        JsonArray adjacent=new JsonArray();
        for(int j:ids.subList(1,ids.size())){
            JsonObject t=tile(j,decoded);
            adjacent.add(obj("x",left(j),"z",top(j),"width",width(j),"depth",depth(j),"files",t.get("files")));
        }
        return bytes(JSON.toJson(obj("tile",tile(i,decoded),"neighbors",adjacent,"dx",left(i)-x,"dz",top(i)-z,"step",step,"autoGrid",auto)));
    }
}
