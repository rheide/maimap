package local.maimap.engine;

import java.io.*;
import java.util.*;
import java.nio.file.*;
import java.util.zip.*;

/** Bounded, read-only Anvil access. No game classes, world creation or chunk requests. */
final class Anvil {
    static final int LIMIT=32*1024*1024;
    static class Tag extends HashMap<String,Object> {
        int number(String k,int fallback){Object n=get(k);return n instanceof Number?((Number)n).intValue():fallback;}
        String str(String k){return Objects.toString(get(k),"");}
        Tag tag(String k){return get(k) instanceof Tag?(Tag)get(k):new Tag();}
        @SuppressWarnings("unchecked") <T> List<T> list(String k){return (List<T>)getOrDefault(k,Collections.emptyList());}
    }
    private final DataInputStream in;
    private int count;
    private Anvil(InputStream src){in=new DataInputStream(new BufferedInputStream(src));}
    static Tag read(InputStream input)throws IOException{
        try(InputStream src=input){
            Anvil n=new Anvil(src);
            if(n.in.readUnsignedByte()!=10)throw new IOException("Expected compound NBT");
            n.in.readUTF();
            return (Tag)n.value(10,0);
        }
    }
    int length(int bytes)throws IOException{
        int size=in.readInt();
        if(size<0||size>(LIMIT-count)/bytes)throw new IOException("Oversized NBT array");
        count+=size*bytes;
        return size;
    }
    Object value(int type,int depth)throws IOException{
        if(depth>128||(count+=16)>LIMIT)throw new IOException("NBT limit");
        switch(type){
            case 1:return in.readByte();
            case 2:return in.readShort();
            case 3:return in.readInt();
            case 4:return in.readLong();
            case 5:return in.readFloat();
            case 6:return in.readDouble();
            case 7:byte[] b=new byte[length(1)];in.readFully(b);return b;
            case 8:return in.readUTF();
            case 9:{
                int element=in.readUnsignedByte(),n=length(8);
                List<Object> list=new ArrayList<>();
                for(int i=0;i<n;i++)list.add(value(element,depth+1));
                return list;
            }
            case 10:{
                Tag result=new Tag();int t;
                while((t=in.readUnsignedByte())!=0)result.put(in.readUTF(),value(t,depth+1));
                return result;
            }
            case 11:int[] ints=new int[length(4)];for(int i=0;i<ints.length;i++)ints[i]=in.readInt();return ints;
            case 12:long[] longs=new long[length(8)];for(int i=0;i<longs.length;i++)longs[i]=in.readLong();return longs;
            default:throw new IOException("Bad NBT type "+type);
        }
    }
    // Some Forge feature lists exceed the per-chunk NBT budget. Decode and
    // discard one start at a time, retaining no inventories or piece data.
    static void features(Path path,java.util.function.Consumer<Tag> consume)throws IOException{
        try(InputStream src=Files.newInputStream(path); GZIPInputStream gz=new GZIPInputStream(src)){
            Anvil n=new Anvil(gz);
            if(n.in.readUnsignedByte()!=10)throw new IOException("Expected root tag");
            n.in.readUTF();
            n.features(0,consume);
            if(n.in.read()!=-1)throw new IOException("Trailing NBT");
        }
    }
    private void features(int depth,java.util.function.Consumer<Tag> consume)throws IOException{
        int type;
        while((type=in.readUnsignedByte())!=0){
            String name=in.readUTF();
            if(depth==2){
                count=0;
                Object start=value(type,0);
                if(start instanceof Tag)consume.accept((Tag)start);
            }else if(type==10&&name.equals(depth==0?"data":"Features"))features(depth+1,consume);
            else value(type,0);
        }
    }
    static Tag level(Path save)throws IOException{
        try(InputStream in=Files.newInputStream(save.resolve("level.dat"))){return read(new GZIPInputStream(in));}
    }
    static Path region(Path save,int x,int z){
        return save.resolve("region/r."+(x>>5)+"."+(z>>5)+".mca");
    }
    static long timestamp(Path save,int x,int z)throws IOException{
        Path path=region(save,x,z);
        if(!Files.isRegularFile(path))return 0;
        try(RandomAccessFile f=new RandomAccessFile(path.toFile(),"r")){
            int slot=((x&31)+32*(z&31))*4;
            f.seek(slot);
            if((f.readInt()>>>8)<2)return 0;
            f.seek(4096+slot);
            return Math.min((f.readInt()&0xffffffffL)*1000+999,Files.getLastModifiedTime(path).toMillis());
        }
    }
    static Tag chunk(Path save,int x,int z)throws IOException{
        Path path=region(save,x,z);
        if(!Files.isRegularFile(path))return null;
        try(RandomAccessFile f=new RandomAccessFile(path.toFile(),"r")){
            f.seek(((x&31)+32*(z&31))*4);
            int entry=f.readInt(),offset=entry>>>8;
            if(offset<2||(entry&255)==0)return null;
            f.seek(offset*4096L);
            int length=f.readInt()-1,type=f.readUnsignedByte();
            if(length<0||length+5L>(entry&255)*4096L)throw new IOException("Invalid region entry "+path);
            InputStream raw;
            if((type&128)!=0)raw=Files.newInputStream(path.resolveSibling("c."+x+"."+z+".mcc"));
            else{byte[] bytes=new byte[length];f.readFully(bytes);raw=new ByteArrayInputStream(bytes);}
            try(InputStream stream=raw){
                switch(type&127){
                    case 1:return read(new GZIPInputStream(stream));
                    case 2:return read(new InflaterInputStream(stream));
                    case 3:return read(stream);
                    default:throw new IOException("Unsupported region compression "+type+" in "+path);
                }
            }
        }
    }
}
