package local.maimap;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.zip.*;

/** Bounded, typed input. The peer never chooses a filename, PNG or JSON document. */
final class CaptureWire {
    static final int MAX=1024*1024, FACES=24576, ROWS=4096, SPRITES=512;
    static final Gson JSON=new Gson();
    static void require(boolean ok)throws IOException{if(!ok)throw new IOException("Invalid model packet");}
    static byte[] hash(byte[] data){
        try{return MessageDigest.getInstance("SHA-256").digest(data);}
        catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    static final class Policy {
        final boolean enabled,ops,offline;
        final int rate;
        final Set<UUID> trusted=new HashSet<>();
        Policy(Properties options){
            enabled=Boolean.parseBoolean(options.getProperty("clientCapture","false").trim());
            ops=Boolean.parseBoolean(options.getProperty("clientCaptureTrustOps","false").trim());
            offline=Boolean.parseBoolean(options.getProperty("clientCaptureAllowOffline","false").trim());
            int n=256;
            try{n=Integer.parseInt(options.getProperty("clientCaptureBandwidthKiB","256").trim());}
            catch(NumberFormatException ignored){}
            rate=1024*Math.max(1,Math.min(2048,n));
            for(String id:options.getProperty("clientCaptureTrustedPlayers","").split(",")){
                if(id.trim().isEmpty())continue;
                try{
                    UUID key=UUID.fromString(id.trim());
                    if(!key.toString().equalsIgnoreCase(id.trim()))throw new IllegalArgumentException();
                    trusted.add(key);
                }catch(IllegalArgumentException bad){System.err.println("[MaiMap] Ignored invalid capture UUID");}
            }
        }
        boolean allows(UUID id,boolean op){return enabled&&(ops&&op||trusted.contains(id));}
    }
    static final class Budget {
        final int rate,burst;
        long last=System.nanoTime();
        double credit;
        Budget(int rate){this(rate,1);}
        // Allow the receiver one extra burst for packets arriving together.
        Budget(int rate,int bursts){this.rate=rate;burst=bursts*Math.max(16384,rate/4);credit=burst;}
        synchronized boolean take(int n){
            long now=System.nanoTime();
            credit=Math.min(burst,credit+(now-last)*1e-9*rate);last=now;
            if(n>credit)return false;
            credit-=n;return true;
        }
    }
    static byte[] encode(List<Object> rows,Map<UUID,Integer> ids)throws IOException{
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(DataOutputStream out=new DataOutputStream(new GZIPOutputStream(bytes))){
            out.writeInt(rows.size());
            for(Object value:rows){
                Object[] row=(Object[])value;
                out.writeShort((int)row[0]);out.writeUTF((String)row[1]);out.writeByte((int)row[2]);
                List<?> faces=(List<?>)row[3];out.writeShort(faces.size());
                for(Object face:faces){
                    Object[] q=(Object[])face;
                    UUID sprite=UUID.fromString(((String)q[1]).substring(0,36));
                    out.writeShort(ids.computeIfAbsent(sprite,key->ids.size()));
                    out.writeByte((int)q[0]);out.writeBoolean((boolean)q[4]);
                    for(int i:new int[]{2,3,6})for(float[] v:(float[][])q[i]){
                        for(float f:v)out.writeFloat(f);
                        if(i==6&&v.length==3)out.writeFloat(1);
                    }
                }
            }
        }
        require(bytes.size()<=MAX&&ids.size()<=SPRITES);
        return bytes.toByteArray();
    }
    static float[][] points(DataInputStream in,int width,float bound)throws IOException{
        float[][] a=new float[4][width];
        for(float[] v:a)for(int j=0;j<width;j++){
            float f=in.readFloat();require(Math.abs(f)<=bound);v[j]=f;
        }
        return a;
    }
    static final class Row {
        final int p,meta;
        final String name;
        final List<Object> quads=new ArrayList<>();
        Row(DataInputStream in)throws IOException{
            p=in.readUnsignedShort();name=in.readUTF();meta=in.readUnsignedByte();
            require(meta<16&&name.length()<=256&&name.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")&&!name.startsWith("minecraft:"));
        }
        Object[] data(){return new Object[]{p,name,meta,quads};}
    }
    static List<Row> decode(byte[] bytes,List<UUID> ids)throws IOException{
        List<Row> rows=new ArrayList<>();
        BitSet seen=new BitSet(),used=new BitSet();
        try(DataInputStream in=new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(bytes)))){
            int count=in.readInt(),total=0;require(count>0&&count<=ROWS);
            for(int i=0;i<count;i++){
                Row row=new Row(in);require(!seen.get(row.p));seen.set(row.p);
                int n=in.readUnsignedShort();total+=n;require(n>0&&n<=4096&&total<=FACES);
                for(int j=0;j<n;j++){
                    int id=in.readUnsignedShort(),side=in.readUnsignedByte();
                    require(id<ids.size()&&side<6);used.set(id);
                    boolean translucent=in.readBoolean();
                    row.quads.add(new Object[]{side,ids.get(id)+".png",points(in,3,64),points(in,2,256),translucent,null,points(in,4,1)});
                }
                rows.add(row);
            }
            require(used.cardinality()==ids.size()&&in.read()==-1);
        }
        return rows;
    }
    static void write(Path file,byte[] data)throws IOException{
        Path tmp=Files.createTempFile(file.getParent(),"capture-",".tmp");
        try{
            Files.write(tmp,data);
            Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(tmp);}
    }
    static void sprite(Path dir,UUID id,byte[] raw)throws IOException{
        require(raw.length==4096&&UUID.nameUUIDFromBytes(raw).equals(id));
        Path file=dir.resolve(id+".png");
        if(Files.exists(file))return;
        int[] pixels=new int[1024];ByteBuffer.wrap(raw).asIntBuffer().get(pixels);
        BufferedImage image=new BufferedImage(32,32,BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0,0,32,32,pixels,0,32);
        ByteArrayOutputStream png=new ByteArrayOutputStream();
        ImageIO.write(image,"PNG",png);write(file,png.toByteArray());
    }
    // Keep unrelated renderer observations, including hidden multiblock parts.
    static boolean merge(Path file,List<Row> rows)throws IOException{
        if(rows.isEmpty())return false;
        Map<Integer,JsonArray> updates=new TreeMap<>();
        for(Row r:rows)updates.put(r.p,JSON.toJsonTree(r.data()).getAsJsonArray());
        ByteArrayOutputStream buf=new ByteArrayOutputStream();
        boolean changed=false;
        try(Writer out=new OutputStreamWriter(new GZIPOutputStream(buf),"UTF-8")){
            out.write('[');
            boolean comma=false;
            if(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)){
                try(JsonReader in=new JsonReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(file)),"UTF-8"))){
                    JsonParser parser=new JsonParser();
                    in.beginArray();
                    while(in.hasNext()){
                        JsonArray old=parser.parse(in).getAsJsonArray();
                        JsonArray update=updates.remove(old.get(0).getAsInt());
                        if(update!=null&&!old.equals(update))changed=true;
                        if(comma)out.write(',');comma=true;
                        JSON.toJson(update==null?old:update,out);
                    }
                    in.endArray();
                }
            }
            for(JsonArray row:updates.values()){
                changed=true;if(comma)out.write(',');comma=true;JSON.toJson(row,out);
            }
            out.write(']');
        }
        if(changed)write(file,buf.toByteArray());
        return changed;
    }
}
