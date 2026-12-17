package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;
import static local.maimap.engine.ArchiveUpdates.key;

/** The bridge sends positions only. The map process discovers saved terrain on disk. */
final class Nearby {
    final Engine app;
    final int radius;
    final Path signal;
    final Map<Long,Integer> extra=new HashMap<>();
    long retry;
    String previous="";
    final Map<Long,BitSet> regions=new HashMap<>();
    final LinkedHashSet<Long> pending=new LinkedHashSet<>();
    Nearby(Engine app){
        this.app=app;
        radius=Integer.parseInt(app.options.getProperty("playerRadius","0"));
        if(radius<0||radius>32)throw new IllegalArgumentException("playerRadius must be 0..32");
        signal=app.bridge.resolve("nearby.tsv");
    }
    int nextId=-1;
    void index(){
        for(int id:app.store.tiles.keySet())if(id<0)nextId=Math.min(nextId,id-1);
        app.store.tiles.forEach((id,t)->{if(id<0)extra.put(key(num(t,"x"),num(t,"z")),id);});
    }
    Integer id(int i,int j,boolean create){
        if(i>=0&&j>=0&&i<app.cols&&j<app.cols)return j*app.cols+i;
        long k=key(app.x+i*128,app.z+j*128);
        if(!create)return extra.get(k);
        return extra.computeIfAbsent(k,v->nextId--);
    }
    void dirty(int a,int b,Set<Integer> ids){
        for(int j=(b-Surface.H)>>7;j<=(b+15+Surface.H)>>7;j++)
            for(int i=(a-Surface.H)>>7;i<=(a+15+Surface.H)>>7;i++){
                Integer id=id(i,j,false);
                if(id!=null&&id<0&&app.store.tiles.containsKey(id))ids.add(id);
            }
    }

    static void request(Set<Long> tiles,int x,int z,int radius,int ox,int oz){
        for(int ring=0;ring<=radius;ring++){
            int left=((x-ring)*16-ox)>>7,right=((x+ring)*16+15-ox)>>7;
            int top=((z-ring)*16-oz)>>7,bottom=((z+ring)*16+15-oz)>>7;
            for(int j=top;j<=bottom;j++)for(int i=left;i<=right;i++)
                if(i==left||i==right||j==top||j==bottom)tiles.add(key(ox+128*i,oz+128*j));
        }
    }
    boolean refresh(int ox,int oz)throws IOException{
        if(radius==0||!Files.isRegularFile(signal,LinkOption.NOFOLLOW_LINKS))return false;
        long now=System.currentTimeMillis();
        if(now-Files.getLastModifiedTime(signal).toMillis()>60000||Files.size(signal)>262144)return false;
        String sample=text(Files.readAllBytes(signal));
        if(!previous.equals(sample)||now>=retry){
            previous=sample;retry=now+30000;
            Set<Long> active=new LinkedHashSet<>();
            for(String line:sample.split("\n")){
                String[] pair=line.split("\t");
                if(pair.length!=2)continue;
                try{
                    int x=Integer.parseInt(pair[0]),z=Integer.parseInt(pair[1]);
                    if(Math.abs((long)x)<=1875000&&Math.abs((long)z)<=1875000)request(active,x,z,radius,ox,oz);
                }catch(NumberFormatException ignored){}
            }
            pending.retainAll(active);
            pending.addAll(active);
        }
        regions.clear();
        return !pending.isEmpty();
    }
    boolean saved(int x,int z)throws IOException{
        long k=key(x>>5,z>>5);
        BitSet slots=regions.get(k);
        if(slots==null){
            slots=new BitSet(1024);
            Path path=Anvil.region(app.save,x,z);
            if(Files.isRegularFile(path))try(DataInputStream in=new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))){
                for(int i=0;i<1024;i++){
                    int entry=in.readInt();
                    if((entry>>>8)>=2&&(entry&255)>0)slots.set(i);
                }
            }
            regions.put(k,slots);
        }
        return slots.get((x&31)+32*(z&31));
    }
    boolean missing(JsonObject prior,int x,int z)throws IOException{
        int w=prior==null?0:num(prior,"width"),d=prior==null?0:num(prior,"depth");
        boolean full=prior!=null&&num(prior,"columns")==w*d;
        if(full&&w==128&&d==128)return false;
        BitSet mask=prior==null||full?null:BitSet.valueOf(Base64.getDecoder().decode(
            str(prior,"savedMask",str(prior,"coverage",""))));
        for(int j=z>>4;j<=(z+127)>>4;j++)for(int i=x>>4;i<=(x+127)>>4;i++){
            int a=Math.max(0,i*16-x),b=Math.max(0,j*16-z);
            int right=Math.min(128,(i+1)*16-x),bottom=Math.min(128,(j+1)*16-z);
            if(right<=w&&bottom<=d&&(full||mask!=null&&mask.get(b*128+a)&&mask.get((bottom-1)*128+right-1)))continue;
            if(saved(i,j))return true;
        }
        return false;
    }
    boolean renderCell(int x,int z,boolean fill,AreaRender.Job job)throws Exception{
        int i=(x-app.x)>>7,j=(z-app.z)>>7;
        Integer id=id(i,j,false);
        JsonObject prior=id==null?null:app.store.tiles.get(id);
        Tile tile;
        try{
            if((fill||prior==null)&&!missing(prior,x,z))return false;
            tile=prior!=null&&prior.has("coverage")&&app.predictions!=null
                ?app.predictions.combine(id,x,z,128,128,null):app.surface.render(x,z,128,128);
        }catch(IOException e){
            AreaRender.readFailure(job,x,z,e);
            return false;
        }
        if(tile==null)return false;
        app.store.save(id(i,j,true),tile);
        return true;
    }
    void expand()throws Exception{
        if(!refresh(app.x,app.z))return;
        int changed=0;
        Iterator<Long> it=pending.iterator();
        for(int n=0;n<128&&changed<8&&it.hasNext()&&app.stop.getCount()!=0;n++){
            long k=it.next();it.remove();
            if(renderCell((int)(k>>32),(int)k,true,null))changed++;
        }
        if(changed>0)app.publish();
    }
}
