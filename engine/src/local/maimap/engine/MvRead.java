package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.zip.*;
import com.google.gson.*;
import com.google.gson.stream.JsonWriter;
import com.sun.net.httpserver.HttpExchange;
import static local.maimap.engine.IO.*;
import static local.maimap.engine.MvFormat.unpack;

/** Direct typed lookups over the published map. No SQL driver or object deserializer. */
final class MvRead {
    static byte[] asset(Path path,String name)throws IOException{
        try(MvFiles.View v=MvFiles.at(path).read()){
            if(name.startsWith("live-")){
                byte[] rev=v.get("revisions",name);
                return rev==null?null:unpack(rev,2)[0];
            }
            byte[] ref=v.get("published",name);
            return ref==null?null:v.get("blobs",hex(ref));
        }
    }
    static byte[] info(Path path,String key)throws IOException{
        try(MvFiles.View v=MvFiles.at(path).read()){return v.get("map_info",key);}
    }
    static void tiles(MvFiles.View v,MapStore.Visitor visitor)throws IOException{
        tiles(v,(id,t)->visitor.tile(t));
    }
    interface Indexed {void tile(int id,JsonObject t)throws IOException;}
    static void tiles(MvFiles.View v,Indexed visitor)throws IOException{
        MvFiles.Rows scenes=v.rows("scenes"),levels=v.rows("lods");
        boolean more=levels.next();
        while(scenes.next()){
            byte[][] row=unpack(scenes.value,2);
            JsonObject tile=parse(text(row[0]));
            JsonObject files=tile.has("files")?tile.getAsJsonObject("files"):new JsonObject();
            if(row[1]!=null)files.addProperty("1",Storage.name(1,row[1]));
            while(more&&levels.key.startsWith(scenes.key)){
                int step=Integer.parseInt(levels.key.substring(17),16);
                files.addProperty(""+step,Storage.name(step,levels.value));
                more=levels.next();
            }
            tile.add("files",files);
            visitor.tile((int)Long.parseUnsignedLong(scenes.key,16),tile);
        }
        if(more)throw new IOException("Orphaned MV LOD row");
    }
    static JsonObject tile(MvFiles.View v,int id)throws IOException{
        String key=String.format(Locale.ROOT,"%016x",(long)id);
        byte[] value=v.get("scenes",key);
        if(value==null)return null;
        byte[][] row=unpack(value,2);
        JsonObject t=parse(text(row[0]));
        JsonObject files=t.has("files")?t.getAsJsonObject("files"):new JsonObject();
        if(row[1]!=null)files.addProperty("1",Storage.name(1,row[1]));
        v.scan("lods",key+":",(k,hash)->{
            int step=Integer.parseInt(k.substring(17),16);
            files.addProperty(""+step,Storage.name(step,hash));
        });
        t.add("files",files);
        return t;
    }
    static byte[] restore(Path dir,String name)throws IOException{
        try(MvFiles.View v=MvFiles.at(MvFiles.history(dir)).read()){
            byte[] row=v.get("details",name);
            if(row==null)return null;
            byte[][] f=unpack(row,3);
            String base=text(f[0]);
            if(!base.matches(HistoryDetail.DETAIL))throw new IOException("Invalid history anchor");
            byte[] raw=new HistoryDetail(unzip(Published.read(dir.getParent().resolve(base)))).restore(f[1]);
            if(!Arrays.equals(hash(raw),f[2]))throw new IOException("Corrupt history record");
            return gzip(raw);
        }
    }
    interface Row {void visit(String k,byte[] body,byte[] bounds,String region)throws IOException;}
    static void history(MvFiles.View v,String date,String prefix,Row visitor)throws IOException{
        v.scan("versions",prefix,(id,record)->{
            byte[][] f=unpack(record,5);
            if(text(f[1]).compareTo(date)<=0&&(f[2]==null||text(f[2]).compareTo(date)>0))
                visitor.visit(text(f[0]),f[3],f[4],id.substring(0,id.indexOf('/')));
        });
    }
    static byte[] region(Path path,String date,long region)throws IOException{
        try(MvFiles.View v=MvFiles.at(path).read()){
            if(v.get("frames",date)==null)return null;
            ByteArrayOutputStream buffer=new ByteArrayOutputStream();
            boolean[] found={false};
            try(JsonWriter out=new JsonWriter(new OutputStreamWriter(new GZIPOutputStream(buffer),"UTF-8"))){
                out.beginArray();
                history(v,date,region+"/",(key,body,bounds,r)->{out.jsonValue(HistoryRow.decode(body));found[0]=true;});
                out.endArray();
            }
            return found[0]?buffer.toByteArray():null;
        }
    }
    static boolean serve(Path path,String date,HttpExchange req,boolean head)throws IOException{
        try(MvFiles.View v=MvFiles.at(path).read()){
            if(v.get("frames",date)==null)return false;
            req.getResponseHeaders().set("Content-Type","application/json");
            req.sendResponseHeaders(200,head?-1:0);
            if(!head)stream(v,date,new GZIPOutputStream(req.getResponseBody(),32768),"packed=1".equals(req.getRequestURI().getRawQuery()));
            return true;
        }
    }
    static void stream(MvFiles.View v,String date,OutputStream target,boolean packed)throws IOException{
        JsonObject[] header={null};
        Map<String,List<byte[]>> wide=new HashMap<>();
        history(v,date,"_/",(key,body,box,r)->{
            if(key.equals("header"))header[0]=parse(HistoryRow.decode(body));
            else wide.computeIfAbsent(key.split(":",2)[0],k->new ArrayList<>()).add(body);
        });
        if(header[0]==null)throw new IOException("Missing timeline header");
        JsonObject scene=header[0].remove("scenes").getAsJsonArray().get(0).getAsJsonObject();
        JsonElement levels=scene.remove("wide");
        Map<String,Integer> regions=new LinkedHashMap<>();
        JsonElement[] steps={null};
        try(JsonWriter out=new JsonWriter(new BufferedWriter(new OutputStreamWriter(target,"UTF-8")))){
            out.beginObject();
            for(Map.Entry<String,JsonElement> e:header[0].entrySet())JSON.toJson(e.getValue(),out.name(e.getKey()));
            out.name("scenes").beginArray().beginObject();
            for(Map.Entry<String,JsonElement> e:scene.entrySet())JSON.toJson(e.getValue(),out.name(e.getKey()));
            out.name("tiles").beginArray();
            history(v,date,"",(key,body,box,region)->{
                if(box==null)return;
                if(!packed){out.jsonValue(HistoryRow.decode(body));return;}
                if(steps[0]==null)steps[0]=JSON.toJsonTree(parse(HistoryRow.decode(body)).getAsJsonObject("files").keySet());
                ByteBuffer b=ByteBuffer.wrap(box).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                out.beginArray();
                while(b.hasRemaining())out.value(b.getInt());
                out.value(regions.computeIfAbsent(region,k->regions.size())).endArray();
            });
            out.endArray();
            if(levels!=null){
                out.name("wide").beginObject();
                for(String level:levels.getAsJsonObject().keySet()){
                    out.name(level).beginArray();
                    for(byte[] b:wide.getOrDefault(level,Collections.emptyList()))out.jsonValue(HistoryRow.decode(b));
                    out.endArray();
                }
                out.endObject();
            }
            out.endObject().endArray();
            if(steps[0]!=null){
                out.name("packed").value(true);
                JSON.toJson(steps[0],out.name("levels"));
                out.name("regions").beginArray();
                for(String r:regions.keySet())out.value("history-region/"+date+"/"+r);
                out.endArray();
            }
            out.endObject();
        }
    }
}
