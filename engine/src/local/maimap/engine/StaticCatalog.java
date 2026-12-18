package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.*;
import java.util.*;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import static local.maimap.engine.IO.*;

/** Copy only the geometry, vertex lighting and sprites reachable from exported tiles. */
final class StaticCatalog {
    final StaticExport export;
    final JsonObject catalog;
    final int pageSize,outputSize;
    final Map<Integer,Integer> sprites=new LinkedHashMap<>();
    final JsonArray pages=new JsonArray(),models=new JsonArray();
    final ByteArrayOutputStream lighting=new ByteArrayOutputStream();
    final Map<String,Integer> ranges=new HashMap<>();
    final Set<Integer> png=new HashSet<>();

    StaticCatalog(StaticExport export,JsonObject catalog){
        this.export=export;this.catalog=catalog;pageSize=num(catalog,"pageSize");outputSize=Math.min(256,pageSize);
        if(catalog.has("pngPages"))for(JsonElement e:catalog.getAsJsonArray("pngPages"))png.add(e.getAsInt());
    }
    ByteBuffer page(String key,int number)throws IOException{
        String name=catalog.getAsJsonArray(key).get(number).getAsString();
        return ByteBuffer.wrap(unzip(export.asset(name))).order(ByteOrder.LITTLE_ENDIAN);
    }
    JsonArray header(ByteBuffer b)throws IOException{
        return header(b,0,null,false);
    }
    // During dependency discovery skip vertex arrays entirely. During export
    // materialize only selected rows and read the header in place.
    JsonArray header(ByteBuffer b,int page,Set<Integer> selected,boolean refs)throws IOException{
        return header(b,page,pageSize,selected,refs);
    }
    // Repeated vertices, UVs and colors can otherwise retain millions of
    // identical Gson numbers. Share immutable scalars only, keyed by their
    // original numeric spelling so no coordinates are rounded or retyped.
    private static JsonElement compact(com.google.gson.stream.JsonReader r,Map<String,JsonPrimitive> numbers,int depth)throws IOException{
        if(depth>128)throw new IOException("Deep model metadata");
        switch(r.peek()){
            case BEGIN_ARRAY:
                JsonArray a=new JsonArray(3);
                r.beginArray();
                while(r.hasNext())a.add(compact(r,numbers,depth+1));
                r.endArray();
                return a;
            case BEGIN_OBJECT:
                JsonObject o=new JsonObject();
                r.beginObject();
                while(r.hasNext())o.add(r.nextName(),compact(r,numbers,depth+1));
                r.endObject();
                return o;
            case NUMBER:
                JsonPrimitive number=JsonParser.parseReader(r).getAsJsonPrimitive();
                String key=number.getAsString();
                JsonPrimitive existing=numbers.get(key);
                if(existing!=null)return existing;
                if(numbers.size()<16384)numbers.put(key,number);
                return number;
            default:return JsonParser.parseReader(r);
        }
    }
    static JsonArray header(ByteBuffer b,int page,int pageSize,Set<Integer> selected,boolean refs)throws IOException{
        Map<String,JsonPrimitive> numbers=new HashMap<>();
        int n=b.getInt();
        if(n<0||n>b.remaining())throw new IOException("Invalid model header");
        InputStream in=new ByteArrayInputStream(b.array(),b.arrayOffset()+b.position(),n);
        b.position(b.position()+n);
        JsonArray rows=new JsonArray();
        try(com.google.gson.stream.JsonReader r=new com.google.gson.stream.JsonReader(new InputStreamReader(in,"UTF-8"))){
            r.beginArray();
            while(r.hasNext()){
                if(refs){
                    JsonObject row=new JsonObject();
                    r.beginObject();
                    while(r.hasNext()){
                        if(r.nextName().equals("geometryRef"))row.addProperty("geometryRef",r.nextInt());
                        else r.skipValue();
                    }
                    r.endObject();rows.add(row);
                }else if(selected==null||selected.contains(page*pageSize+rows.size()))rows.add(compact(r,numbers,0));
                else{r.skipValue();rows.add(JsonNull.INSTANCE);}
            }
            r.endArray();
        }
        return rows;
    }
    int sprite(JsonElement e){
        int i=e.getAsInt();
        return i<0?i:sprites.computeIfAbsent(i,k->sprites.size());
    }
    void faces(JsonArray a){
        for(int i=0;i<a.size();i++)a.set(i,new JsonPrimitive(sprite(a.get(i))));
    }
    void quads(JsonArray a){
        for(JsonElement e:a){
            JsonArray q=e.getAsJsonArray();q.set(1,new JsonPrimitive(sprite(q.get(1))));
        }
    }
    // A single captured shape often occurs in thousands of lighting conditions.
    // Preserve the placement's colors in the viewer's RGBA8 stream, and only
    // share the post-remap quads. Never turn an existing target into a chain.
    final Map<String,Integer> shapes=new HashMap<>();
    final Set<Integer> targets=new HashSet<>();
    void compactCapture(JsonObject row,int id)throws IOException{
        if(!"captured".equals(str(row,"kind",""))||!row.has("variants"))return;
        JsonObject variants=row.getAsJsonObject("variants");
        if(variants.size()!=1||!variants.has("0"))return;
        JsonArray quads=variants.getAsJsonArray("0");
        if(quads.size()==0)return;
        if(!row.has("lightRange")){
            byte[] colors;
            if(row.has("packedColors")){
                colors=Base64.getDecoder().decode(row.get("packedColors").getAsString());
                if(colors.length!=quads.size()*16)throw new IOException("Invalid captured vertex count");
                row.remove("packedColors");
            }else{
                colors=new byte[quads.size()*16];
                int cursor=0;
                for(JsonElement el:quads){
                    JsonArray q=el.getAsJsonArray();
                    if(q.size()!=7||!q.get(6).isJsonArray()||q.get(6).getAsJsonArray().size()!=4)return;
                    for(JsonElement v:q.get(6).getAsJsonArray()){
                        JsonArray rgba=v.getAsJsonArray();
                        if(rgba.size()<3||rgba.size()>4)return;
                        for(int j=0;j<4;j++){
                            double value=j<rgba.size()?rgba.get(j).getAsDouble():1;
                            if(!(value>=0&&value<=1)||j==3&&value!=1)return;
                            colors[cursor++]=(byte)Math.round(value*255);
                        }
                    }
                }
                for(JsonElement el:quads)el.getAsJsonArray().remove(6);
            }
            row.add("lightRange",JSON.toJsonTree(new int[]{lighting.size(),colors.length}));
            lighting.write(colors);
        }
        String key=hex(hash(bytes(JSON.toJson(variants))));
        Integer first=shapes.putIfAbsent(key,id);
        if(first!=null&&!targets.contains(id)){
            row.remove("variants");row.addProperty("geometryRef",first);
        }
    }
    void add(JsonObject row,ByteBuffer raw,int sourcePage,int id)throws IOException{
        for(String field:new String[]{"captureKey","stateKey","emptyPass","source"})row.remove(field);
        if(row.has("geometryRef"))row.addProperty("geometryRef",export.ids.get(num(row,"geometryRef")));
        if(row.has("lightRange")){
            JsonArray r=row.getAsJsonArray("lightRange");
            int start=r.get(0).getAsInt(),size=r.get(1).getAsInt();
            String key=sourcePage+","+start+","+size;
            if(!ranges.containsKey(key)){
                ranges.put(key,lighting.size());lighting.write(raw.array(),raw.position()+start,size);
            }
            r.set(0,new JsonPrimitive(ranges.get(key)));
        }
        for(String key:new String[]{"faces","textureVariants"})if(row.has(key))faces(row.getAsJsonArray(key));
        if(row.has("ctm"))row.addProperty("ctm",sprite(row.get("ctm")));
        if(row.has("boxes"))for(JsonElement e:row.getAsJsonArray("boxes"))faces(e.getAsJsonArray().get(6).getAsJsonArray());
        if(row.has("quads"))quads(row.getAsJsonArray("quads"));
        if(row.has("parts"))for(JsonElement e:row.getAsJsonArray("parts"))quads(e.getAsJsonArray().get(2).getAsJsonArray());
        if(row.has("variants"))for(Map.Entry<String,JsonElement> e:row.getAsJsonObject("variants").entrySet())
            quads(e.getValue().getAsJsonArray());
        compactCapture(row,id);
        models.add(row);
        if(models.size()==outputSize)flush();
    }
    void flush()throws IOException{
        if(models.size()==0)return;
        byte[] json=bytes(JSON.toJson(models));
        byte[] body=buffer(4+json.length+lighting.size()).putInt(json.length).put(json).put(lighting.toByteArray()).array();
        pages.add(blob(export.output,"models",gzip(body)));
        lighting.reset();ranges.clear();models.asList().clear();
    }
    static byte[] toPNG(byte[] rgba)throws IOException{
        BufferedImage image=new BufferedImage(32,32,BufferedImage.TYPE_INT_ARGB);
        for(int i=0;i<1024;i++){
            int j=i*4;
            image.setRGB(i%32,i/32,(rgba[j+3]<<24)|((rgba[j]&255)<<16)|((rgba[j+1]&255)<<8)|(rgba[j+2]&255));
        }
        ByteArrayOutputStream png=new ByteArrayOutputStream();
        ImageIO.write(image,"png",png);return png.toByteArray();
    }
    JsonObject build()throws IOException{
        // Geometry can be shared by rows on distant pages. Resolve transitive references first.
        SortedSet<Integer> needed=new TreeSet<>(export.ids.keySet());
        JsonObject aliases=obj();
        if(catalog.has("billboards"))for(Map.Entry<String,JsonElement> entry:catalog.getAsJsonObject("billboards").entrySet()){
            if(!export.ids.containsKey(Integer.parseInt(entry.getKey())))continue;
            needed.add(entry.getValue().getAsInt());
            aliases.add(entry.getKey(),entry.getValue());
        }
        Set<Integer> seen=new HashSet<>();
        Map<Integer,Integer> references=new HashMap<>();
        while(!needed.isEmpty()){
            int p=needed.first()/pageSize;JsonArray rows=header(page("pages",p),p,null,true);
            while(!needed.isEmpty()&&needed.first()/pageSize==p){
                int id=needed.first();needed.remove(id);seen.add(id);
                JsonObject row=rows.get(id%pageSize).getAsJsonObject();
                if(row.has("geometryRef"))references.put(id,num(row,"geometryRef"));
                if(row.has("geometryRef")&&!seen.contains(num(row,"geometryRef")))needed.add(num(row,"geometryRef"));
            }
        }
        Map<Integer,Integer> levels=export.priorities;
        references.forEach((id,ref)->levels.merge(ref,levels.getOrDefault(id,0),Math::max));
        List<Integer> order=new ArrayList<>(seen);
        order.sort(Comparator.comparingInt((Integer id)->-levels.getOrDefault(id,0)).thenComparingInt(id->id));
        List<Integer> old=new ArrayList<>(export.ids.keySet());
        export.ids.clear();
        for(int i:order)export.ids.put(i,export.ids.size());
        for(int ref:references.values())targets.add(export.ids.get(ref));
        for(JsonArray palette:export.palettes)for(int i=0;i<palette.size();i++)
            palette.set(i,new JsonPrimitive(export.ids.get(old.get(palette.get(i).getAsInt()))));
        int p=-1;ByteBuffer raw=null;JsonArray rows=null;
        for(int i:order){
            if(i/pageSize!=p){rows=null;p=i/pageSize;raw=page("pages",p);rows=header(raw,p,seen,false);}
            add(rows.get(i%pageSize).getAsJsonObject(),raw,p,export.ids.get(i));
        }
        flush();
        JsonArray files=new JsonArray(),pngPages=new JsonArray();
        boolean rgba=catalog.has("rgba")&&catalog.get("rgba").getAsBoolean();
        byte[][] selected=new byte[sprites.size()][];boolean[] pixels=new boolean[selected.length];
        for(int i=0;i<num(catalog,"imageCount");i+=64){
            int number=i/64;
            boolean cells=rgba&&!png.contains(number);
            ByteBuffer b=null;
            for(int j=i;j<i+64;j++)if(sprites.containsKey(j)){b=page("sprites",number);break;}
            if(b==null)continue;
            for(int j=i;j<i+64&&b.hasRemaining();j++){
                int size=cells?4096:b.getInt();
                Integer dest=sprites.get(j);
                if(dest==null)b.position(b.position()+size);
                else{pixels[dest]=cells;selected[dest]=new byte[size];b.get(selected[dest]);}
            }
        }
        for(int i=0;i<selected.length;i+=64){
            int end=Math.min(i+64,selected.length);
            boolean cells=true;
            for(int j=i;j<end;j++)cells&=pixels[j];
            if(!cells&&rgba)pngPages.add(i/64);
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            for(int j=i;j<end;j++){
                byte[] body=selected[j];
                if(body==null)throw new IOException("Missing sprite");
                if(!cells){
                    if(pixels[j])body=toPNG(body);
                    out.write(buffer(4).putInt(body.length).array());
                }
                out.write(body);
            }
            files.add(blob(export.output,"sprites",gzip(out.toByteArray())));
        }
        JsonObject spritesByMaterial=obj();
        for(Map.Entry<String,JsonElement> e:aliases.entrySet())
            spritesByMaterial.addProperty(""+export.ids.get(Integer.parseInt(e.getKey())),export.ids.get(e.getValue().getAsInt()));
        return obj("billboards",spritesByMaterial,"pages",pages,"pageSize",outputSize,"sprites",files,"imageCount",sprites.size(),"rgba",rgba,"pngPages",pngPages);
    }
}
