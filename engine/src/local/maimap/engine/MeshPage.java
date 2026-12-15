package local.maimap.engine;

import com.google.gson.*;
import java.nio.*;
import java.io.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Derived model pages. Keep exact doubles once per page, and address them with
 * unsigned 16-bit indices. Nonstandard quads retain their original encoding. */
final class MeshPage {
    static final int MAGIC=0xb14d4d01;
    final Map<Double,Integer> numbers=new LinkedHashMap<>();
    final ByteArrayOutputStream geometry=new ByteArrayOutputStream();
    int index(double x){
        Integer i=numbers.get(x);
        if(i==null){i=numbers.size();numbers.put(x,i);}
        return i;
    }
    void vector(ByteBuffer record,JsonElement value,int n){
        JsonArray v=value.getAsJsonArray();
        if(v.size()!=n)throw new IllegalArgumentException("vector size");
        for(JsonElement e:v)record.putShort((short)index(e.getAsDouble()));
    }
    void convert(JsonObject m){
        if(!"captured".equals(str(m,"kind",""))||!m.has("variants"))return;
        JsonObject variants=m.getAsJsonObject("variants"),ranges=obj();
        int mark=geometry.size();
        for(Map.Entry<String,JsonElement> e:variants.entrySet()){
            JsonArray list=e.getValue().getAsJsonArray();
            for(JsonElement item:list){
                JsonArray q=item.getAsJsonArray();
                if(q.size()<5||q.size()>7||q.get(2).getAsJsonArray().size()!=4||q.get(3).getAsJsonArray().size()!=4)return;
                if(q.size()==7&&!q.get(6).isJsonNull()&&q.get(6).getAsJsonArray().size()!=4)return;
            }
        }
        ByteBuffer b=buffer(84);
        for(Map.Entry<String,JsonElement> e:variants.entrySet()){
            JsonArray list=e.getValue().getAsJsonArray();
            ranges.add(e.getKey(),JSON.toJsonTree(new int[]{geometry.size()-mark,list.size()}));
            for(JsonElement item:list){
                JsonArray q=item.getAsJsonArray();
                int side=q.get(0).getAsInt(),tex=q.get(1).getAsInt();
                if(side<0||side>5||tex< -1||tex>=65535)throw new IllegalArgumentException("quad");
                boolean tint=q.size()>5&&!q.get(5).isJsonNull(),lit=q.size()>6&&!q.get(6).isJsonNull();
                b.clear();
                b.putShort((short)(side|(q.get(4).getAsBoolean()?8:0)|(tint?16:0)|(lit?32:0)));
                b.putShort((short)(tex+1));
                for(JsonElement p:q.get(2).getAsJsonArray())vector(b,p,3);
                for(JsonElement uv:q.get(3).getAsJsonArray())vector(b,uv,2);
                if(tint)vector(b,q.get(5),3);else b.position(25*2);
                int mask=0;
                if(lit)for(int i=0;i<4;i++){
                    JsonElement v=q.get(6).getAsJsonArray().get(i);
                    int n=v.getAsJsonArray().size();
                    if(n!=3&&n!=4)throw new IllegalArgumentException("color");
                    vector(b,v,n);
                    if(n==3)b.putShort((short)0);else mask|=1<<i;
                }
                b.putShort(82,(short)mask);
                geometry.write(b.array(),0,84);
            }
        }
        m.remove("variants");m.add("meshRanges",ranges);m.addProperty("meshOffset",mark);
    }
    static byte[] encode(byte[] source)throws IOException{
        ByteBuffer original=ByteBuffer.wrap(unzip(source)).order(ByteOrder.LITTLE_ENDIAN);
        int length=original.getInt();
        JsonArray rows=JsonParser.parseString(new String(original.array(),4,length,"UTF-8")).getAsJsonArray();
        original.position(4+length);
        return encode(rows,original);
    }
    // Keep one cache file per content hash. Each range is independently
    // decodable with its own dictionary and only its own lighting bytes.
    static final int GROUP=16,HEADER=33*4;
    static byte[] parts(byte[] source)throws IOException{
        ByteBuffer in=ByteBuffer.wrap(unzip(source)).order(ByteOrder.LITTLE_ENDIAN);
        int length=in.getInt(),base=4+length;
        JsonArray rows=JsonParser.parseString(new String(in.array(),4,length,"UTF-8")).getAsJsonArray();
        if(rows.size()>512)throw new IOException("Oversized model page");
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        ByteBuffer offsets=buffer(HEADER);
        offsets.putInt(HEADER);
        for(int start=0;start<rows.size();start+=GROUP){
            JsonArray group=new JsonArray();
            ByteArrayOutputStream lights=new ByteArrayOutputStream();
            Map<Long,Integer> locations=new HashMap<>();
            for(int i=start;i<Math.min(start+GROUP,rows.size());i++){
                JsonObject m=rows.get(i).getAsJsonObject();
                if(m.has("lightRange")){
                    JsonArray range=m.getAsJsonArray("lightRange");
                    int from=range.get(0).getAsInt(),n=range.get(1).getAsInt();
                    long key=((long)from<<32)|(n&0xffffffffL);
                    Integer offset=locations.get(key);
                    if(offset==null){
                        offset=lights.size();locations.put(key,offset);
                        lights.write(in.array(),base+from,n);
                    }
                    range.set(0,new JsonPrimitive(offset));
                }
                group.add(m);
            }
            out.write(encode(group,ByteBuffer.wrap(lights.toByteArray())));
            offsets.putInt(HEADER+out.size());
        }
        return buffer(HEADER+out.size()).put(offsets.array()).put(out.toByteArray()).array();
    }
    private static byte[] encode(JsonArray rows,ByteBuffer original)throws IOException{
        MeshPage page=new MeshPage();
        ByteArrayOutputStream meta=new ByteArrayOutputStream();
        int[] ends=new int[rows.size()];
        for(int i=0;i<ends.length;i++){
            JsonObject m=rows.get(i).getAsJsonObject();
            page.convert(m);
            if(page.numbers.size()>65536)throw new IOException("model dictionary full");
            for(String key:new String[]{"captureKey","stateKey","source","emptyPass"})m.remove(key);
            meta.write(bytes(JSON.toJson(m)));
            ends[i]=meta.size();
        }
        int start=(20+4*ends.length+meta.size()+7)&~7;
        int geometry=start+page.numbers.size()*8,lights=geometry+page.geometry.size();
        ByteBuffer out=buffer(lights+original.remaining());
        out.putInt(MAGIC).putInt(ends.length).putInt(start).putInt(geometry).putInt(lights);
        for(int end:ends)out.putInt(end);
        out.put(meta.toByteArray());out.position(start);
        for(double number:page.numbers.keySet())out.putDouble(number);
        out.put(page.geometry.toByteArray());out.put(original);
        return gzip(out.array());
    }
}
