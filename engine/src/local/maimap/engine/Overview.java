package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.*;
import java.util.*;
import static local.maimap.engine.IO.*;
import static local.maimap.engine.ArchiveUpdates.key;

/** Group native height grids into the same 64-cell overview hierarchy as imported maps. */
final class Overview {
    static final int N=64, STRIDE=10, EDGE=N*N*STRIDE, END=EDGE+4*N*4;
    static final int[] DX={1,-1,0,0}, DZ={0,0,1,-1};
    final Storage store;
    final Map<Integer,JsonObject> materials=new HashMap<>();
    final JsonObject cache=new JsonObject();
    final JsonObject old;
    final int originX,originZ;
    Overview(Storage s,int x,int z){
        store=s;old=s.settings.getAsJsonObject("overview2");originX=x;originZ=z;
    }
    static JsonObject build(Storage store)throws IOException{
        if(store.tiles.isEmpty())return null;
        JsonObject first=store.tiles.firstEntry().getValue();
        Overview pages=new Overview(store,num(first,"x")&127,num(first,"z")&127);
        if(store.tiles.size()<256&&pages.old==null)return null;
        for(JsonObject t:store.tiles.values()){
            if((num(t,"x")&127)!=pages.originX||(num(t,"z")&127)!=pages.originZ||
               !t.getAsJsonObject("files").has("16"))return null;
        }
        return pages.generate();
    }
    final class Group {
        final int x,z,step;
        final List<JsonObject> sources=new ArrayList<>();
        String digest;
        ByteBuffer grid;
        Group(int x,int z,int step){this.x=x;this.z=z;this.step=step;}
        ByteBuffer cells()throws IOException{
            if(grid!=null)return grid;
            grid=buffer(END);
            for(JsonObject tile:sources){
                int source=step==16?16:step/2;
                String file=tile.getAsJsonObject("files").get(""+source).getAsString();
                byte[] bytes=unzip(Published.read(store.db,store.site,file));
                ByteBuffer in=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                int a=(num(tile,"x")-originX)/step-x*N,b=(num(tile,"z")-originZ)/step-z*N;
                if(step==16){
                    if(bytes.length!=643||bytes[0]!='G')throw new IOException("Invalid saved overview grid");
                    JsonArray palette=tile.getAsJsonArray("palette");
                    in.position(3);
                    for(int j=0;j<8;j++)for(int i=0;i<8;i++){
                        int y=in.getInt(),m=in.getInt();short aux=in.getShort();
                        if(m==0)continue;
                        grid.position(((b+j)*N+a+i)*STRIDE);
                        grid.putInt(y).putInt(palette.get(m-1).getAsInt()+1).putShort(aux);
                    }
                }else{
                    for(int j=0;j<N;j+=2)for(int i=0;i<N;i+=2){
                        int best=choose(in,(j*N+i)*STRIDE);
                        if(best<0)continue;
                        grid.position(((b+j/2)*N+a+i/2)*STRIDE);
                        grid.put(bytes,best,STRIDE);
                    }
                }
            }
            return grid;
        }
        JsonObject publish(Map<Long,Group> groups)throws IOException{
            Group[] neighbors=new Group[4];
            StringBuilder input=new StringBuilder(digest);
            for(int side=0;side<4;side++){
                Group g=neighbors[side]=groups.get(key(x+DX[side],z+DZ[side]));
                input.append(':').append(g==null?"":g.digest);
            }
            String signature=hex(hash(bytes(input.toString())));
            String k=step+":"+x+","+z;
            JsonObject prior=old==null?null:old.getAsJsonObject(k);
            if(prior!=null&&signature.equals(str(prior,"signature",""))){
                cache.add(k,prior);return prior.getAsJsonObject("tile");
            }
            ByteBuffer buf=cells();
            for(int side=0;side<4;side++){
                ByteBuffer other=neighbors[side]==null?null:neighbors[side].cells();
                for(int i=0;i<N;i++){
                    int p=STRIDE*(side==0?i*N:side==1?i*N+N-1:side==2?i:(N-1)*N+i);
                    int y=other!=null&&other.getInt(p+4)!=0?other.getInt(p):Integer.MIN_VALUE;
                    buf.putInt(EDGE+4*(side*N+i),y);
                }
            }
            JsonObject palette=new JsonObject();
            int low=Integer.MAX_VALUE,high=Integer.MIN_VALUE;
            for(int p=0;p<EDGE;p+=STRIDE){
                int id=buf.getInt(p+4)-1;
                if(id<0)continue;
                low=Math.min(low,buf.getInt(p));high=Math.max(high,buf.getInt(p));
                if(!palette.has(""+id))palette.add(""+id,materials.computeIfAbsent(id,n->ArchiveCatalog.summary(store.models.rows.get(n))));
            }
            if(low>high)low=high=0;
            ByteArrayOutputStream raw=new ByteArrayOutputStream();
            raw.write(buf.array());raw.write(bytes(JSON.toJson(palette)));
            String file=Published.put(store.db,"lod-"+step,gzip(raw.toByteArray()));
            JsonObject tile=obj("x",originX+x*N*step,"z",originZ+z*N*step,"width",N*step,"depth",N*step,
                "ymin",low,"ymax",high+1,"wide",true,"signedY",true,"files",obj(""+step,file));
            cache.add(k,obj("tile",tile,"signature",signature));
            if(store.timeline!=null)store.timeline.edited(step,tile,false);
            return tile;
        }
    }
    // Favor a representative material and use its original elevation and tint.
    static int choose(ByteBuffer b,int start){
        int best=-1,score=-1;
        for(int d:OFFSETS){
            int p=start+d,m=b.getInt(p+4);
            if(m==0)continue;
            int votes=0;
            for(int e:OFFSETS)if(b.getInt(start+e+4)==m&&b.getShort(start+e+8)==b.getShort(p+8))votes++;
            if(votes>score||votes==score&&b.getInt(p)>b.getInt(best)){best=p;score=votes;}
        }
        return best;
    }
    static final int[] OFFSETS={0,STRIDE,N*STRIDE,(N+1)*STRIDE};
    JsonObject generate()throws IOException{
        JsonObject levels=new JsonObject();
        Collection<JsonObject> inputs=store.tiles.values();
        for(int step=16;step<=256;step*=2){
            Map<Long,Group> groups=new TreeMap<>();
            for(JsonObject t:inputs){
                int x=Math.floorDiv(num(t,"x")-originX,N*step),z=Math.floorDiv(num(t,"z")-originZ,N*step);
                long pos=key(x,z);
                Group g=groups.get(pos);
                if(g==null)groups.put(pos,g=new Group(x,z,step));
                g.sources.add(t);
            }
            for(Group g:groups.values()){
                StringBuilder s=new StringBuilder();
                for(JsonObject t:g.sources)s.append(t.get("x")).append(',').append(t.get("z")).append(':')
                    .append(step==16?t.get("liveVersion"):t.get("files")).append(';');
                g.digest=hex(hash(bytes(s.toString())));
            }
            inputs=new ArrayList<>();
            JsonArray level=new JsonArray();
            for(Group g:groups.values()){
                JsonObject t=g.publish(groups);level.add(t);inputs.add(t);
            }
            levels.add(""+step,level);
        }
        if(old!=null&&store.timeline!=null)for(Map.Entry<String,JsonElement> e:old.entrySet())if(!cache.has(e.getKey()))
            store.timeline.edited(Integer.parseInt(e.getKey().split(":")[0]),e.getValue().getAsJsonObject().getAsJsonObject("tile"),true);
        store.settings.add("overview2",cache);
        return levels;
    }
}
