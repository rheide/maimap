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
    static byte[] copy(Value value,int start,int length){
        if(length<0||length>64*1024*1024)throw new IllegalArgumentException();
        ByteBuffer buf=buffer(length);
        int i=0;
        for(;i<=length-8;i+=8)buf.putLong(value.readBufferLong(ByteOrder.LITTLE_ENDIAN,start+i));
        for(;i<length;i++)buf.put(value.readBufferByte(start+i));
        return buf.array();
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
        ByteArrayOutputStream raw=new ByteArrayOutputStream();
        raw.write(buffer(4+((header.length+3)&~3)).putInt(header.length).put(header).array());
        for(int i=1;i<result.getArraySize();i++){
            Value array=result.getArrayElement(i);
            int size=array.getMember("byteLength").asInt();
            if(size>64*1024*1024-raw.size())throw new IOException("Large tile");
            raw.write(copy(array.getMember("buffer"),array.getMember("byteOffset").asInt(),size));
        }
        result=null;
        return gzip(encode(raw.toByteArray()));
    }
    // Bit-compatible with the browser's encodeMesh word dictionary.
    static byte[] encode(byte[] bytes){
        int[] table=new int[16384],last=new int[16384];
        Arrays.fill(last,-256);
        ByteBuffer input=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer out=buffer(4+bytes.length+(bytes.length+15)/16);
        out.putInt(bytes.length);
        int flags=0;
        for(int i=0;input.hasRemaining();i++){
            if((i&3)==0){flags=out.position();out.put((byte)0);}
            int v=input.getInt();
            if(v==(i<8?0:input.getInt((i-8)*4)))continue;
            int h=v*0x9e3779b1>>>18,type;
            if(table[h]==v){
                if(i-last[h]<256){type=1;out.put((byte)(i-last[h]));}
                else{type=2;out.putShort((short)h);}
            }else{type=3;table[h]=v;out.putInt(v);}
            last[h]=i;
            out.put(flags,(byte)(out.get(flags)|(type<<((i&3)*2))));
        }
        return Arrays.copyOf(out.array(),out.position());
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
