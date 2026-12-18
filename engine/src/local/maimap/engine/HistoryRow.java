package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.zip.*;
import static local.maimap.engine.IO.*;

/** Compact descriptors, with independently readable bounds for the camera index. */
final class HistoryRow {
    private static final byte[] DICT=bytes("{\"x\":,\"z\":,\"width\":128,\"depth\":128,\"ymin\":,\"ymax\":,\"columns\":16384,\"palette\":[0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31,32],\"files\":{\"1\":\"lod-1-.bin.gz\",\"2\":\"lod-2-.bin.gz\",\"4\":\"lod-4-.bin.gz\",\"8\":\"lod-8-.bin.gz\",\"16\":\"lod-16-.bin.gz\",\"structure\":\"structure-.bin.gz\"},\"liveVersion\":\"\"}");
    static byte[] encode(String json)throws IOException{
        Deflater def=new Deflater(2,true);
        try{
            def.setDictionary(DICT);
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            out.write(1);
            try(DeflaterOutputStream zip=new DeflaterOutputStream(out,def)){zip.write(bytes(json));}
            return out.toByteArray();
        }finally{def.end();}
    }
    static String decode(byte[] body)throws IOException{
        if(body[0]=='{')return text(body);
        if(body[0]!=1)throw new IOException("Unknown timeline encoding");
        Inflater inf=new Inflater(true);
        try{
            inf.setDictionary(DICT);
            return text(read(new InflaterInputStream(new ByteArrayInputStream(body,1,body.length-1),inf)));
        }finally{inf.end();}
    }
    static String insert(MvDatabase db,String key,String since,String body,JsonObject t)throws IOException{
        String region="_";
        byte[] bounds=null;
        if(key.startsWith("0:")){
            int x=num(t,"x"),z=num(t,"z");
            region=Long.toString(ArchiveUpdates.key(x>>9,z>>9));
            ByteBuffer box=buffer(24);
            for(String field:LiveIndex.BOUNDS)box.putInt(t.has(field)?num(t,field):0);
            bounds=box.array();
        }
        String id=region+"/"+since+"/"+key;
        db.put("versions",id,MvFormat.pack(bytes(key),bytes(since),null,encode(body),bounds));
        return id;
    }
}
