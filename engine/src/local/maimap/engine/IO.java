package local.maimap.engine;

import com.google.gson.*;
import java.nio.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.io.*;
import java.util.zip.*;

final class IO {
    static int num(JsonObject o,String name){return o.get(name).getAsInt();}
    static final Gson JSON=new GsonBuilder().disableHtmlEscaping().create();
    static JsonObject obj(Object... kv){
        JsonObject o=new JsonObject();
        for(int i=0;i<kv.length;i+=2)o.add((String)kv[i],kv[i+1] instanceof JsonElement?(JsonElement)kv[i+1]:JSON.toJsonTree(kv[i+1]));
        return o;
    }
    static String str(JsonObject o,String key,String def){return o.has(key)?o.get(key).getAsString():def;}
    static String text(byte[] bytes){return new String(bytes,StandardCharsets.UTF_8);}
    static byte[] bytes(String text){return text.getBytes(StandardCharsets.UTF_8);}
    static byte[] read(InputStream stream)throws IOException{
        try(InputStream src=stream;ByteArrayOutputStream dest=new ByteArrayOutputStream()){
            byte[] buf=new byte[16384];int n;
            while((n=src.read(buf))!=-1)dest.write(buf,0,n);
            return dest.toByteArray();
        }
    }
    static byte[] unzip(byte[] b)throws IOException{return read(new GZIPInputStream(new ByteArrayInputStream(b)));}
    static byte[] gzip(byte[] b)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(GZIPOutputStream zip=new GZIPOutputStream(out)){zip.write(b);}
        return out.toByteArray();
    }
    static byte[] hash(byte[] b){
        try{return MessageDigest.getInstance("SHA-256").digest(b);}
        catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    static String hex(byte[] b){
        StringBuilder sb=new StringBuilder();
        for(byte v:b)sb.append(Character.forDigit((v>>4)&15,16)).append(Character.forDigit(v&15,16));
        return sb.toString();
    }
    static ByteBuffer buffer(int size){return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);}
    static void atomic(Path path,byte[] data)throws IOException{
        Path tmp=Files.createTempFile(path.getParent(),".maimap-",".tmp");
        try{
            Files.write(tmp,data);
            replace(tmp,path);
        }finally{Files.deleteIfExists(tmp);}
    }
    private static void replace(Path tmp,Path path)throws IOException{
        try{Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
        catch(AtomicMoveNotSupportedException e){Files.move(tmp,path,StandardCopyOption.REPLACE_EXISTING);}
    }
    // Avoid several simultaneous full-size UTF-16/UTF-8 copies on publication.
    // Only the JSON section escapes '<', so a name cannot close its script tag.
    static void publishIndex(Path path,String template,JsonObject data)throws IOException{
        int marker=template.indexOf("/*DATASET*/");
        if(marker<0)throw new IOException("Missing dataset marker");
        Path tmp=Files.createTempFile(path.getParent(),".maimap-",".tmp");
        try{
            try(Writer file=Files.newBufferedWriter(tmp,StandardCharsets.UTF_8)){
                file.write(template,0,marker);
                BufferedWriter json=new BufferedWriter(new Writer(){
                    public void write(char[] chars,int off,int count)throws IOException{
                        int end=off+count;
                        for(int i=off;i<end;i++)if(chars[i]=='<'){
                            file.write(chars,off,i-off);
                            file.write("\\u003c");off=i+1;
                        }
                        file.write(chars,off,end-off);
                    }
                    public void flush()throws IOException{file.flush();}
                    public void close()throws IOException{flush();}
                },65536);
                JSON.toJson(data,json);json.flush();
                file.write(template.substring(marker+"/*DATASET*/".length()));
            }catch(JsonIOException ex){throw new IOException("Writing map index",ex);}
            replace(tmp,path);
        }finally{Files.deleteIfExists(tmp);}
    }
    static String blob(Path site,String prefix,byte[] data)throws IOException{
        String name=prefix+"-"+hex(hash(data))+".bin.gz";
        if(!Files.isRegularFile(site.resolve(name)))atomic(site.resolve(name),data);
        return name;
    }
    static JsonObject parse(String json){return JsonParser.parseString(json).getAsJsonObject();}
    static JsonObject manifest(Path path)throws IOException{
        String html=text(Files.readAllBytes(path));
        String tag="<script id=\"data\" type=\"application/json\">";
        int pos=html.indexOf(tag);
        if(pos<0)throw new IOException("Missing map manifest");
        return parse(html.substring(pos+tag.length(),html.indexOf("</script>",pos)));
    }
}
