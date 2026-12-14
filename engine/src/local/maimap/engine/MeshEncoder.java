package local.maimap.engine;

import java.io.*;
import java.nio.*;
import java.util.*;

/** Stream the browser's encodeMesh dictionary directly to gzip. The dictionary,
 * eight-word predictor and flag group must survive arbitrary buffer splits. */
final class MeshEncoder {
    private final OutputStream stream;
    private final int[] table=new int[16384],last=new int[16384],ring=new int[8];
    private final ByteBuffer out=ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN);
    private int flags,words,left,partial,bits;
    MeshEncoder(OutputStream stream,int length){
        if(length<0||(length&3)!=0)throw new IllegalArgumentException("Unaligned mesh");
        Arrays.fill(last,-256);
        this.stream=stream;left=length;
        out.putInt(length);
    }
    void write(byte[] bytes,int start,int length)throws IOException{
        if(length<0||length>left||start<0||start>bytes.length-length)throw new IOException("Invalid mesh segment");
        left-=length;
        int end=start+length;
        for(int i=start;i<end;i++){
            partial|=(bytes[i]&255)<<bits;
            bits+=8;
            if(bits==32){word(partial);partial=bits=0;}
        }
    }
    private void word(int v)throws IOException{
        int i=words++;
        if((i&3)==0){
            if(out.remaining()<17)flush();
            flags=out.position();out.put((byte)0);
        }
        if(v==ring[i&7])return;
        ring[i&7]=v;
        int h=v*0x9e3779b1>>>18,type;
        if(table[h]==v){
            if(i-last[h]<256){type=1;out.put((byte)(i-last[h]));}
            else{type=2;out.putShort((short)h);}
        }else{type=3;table[h]=v;out.putInt(v);}
        last[h]=i;
        out.put(flags,(byte)(out.get(flags)|(type<<((i&3)*2))));
    }
    private void flush()throws IOException{
        stream.write(out.array(),0,out.position());
        out.clear();
    }
    void finish()throws IOException{
        if(left!=0||bits!=0)throw new IOException("Incomplete mesh");
        flush();
    }
}
