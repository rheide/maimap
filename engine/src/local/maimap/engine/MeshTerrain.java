package local.maimap.engine;

import java.io.*;
import java.nio.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Surface extraction for the cache. Rows use the viewer's x,y,z,face,width,
 * height,material,aux layout. Source detail uses tile-local positions and IDs. */
final class MeshTerrain {
    final MeshCatalog catalog;
    final JsonObject tile;
    final int dx,dz,step,width,depth;
    final int[] palette;
    final Set<Integer> trackIds=new HashSet<>();
    final List<int[]> tracks=new ArrayList<>();
    final Map<Long,int[]> tops=new HashMap<>();
    final Map<Integer,List<int[]>> bands=new HashMap<>();
    final BitSet regions=new BitSet(64);
    List<int[]> rows=new ArrayList<>();

    static long key(int x,int z){return ArchiveUpdates.key(x,z);}
    static boolean wall(int f){return f<2||f==4||f==5;}
    static int endX(int[] r){return r[0]+(r[3]<2||r[3]==6?1:r[4]);}
    static int endZ(int[] r){return r[2]+(r[3]<2?r[4]:r[3]<4?r[5]:1);}
    static int region(int x,int z){return (z>>4)*8+(x>>4);}
    byte[] data(JsonObject t,String level)throws IOException{
        return catalog.asset(t.getAsJsonObject("files").get(level).getAsString());
    }
    MeshTerrain(MeshCatalog catalog,JsonObject job)throws IOException{
        this.catalog=catalog;catalog.models.clear();
        tile=job.getAsJsonObject("tile");palette=ArchiveUpdates.palette(tile);
        dx=num(job,"dx");dz=num(job,"dz");step=num(job,"step");
        width=num(tile,"width");depth=num(tile,"depth");
        if(step!=1&&step!=2&&step!=4)throw new IOException("Unsupported mesh step");
        if(tile.has("rails"))for(JsonElement e:tile.getAsJsonArray("rails")){
            int[] r=JSON.fromJson(e,int[].class);
            r[0]+=dx;r[2]+=dz;r[3]=palette[r[3]];
            tracks.add(r);trackIds.add(r[3]);
        }
        if(step==1){
            for(int[] r:Detail.read(data(tile,"1"))){
                r[0]+=dx;r[2]+=dz;r[6]=palette[r[6]];
                if(!trackIds.contains(r[6]))rows.add(r);
            }
            rows=sprites(rows);
        }else grid(job);
        load();
        if(step==1||tile.has("layered"))slabs();
    }
    void load()throws IOException{
        Set<Integer> ids=new HashSet<>(trackIds);
        for(int[] r:rows)ids.add(r[6]);
        catalog.load(ids);
    }
    List<int[]> sprites(List<int[]> input){
        if(catalog.aliases.isEmpty())return input;
        Set<Long> seen=new HashSet<>();List<int[]> out=new ArrayList<>();
        for(int[] r:input){
            Integer m=catalog.aliases.get(r[6]);
            if(m==null){out.add(r);continue;}
            int f=r[3];
            for(int j=0;j<r[5];j++)for(int i=0;i<r[4];i++){
                int x=r[0]+(f<2?0:i),y=r[1]+(f==2||f==3?0:j),z=r[2]+(f<2?i:f<4?j:0);
                if(seen.add(key(y,(x-dx)*128+z-dz)))out.add(new int[]{x,y,z,6,1,1,m,0});
            }
        }
        return out;
    }
    void hints(String name,int threshold){
        if(tile.has(name))for(JsonElement e:tile.getAsJsonArray(name)){
            JsonArray r=e.getAsJsonArray();
            if(r.get(2).getAsInt()>=threshold)regions.set(region(r.get(0).getAsInt(),r.get(1).getAsInt()));
        }
    }
    // Decode the grid itself and only the touching edge of adjacent grids.
    void samples(JsonObject t,boolean neighbor)throws IOException{
        ByteBuffer b=ByteBuffer.wrap(data(t,""+step)).order(ByteOrder.LITTLE_ENDIAN);
        int type=Detail.u(b),size=Detail.u(b),cols=(size+step-1)/step;
        if((type!='G'&&type!='L')||Detail.u(b)!=step)throw new IOException("Invalid height grid");
        int ox=num(t,"x")-num(tile,"x"),oz=num(t,"z")-num(tile,"z");
        int w=num(t,"width"),d=num(t,"depth");
        boolean alongZ=ox+w==0||width==ox;
        int edge=alongZ?(ox<0?(w-1)/step:0):(oz<0?(d-1)/step:0);
        for(int j=0;j<cols;j++)for(int i=0;i<cols;i++){
            int y=type=='G'?b.getInt():Detail.u(b),slot=type=='G'?b.getInt():Detail.word(b),aux=Detail.word(b);
            int a=i*step,c=j*step;
            if(slot==0||a>=w||c>=d)continue;
            if(neighbor){
                if((alongZ?i:j)!=edge)continue;
                int x=dx+(alongZ?(ox<0?-1:width):ox+a),z=dz+(alongZ?oz+c:(oz<0?-1:depth));
                int[] sample={x,y,z};
                for(int k=0;k<Math.min(step,alongZ?d-c:w-a);k++)
                    tops.put(key(x+(alongZ?0:k),z+(alongZ?k:0)),sample);
            }else if(!trackIds.contains(palette[slot-1])){
                int[] r={a+dx,y,c+dz,2,Math.min(step,w-a),Math.min(step,d-c),palette[slot-1],aux};
                tops.put(key(r[0],r[2]),r);rows.add(r);
            }
        }
        if(!neighbor)while(b.hasRemaining()){
            int k=(Detail.u(b)*256+Detail.u(b))*8+Detail.u(b);
            bands.computeIfAbsent(k,v->new ArrayList<>()).add(new int[]{Detail.u(b),Detail.u(b),Detail.word(b),Detail.word(b)});
        }
    }
    void grid(JsonObject job)throws IOException{
        JsonObject files=tile.getAsJsonObject("files");
        boolean auto=job.get("autoGrid").getAsBoolean();
        if(!auto||files.has("structure")||step==2){
            hints("layered",step*12);hints("openSpans",step==2?4:16);
        }else if(step==4)hints("openSpans",64);
        samples(tile,false);
        for(JsonElement n:job.getAsJsonArray("neighbors"))samples(n.getAsJsonObject(),true);
        MeshSpans spans=null;
        List<int[]> detail=Collections.emptyList();
        if(!regions.isEmpty()){
            detail=Detail.read(data(tile,files.has("structure")?"structure":"1"));
            for(int[] r:detail)if(r[3]==2&&r[7]!=0)
                for(int a=r[0]&-step;a<endX(r);a+=step)for(int b=r[2]&-step;b<endZ(r);b+=step){
                    int[] top=tops.get(key(dx+a,dz+b));
                    if(top!=null&&top.length==8&&top[7]==0&&top[6]==palette[r[6]]&&top[1]==r[1])top[7]=r[7];
                }
            if(auto&&(!files.has("structure")||files.get("structure").equals(files.get("1"))||
                tile.has("fullStructure")&&tile.get("fullStructure").getAsBoolean()))spans=new MeshSpans(this,detail);
            else rows.removeIf(r->regions.get(region(r[0]-dx,r[2]-dz)));
        }
        int begin=rows.size();
        for(int i=0;i<begin;i++){
            int[] r=rows.get(i);
            for(int f:SIDES)stitch(r,f,spans==null?null:spans.gaps.get(key(r[0],r[2])));
        }
        if(spans!=null)spans.project(begin);
        else if(!regions.isEmpty()){
            List<int[]> clipped=new ArrayList<>();
            for(int[] r:detail){
                int f=r[3];
                for(int b=r[2]&-16;b<endZ(r);b+=16)for(int a=r[0]&-16;a<endX(r);a+=16){
                    if(!regions.get(region(a,b)))continue;
                    int x=Math.max(r[0],a),z=Math.max(r[2],b);
                    int w=Math.min(endX(r),a+16)-x,h=Math.min(endZ(r),b+16)-z;
                    clipped.add(new int[]{dx+x,r[1],dz+z,f,f<2?h:w,f==2||f==3?h:r[5],palette[r[6]],r[7]});
                }
            }
            for(int[] r:sprites(clipped))if(!trackIds.contains(r[6]))rows.add(r);
        }
        rows=merge(rows);
        if(spans!=null){load();spans.interiors();}
    }
    static final int[] SIDES={0,1,4,5};
    void stitch(int[] r,int f,List<int[]> gaps){
        int x=r[0],y=r[1],z=r[2],w=r[4],h=r[5];
        int X=f==0?x+w:f==1?x-(x==dx?1:step):x;
        int Z=f==4?z+h:f==5?z-(z==dz?1:step):z;
        boolean edge=X<dx||X==dx+width||Z<dz||Z==dz+depth;
        int len=f<2?h:w;
        for(int i=0,end;i<len;i=end){
            int[] other=tops.get(key(X+(f<2?0:i),Z+(f<2?i:0)));
            end=edge?i+1:len;
            while(end<len&&tops.get(key(X+(f<2?0:end),Z+(f<2?end:0)))==other)end++;
            if(other==null||other[1]>=y)continue;
            int low=other[1]+1;
            int a=x+(f==0?w-1:f>=4?i:0),b=z+(f==4?h-1:f<2?i:0);
            List<int[]> strips=bands.get(((x-dx)*256+z-dz)*8+f);
            if(strips!=null)for(int[] s:strips){
                if(s[1]<low||s[0]>y)continue;
                if(s[0]>low)wall(a,b,f,end-i,y,low,s[0]-1,r[6],r[7],gaps);
                wall(a,b,f,end-i,y,Math.max(s[0],low),Math.min(s[1],y),palette[s[2]],s[3],gaps);
                low=s[1]+1;
            }
            wall(a,b,f,end-i,y,low,y,r[6],r[7],gaps);
        }
    }
    void wall(int x,int z,int f,int w,int top,int low,int high,int mat,int aux,List<int[]> gaps){
        if(gaps!=null)for(int[] g:gaps){
            if(g[8]>top||high<=g[1]||low>=g[8])continue;
            if(low<=g[1])rows.add(new int[]{x,low,z,f,w,g[1]-low+1,mat,aux});
            low=g[8];
        }
        if(low<=high)rows.add(new int[]{x,low,z,f,w,high-low+1,mat,aux});
    }

