package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;
import static local.maimap.engine.Anvil.Tag;

/** Index structure starts only. Neither terrain generation nor a seed is needed by the viewer. */
final class Structures {
    static final List<String> LEGACY=Arrays.asList("Village","Stronghold","Temple","Mansion","Monument","Mineshaft");
    static final class Point {
        String type;
        int x,y,z,cx,cz;
        boolean predicted;
        String key(){return type+"/"+cx+"/"+cz;}
        boolean valid(){
            return type!=null&&type.matches("[a-zA-Z0-9_./:-]{1,128}")&&Math.abs((long)x)<=30000000&&
                Math.abs((long)z)<=30000000&&Math.abs((long)y)<=32768&&Math.abs((long)cx)<=1875000&&Math.abs((long)cz)<=1875000;
        }
    }
    final Map<String,Point> points=new TreeMap<>();
    final Map<String,Long> stamps=new HashMap<>();
    final Path file;
    boolean dirty;
    long next;
    Structures(Path site){file=site.resolve("structures.json.gz");}
    void restore()throws IOException{
        if(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))
            for(Point p:JSON.fromJson(text(unzip(Files.readAllBytes(file))),Point[].class))
                if(p.valid())points.put(p.key(),p);
    }
    static Point point(String type,Tag tag){
        if("INVALID".equals(tag.str("id"))||tag.number("Valid",1)==0)return null;
        int[] box=tag.get("BB") instanceof int[]?(int[])tag.get("BB"):null;
        if(box==null){
            // Modern starts store bounds on the pieces.
            for(Tag piece:tag.<Tag>list("Children")){
                if(!(piece.get("BB") instanceof int[]))continue;
                int[] b=(int[])piece.get("BB");
                if(b.length!=6)continue;
                if(box==null)box=b.clone();
                else for(int i=0;i<3;i++){box[i]=Math.min(box[i],b[i]);box[i+3]=Math.max(box[i+3],b[i+3]);}
            }
        }
        if(box==null||box.length!=6)return null;
        for(int i=0;i<3;i++)if(box[i]>box[i+3])return null;
        Point p=new Point();p.type=type;
        p.cx=tag.number("ChunkX",Integer.MAX_VALUE);p.cz=tag.number("ChunkZ",Integer.MAX_VALUE);
        p.x=(int)(((long)box[0]+box[3])>>1);p.y=(int)(((long)box[1]+box[4])>>1);p.z=(int)(((long)box[2]+box[5])>>1);
        return p.valid()?p:null;
    }
    synchronized void add(Point p){
        if(p==null)return;
        Point old=points.get(p.key());
        if(old!=null&&(!old.predicted&&p.predicted||old.predicted==p.predicted&&old.x==p.x&&old.y==p.y&&old.z==p.z))return;
        points.put(p.key(),p);dirty=true;
    }
    void chunk(Tag chunk){
        Tag starts=chunk.tag("structures").tag("starts");
        for(String name:starts.keySet())add(point(name,starts.tag(name)));
    }
    static List<Point> legacy(Path file,String type)throws IOException{
        List<Point> result=new ArrayList<>();
        Anvil.features(file,tag->{
            Point p=point(type,tag);
            if(p!=null)result.add(p);
        });
        return result;
    }
    void scan(Path save){
        if(System.currentTimeMillis()<next)return;
        next=System.currentTimeMillis()+60000;
        for(String type:LEGACY){
            Path path=save.resolve("data/"+type+".dat");
            if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))continue;
            try{
                long stamp=Files.getLastModifiedTime(path).toMillis();
                if(Objects.equals(stamps.get(type),stamp))continue;
                List<Point> rows=legacy(path,type);
                if(stamp!=Files.getLastModifiedTime(path).toMillis())continue;
                if(points.values().removeIf(p->!p.predicted&&type.equals(p.type)))dirty=true;
                for(Point p:rows)add(p);
                stamps.put(type,stamp);
            }catch(IOException|RuntimeException e){System.err.println("[MaiMap] Skipping "+type+" index: "+e);}
        }
    }
    synchronized void publish()throws IOException{
        if(!dirty&&Files.isRegularFile(file))return;
        atomic(file,gzip(bytes(JSON.toJson(points.values()))));dirty=false;
    }
}
