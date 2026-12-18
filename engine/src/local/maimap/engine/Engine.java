package local.maimap.engine;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

public final class Engine {
    final Properties options=new Properties();
    final Path server,save,site,bridge;
    final int workers;
    final boolean live;
    final History history;
    long retryMaintenance;
    final Web web;
    final ExecutorService pool;
    final Places places;
    Structures structures;
    final JournalRotation rotation=new JournalRotation();
    final LiveEdits edits=new LiveEdits();
    final AreaRender areas=new AreaRender();
    final CountDownLatch stop;
    Dimensions dimensions;
    final String dimensionName;
    final Object dimensionId;
    final String template;
    static final class Busy extends IOException {
        Busy(){super("Map already has a writer");}
    }
    boolean drain,initialScan;
    Predictions predictions;
    final Nearby nearby;
    Storage store;
    Surface surface;
    int x,z,size,cols;
    long nextSweep;
    Future<AssetCleanup> sweep;
    JsonObject publication;
    MvDatabase archive;

    Engine(String[] args)throws IOException{
        stop=new CountDownLatch(1);
        dimensionName="Overworld";dimensionId=0;
        for(String arg:args){
            int i=arg.indexOf('=');
            options.setProperty(arg.substring(0,i),arg.substring(i+1));
        }
        server=Paths.get(options.getProperty("server",".")).toRealPath();
        save=server.resolve(options.getProperty("world","world")).toFile().getCanonicalFile().toPath();
        bridge=server.resolve(options.getProperty("bridgeDir","maimap-bridge")).toFile().getCanonicalFile().toPath();
        Path base=Paths.get(options.getProperty("dataDir","maimap")).toFile().getCanonicalFile().toPath();
        site=MvFiles.exists(MvFiles.live(base))||Files.exists(base.resolveSibling(base.getFileName()+".sqlite"))||Files.isRegularFile(base.resolve("index.html"))?base:base.resolve("overworld");
        if(!MvFiles.exists(MvFiles.live(site))&&Files.exists(site.resolveSibling(site.getFileName()+".sqlite")))
            throw new IOException("SQLite map detected. Convert offline with tools/mvstore/import.sh into a new dataDir first.");
        if(Files.isSymbolicLink(site.resolve("snapshots"))||Files.isSymbolicLink(site.resolveSibling(site.getFileName()+".mv")))
            throw new IOException("Invalid map directory");
        if(site.startsWith(save)||bridge.startsWith(save)||Files.isSymbolicLink(site))
            throw new IOException("Keep dataDir and bridgeDir outside the save");
        workers=Integer.parseInt(options.getProperty("workers","1"));
        if(workers<1||workers>2)throw new IOException("workers must be 1 or 2");
        live=Boolean.parseBoolean(options.getProperty("liveUpdates","true"));
        history=new History(options);
        places=new Places(site);
        nearby=new Nearby(this);
        template=template();
        pool=Executors.newFixedThreadPool(workers);
        web=new Web(site,bridge,options);
    }
    Engine(Engine parent,Web child,Dimensions.Info info){
        server=parent.server;bridge=parent.bridge;site=child.site;save=parent.save.resolve(info.path);
        options.putAll(child.config);
        web=child;stop=parent.stop;pool=parent.pool;workers=1;template=parent.template;live=parent.live;
        history=new History(options);places=new Places(site);nearby=new Nearby(this);
        dimensionName=info.name;dimensionId=info.id;
    }
    void ready(){
        areas.ready();
        dimensions=new Dimensions(this);
        dimensions.start();
    }
    static String template()throws IOException{
        return text(read(Engine.class.getResourceAsStream("/viewer.html")))
            .replace("/*VIEWER*/",text(read(Engine.class.getResourceAsStream("/viewer.js"))));
    }
    int center(String key,int fallback){
        String value=options.getProperty(key,"spawn");
        return value.equals("spawn")?fallback:Integer.parseInt(value);
    }
    void run()throws Exception{
        boolean reader=Boolean.parseBoolean(options.getProperty("readOnly","false"));
        if(!reader&&!Files.exists(site.resolve("index.html"))&&!Files.exists(site.resolveSibling(site.getFileName()+".mv"))&&Files.isDirectory(site)){
            try(DirectoryStream<Path> entries=Files.newDirectoryStream(site)){
                if(entries.iterator().hasNext())throw new IOException("Expected an empty map directory");
            }
        }
        if(!reader)Files.createDirectories(site);
        try(Web service=web){
            if(reader){
                if(!MapStore.visible(site))throw new IOException("No published map at "+site);
                System.out.println("[MaiMap] Explicit read-only mode.");
                dimensions=new Dimensions(this);
                dimensions.start();
                try{web.start();stop.await();}finally{dimensions.close();}
                return;
            }
            Path lock=site.resolveSibling(site.getFileName()+".host.lock");
            try(FileChannel channel=FileChannel.open(lock,StandardOpenOption.CREATE,StandardOpenOption.WRITE);
                FileLock exclusive=channel.tryLock()){
                if(exclusive==null)throw new Busy();
                System.out.println("[MaiMap] Map directory: "+site);
                while(!Files.isRegularFile(save.resolve("level.dat"))){
                    if(!Boolean.parseBoolean(options.getProperty("waitForSave","false")))throw new IOException("No save in "+save);
                    if(stop.await(1,TimeUnit.SECONDS))return;
                }
                WorldSource source=WorldSource.open(save);
                SaveIdentity.verify(site,save,source.seed,options.getProperty("adoptExistingMap",""));
                web.start();
                try{runWriter(source);}finally{
                    stop.countDown();
                    if(dimensions!=null)dimensions.close();
                    places.flush();
                }
            }
        }finally{pool.shutdownNow();}
    }
    private void runWriter(WorldSource world)throws Exception{
        if(Boolean.parseBoolean(options.getProperty("structureLayers","false"))){
            try{
                structures=new Structures(site);
                structures.restore();
                // Independent decoder so verification never queues more structure starts.
                structures.source=WorldSource.open(save);
                if(world instanceof WorldSource.Legacy)structures.scan(save);
                else{world.structures=structures;structures.next=Long.MAX_VALUE;}
                structures.publish();
            }catch(IOException|RuntimeException e){
                structures=null;world.structures=null;
                System.err.println("[MaiMap] Structure index unavailable: "+e);
            }
        }
        if(world instanceof WorldSource.Legacy)try{
            predictions=new Predictions(this,(WorldSource.Legacy)world);
        }catch(IOException e){
            if(drain)throw e;
            System.err.println("[MaiMap] Prediction queue unavailable: "+e);
        }
        if(drain&&predictions==null)throw new IOException("Unsupported prediction target");
        if(MapStore.read(site,"irregular")!=null){
            JsonObject existing=MapStore.readMap(site,0,0,0);
            try(ArchiveUpdates updater=new ArchiveUpdates(this,world,existing)){updater.run();}
            return;
        }
        size=Integer.parseInt(options.getProperty("size","256"));
        if(size<1||size>65536)throw new IOException("Invalid map size");
        JsonObject settings=obj("world",hex(hash(bytes(save.toString()))),"size",size,
            "x",center("centerX",world.spawnX)-size/2,"z",center("centerZ",world.spawnZ)-size/2);
        try(Models models=new Models(server,options.getProperty("clientJar",""),world.version);
            Storage db=new Storage(site,models,settings)){
            archive=db.db;store=db;db.timeline=history.timeline;
            surface=new Surface(world,models);
            if(world instanceof WorldSource.Legacy)surface.samples=new RenderSamples(bridge,models);
            x=db.settings.get("x").getAsInt();z=db.settings.get("z").getAsInt();
            size=db.settings.get("size").getAsInt();cols=(size+127)/128;
            nearby.index();
            edits.covered=(a,b)->{
                Integer id=nearby.id((a-x)>>7,(b-z)>>7,false);
                return id!=null&&LiveEdits.inside(store.tiles.get(id),a,b);
            };
            if(drain){
                db.settings.addProperty("built",true);
                while(stop.getCount()!=0&&predictions.consume()){}
                return;
            }
            boolean packChanged=models.registry!=null&&!models.registry.version.equals(str(db.settings,"modelPack",""));
            if(db.settings.has("built")&&surface.samples!=null&&(!db.settings.has("rendererV2")||packChanged)){
                render(new LinkedHashSet<>(db.tiles.keySet()));
                if(stop.getCount()==0)return;
            }
            if(!db.settings.has("built")){
                // A full render supersedes older journal entries. Retain concurrent saves.
                Path journal=bridge.resolve("updates.tsv");
                if(Files.exists(journal)){
                    db.settings.addProperty("journalSource",JournalRotation.identity(journal));
                    db.settings.addProperty("cursor",Files.size(journal));
                }
                Set<Integer> all=new LinkedHashSet<>();
                for(int i=0;i<cols*cols;i++)all.add(i);
                render(all);
                if(stop.getCount()==0)return;
                db.settings.addProperty("built",true);
            }
            if(models.registry!=null)db.settings.addProperty("modelPack",models.registry.version);
            db.settings.addProperty("rendererV2",true);
            publish();
            ready();
            while(!edits.waitForWork(this,surface,System.currentTimeMillis()+(areas.pending()?100:2000))){
                areas.batch(this,null);
                if(predictions!=null)predictions.consume();
                try{
                    if(live){poll();nearby.expand();}
                    maintain();
                }catch(IOException e){
                    // Never advance the durable journal cursor on an incomplete region read.
                    System.err.println("[MaiMap] Will retry: "+e);
                }
            }
        }
    }
    void render(Set<Integer> ids)throws Exception{
        Iterator<Integer> it=ids.iterator();
        while(it.hasNext()&&stop.getCount()!=0){
            Map<Integer,Future<Tile>> batch=new LinkedHashMap<>();
            while(it.hasNext()&&batch.size()<workers){
                int id=it.next(),a=id%cols*128,b=id/cols*128;
                JsonObject prior=store.tiles.get(id);
                if(predictions!=null&&prior!=null&&prior.has("coverage"))
                    batch.put(id,pool.submit(()->predictions.combine(id,num(prior,"x"),num(prior,"z"),
                        num(prior,"width"),num(prior,"depth"),null)));
                else if(prior!=null)
                    batch.put(id,pool.submit(()->surface.render(num(prior,"x"),num(prior,"z"),num(prior,"width"),num(prior,"depth"))));
                else if(id>=0)
                    batch.put(id,pool.submit(()->surface.render(x+a,z+b,Math.min(128,size-a),Math.min(128,size-b))));
            }
            List<Tile> ready=new ArrayList<>();
            try{
                for(Future<Tile> f:batch.values())ready.add(f.get());
            }catch(ExecutionException e){
                if(e.getCause() instanceof IOException)throw (IOException)e.getCause();
                throw e;
            }
            int i=0;
            for(int id:batch.keySet())store.save(id,ready.get(i++));
        }
    }
    void poll()throws Exception{
        Path journal=bridge.resolve("updates.tsv");
        if(!Files.isRegularFile(journal))return;
        Set<Integer> dirty=new LinkedHashSet<>();
        Map<Long,Long> confirmed=new HashMap<>();
        String source=JournalRotation.identity(journal),previous=str(store.settings,"journalSource",null);
        long offset=store.settings.has("cursor")?store.settings.get("cursor").getAsLong():0,end;
        long start=JournalRotation.resume(previous,source,offset,Files.size(journal));
        if(rotation.retire(journal,source,start))return;
        try(RandomAccessFile f=new RandomAccessFile(journal.toFile(),"r")){
            if(f.length()==start)return;
            if(f.length()<start)start=0;
            f.seek(start);end=start;
            long now=System.currentTimeMillis();
            for(int n=0;n<4096&&dirty.size()<32;n++){
                String line=f.readLine();if(line==null)break;
                long next=f.getFilePointer();f.seek(next-1);
                if(f.read()!='\n')break;
                String[] fields=line.split("\t");
                if(fields.length>=4&&fields[1].equals("0"))try{
                    long stamp=Long.parseLong(fields[0]);
                    int cx=Integer.parseInt(fields[2]),cz=Integer.parseInt(fields[3]);
                    int a=cx*16-x,b=cz*16-z,h=Surface.H;
                    Set<Integer> extra=new LinkedHashSet<>();
                    nearby.dirty(a,b,extra);
                    int extent=cols*128;
                    if(!extra.isEmpty()||a<extent+h&&a+16+h>0&&b<extent+h&&b+16+h>0){
                        long saved=Anvil.timestamp(save,cx,cz);
                        if(now-stamp<250||saved<stamp&&now-stamp<30000)break;
                        if(stamp>0&&saved>=stamp)confirmed.merge(ArchiveUpdates.key(cx,cz),stamp,Math::max);
                        if(stamp==0&&surface.samples!=null)surface.samples.invalidate(cx,cz);
                        dirty.addAll(extra);
                        for(int j=Math.max(0,b-h)>>7;j<=Math.min(cols-1,(b+15+h)>>7);j++)
                            for(int i=Math.max(0,a-h)>>7;i<=Math.min(cols-1,(a+15+h)>>7);i++)dirty.add(j*cols+i);
                    }
                }catch(NumberFormatException ignored){}
                end=next;
            }
        }
        if(start==end)return;
        render(dirty);
        if(stop.getCount()==0)return;
        store.settings.addProperty("journalSource",source);
        store.settings.addProperty("cursor",end);
        if(!dirty.isEmpty()){
            try{publish();}
            catch(IOException e){store.settings.addProperty("cursor",start);throw e;}
        }
        else{
            store.db.put("map_state","1",bytes(JSON.toJson(store.settings)));
            store.db.commit();
        }
        edits.confirmed(confirmed);
    }
    void publish()throws Exception{
        JsonObject files=store.catalog();
        ModelReport.write(this);
        if(store.tiles.isEmpty()){MapStore.publish(store.db,null);store.db.commit();return;}
        JsonObject home=null;
        if(!dimensionId.equals(0)){
            home=Dimensions.home(store.tiles.values());
            x=num(home,"x")+64-size/2;z=num(home,"z")+64-size/2;
        }
        int min=Integer.MAX_VALUE,max=Integer.MIN_VALUE,left=x,top=z,right=x+size,bottom=z+size;
        for(JsonObject t:store.tiles.values()){
            left=Math.min(left,num(t,"x"));top=Math.min(top,num(t,"z"));
            right=Math.max(right,num(t,"x")+num(t,"width"));bottom=Math.max(bottom,num(t,"z")+num(t,"depth"));
            min=Math.min(min,t.get("ymin").getAsInt());max=Math.max(max,t.get("ymax").getAsInt());
        }
        // A client can skip revisions. Include all current tile descriptors, never the geometry.
        JsonObject tiles=new JsonObject();
        for(JsonObject tile:store.tiles.values()){
            tile.remove("liveVersion");
            tile.addProperty("liveVersion",hex(hash(bytes(JSON.toJson(tile)))));
            tiles.add(tile.get("x")+","+tile.get("z"),tile);
        }
        JsonObject overview=Overview.build(store);
        JsonObject update=obj("complete",true,"tiles",tiles,"catalogFiles",files);
        if(overview!=null){
            update.add("wide",overview);
            store.db.put("map_state","1",bytes(JSON.toJson(store.settings)));
        }
        byte[] patch=gzip(bytes(JSON.toJson(update)));
        String revision="live-"+hex(hash(patch))+".json.gz";
        JsonObject scene=obj("name",dimensionName,"dimension",dimensionId,"x",left,"z",top,"size",Math.max(right-left,bottom-top),"home",new int[]{x+size/2,z+size/2},"height",(min+max)/2,
            "focusSpan",size,"ymin",min,"ymax",max,"minY",Math.min(min,surface.world.bottom),
            "maxY",Math.max(max,surface.world.top),"tiles",store.tiles.values(),"predict",false,"savedOnly",true);
        if(overview!=null)scene.add("wide",overview);
        if(home!=null)scene.addProperty("height",(num(home,"ymin")+num(home,"ymax"))/2);
        web.meshCache.warmSprites(files);
        JsonObject data=obj("surfaceFormat",1,"catalogFiles",files,"scenes",Collections.singletonList(scene),"liveUpdates",live);
        data.addProperty("liveRevision",revision);
        Published.revision(store.db,revision,patch);
        MapStore.publish(store.db,data);
        store.db.commit();
        publication=data;
        web.changes.committed();
        web.geometry.changed();
        if(history.enabled)history.timeline.publish(data,store.tiles.values());
        System.out.println("[MaiMap] Published "+store.tiles.size()+" tiles in "+site);
        maintain();
    }
    void overlays(){
        places.flush();
        if(structures!=null)try{
            structures.scan(save);
            structures.verifyBatch();
            structures.publish();
        }catch(IOException e){System.err.println("[MaiMap] Structure index: "+e);}
    }
    void maintain(){
        overlays();
        if(store!=null&&store.tiles.isEmpty())return;
        Instant now=Instant.now();
        if(now.getEpochSecond()<retryMaintenance)return;
        try{
            if(!initialScan)history.capture(web,now);
            if(publication!=null&&!drain)collect(now.toEpochMilli());
        }catch(IOException|RuntimeException e){
            retryMaintenance=now.getEpochSecond()+60;
            System.err.println("[MaiMap] Snapshot maintenance failed, retrying in one minute: "+e);
        }
    }
    void collect(long now)throws IOException{
        if(sweep==null&&now>=nextSweep){
            AssetCleanup job=new AssetCleanup(site,web.dates());
            sweep=pool.submit(()->{job.scan();return job;});
        }
        if(sweep==null||!sweep.isDone())return;
        try{
            AssetCleanup job=sweep.get();
            if(!job.dates.equals(web.dates()))return; // New historical roots appeared during the scan.
            int count=job.finish(publication,now,archive);
            System.out.println("[MaiMap] Retired "+count+" assets after 24h grace");
            nextSweep=now+(count==2048?3600000L:AssetCleanup.DAY);
        }catch(InterruptedException e){
            Thread.currentThread().interrupt();throw new InterruptedIOException();
        }catch(ExecutionException e){throw new IOException("Asset cleanup failed",e);}
        finally{sweep=null;}
    }
    static void retainCatalog(JsonObject data,Set<String> keep){
        for(String key:new String[]{"pages","sprites"})
            for(JsonElement v:data.getAsJsonObject("catalogFiles").getAsJsonArray(key))keep.add(v.getAsString());
    }
    public static void main(String[] args)throws Exception{
        if(args.length>0&&args[0].equals("--export-models")){ModelPacks.main(args);return;}
        if(args.length>0&&args[0].equals("pregen")){
            Pregen.main(Arrays.copyOfRange(args,1,args.length));
            return;
        }
        if(args.length>0&&args[0].equals("--screenshot")){Picture.main(Arrays.copyOfRange(args,1,args.length));return;}
        if(args.length>0&&args[0].equals("--export")){
            StaticExport.main(Arrays.copyOfRange(args,1,args.length));
            return;
        }
        Engine engine=new Engine(args);
        Thread pipe=new Thread(()->{
            try(BufferedReader input=new BufferedReader(new InputStreamReader(System.in,java.nio.charset.StandardCharsets.US_ASCII))){
                String line;
                while((line=input.readLine())!=null){
                    if(line.startsWith("edit "))engine.edits.offer(line.substring(5));
                    else if(line.startsWith("mark ")||line.startsWith("unmark ")||line.startsWith("category "))engine.places.request(line);
                    else engine.areas.request(line);
                }
            }
            catch(IOException ignored){}
            finally{engine.stop.countDown();}
        },"MaiMap parent monitor");
        pipe.setDaemon(true);pipe.start();
        engine.run();
    }
}