    static List<int[]> merge(List<int[]> rows){return merge(merge(rows,false),true);}
    static List<int[]> merge(List<int[]> rows,boolean vertical){
        Map<Integer,int[]> ends=new HashMap<>();
        List<int[]> out=new ArrayList<>();
        for(int[] r:rows){
            int f=r[3];
            if(f==6||vertical&&f!=2){out.add(r);continue;}
            int axis=vertical||f<2?2:0,len=vertical?5:4;
            int k=(r[2-axis]*257+r[1])*65537^r[6]*193^r[7]*31^r[9-len]*7919^f*997;
            int[] p;
            while((p=ends.get(k))!=null&&(p[3]!=f||p[1]!=r[1]||p[2-axis]!=r[2-axis]||
                    p[9-len]!=r[9-len]||p[6]!=r[6]||p[7]!=r[7]))k=k*5+1;
            if(p!=null&&p[axis]+p[len]==r[axis])p[len]+=r[len];
            else{ends.put(k,r);out.add(r);}
        }
        return out;
    }
    void slabs(){
        Map<List<Integer>,int[]> groups=new LinkedHashMap<>();
        rows.removeIf(r->{
            if(r[3]!=6)return false;
            String kind=catalog.models.get(r[6]).kind;
            if(!kind.equals("slab")&&!kind.equals("layer"))return false;
            int x=Math.floorDiv(r[0],24)*24,z=Math.floorDiv(r[2],24)*24;
            int[] lines=groups.computeIfAbsent(Arrays.asList(x,z,r[1],r[6],r[7]),k->new int[24]);
            lines[r[2]-z]|=1<<(r[0]-x);
            return true;
        });
        groups.forEach((k,lines)->{
            for(int z=0;z<24;z++)while(lines[z]!=0){
                int x=Integer.numberOfTrailingZeros(lines[z]),w=Integer.numberOfTrailingZeros(~(lines[z]>>>x));
                int mask=((1<<w)-1)<<x,h=1;
                while(z+h<24&&(lines[z+h]&mask)==mask)h++;
                for(int i=0;i<h;i++)lines[z+i]&=~mask;
                rows.add(new int[]{k.get(0)+x,k.get(2),k.get(1)+z,6,w,h,k.get(3),k.get(4)});
            }
        });
    }
}
