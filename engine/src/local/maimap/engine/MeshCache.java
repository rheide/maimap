package local.maimap.engine;

import java.io.*;
import java.awt.image.BufferedImage;
import java.nio.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static local.maimap.engine.IO.*;

/** A single low-priority writer owns the disposable cache. Read-only mirrors
 * may consume it. Every miss can be served immediately from the original. */
final class MeshCache implements AutoCloseable {
    final Path dir;
    final long limit;
    private final ExecutorService writer;
    private final Set<Path> pending=ConcurrentHashMap.newKeySet();
    private final LinkedHashMap<Path,Long> sizes=new LinkedHashMap<>();
    private long total;
    private boolean initialized;

    MeshCache(Path site,Properties config){
        dir=site.resolve("browser-models-v1");
        limit=Long.parseLong(config.getProperty("modelCacheMiB","128").trim())*1048576L;
        writer=limit<=0||!Boolean.parseBoolean(config.getProperty("webEnabled","true"))||Boolean.parseBoolean(config.getProperty("readOnly","false"))?null:
            Executors.newSingleThreadExecutor(job->{
                Thread t=new Thread(job,"MaiMap browser models");
                t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;
            });
    }
    Path lookup(Path original){return lookup(original,false);}
    private Path target(Path original,boolean parts){
        String name=original.getFileName().toString();
        return dir.resolve(parts?"parts1-"+name.substring(7):name);
    }
    private Path lookup(Path original,boolean parts){
        if(limit<=0||Files.isSymbolicLink(dir))return original;
        Path cached=target(original,parts);
        if(Files.isRegularFile(cached,LinkOption.NOFOLLOW_LINKS))return cached;
        if(writer!=null&&pending.size()<512&&pending.add(cached)){
            try{writer.execute(()->{
                try{generate(original,parts);}
                catch(IOException|RuntimeException ex){System.err.println("[MaiMap] Using original catalog page: "+ex);}
                finally{pending.remove(cached);}
            });}catch(RejectedExecutionException ex){pending.remove(cached);}
        }
        return original;
    }
    void generate(Path original)throws IOException{generate(original,false);}
    void generate(Path original,boolean parts)throws IOException{
        if(Files.isSymbolicLink(dir))return;
        if(!initialized){
            Files.createDirectories(dir);
            try(DirectoryStream<Path> entries=Files.newDirectoryStream(dir)){
                for(Path p:entries)if(p.getFileName().toString().matches("(models|sprites|parts1)-[0-9a-f]{64}\\.bin\\.gz")&&Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)){
                    long size=Files.size(p);
                    if(sizes.put(p,size)==null)total+=size;
                }
            }
            initialized=true;
            trim(0);
        }
        Path cached=target(original,parts);
        if(sizes.containsKey(cached)&&Files.isRegularFile(cached,LinkOption.NOFOLLOW_LINKS))return;
        boolean sprite=original.getFileName().toString().startsWith("sprites-");
        byte[] source=Published.read(original);
        if(source.length>(sprite?16777216:4194304))return;
        if(!original.getFileName().toString().equals((sprite?"sprites-":"models-")+hex(hash(source))+".bin.gz"))return;
        long expanded=Integer.toUnsignedLong(bufferSize(source));
        Runtime vm=Runtime.getRuntime();
        long free=vm.maxMemory()-vm.totalMemory()+vm.freeMemory();
        if(expanded>24L*1024*1024||free<expanded*(sprite?4:18)+Math.min(96L*1024*1024,vm.maxMemory()/4))return;
        byte[] page=sprite?cells(source):parts?MeshPage.parts(source):MeshPage.encode(source);
        if(page.length>limit||page.length>4194304||Thread.currentThread().isInterrupted())return;
        Long prior=sizes.remove(cached);
        if(prior!=null)total-=prior;
        trim(page.length);
        atomic(cached,page);
        sizes.put(cached,(long)page.length);total+=page.length;
    }
    byte[] part(Path original,int group,int budget)throws IOException{
        Path file=lookup(original,true);
        if(file.equals(original))return null;
        try(java.nio.channels.FileChannel channel=java.nio.channels.FileChannel.open(file,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
            ByteBuffer offsets=buffer(8);
            channel.position(4L*group);
            while(offsets.hasRemaining())if(channel.read(offsets)<0)return null;
            int start=offsets.getInt(0),end=offsets.getInt(4);
            if(start<MeshPage.HEADER||end<=start||end-start>budget||end>channel.size())return null;
            ByteBuffer body=buffer(end-start);
            channel.position(start);
            while(body.hasRemaining())if(channel.read(body)<0)return null;
            return body.array();
        }catch(NoSuchFileException evicted){return null;}
    }
    void warmSprites(JsonObject files){
        if(writer==null||files==null||!files.has("sprites")||files.has("rgba")&&files.get("rgba").getAsBoolean())return;
        for(JsonElement e:files.getAsJsonArray("sprites")){
            String name=e.getAsString();
            if(name.matches("sprites-[a-f0-9]{64}[.]bin[.]gz"))lookup(dir.resolveSibling(name));
        }
    }
    // Match the viewer's nearest-neighbour 32px crop of the first frame.
    // The original PNGs remain authoritative for exports and history.
    static byte[] cells(byte[] source)throws IOException{
        ByteBuffer in=ByteBuffer.wrap(unzip(source)).order(ByteOrder.LITTLE_ENDIAN);
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] cell=buffer(4100).putInt(-4096).array();
        int count=0;
        while(in.hasRemaining()){
            int length=in.getInt(),start=in.position();
            if(length<33||length>in.remaining()||++count>64)throw new IOException("Invalid sprite page");
            ByteBuffer png=in.slice().order(ByteOrder.BIG_ENDIAN);
            png.limit(length);
            int w=png.getInt(16),h=png.getInt(20);
            if(png.getLong(0)!=0x89504e470d0a1a0aL||w<1||h<1)throw new IOException("Invalid sprite");
            if((long)w*h>4194304||browserColor(png)){
                // Positive lengths retain the original PNG for browser color management.
                out.write(in.array(),start-4,length+4);
            }else{
                BufferedImage image=ImageIO.read(new MemoryCacheImageInputStream(new ByteArrayInputStream(in.array(),start,length)));
                if(image==null||image.getWidth()!=w||image.getHeight()!=h)throw new IOException("Invalid PNG");
                int offset=4;
                boolean ambiguous=false;
                for(int y=0;y<32;y++)for(int x=0;x<32;x++){
                    int argb=image.getRGB(((2*x+1)*w-1)/64,((2*y+1)*Math.min(w,h)-1)/64);
                    int a=argb>>>24;
                    for(int shift=16;shift>=0;shift-=8){
                        int v=(argb>>>shift)&255;
                        // Canvas stores premultiplied color and exposes straight alpha.
                        int scaled=((v*a+127)/255)*255;
                        if(a!=0&&2*(scaled%a)==a)ambiguous=true;
                        cell[offset++]=(byte)(a==0?0:(scaled+a/2)/a);
                    }
                    cell[offset++]=(byte)a;
                }
                // Chromium and other canvases can round half values differently.
                if(ambiguous)out.write(in.array(),start-4,length+4);
                else out.write(cell);
            }
            in.position(start+length);
        }
        return gzip(out.toByteArray());
    }
    private static boolean browserColor(ByteBuffer png){
        int type=png.get(25);
        if(type==0||type==4||(png.get(24)&255)>8)return true;
        for(int p=8;p<=png.limit()-12;){
            int n=png.getInt(p),tag=png.getInt(p+4);
            if(n<0||n>png.limit()-p-12)return true;
            if(tag==0x49444154)return false; // IDAT
            if(tag==0x69434350||tag==0x67414d41||tag==0x6348524d)return true; // iCCP, gAMA, cHRM
            p+=12+n;
        }
        return true;
    }
    private static int bufferSize(byte[] bytes){
        return java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(bytes.length-4);
    }
    private void trim(long incoming)throws IOException{
        Iterator<Map.Entry<Path,Long>> it=sizes.entrySet().iterator();
        while(total+incoming>limit&&it.hasNext()){
            Map.Entry<Path,Long> e=it.next();
            Files.deleteIfExists(e.getKey());total-=e.getValue();it.remove();
        }
    }
    public void close(){if(writer!=null)writer.shutdownNow();}
}
