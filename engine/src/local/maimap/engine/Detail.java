package local.maimap.engine;

import java.io.*;
import java.nio.*;
import java.util.*;

/** Decode all published detail rectangle formats, including shared motifs. */
final class Detail {
    static int u(ByteBuffer b){return b.get()&255;}
    static int word(ByteBuffer b){return b.getShort()&65535;}
    static void flat(ByteBuffer b,int count,int dx,int dy,int dz,List<int[]> out){
        while(count-->0)out.add(new int[]{u(b)+dx,u(b)+dy,u(b)+dz,u(b),u(b),u(b),word(b),word(b)});
    }
    static List<int[]> read(byte[] raw)throws IOException{
        ByteBuffer b=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        int type=u(b);
        List<int[]> out=new ArrayList<>();
        if(type=='S'||type=='J'){
            int fields=type=='J'?15:10,n=b.remaining()/fields;
            if(n*fields!=b.remaining())throw new IOException("Truncated detail");
            byte[] row=new byte[fields];ByteBuffer v=ByteBuffer.wrap(row).order(ByteOrder.LITTLE_ENDIAN);
            for(int i=0;i<n;i++){
                for(int j=0;j<fields;j++)row[j]=raw[1+i+j*n];
                v.rewind();
                if(type=='S')flat(v,1,0,0,0,out);
                else out.add(new int[]{u(v),v.getInt(),u(v),u(v),u(v),u(v),v.getInt(),word(v)});
            }
        }else if(type=='M'||type=='P'){
            if(type=='P')flat(b,b.getInt(),0,0,0,out);
            int n=b.getInt();
            if(n<0||n>65536)throw new IOException("Invalid motif count");
            ByteBuffer[] patterns=new ByteBuffer[n];
            for(int i=0;i<n;i++){
                int length=b.getInt();
                patterns[i]=b.slice().order(ByteOrder.LITTLE_ENDIAN);
                patterns[i].limit(length);b.position(b.position()+length);
            }
            while(b.hasRemaining()){
                int x=u(b),y=u(b),z=u(b);
                ByteBuffer pattern=patterns[word(b)];pattern.rewind();
                flat(pattern,pattern.remaining()/10,x,y,z,out);
            }
        }else{
            if(type=='H'){
                int n=u(b);
                for(int i=0;i<n*n;i++){
                    int y=u(b),m=word(b),aux=word(b);
                    if(m>0)out.add(new int[]{i%n,y,i/n,2,1,1,m-1,aux});
                }
            }else if(type!='R')throw new IOException("Unsupported detail format "+type);
            flat(b,b.remaining()/10,0,0,0,out);
        }
        return out;
    }
    static void expand(List<int[]> rows,Tile tile,int dx,int dz,int[] palette){
        for(int[] r:rows){
            int f=r[3];
            for(int j=0;j<r[5];j++)for(int i=0;i<r[4];i++){
                int x=r[0]+dx+(f<2?0:i),z=r[2]+dz+(f<2?i:f<4?j:0);
                if(x<0||z<0||x>=tile.width||z>=tile.depth)continue;
                tile.face(x,r[1]+(f==2||f==3?0:j),z,f,palette[r[6]],r[7]);
            }
        }
    }
}
