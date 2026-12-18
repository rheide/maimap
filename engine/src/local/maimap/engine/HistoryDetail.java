package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Lossless one-hop deltas. Reuse unchanged 16x16 groups of face records.
 * A face belongs to the group of its origin, even if it spans a boundary.
 * The order stream preserves the exact original draw order. */
final class HistoryDetail {
    static final String DETAIL="(?:lod-1|structure)-[0-9a-f]{64}\\.bin\\.gz";
    final byte[] raw,order;
    final int fields,count;
    final int[][] groups=new int[64][];
    HistoryDetail(byte[] raw)throws IOException{
        this.raw=raw;
        fields=raw[0]=='S'?10:15;
        count=(raw.length-1)/fields;
        if((raw[0]!='S'&&raw[0]!='J')||count*fields+1!=raw.length||count>2000000)throw new IOException("Unsupported detail");
        order=new byte[count];
        int[] offsets=new int[64];
        for(int i=0;i<count;i++){
            int x=raw[1+i]&255,z=raw[1+i+(fields==10?2:5)*count]&255;
            if(x>=128||z>=128)throw new IOException("Detail outside tile");
            order[i]=(byte)((x>>4)+8*(z>>4));
            offsets[order[i]]++;
        }
        for(int g=0;g<64;g++)groups[g]=new int[offsets[g]];
        for(int i=count-1;i>=0;i--)groups[order[i]][--offsets[order[i]]]=i;
    }
    boolean same(HistoryDetail base,int g){
        int[] a=groups[g],b=base.groups[g];
        if(a.length!=b.length)return false;
        for(int f=0;f<fields;f++)for(int j=0;j<a.length;j++)
            if(raw[1+count*f+a[j]]!=base.raw[1+base.count*f+b[j]])return false;
        return true;
    }
    byte[] diff(HistoryDetail base)throws IOException{
        if(fields!=base.fields)return null;
        long changed=0;
        for(int g=0;g<64;g++)if(!same(base,g))changed|=1L<<g;
        ByteArrayOutputStream buf=new ByteArrayOutputStream();
        try(DataOutputStream out=new DataOutputStream(buf)){
            out.writeLong(changed);out.writeInt(count);out.write(order);
            for(int f=0;f<fields;f++)for(int i=0;i<count;i++)
                if((changed&(1L<<order[i]))!=0)out.write(raw[1+f*count+i]);
        }
        return gzip(buf.toByteArray());
    }
    byte[] restore(byte[] patch)throws IOException{
        DataInputStream in=new DataInputStream(new ByteArrayInputStream(unzip(patch)));
        long changed=in.readLong();int n=in.readInt();
        if(n<0||n>2000000)throw new IOException("Bad detail count");
        byte[] sequence=new byte[n],result=new byte[n*fields+1];
        result[0]=raw[0];in.readFully(sequence);
        int[] cursors=new int[64];
        for(int f=0;f<fields;f++){
            Arrays.fill(cursors,0);
            for(int i=0;i<n;i++){
                int g=sequence[i];
                result[1+f*n+i]=(changed&(1L<<g))!=0?in.readByte():raw[1+f*count+groups[g][cursors[g]++]];
            }
        }
        if(in.read()!=-1)throw new IOException("Trailing patch data");
        return result;
    }
    static String anchor(MvDatabase db,String name)throws IOException{
        byte[] row=db.get("details",name);
        return row==null?null:text(MvFormat.unpack(row,3)[0]);
    }
    static void record(MvDatabase c,Path site,String key,String since,JsonObject old,JsonObject tile)throws IOException{
        JsonObject files=tile.getAsJsonObject("files"),prior=old.getAsJsonObject("files");
        Set<String> seen=new HashSet<>();
        for(String layer:new String[]{"1","structure"}){
            String name=str(files,layer,""),previous=str(prior,layer,"");
            if(!name.matches(DETAIL)||!seen.add(name))continue;
            if(anchor(c,name)==null){
                if(!previous.matches(DETAIL)||name.equals(previous))continue;
                String base=anchor(c,previous);
                if(base==null)base=previous;
                if(name.equals(base))continue;
                try{
                    byte[] content=Published.read(site.resolve(name));
                    if(content.length<512)continue;
                    byte[] raw=unzip(content);
                    HistoryDetail source=new HistoryDetail(unzip(Published.read(site.resolve(base))));
                    byte[] diff=new HistoryDetail(raw).diff(source);
                    if(diff==null||diff.length+384>=content.length||!Arrays.equals(raw,source.restore(diff)))continue;
                    c.put("details",name,MvFormat.pack(bytes(base),diff,hash(raw)));
                }catch(IOException unsupported){continue;} // Other encodings retain the complete file.
            }
            c.put("detail_refs",key+"/"+since+"/"+name,bytes(name));
        }
    }
    static byte[] restore(Path dir,String name)throws IOException{
        if(name.matches(DETAIL)&&MvFiles.exists(MvFiles.history(dir)))return MvRead.restore(dir,name);
        return null;
    }
}
