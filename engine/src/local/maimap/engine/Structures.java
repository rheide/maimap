package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;
import static local.maimap.engine.Anvil.Tag;

/** Verify structure starts incrementally against existing chunks. Neither terrain generation nor a seed is needed by the viewer. */
final class Structures {
    static final List<String> LEGACY=Arrays.asList("Village","Stronghold","Temple","Mansion","Monument","Mineshaft");
    static final class Point {
        String type;
        int x,y,z,cx,cz;
        boolean predicted,verified;
        String subtype;
        transient int sampleX,sampleY,sampleZ;
        transient int centerX,centerY,centerZ;
        long evidence;
        transient long revision;
        transient boolean initialized;
        String key(){return type+"/"+cx+"/"+cz;}
        boolean valid(){
            return type!=null&&type.matches("[a-zA-Z0-9_./:-]{1,128}")&&Math.abs((long)x)<=30000000&&
                Math.abs((long)z)<=30000000&&Math.abs((long)y)<=32768&&Math.abs((long)cx)<=1875000&&Math.abs((long)cz)<=1875000;
        }
    }
    final Map<String,Point> points=new TreeMap<>();
    final Map<String,Long> stamps=new HashMap<>();
    final Path site;
    boolean stored;
    boolean dirty;
    long next;
    Structures(Path site){this.site=site;}
    void restore()throws IOException{
        byte[] saved=MapStore.read(site,"structures.json.gz");
        if(stored=saved!=null)
            for(Point p:JSON.fromJson(text(unzip(saved)),Point[].class))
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
        p.initialized=true;
        p.centerX=p.sampleX=p.x;p.centerY=p.sampleY=p.y;p.centerZ=p.sampleZ=p.z;
        for(Tag part:tag.<Tag>list("Children")){
            String id=part.str("id");
            if(type.equals("Temple"))switch(id){
                case "TeDP":p.subtype="desert_pyramid";break;
                case "TeJP":p.subtype="jungle_temple";break;
                case "TeSH":p.subtype="witch_hut";break;
                case "Iglu":p.subtype="igloo";break;
            }
            if(id.equals("SHPR")||id.equals("minecraft:shpr")||id.equals("MSCorridor")||id.equals("minecraft:mscorridor")){
                if(!(part.get("BB") instanceof int[]))continue;
                int[] b=(int[])part.get("BB");if(b.length!=6)continue;
                p.sampleX=(int)(((long)b[0]+b[3])>>1);p.sampleY=(int)(((long)b[1]+b[4])>>1);
                p.sampleZ=(int)(((long)b[2]+b[5])>>1);
                break;
            }
        }
        return p.valid()?p:null;
    }
    synchronized void add(Point p){
        if(p==null)return;
        Point old=points.get(p.key());
        if(p.predicted){
            p.verified=false;p.evidence=0;
            if(old!=null&&(!old.predicted||old.x==p.x&&old.y==p.y&&old.z==p.z))return;
        }else{
            if(old!=null&&old.initialized&&!old.predicted&&old.centerX==p.centerX&&old.centerZ==p.centerZ&&old.centerY==p.centerY&&
                old.sampleX==p.sampleX&&old.sampleY==p.sampleY&&old.sampleZ==p.sampleZ&&Objects.equals(old.subtype,p.subtype))return;
            if(old!=null&&!old.initialized&&!old.predicted&&old.evidence!=0&&Objects.equals(old.subtype,p.subtype)){
                p.evidence=old.evidence;p.verified=old.verified;p.x=old.x;p.y=old.y;p.z=old.z;
            }else pending.add(p.key());
            nextRevision=0;
        }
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
    final Set<String> pending=new LinkedHashSet<>();
    WorldSource source;
    long nextRevision;
    // Region mtimes also catch terrain saves that leave the structure index unchanged.
    void verifyBatch(){
        if(source==null)return;
        long now=System.currentTimeMillis();
        synchronized(this){
            if(now>=nextRevision){
                nextRevision=now+60000;
                Map<Path,Long> stamps=new HashMap<>();
                for(Point p:points.values())if(!p.predicted&&p.initialized){
                    long rev=Objects.hash(1,p.sampleX,p.sampleY,p.sampleZ,p.centerX,p.centerY,p.centerZ);
                    for(int dx:new int[]{-12,12})for(int dz:new int[]{-12,12}){
                        Path region=Anvil.region(source.path,(p.sampleX+dx)>>4,(p.sampleZ+dz)>>4);
                        rev=31*rev+stamps.computeIfAbsent(region,f->f.toFile().lastModified());
                    }
                    p.revision=rev;
                    if(rev!=p.evidence)pending.add(p.key());
                }
            }
        }
        long deadline=System.nanoTime()+25000000;
        do{
            Point p;
            synchronized(this){
                Iterator<String> it=pending.iterator();
                if(!it.hasNext())return;
                p=points.get(it.next());it.remove();
            }
            if(p==null||p.predicted)continue;
            Point result=new Point();result.type=p.type;result.subtype=p.subtype;
            result.sampleX=p.sampleX;result.sampleY=p.sampleY;result.sampleZ=p.sampleZ;
            result.x=p.centerX;result.y=p.centerY;result.z=p.centerZ;
            try{result.verified=StructureEvidence.check(source,result);}
            catch(IOException|RuntimeException ex){
                System.err.println("[MaiMap] Will retry structure "+p.key()+": "+ex);
                continue;
            }
            synchronized(this){
                if(p.evidence!=p.revision){p.evidence=p.revision;dirty=true;}
                if(p.verified!=result.verified||p.x!=result.x||p.y!=result.y||p.z!=result.z){
                    p.verified=result.verified;p.x=result.x;p.y=result.y;p.z=result.z;dirty=true;
                }
            }
        }while(System.nanoTime()<deadline);
    }
    synchronized void scan(Path save){
        if(System.currentTimeMillis()<next)return;
        next=System.currentTimeMillis()+60000;
        for(String type:Arrays.asList("Stronghold","Temple","Monument","Mansion","Village","Mineshaft")){
            Path path=save.resolve("data/"+type+".dat");
            if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)){
                if(Files.notExists(path)&&points.values().removeIf(p->!p.predicted&&type.equals(p.type)))dirty=true;
                stamps.remove(type);continue;
            }
            try{
                long stamp=Files.getLastModifiedTime(path).toMillis();
                if(Objects.equals(stamps.get(type),stamp))continue;
                List<Point> rows=legacy(path,type);
                if(stamp!=Files.getLastModifiedTime(path).toMillis())continue;
                Set<String> keys=new HashSet<>();
                for(Point p:rows)keys.add(p.key());
                if(points.values().removeIf(p->!p.predicted&&type.equals(p.type)&&!keys.contains(p.key())))dirty=true;
                for(Point p:rows)add(p);
                stamps.put(type,stamp);
            }catch(IOException|RuntimeException e){System.err.println("[MaiMap] Skipping "+type+" index: "+e);}
        }
    }
    synchronized void publish()throws IOException{
        if(!dirty&&stored)return;
        MapStore.write(site,"structures.json.gz",gzip(bytes(JSON.toJson(points.values()))));stored=true;dirty=false;
    }
}
