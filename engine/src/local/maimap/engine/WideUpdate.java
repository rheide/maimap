package local.maimap.engine;

import java.util.*;
import java.nio.*;
import java.nio.file.*;
import java.io.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;
import static local.maimap.engine.ArchiveUpdates.key;

/** Propagate modified 16-block samples into existing overview pages. */
final class WideUpdate {
    final ArchiveUpdates writer;
    WideUpdate(ArchiveUpdates writer){this.writer=writer;}
    static final int N=64,END=64*64*7+512;
    static class Page {
        JsonObject tile,palette;
        ByteBuffer cells;
        Page(JsonObject tile,byte[] raw){
            this.tile=tile;
            cells=ByteBuffer.wrap(raw,0,END).order(ByteOrder.LITTLE_ENDIAN);
            palette=parse(text(Arrays.copyOfRange(raw,END,raw.length)));
        }
    }
    void refresh(Set<String> changed)throws IOException{
        Map<Long,int[]> samples=new HashMap<>();
        for(String k:changed){
            JsonObject t=writer.tiles.get(k);int x=num(t,"x"),z=num(t,"z");
            int[] ids=ArchiveUpdates.palette(t);
            byte[] raw=unzip(Published.read(writer.db,writer.site,t.getAsJsonObject("files").get("16").getAsString()));
            ByteBuffer b=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            for(int j=Math.floorMod(8-z,16);j<num(t,"depth");j+=16)for(int i=Math.floorMod(8-x,16);i<num(t,"width");i+=16){
                int p=3+5*(j/16*8+i/16),m=b.getShort(p+1)&65535;
                samples.put(key((x+i)>>4,(z+j)>>4),new int[]{raw[p]&255,m==0?0:ids[m-1]+1,b.getShort(p+3)&65535});
            }
        }
        for(int step=16;step<=256;step*=2){
            JsonArray level=writer.scene.getAsJsonObject("wide").getAsJsonArray(""+step);
            if(level==null)break;
            Map<Long,JsonObject> index=new HashMap<>();
            for(JsonElement e:level){
                JsonObject t=e.getAsJsonObject();index.put(key(num(t,"x")/(step*N),num(t,"z")/(step*N)),t);
            }
            Map<Long,Page> dirty=new HashMap<>();Map<Long,int[]> next=new HashMap<>();
            for(Map.Entry<Long,int[]> e:samples.entrySet()){
                long k=e.getKey();int x=(int)(k>>32),z=(int)k;
                Page page=load(index,dirty,x>>6,z>>6,step);
                if(page==null){
                    int size=step*N;
                    JsonObject t=obj("x",(x>>6)*size,"z",(z>>6)*size,"width",size,"depth",size,
                        "ymin",0,"ymax",256,"wide",true,"files",obj());
                    long pos=key(x>>6,z>>6);
                    byte[] empty=new byte[END+2];empty[END]='{';empty[END+1]='}';
                    page=new Page(t,empty);
                    level.add(t);index.put(pos,t);dirty.put(pos,page);
                }
                int[] v=e.getValue();int i=x&63,j=z&63,p=(j*N+i)*7;
                ByteBuffer b=page.cells;
                if((b.get(p)&255)==v[0]&&b.getInt(p+1)==v[1]&&(b.getShort(p+5)&65535)==v[2])continue;
                b.put(p,(byte)v[0]);b.putInt(p+1,v[1]);b.putShort(p+5,(short)v[2]);
                if(v[1]!=0&&!page.palette.has(""+(v[1]-1))){
                    JsonObject m=writer.catalog.summary(v[1]-1);
                    if(m==null)m=obj("kind","cube","name",writer.catalog.name(v[1]-1),"faces",new int[]{-1,-1,-1,-1,-1,-1});
                    page.palette.add(""+(v[1]-1),m);
                }
                if(i==0)edge(load(index,dirty,(x>>6)-1,z>>6,step),j,v);
                if(i==63)edge(load(index,dirty,(x>>6)+1,z>>6,step),N+j,v);
                if(j==0)edge(load(index,dirty,x>>6,(z>>6)-1,step),2*N+i,v);
                if(j==63)edge(load(index,dirty,x>>6,(z>>6)+1,step),3*N+i,v);
                List<int[]> children=new ArrayList<>();
                for(int a:new int[]{0,1,N,N+1}){
                    int q=((j&62)*N+(i&62)+a)*7;
                    if(b.getInt(q+1)!=0)children.add(new int[]{b.get(q)&255,b.getInt(q+1),b.getShort(q+5)&65535});
                }
                int[] best=new int[3];
                if(!children.isEmpty()){
                    int median=children.stream().mapToInt(c->c[0]).sorted().toArray()[children.size()/2];
                    int score=Integer.MIN_VALUE;
                    for(int[] c:children){
                        int votes=-Math.abs(c[0]-median);
                        for(int[] other:children)if(other[1]==c[1]&&other[2]==c[2])votes+=256;
                        if(votes>score){best=c;score=votes;}
                    }
                }
                next.put(key(x>>1,z>>1),best);
            }
            for(Page page:dirty.values()){
                if(writer.app.history.enabled)writer.app.history.timeline.edited(step,page.tile,false);
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                out.write(page.cells.array(),0,END);out.write(bytes(JSON.toJson(page.palette)));
                page.tile.getAsJsonObject("files").addProperty(""+step,Published.put(writer.db,"lod-"+step,gzip(out.toByteArray())));
            }
            samples=next;
        }
    }
    void edge(Page page,int n,int[] cell){
        if(page!=null)page.cells.putShort(64*64*7+2*n,(short)(cell[1]==0?0:cell[0]+1));
    }
    Page load(Map<Long,JsonObject> index,Map<Long,Page> dirty,int x,int z,int step)throws IOException{
        long k=key(x,z);JsonObject t=index.get(k);if(t==null)return null;
        if(!dirty.containsKey(k)){
            byte[] raw=unzip(Published.read(writer.db,writer.site,t.getAsJsonObject("files").get(""+step).getAsString()));
            dirty.put(k,new Page(t,raw));
        }
        return dirty.get(k);
    }
}
