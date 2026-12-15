package local.maimap.engine;

import java.io.*;
import java.util.*;
import java.nio.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Format contract. No Minecraft IDs, numeric metadata or version-specific height limits. */
final class Tile {
    static final int N=128;
    final int x,z,width,depth;
    int min=Integer.MAX_VALUE,max=Integer.MIN_VALUE;
    final Map<Integer,Integer> palette=new LinkedHashMap<>();
    final Map<Integer,byte[]> levels=new TreeMap<>();
    final int[] heights=new int[N*N],tops=new int[N*N];
    private short[] topAux;
    boolean predicted;
    final boolean[] covered=new boolean[N*N];
    final List<int[]> rows=new ArrayList<>();
    // Position observations for the live archive merge, including empty renders.
    final Map<Integer,Integer> observed=new HashMap<>();
    final Map<Integer,Integer> spans=new HashMap<>();
    Tile(int x,int z,int w,int d){
        this.x=x;this.z=z;width=w;depth=d;
        Arrays.fill(heights,Integer.MIN_VALUE);
    }
    void face(int a,int y,int b,int f,int global,int aux){
        int local=palette.computeIfAbsent(global,k->palette.size());
        min=Math.min(y,min);max=Math.max(y,max);
        rows.add(new int[]{a,y,b,f,1,1,local,aux});
        top(a,y,b,f,local,aux);
    }
    void top(int a,int y,int b,int f,int local,int aux){
        int i=b*N+a;
        if((f==2||f==6)&&y>heights[i]){
            heights[i]=y;tops[i]=local+1;
            // Placement masks describe model connections, not a top face.
            if(f==2&&aux!=0&&topAux==null)topAux=new short[N*N];
            if(topAux!=null)topAux[i]=(short)(f==2?aux:0);
        }
    }
    void resampleTops(java.util.function.IntPredicate excluded){
        Arrays.fill(heights,Integer.MIN_VALUE);
        Arrays.fill(tops,0);
        topAux=null;
        for(int[] r:rows)if(r[3]==2||(r[3]==6&&!excluded.test(r[6])))
            top(r[0],r[1],r[2],r[3],r[6],r[7]);
    }
    JsonObject metadata(){
        int columns=0;for(boolean b:covered)if(b)columns++;
        JsonObject t=obj("x",x,"z",z,"width",width,"depth",depth,"columns",columns,
            "ymin",min,"ymax",max+1,"palette",palette.keySet());
        if(predicted||columns<width*depth){
            BitSet mask=new BitSet();
            for(int i=0;i<covered.length;i++)if(covered[i])mask.set(i);
            t.addProperty(predicted?"coverage":"savedMask",columns==width*depth?"full":Base64.getEncoder().encodeToString(mask.toByteArray()));
        }
        if(!spans.isEmpty()){
            JsonArray arr=new JsonArray();
            spans.forEach((k,gap)->arr.add(JSON.toJsonTree(new int[]{(k%8)*16,(k/8)*16,gap})));
            t.add("openSpans",arr);
        }
        return t;
    }
    // Merge consecutive runs in the two axes of each exposed plane.
    List<int[]> rectangles(){
        List<int[]> out=new ArrayList<>();
        rows.sort((a,b)->{
            int f=a[3];if(f!=b[3])return f-b[3];
            int plane=f<2?0:f<4?1:2,v=f<2?1:f<4?2:1,u=f<2?2:0;
            int cmp=Integer.compare(a[plane],b[plane]);
            if(cmp==0)cmp=Integer.compare(a[v],b[v]);
            return cmp!=0?cmp:Integer.compare(a[u],b[u]);
        });
        int[] last=null;
        for(int[] r:rows){
            int f=r[3],u=f<2?2:0;
            if(f!=6&&last!=null&&f==last[3]&&r[6]==last[6]&&r[7]==last[7]&&r[1]==last[1]&&
               r[2-u]==last[2-u]&&r[u]==last[u]+last[4])last[4]++;
            else{last=r.clone();out.add(last);}
        }
        return out;
    }
    static byte[] rawDetail(List<int[]> rect)throws IOException{
        // J: field-ordered x:u8, y:i32, z,side,w,h:u8, local:u32, aux:u16.
        int n=rect.size();byte[] body=new byte[1+n*15];body[0]='J';
        int[] sizes={1,4,1,1,1,1,4,2};
        for(int i=0;i<n;i++){
            int[] r=rect.get(i);int p=i+1;
            for(int j=0;j<8;j++)for(int k=0;k<sizes[j];k++,p+=n)body[p]=(byte)(r[j]>>>(8*k));
        }
        return body;
    }
    void encode()throws IOException{
        levels.put(1,gzip(rawDetail(rectangles())));
        for(int step:new int[]{2,4,8,16}){
            int cells=N/step;
            ByteBuffer grid=buffer(3+cells*cells*10);
            grid.put((byte)'G').put((byte)N).put((byte)step);
            int[] ys=new int[step*step];
            for(int b=0;b<N;b+=step)for(int a=0;a<N;a+=step){
                boolean complete=true;int count=0,mat=0,best=0;short aux=0;
                Map<Integer,Integer> freq=new HashMap<>();
                for(int j=b;j<Math.min(depth,b+step);j++)for(int i=a;i<Math.min(width,a+step);i++){
                    int pos=j*N+i;
                    if(!covered[pos])complete=false;
                    if(tops[pos]==0)continue;
                    ys[count++]=heights[pos];
                    int votes=freq.merge(tops[pos],1,Integer::sum);
                    if(votes>best){mat=tops[pos];best=votes;if(topAux!=null)aux=topAux[pos];}
                }
                Arrays.sort(ys,0,count);
                grid.putInt(count==0?0:ys[count*(step>=16?3:2)/4]).putInt(complete?mat:0).putShort(complete?aux:(short)0);
            }
            levels.put(step,gzip(grid.array()));
        }
        rows.clear();
    }
}
