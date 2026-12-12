package local.maimap.engine;

import java.io.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Only tiles straddling the export boundary need decoding. Clip crossing
 * rectangles before rebuilding edge grids so they cannot leak outside blocks. */
final class TileCrop {
    final StaticExport export;
    final JsonObject src;
    final Tile tile;
    final int dx,dz;
    TileCrop(StaticExport export,JsonObject src,Tile tile){
        this.export=export;this.src=src;this.tile=tile;
        dx=num(src,"x")-tile.x;dz=num(src,"z")-tile.z;
    }
    JsonObject crop()throws IOException{
        int[] palette=ArchiveUpdates.palette(src);
        String name=src.getAsJsonObject("files").get("1").getAsString();
        Detail.expand(Detail.read(unzip(export.asset(name))),tile,dx,dz,palette);
        if(tile.rows.isEmpty())return null;
        boolean complete=src.has("columns")&&num(src,"columns")==num(src,"width")*num(src,"depth");
        for(int z=0;z<tile.depth;z++)for(int x=0;x<tile.width;x++){
            int c=z*Tile.N+x;
            tile.covered[c]=complete||tile.tops[c]!=0;
        }
        JsonObject out=tile.metadata(),files=obj();
        if(src.has("rails")){
            JsonArray rails=new JsonArray();
            for(JsonElement v:src.getAsJsonArray("rails")){
                int[] r=JSON.fromJson(v,int[].class);
                r[0]+=dx;r[2]+=dz;
                if(r[0]<0||r[0]>=tile.width||r[2]<0||r[2]>=tile.depth)continue;
                r[3]=tile.palette.get(palette[r[3]]);
                rails.add(JSON.toJsonTree(r));
            }
            if(rails.size()>0)out.add("rails",rails);
        }
        tile.encode();
        for(Map.Entry<Integer,byte[]> level:tile.levels.entrySet())
            files.addProperty(""+level.getKey(),blob(export.output,"lod-"+level.getKey(),level.getValue()));
        for(String key:new String[]{"openSpans","layered"})if(src.has(key)){
            Map<Integer,Integer> areas=new TreeMap<>();
            for(JsonElement e:src.getAsJsonArray(key)){
                int[] r=JSON.fromJson(e,int[].class);
                int x=r[0]+dx,z=r[1]+dz;
                for(int j=Math.max(0,z)>>4;j<=(Math.min(tile.depth,z+16)-1)>>4;j++)
                    for(int i=Math.max(0,x)>>4;i<=(Math.min(tile.width,x+16)-1)>>4;i++)
                        areas.merge(i+j*8,r[2],Math::max);
            }
            if(areas.isEmpty())continue;
            JsonArray list=new JsonArray();
            areas.forEach((i,h)->list.add(JSON.toJsonTree(new int[]{i%8*16,i/8*16,h})));
            out.add(key,list);files.add("structure",files.get("1"));
        }
        out.add("files",files);
        return out;
    }
}
