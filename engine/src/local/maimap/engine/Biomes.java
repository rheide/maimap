package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;
import local.maimap.engine.Anvil.Tag;

/** Read only saved biome palettes. No game calls, block decoding or generation. */
final class Biomes {
    final Path save,root;
    Map<Integer,String> ids;
    final Map<String,byte[]> pages=new LinkedHashMap<String,byte[]>(128,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<String,byte[]> e){return size()>128;}
    };
    long expires;
    Biomes(Properties config){
        root=Paths.get(config.getProperty("server",".")).resolve(config.getProperty("world","world"));
        save=root.resolve(config.getProperty("dimensionFolder",""));
    }
    synchronized byte[] page(String key){
        if(!key.matches("-?[0-9]{1,7}/-?[0-9]{1,7}"))return bytes("{}");
        long now=System.currentTimeMillis();
        if(now>=expires){pages.clear();expires=now+60000;}
        byte[] hit=pages.get(key);
        if(hit!=null)return hit;
        try{
            String[] parts=key.split("/");
            int x=Integer.parseInt(parts[0]),z=Integer.parseInt(parts[1]);
            Tag t=Anvil.chunk(save,x,z);
            if(t==null)return bytes("{}");
            if(t.containsKey("Level"))t=t.tag("Level");
            if(t.number("xPos",-99999999)!=x||t.number("zPos",-99999999)!=z)return bytes("{}");
            Map<String,Object> data=new HashMap<>();
            if(t.get("Biomes") instanceof byte[]){
                if(ids==null){
                    Tag registry=Anvil.level(root).tag("FML").tag("Registries").tag("minecraft:biomes");
                    ids=new HashMap<>();
                    for(Tag e:registry.<Tag>list("ids"))ids.put(e.number("V",-1),e.str("K"));
                }
                byte[] b=(byte[])t.get("Biomes");
                if(b.length!=256)return bytes("{}");
                String[] names=new String[256];
                for(int i=0;i<256;i++)names[i]=ids.get(b[i]&255);
                data.put("columns",names);
            }else for(Tag section:t.<Tag>list("sections")){
                Tag palette=section.tag("biomes");
                if(palette.isEmpty())continue;
                String[] cells=new String[64];
                WorldSource.Paletted.unpack(cells,palette.list("palette"),(long[])palette.get("data"),1);
                data.put(Integer.toString(section.number("Y",0)),cells);
            }
            byte[] result=bytes(JSON.toJson(data));
            pages.put(key,result);
            return result;
        }catch(IOException|RuntimeException e){return bytes("{}");}
    }
}
