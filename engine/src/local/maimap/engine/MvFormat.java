package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import org.h2.mvstore.*;
import org.h2.mvstore.type.*;

/** Explicit, non-serializing types. Values with one field (including blobs) have no framing. */
final class MvFormat {
    static MVStore open(Path p,boolean create,int cache)throws IOException{
        if(Files.isSymbolicLink(p)||create==Files.exists(p))throw new IOException("Invalid store path "+p);
        MVStore.Builder b=new MVStore.Builder().fileName(p.toString()).autoCommitDisabled().cacheSize(cache);
        return (create?b.keysPerPage(16):b.readOnly()).open();
    }
    static MVMap<String,byte[]> table(MVStore db,String name){
        return db.openMap(name,new MVMap.Builder<String,byte[]>().keyType(StringDataType.INSTANCE).valueType(ByteArrayDataType.INSTANCE));
    }
    static String text(byte[] b){return new String(b,StandardCharsets.UTF_8);}
    static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static byte[] pack(byte[]... values)throws IOException{
        ByteArrayOutputStream buf=new ByteArrayOutputStream();
        DataOutputStream out=new DataOutputStream(buf);
        for(byte[] v:values){out.writeInt(v==null?-1:v.length);if(v!=null)out.write(v);}
        return buf.toByteArray();
    }
    static byte[][] unpack(byte[] row,int fields)throws IOException{
        DataInputStream in=new DataInputStream(new ByteArrayInputStream(row));
        byte[][] data=new byte[fields][];
        for(int i=0;i<fields;i++){
            int len=in.readInt();
            if(len< -1||len>in.available())throw new IOException("Invalid MV row");
            if(len>=0){data[i]=new byte[len];in.readFully(data[i]);}
        }
        if(in.available()!=0)throw new IOException("Unexpected MV field");
        return data;
    }
}
