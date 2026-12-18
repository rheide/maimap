package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Disposable startup projections keyed by immutable published page names.
 * Bump the version if the projection, material digest or grid algorithm changes. */
final class ArchiveIndex {
    private static final int LIMIT=32<<20;
    private final Path file;
    private final Map<String,byte[]> pages=new LinkedHashMap<>();
    private int size;
    private boolean dirty;

    ArchiveIndex(Path site,JsonArray current){
        file=site.resolveSibling(site.getFileName()+"-cache.mv");
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return;
        Set<String> live=new HashSet<>();
        for(JsonElement key:current)live.add(key.getAsString());
        try{
            byte[] body=MapStore.readFile(file,"projections");
            if(body==null||body.length>LIMIT)return;
            DataInputStream in=new DataInputStream(new ByteArrayInputStream(body));
            while(in.available()>0){
                byte[] sum=new byte[32];in.readFully(sum);
                byte[] record=read(in,LIMIT);
                if(!Arrays.equals(sum,hash(record))){dirty=true;continue;}
                String key=input(record).readUTF();
                if(!live.remove(key)){dirty=true;continue;}
                pages.put(key,record);size+=36+record.length;
            }
        }catch(IOException bad){dirty=true;}
    }
    private static DataInputStream input(byte[] bytes){
        return new DataInputStream(new ByteArrayInputStream(bytes));
    }
    private static byte[] read(DataInputStream in,int limit)throws IOException{
        int n=in.readInt();
        if(n<0||n>limit||n>in.available())throw new IOException("Invalid model index length");
        byte[] data=new byte[n];in.readFully(data);return data;
    }
    JsonArray get(String key,GridMaterials grid){
        byte[] record=pages.get(key);
        if(record==null)return null;
        try{
            DataInputStream in=input(record);
            in.readUTF();
            int length=in.readInt();
            if(length<0||length>4<<20)throw new IOException("Invalid projection size");
            byte[] json=new byte[length];
            try(DataInputStream stream=new DataInputStream(new java.util.zip.GZIPInputStream(input(read(in,5<<20)),16384))){
                stream.readFully(json);
                if(stream.read()!=-1)throw new IOException("Unexpected projection data");
            }
            JsonArray rows=JsonParser.parseString(text(json)).getAsJsonArray();
            grid.remember(key,read(in,1<<20));
            return rows;
        }catch(IOException|RuntimeException bad){
            size-=36+pages.remove(key).length;dirty=true;return null;
        }
    }
    void put(String key,JsonArray rows,byte[] grid){
        if(grid==null||size>=LIMIT||!key.matches("models-[0-9a-f]{64}\\.bin\\.gz"))return;
        try{
            byte[] json=bytes(JSON.toJson(rows));
            if(json.length>4<<20)return;
            byte[] compressed=gzip(json);
            if(size+compressed.length+grid.length+128>LIMIT)return;
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            DataOutputStream data=new DataOutputStream(out);
            data.writeUTF(key);data.writeInt(json.length);data.writeInt(compressed.length);data.write(compressed);
            data.writeInt(grid.length);data.write(grid);
            pages.put(key,out.toByteArray());size+=36+out.size();dirty=true;
        }catch(IOException impossible){throw new AssertionError(impossible);}
    }
    void save(){
        if(!dirty)return;
        try{
            ByteArrayOutputStream out=new ByteArrayOutputStream(size);
            DataOutputStream data=new DataOutputStream(out);
            for(byte[] record:pages.values()){
                data.write(hash(record));data.writeInt(record.length);data.write(record);
            }
            MapStore.writeFile(file,"projections",out.size()==0?null:out.toByteArray());
            dirty=false;
        }catch(IOException bad){System.err.println("[MaiMap] Cannot cache model index: "+bad);}
    }
}
