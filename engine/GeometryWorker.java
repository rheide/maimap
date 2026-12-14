package local.maimap.engine;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.graalvm.polyglot.*;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import static local.maimap.engine.IO.*;

/** A single isolated JVM executes only the renderer bundled with MaiMap.
 * No browser, Java host objects, executable map data or network access. */
public final class GeometryWorker {
    private final Path site;
    private final Context context;
    private Value result;
    private String error;

    GeometryWorker(Path site)throws IOException{
        this.site=site;
        context=Context.newBuilder("js").option("engine.WarnInterpreterOnly","false")
            .option("js.intl-402","false").option("js.ecmascript-version","2022")
            .allowHostAccess(HostAccess.newBuilder(HostAccess.NONE).allowBufferAccess(true).build()).build();
        Value scope=context.getBindings("js");
        scope.putMember("asset",(ProxyExecutable)a->asset(a[0].asString()));
        scope.putMember("utf8",(ProxyExecutable)a->text(copy(a[0],a[1].asInt(),a[2].asInt())));
        scope.putMember("base64Decode",(ProxyExecutable)a->new String(Base64.getDecoder().decode(a[0].asString()),java.nio.charset.StandardCharsets.ISO_8859_1));
        context.eval("js",text(read(GeometryWorker.class.getResourceAsStream("/geometry.js"))));
    }
    private ByteBuffer asset(String name){
        if(!name.matches("(models|lod-[124]|structure)-[0-9a-f]{64}\\.bin\\.gz"))throw new IllegalArgumentException("Unknown published asset");
        Path path=site.resolve(name);
        Path derived=site.resolve("browser-models-v1").resolve(name);
        if(name.startsWith("models-")&&!Files.isSymbolicLink(derived.getParent())&&Files.isRegularFile(derived,LinkOption.NOFOLLOW_LINKS))path=derived;
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("Expired asset");
        try(InputStream in=new GZIPInputStream(Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS))){
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            byte[] bytes=new byte[32768];
            int n;
            while((n=in.read(bytes))!=-1){
                if(out.size()+n>32*1024*1024)throw new IOException("Large asset");
                out.write(bytes,0,n);
            }
            return ByteBuffer.wrap(out.toByteArray());
        }catch(IOException e){throw new UncheckedIOException(e);}
    }
    static void readSegment(Value data,int start,int length,byte[] target){
        ByteBuffer buf=ByteBuffer.wrap(target).order(ByteOrder.LITTLE_ENDIAN);
        int i=0;
        for(;i<=length-8;i+=8)buf.putLong(data.readBufferLong(ByteOrder.LITTLE_ENDIAN,start+i));
        for(;i<length;i++)buf.put(data.readBufferByte(start+i));
    }
    static byte[] copy(Value data,int start,int length){
        if(length<0||length>64*1024*1024)throw new IllegalArgumentException();
        byte[] target=new byte[length];
        readSegment(data,start,length,target);
        return target;
    }
    String configure(String catalog){
        return hex(hash(bytes(context.getBindings("js").getMember("configure").execute(catalog).asString())));
    }
    byte[] generate(String job)throws IOException{
        result=null;error=null;
        Value promise=context.getBindings("js").getMember("generate").execute(job);
        promise.invokeMember("then",(ProxyExecutable)a->{result=a[0];return null;},
            (ProxyExecutable)a->{error=a[0].toString();return null;});
        if(error!=null)throw new IOException(error);
        if(result==null||!result.hasArrayElements())throw new IOException("Cannot compact tile");
        byte[] header=bytes(result.getArrayElement(0).asString());
        if(header.length>4*1024*1024)throw new IOException("Large header");
        int length=4+((header.length+3)&~3);
        for(int i=1;i<result.getArraySize();i++){
            int size=result.getArrayElement(i).getMember("byteLength").asInt();
            if(size<0||size>64*1024*1024-length)throw new IOException("Large tile");
            length+=size;
        }
        ByteArrayOutputStream compressed=new ByteArrayOutputStream();
        try(GZIPOutputStream zip=new GZIPOutputStream(compressed)){
            MeshEncoder encoder=new MeshEncoder(zip,length);
            encoder.write(buffer(4+((header.length+3)&~3)).putInt(header.length).put(header).array(),0,
                4+((header.length+3)&~3));
            byte[] chunk=new byte[65536];
            for(int i=1;i<result.getArraySize();i++){
                Value array=result.getArrayElement(i),data=array.getMember("buffer");
                int start=array.getMember("byteOffset").asInt(),size=array.getMember("byteLength").asInt();
                for(int pos=0;pos<size;pos+=chunk.length){
                    int n=Math.min(chunk.length,size-pos);
                    readSegment(data,start+pos,n,chunk);
                    encoder.write(chunk,0,n);
                }
            }
            encoder.finish();
        }finally{result=null;}
        return compressed.toByteArray();
    }
    public static void main(String[] args)throws Exception{
        Thread.currentThread().setPriority(Thread.MIN_PRIORITY);
        GeometryWorker worker=new GeometryWorker(Paths.get(args[0]));
        DataInputStream in=new DataInputStream(new BufferedInputStream(System.in));
        DataOutputStream out=new DataOutputStream(new BufferedOutputStream(System.out));
        for(int type;(type=in.read())!=-1;){
            int n=in.readInt();
            if(n<0||n>16777216)return;
            byte[] input=new byte[n];in.readFully(input);
            byte[] payload;
            try{
                payload=type==0?bytes(worker.configure(text(input))):worker.generate(text(input));
            }catch(Exception e){
                System.err.println("[MaiMap] Geometry skipped: "+e.getClass().getSimpleName());
                payload=new byte[0];
            }
            out.writeInt(payload.length);out.write(payload);out.flush();
        }
    }
}
