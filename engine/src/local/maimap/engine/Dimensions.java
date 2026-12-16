package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** One coordinator for every secondary surface. Only the primary owns a
 * listener, worker pool, game journal and position-specific Overworld captures. */
final class Dimensions implements AutoCloseable {
    final Engine root;
    final Path base;
    final boolean reader;
    final Map<String,Job> jobs=new ConcurrentSkipListMap<>();
    final Thread thread;
    Dimensions(Engine root){
        this.root=root;
        base=root.site.resolveSibling(root.site.getFileName()+"-dimensions");
        reader=Boolean.parseBoolean(root.options.getProperty("readOnly","false"));
        thread=new Thread(this::loop,"MaiMap saved dimensions");
        thread.setDaemon(true);thread.setPriority(Thread.MIN_PRIORITY);
    }
    void start(){
        root.web.dimensions=this;
        thread.start();
    }
    public void close(){
        thread.interrupt();
        try{thread.join();}catch(InterruptedException e){Thread.currentThread().interrupt();}
        for(Job j:jobs.values())j.app.web.close();
    }
    static final class Info {
        final String path,key,name;
        final Object id;
        Info(String path,String key,String name,Object id){
            this.path=path;this.key=key;this.name=name;this.id=id;
        }
    }
    static Info identify(String path){
        if(path.equals("DIM-1")||path.equals("DIM0")||path.equals("dimensions/minecraft/the_nether")
            ||path.equals("dimensions/minecraft/overworld"))return null;
        if(path.matches("DIM-?[0-9]+")){
            try{
                int id=Integer.parseInt(path.substring(3));
                if(id==0||id==-1||!path.equals("DIM"+id))return null;
                return new Info(path,"dim"+id,id==1?"The End":"Dimension "+id,id);
            }catch(NumberFormatException e){return null;}
        }
        if(path.matches("[A-Za-z0-9_][A-Za-z0-9_.-]*/DIM-?[0-9]+")){
            int split=path.indexOf('/');
            Info child=identify(path.substring(split+1));
            if(child==null)return null;
            return new Info(path,child.key+"-"+hex(hash(bytes(path))).substring(0,12),
                path.substring(0,split)+" · "+child.name,child.id);
        }
        String label;
        if(path.matches("dimensions/[a-z0-9_.-]+(/[a-z0-9_.-]+)+")){
            String[] parts=path.split("/");
            for(String part:parts)if(part.equals(".")||part.equals(".."))return null;
            label=path.substring(11).replaceFirst("/",":");
        }else if(path.matches("DIM[A-Za-z0-9_.-]+"))label=path;
        else return null;
        String key=label.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]","_");
        return new Info(path,key.substring(0,Math.min(48,key.length()))+"-"+hex(hash(bytes(path))).substring(0,12),label,label);
    }
    static List<Info> discover(Path save)throws IOException{
        List<Info> result=new ArrayList<>();
        try(DirectoryStream<Path> dirs=Files.newDirectoryStream(save,"DIM*")){
            for(Path dir:dirs){
                Info info=identify(dir.getFileName().toString());
                if(info!=null&&Files.isDirectory(dir,NOFOLLOW_LINKS)&&Files.isDirectory(dir.resolve("region"),NOFOLLOW_LINKS))result.add(info);
            }
        }
        Path modern=save.resolve("dimensions");
        if(Files.isDirectory(modern,NOFOLLOW_LINKS))Files.walkFileTree(modern,new SimpleFileVisitor<Path>(){
            public FileVisitResult preVisitDirectory(Path dir,BasicFileAttributes attrs){
                if(!dir.getFileName().toString().equals("region"))return FileVisitResult.CONTINUE;
                Info info=identify(save.relativize(dir.getParent()).toString().replace(File.separatorChar,'/'));
                if(info!=null){result.add(info);return FileVisitResult.SKIP_SUBTREE;}
                return FileVisitResult.CONTINUE;
            }
        });
        return result;
    }
    void register(Info info)throws IOException{
        if(info==null||jobs.containsKey(info.key))return;
        Path site=base.resolve(info.key);
        if(Files.isSymbolicLink(site)||Files.isSymbolicLink(site.resolve("snapshots"))||
           Files.isSymbolicLink(base.resolve(info.key+".sqlite")))throw new IOException("Invalid dimension directory");
        Properties p=new Properties();p.putAll(root.options);
        p.setProperty("dimensionFolder",info.path);
        p.setProperty("dimensionClock",info.id instanceof Integer?info.id.toString():"unavailable");
        p.setProperty("playersUrl","");p.setProperty("geometryCacheMiB","0");
        p.setProperty("modelCacheMiB","0");
        Web web=new Web(site,root.bridge,p);
        Engine app=new Engine(root,web,info);
        if(!reader&&app.history.enabled)Timeline.upgrade(web.history);
        jobs.put(info.key,new Job(info,app,root.save));
    }
    void refresh()throws IOException{
        if(Files.isSymbolicLink(base))throw new IOException("Invalid dimension root");
        if(!reader){
            for(Info info:discover(root.save))register(info);
            // Only read explicitly selected nested saves. Sibling folders may
            // contain private copies of the world or unrelated mod data.
            for(String folder:root.options.getProperty("extraDimensions","").split(",")){
                Info info=identify(folder.trim());
                if(info==null||!info.path.contains("/")||!(info.id instanceof Integer))continue;
                Path dir=root.save.resolve(info.path);
                if(Files.isDirectory(dir.resolve("region"),NOFOLLOW_LINKS)&&dir.toRealPath().equals(dir))register(info);
            }
        }else if(Files.isDirectory(base,NOFOLLOW_LINKS)){
            try(DirectoryStream<Path> dirs=Files.newDirectoryStream(base)){
                for(Path dir:dirs){
                    Path file=dir.resolve("dimension.txt");
                    if(!Files.isDirectory(dir,NOFOLLOW_LINKS)||!Files.isRegularFile(file,NOFOLLOW_LINKS)||Files.size(file)>4096)continue;
                    Info info=identify(text(Files.readAllBytes(file)));
                    if(info!=null&&info.key.equals(dir.getFileName().toString()))register(info);
                }
            }
        }
    }
    Web lookup(String key){
        Job job=jobs.get(key);
        return job!=null&&job.visible()?job.app.web:null;
    }
    byte[] menu(){
        JsonArray menu=new JsonArray();
        menu.add(obj("url","/","name","Overworld"));
        for(Job job:jobs.values())if(job.visible())menu.add(obj("name",job.info.name,"url","/d/"+job.info.key+"/"));
        return bytes(JSON.toJson(menu));
    }
    void loop(){
        long next=0;
        try{
            while(root.stop.getCount()!=0&&!Thread.currentThread().isInterrupted()){
                long now=System.currentTimeMillis();
                if(now>=next){
                    next=now+15000;
                    try{refresh();}catch(IOException|RuntimeException e){System.err.println("[MaiMap] Dimension discovery: "+e);}
                }
                boolean backlog=false;
                if(!reader)for(Job job:jobs.values()){
                    if(root.stop.getCount()==0)return;
                    if(job.retry>System.currentTimeMillis())continue;
                    try{backlog|=job.step();}
                    catch(InterruptedException e){throw e;}
                    catch(Exception e){
                        job.retry=System.currentTimeMillis()+60000;
                        job.stamp=null;
                        System.err.println("[MaiMap] Retrying "+job.info.name+" in one minute: "+e);
                    }
                }
                Thread.sleep(backlog?250:5000);
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
    static final Pattern REGION=Pattern.compile("r[.](-?[0-9]{1,6})[.](-?[0-9]{1,6})[.]mca");
    static final Pattern SAMPLE=Pattern.compile("(-?[0-9]{1,7})_(-?[0-9]{1,7})[.]json[.]gz");
    static final class Cell {
        final int x,z;
        long digest=0xcbf29ce484222325L;
        boolean occupied;
        Cell(int x,int z){this.x=x;this.z=z;}
        void add(long v){digest=(digest^v)*0x100000001b3L;}
        String key(){return x+","+z;}
    }
    // Include the one-chunk border read by Surface, even across .mca boundaries.
    static List<Cell> cells(List<Path> files)throws IOException{
        return cells(files,Collections.emptyMap());
    }
    static List<Cell> cells(List<Path> files,Map<Path,FileTime> samples)throws IOException{
        Map<Long,Cell> cells=new HashMap<>();
        for(Path file:files){
            Matcher m=REGION.matcher(file.getFileName().toString());
            if(!m.matches())continue;
            int rx=Integer.parseInt(m.group(1)),rz=Integer.parseInt(m.group(2));
            if(Math.abs(rx)>58594||Math.abs(rz)>58594)continue;
            try(DataInputStream in=new DataInputStream(new BufferedInputStream(Files.newInputStream(file,NOFOLLOW_LINKS)))){
                long modified=Files.getLastModifiedTime(file,NOFOLLOW_LINKS).to(TimeUnit.NANOSECONDS);
                int[] slots=new int[1024];
                for(int i=0;i<1024;i++)slots[i]=in.readInt();
                for(int i=0;i<1024;i++){
                    int time=in.readInt();
                    if((slots[i]>>>8)<2||(slots[i]&255)==0)continue;
                    // Anvil timestamps have one-second precision. Include the fine
                    // file time for slots written during the last save second.
                    int x=rx*32+(i&31),z=rz*32+(i>>5);
                    for(int b=(z-1)>>3;b<=(z+1)>>3;b++)for(int a=(x-1)>>3;a<=(x+1)>>3;a++){
                        long k=ArchiveUpdates.key(a,b);
                        Cell c=cells.get(k);
                        if(c==null)cells.put(k,c=new Cell(a*128,b*128));
                        c.occupied|=a==(x>>3)&&b==(z>>3);
                        c.add(ArchiveUpdates.key(x,z));c.add(ArchiveUpdates.key(slots[i],time));
                        if(time==modified/1000000000L)c.add(modified);
                    }
                }
            }
        }
        // Include capture revisions in the same dependency footprint as a saved
        // chunk. Samples alone must never create coverage or trigger worldgen.
        for(Map.Entry<Path,FileTime> entry:samples.entrySet()){
            Matcher m=SAMPLE.matcher(entry.getKey().getFileName().toString());
            if(!m.matches())continue;
            int x=Integer.parseInt(m.group(1)),z=Integer.parseInt(m.group(2));
            for(int b=(z-1)>>3;b<=(z+1)>>3;b++)for(int a=(x-1)>>3;a<=(x+1)>>3;a++){
                Cell c=cells.get(ArchiveUpdates.key(a,b));
                if(c!=null){c.add(ArchiveUpdates.key(x,z));c.add(entry.getValue().to(TimeUnit.NANOSECONDS));}
            }
        }
        List<Cell> result=new ArrayList<>();
        for(Cell c:cells.values())if(c.occupied)result.add(c);
        result.sort(Comparator.comparingLong(c->(long)c.x*c.x+(long)c.z*c.z));
        return result;
    }
    // Prefer a dense 3x3 neighborhood. Ties go to the closest occupied
    // tile to the origin rather than a distant outpost or a lone spawn chunk.
    static JsonObject home(Collection<JsonObject> tiles){
        Map<Long,Integer> coverage=new HashMap<>();
        for(JsonObject t:tiles)coverage.put(ArchiveUpdates.key(num(t,"x"),num(t,"z")),num(t,"columns"));
        JsonObject best=null;
        long distance=Long.MAX_VALUE;
        int score=-1;
        for(JsonObject t:tiles){
            int x=num(t,"x"),z=num(t,"z"),total=num(t,"columns")*2;
            for(int i=x-128;i<=x+128;i+=128)for(int j=z-128;j<=z+128;j+=128)
                total+=coverage.getOrDefault(ArchiveUpdates.key(i,j),0);
            long d=(long)(x+64)*(x+64)+(long)(z+64)*(z+64);
            if(total>score||total==score&&d<distance){best=t;score=total;distance=d;}
        }
        return best;
    }
    static final class Job {
        final Info info;
        final Engine app;
        final Path rootSave;
        Map<Path,FileTime> stamp;
        long retry;
        boolean more;
        Job(Info info,Engine app,Path rootSave){this.info=info;this.app=app;this.rootSave=rootSave;}
        boolean visible(){return Files.isRegularFile(app.site.resolve("index.html"),NOFOLLOW_LINKS);}
        boolean step()throws Exception{
            if(!app.live&&stamp!=null&&!more)return false;
            Map<Path,FileTime> now=new TreeMap<>();
            Path dir=app.save.resolve("region");
            if(!Files.isDirectory(dir,NOFOLLOW_LINKS)||!app.save.toRealPath().equals(app.save))return false;
            try(DirectoryStream<Path> paths=Files.newDirectoryStream(dir,"r.*.*.mca")){
                for(Path file:paths)if(REGION.matcher(file.getFileName().toString()).matches()&&Files.isRegularFile(file,NOFOLLOW_LINKS))
                    now.put(file,Files.getLastModifiedTime(file,NOFOLLOW_LINKS));
            }
            Path captures=app.bridge.resolve("dimensions").resolve(info.key);
            Path rendered=captures.resolve("rendered");
            Map<Path,FileTime> samples=new TreeMap<>();
            if(Files.isDirectory(rendered,NOFOLLOW_LINKS)){
                try(DirectoryStream<Path> paths=Files.newDirectoryStream(rendered,"*_*.json.gz")){
                    for(Path file:paths)if(SAMPLE.matcher(file.getFileName().toString()).matches()&&Files.isRegularFile(file,NOFOLLOW_LINKS))
                        samples.put(file,Files.getLastModifiedTime(file,NOFOLLOW_LINKS));
                }
            }
            now.putAll(samples);
            if(!more&&now.equals(stamp)){
                if(visible()&&app.history.enabled)app.history.capture(app.web,java.time.Instant.now());
                return false;
            }
            if(now.isEmpty()&&!visible())return false;
            List<Cell> list=cells(new ArrayList<>(now.keySet()),samples);
            if(list.isEmpty()&&!visible())return false;
            Files.createDirectories(app.site);
            if(stamp==null)atomic(app.site.resolve("dimension.txt"),bytes(info.path));
            WorldSource world=WorldSource.open(app.save,rootSave);
            JsonObject settings=obj("world",hex(hash(bytes(app.save.toString()))));
            try(Models models=new Models(app.server,app.options.getProperty("clientJar",""),world.version);
                Storage db=new Storage(app.site,models,settings)){
                app.store=db;app.archive=db.db;app.surface=new Surface(world,models);
                if(!samples.isEmpty()&&world instanceof WorldSource.Legacy)app.surface.samples=new RenderSamples(captures,models);
                db.timeline=app.history.timeline;
                String pack=models.registry==null?"":models.registry.version;
                JsonObject done=db.settings.getAsJsonObject("cells");
                if(done==null||!pack.equals(str(db.settings,"pack",""))){
                    done=obj();db.settings.add("cells",done);db.settings.addProperty("pack",pack);
                }
                // Old solid fallback cubes also culled the ground underneath.
                // Re-extract only tiles referencing a replaced material, once.
                if(models.legacy&&!db.settings.has("plantProjection")){
                    Set<Integer> changedModels=new HashSet<>();
                    WorldSource.Legacy legacy=(WorldSource.Legacy)world;
                    Map<String,Integer> blockIds=new HashMap<>();
                    legacy.ids.forEach((id,name)->blockIds.put(name,id));
                    int count=models.rows.size();
                    for(int i=0;i<count;i++){
                        JsonObject row=models.rows.get(i);
                        if(Models.crossed(row)){changedModels.add(i);continue;}
                        String name=str(row,"name","");
                        if(!name.startsWith("minecraft:")||!"cube".equals(str(row,"kind",""))||
                           !row.has("source")||!row.has("stateKey"))continue;
                        Integer block=blockIds.get(name);
                        if(block==null)continue;
                        WorldSource.State state=legacy.resolve((block<<4)|num(row,"meta"));
                        if(state!=null&&models.resolve(state).id!=i)changedModels.add(i);
                    }
                    int before=done.size();
                    for(JsonObject tile:db.tiles.values())for(JsonElement n:tile.getAsJsonArray("palette")){
                        if(changedModels.contains(n.getAsInt())){done.remove(ArchiveUpdates.key(tile));break;}
                    }
                    if(before>done.size())System.out.println("[MaiMap] Refreshing "+(before-done.size())+" saved tiles for corrected models in "+info.name);
                    db.settings.addProperty("plantProjection",true);
                }
                Map<String,Integer> ids=new HashMap<>();
                db.tiles.forEach((id,t)->ids.put(ArchiveUpdates.key(t),id));
                int id=db.tiles.isEmpty()?0:db.tiles.lastKey()+1;
                int changed=0,limit=visible()?128:8;
                more=false;
                Set<String> present=new HashSet<>();
                for(Cell c:list){
                    String key=c.key();present.add(key);
                    if(str(done,key,"").equals(Long.toString(c.digest)))continue;
                    if(changed>=limit){more=true;continue;}
                    if(app.stop.getCount()==0)return false;
                    Surface surface=app.surface;
                    Tile tile=app.pool.submit(()->surface.render(c.x,c.z,128,128)).get();
                    if(tile!=null||ids.containsKey(key))db.save(ids.containsKey(key)?ids.get(key):id++,tile);
                    done.addProperty(key,Long.toString(c.digest));changed++;
                }
                for(Map.Entry<String,Integer> old:ids.entrySet())if(!present.contains(old.getKey())){
                    db.save(old.getValue(),null);changed++;
                }
                done.entrySet().removeIf(e->!present.contains(e.getKey()));
                if(changed>0||stamp==null||!visible()){
                    app.size=384;
                    app.initialScan=more;
                    app.publish();
                }else app.maintain();
                stamp=now;
            }finally{app.store=null;app.surface=null;app.archive=null;}
            return more;
        }
    }
}
