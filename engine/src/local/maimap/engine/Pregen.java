package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.nio.channels.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static local.maimap.engine.IO.*;

/** Explicit offline command only. No command dispatch from the game or web server. */
final class Pregen {
    static final int SIDE=1024;
    final Path server,world,queue,forge;
    final String identity,java;
    final int workers,heap,pause,x,z,radius;
    final boolean dry,queueOnly;
    final Engine app;
    volatile boolean stopping;
    static final class Area {
        final int x,z,w,d;
        final Path base;
        Area(Path dir,int x,int z,int w,int d){
            this.x=x;this.z=z;this.w=w;this.d=d;
            base=dir.resolve(x+"_"+z+"_"+w+"_"+d);
        }
        Path ready(){return Paths.get(base+".ready");}
        boolean exists(){return Files.exists(ready())||Files.isRegularFile(Paths.get(base+".done"));}
    }
    static int number(String s,int low,int high){
        int value=Integer.parseInt(s);
        if(value<low||value>high)throw new IllegalArgumentException("Expected "+low+".."+high+", got "+s);
        return value;
    }
    Pregen(String[] args)throws Exception{
        Map<String,String> options=new LinkedHashMap<>();
        Set<String> valid=new HashSet<>(Arrays.asList("--server","--world","--config","--data-dir","--center","--radius",
            "--workers","--memory","--pause-ms","--java","--forge","--dry-run","--queue-only"));
        for(int i=0;i<args.length;i++){
            String key=args[i];
            if(!valid.remove(key))throw new IllegalArgumentException("Unknown or repeated option "+key);
            if(key.equals("--dry-run")||key.equals("--queue-only")){options.put(key,"true");continue;}
            if(++i>=args.length)throw new IllegalArgumentException("Missing value for "+key);
            options.put(key,args[i]);
            if(key.equals("--center")){
                if(++i>=args.length)throw new IllegalArgumentException("Expected --center X Z");
                options.put("z",args[i]);
            }
        }
        if(!options.containsKey("--radius"))throw new IllegalArgumentException("Provide --radius in blocks");
        server=Paths.get(options.getOrDefault("--server",".")).toRealPath();
        Properties cfg=new Properties();
        Path config=server.resolve(options.getOrDefault("--config","config/maimap.properties"));
        if(Files.exists(config)||options.containsKey("--config")){
            String text=text(Files.readAllBytes(config));
            if(File.separatorChar=='\\')text=text.replace('\\','/');
            cfg.load(new StringReader(text));
            for(String k:cfg.stringPropertyNames())cfg.setProperty(k,cfg.getProperty(k).trim());
        }
        Properties mc=new Properties();
        if(Files.isRegularFile(server.resolve("server.properties")))
            try(InputStream in=Files.newInputStream(server.resolve("server.properties"))){mc.load(in);}
        world=server.resolve(options.getOrDefault("--world",mc.getProperty("level-name",cfg.getProperty("world","world")))).toRealPath();
        Anvil.Tag root=Anvil.level(world);
        identity=Predictions.identity(root);
        String version="";
        for(Anvil.Tag mod:root.tag("FML").<Anvil.Tag>list("ModList"))
            if(mod.str("ModId").equals("forge"))version=mod.str("ModVersion");
        if(!version.matches("[0-9.]+"))throw new IOException("No Forge version in level.dat");
        forge=server.resolve(options.getOrDefault("--forge","forge-1.12.2-"+version+"-universal.jar"));
        if(!Files.isRegularFile(forge))throw new IOException("Missing matching Forge "+version+" JAR: "+forge+" (use --forge FILE)");
        java=Paths.get(options.getOrDefault("--java",Paths.get(System.getProperty("java.home"),"bin",File.separatorChar=='\\'?"java.exe":"java").toString())).toRealPath().toString();
        if(!options.containsKey("--java")&&!System.getProperty("java.specification.version").equals("1.8"))
            throw new IOException("Use Java 8 for Forge 1.12.2 or specify --java /path/to/java8");
        workers=number(options.getOrDefault("--workers","1"),1,2);
        String mem=options.getOrDefault("--memory","4G").toUpperCase(Locale.ROOT);
        if(!mem.matches("[1-9][0-9]{0,5}[MG]"))throw new IllegalArgumentException("Use --memory 4G or --memory 4096M");
        int total=Integer.parseInt(mem.substring(0,mem.length()-1))*(mem.endsWith("G")?1024:1);
        heap=total/workers;
        if(heap<512||total>32768)throw new IllegalArgumentException("Use at least 512M per worker, at most 32G total");
        pause=number(options.getOrDefault("--pause-ms","1000"),0,600000);
        dry=options.containsKey("--dry-run");queueOnly=options.containsKey("--queue-only");
        if(!queueOnly&&Boolean.parseBoolean(cfg.getProperty("readOnly","false")))throw new IOException("Read-only config: use --queue-only");
        radius=number(options.get("--radius"),1,32767);
        x=number(options.getOrDefault("--center",root.tag("Data").str("SpawnX")),-29999984+radius,29999984-radius);
        z=number(options.getOrDefault("z",root.tag("Data").str("SpawnZ")),-29999984+radius,29999984-radius);
        Path base=server.resolve(options.getOrDefault("--data-dir",cfg.getProperty("dataDir","maimap"))).toFile().getCanonicalFile().toPath();
        List<String> settings=new ArrayList<>(Arrays.asList("server="+server,"world="+world,"dataDir="+base,
            "webEnabled=false","structureLayers="+cfg.getProperty("structureLayers","false"),"liveUpdates="+cfg.getProperty("liveUpdates","true"),"workers=1","centerX="+x,"centerZ="+z,"size="+(2*radius+1),
            "bridgeDir="+cfg.getProperty("bridgeDir","maimap-bridge")));
        String client=cfg.getProperty("clientJar","").trim();
        if(!client.isEmpty())settings.add("clientJar="+server.resolve(client));
        for(String key:cfg.stringPropertyNames())if(key.equals("adoptExistingMap")||key.startsWith("keep")||key.startsWith("history")||key.equals("snapshotIntervalMinutes")||key.equals("hourlyHistory"))
            settings.add(key+"="+cfg.getProperty(key));
        app=new Engine(settings.toArray(new String[0]));
        app.drain=true;
        queue=Predictions.queue(app.site,identity);
        if(queue.startsWith(world)||base.startsWith(world)||Files.isSymbolicLink(queue)||Files.isSymbolicLink(queue.getParent()))
            throw new IOException("Keep pregen data outside the save");
        for(String folder:new String[]{"config","libraries","mods","structures","resources","scripts"})
            if(queue.startsWith(server.resolve(folder)))throw new IOException("Choose a data directory outside "+folder);
    }
    void check()throws InterruptedException{
        if(stopping||Thread.currentThread().isInterrupted())throw new InterruptedException("Stopping pregen");
    }
    void run()throws Exception{
        List<Area> work=new ArrayList<>();
        for(int b=z-radius;b<=z+radius;b+=SIDE)for(int a=x-radius;a<=x+radius;a+=SIDE)
            work.add(new Area(queue,a,b,Math.min(SIDE,x+radius+1-a),Math.min(SIDE,z+radius+1-b)));
        int total=work.size();work.removeIf(Area::exists);
        work.sort(Comparator.comparingDouble(a->Math.hypot(a.x+a.w/2-x,a.z+a.d/2-z)));
        System.out.println("[MaiMap] "+(2*radius+1)+" square centered at "+x+","+z+" -> "+app.site+
            "; "+work.size()+"/"+total+" areas to generate; "+workers+" worker(s), "+heap+" MiB Forge heap each, "+pause+" ms pause");
        if(dry){System.out.println("[MaiMap] Dry run. No generation or writes.");return;}
        if(!work.isEmpty()){
            Properties eula=new Properties();
            try(InputStream in=Files.newInputStream(server.resolve("eula.txt"))){eula.load(in);}
            if(!Boolean.parseBoolean(eula.getProperty("eula")))throw new IOException("Forge server setup is incomplete. Check eula.txt.");
        }
        Files.createDirectories(queue);
        try(FileChannel file=FileChannel.open(queue.resolve("run.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
            FileLock lock=file.tryLock()){
            if(lock==null)throw new IOException("Another pregen is already running for this map");
            // Only remove work directories bearing our marker after taking the job lock.
            try(DirectoryStream<Path> leftovers=Files.newDirectoryStream(queue,"scratch-*")){
                for(Path p:leftovers)if(Files.isRegularFile(p.resolve(".maimap-scratch"),LinkOption.NOFOLLOW_LINKS)&&!Files.isSymbolicLink(p))ForgeGenerator.remove(p);
            }
            AtomicInteger cursor=new AtomicInteger(),done=new AtomicInteger(total-work.size());
            ExecutorService pool=Executors.newFixedThreadPool(workers);
            CompletionService<Void> results=new ExecutorCompletionService<>(pool);
            try{
                int count=Math.min(workers,work.size());
                for(int i=0;i<count;i++)results.submit(()->{
                    try(ForgeGenerator gen=new ForgeGenerator(this);
                        Models models=new Models(server,app.options.getProperty("clientJar",""),"1.12.2")){
                        Files.createFile(gen.root.resolve(".maimap-scratch"));
                        for(int n;(n=cursor.getAndIncrement())<work.size();){
                            check();Area area=work.get(n);
                            gen.render(area,models);
                            System.out.println("[MaiMap] Queued "+done.incrementAndGet()+"/"+total+" at "+area.x+","+area.z);
                        }
                    }
                    return null;
                });
                for(int i=0;i<count;i++)results.take().get();
            }finally{stopping=true;pool.shutdownNow();pool.awaitTermination(60,TimeUnit.SECONDS);}
            if(queueOnly){System.out.println("[MaiMap] Staged for the map writer in "+queue);return;}
            // A hosted writer drains the queue. If no one owns the site, publish once here.
            try(DirectoryStream<Path> entries=Files.newDirectoryStream(queue,"*.ready")){
                if(!entries.iterator().hasNext())return;
            }
            try{app.run();}
            catch(Engine.Busy active){System.out.println("[MaiMap] Queued for the active map writer.");}
        }
    }
    static void main(String[] args)throws Exception{
        if(args.length==0||Arrays.asList(args).contains("--help")){
            System.out.println("pregen [--center X Z] --radius BLOCKS [--workers 1|2] [--memory 4G] [--pause-ms 1000]\n"+
                "       [--server DIR] [--world DIR] [--config FILE] [--data-dir DIR] [--forge FILE] [--java FILE] [--dry-run] [--queue-only]");
            return;
        }
        Pregen job=new Pregen(args);
        Thread main=Thread.currentThread();
        Thread parent=new Thread(()->{
            try{while(System.in.read()!=-1){}}
            catch(IOException ignored){}
            job.stopping=true;job.app.stop.countDown();
        },"MaiMap pregen parent");
        parent.setDaemon(true);parent.start();
        Runtime.getRuntime().addShutdownHook(new Thread(()->{
            job.stopping=true;job.app.stop.countDown();
            try{main.join(10000);}catch(InterruptedException ignored){}
        }));
        job.run();
    }
}
