package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipFile;
import static local.maimap.engine.IO.*;

/** A private Forge installation per worker. No writable links to server files. */
final class ForgeGenerator implements AutoCloseable {
    final Pregen job;
    final Path root;
    final Set<Process> running=ConcurrentHashMap.newKeySet();
    private boolean installed;
    ForgeGenerator(Pregen job)throws IOException{
        this.job=job;
        root=Files.createTempDirectory(job.queue,"scratch-");
    }
    static void remove(Path dir)throws IOException{
        if(!Files.exists(dir,LinkOption.NOFOLLOW_LINKS))return;
        Files.walkFileTree(dir,new SimpleFileVisitor<Path>(){
            public FileVisitResult visitFile(Path p,BasicFileAttributes a)throws IOException{
                Files.delete(p);return FileVisitResult.CONTINUE;
            }
            public FileVisitResult postVisitDirectory(Path p,IOException e)throws IOException{
                if(e!=null)throw e;
                Files.delete(p);return FileVisitResult.CONTINUE;
            }
        });
    }
    static void copy(Path from,Path to)throws IOException{
        if(!Files.isRegularFile(from,LinkOption.NOFOLLOW_LINKS))throw new IOException("Expected regular file: "+from);
        for(int attempt=0;attempt<4;attempt++){
            BasicFileAttributes a=Files.readAttributes(from,BasicFileAttributes.class);
            Files.copy(from,to,StandardCopyOption.REPLACE_EXISTING);
            BasicFileAttributes b=Files.readAttributes(from,BasicFileAttributes.class);
            if(a.size()==b.size()&&a.lastModifiedTime().equals(b.lastModifiedTime())&&Objects.equals(a.fileKey(),b.fileKey()))return;
        }
        throw new IOException("File kept changing: "+from);
    }
    void tree(Path src,Path dest,boolean mods)throws IOException{
        if(!Files.exists(src))return;
        Files.walkFileTree(src,new SimpleFileVisitor<Path>(){
            public FileVisitResult preVisitDirectory(Path p,BasicFileAttributes a)throws IOException{
                Files.createDirectories(dest.resolve(src.relativize(p)));return FileVisitResult.CONTINUE;
            }
            public FileVisitResult visitFile(Path p,BasicFileAttributes a)throws IOException{
                if(!a.isRegularFile())throw new IOException("Use a staging copy without links: "+p);
                if(mods){
                    String name=p.getFileName().toString().toLowerCase(Locale.ROOT);
                    if(name.startsWith("dynmap")||name.startsWith("maimap")||name.startsWith("surfaceatlas-bridge"))return FileVisitResult.CONTINUE;
                    if(name.endsWith(".jar"))try(ZipFile z=new ZipFile(p.toFile())){
                        if(z.getEntry("local/maimap/Bridge.class")!=null||z.getEntry("org/dynmap/forge/DynmapMod.class")!=null)
                            return FileVisitResult.CONTINUE;
                    }
                }
                copy(p,dest.resolve(src.relativize(p)));return FileVisitResult.CONTINUE;
            }
        });
    }
    void install()throws IOException{
        if(installed)return;
        for(String name:new String[]{"libraries","mods","scripts","resources","structures"})
            tree(job.server.resolve(name),root.resolve(name),name.equals("mods"));
        copy(job.forge,root.resolve("forge.jar"));
        for(String name:new String[]{"minecraft_server.1.12.2.jar","eula.txt"})copy(job.server.resolve(name),root.resolve(name));
        Files.createDirectories(root.resolve("home"));
        Files.createDirectories(root.resolve("tmp"));
        installed=true;
    }
    void generate(List<String> batches)throws Exception{
        install();
        remove(root.resolve("config"));
        tree(job.server.resolve("config"),root.resolve("config"),false);
        Files.write(root.resolve("server.properties"),bytes("server-ip=127.0.0.1\nserver-port=0\nlevel-name=world\n"+
            "online-mode=true\nwhite-list=true\nenable-rcon=false\nenable-query=false\nallow-nether=false\nview-distance=3\nmax-tick-time=-1\n"));
        List<String> args=new ArrayList<>();
        if(Files.isExecutable(Paths.get("/usr/bin/nice")))Collections.addAll(args,"/usr/bin/nice","-n","15");
        if(Files.isExecutable(Paths.get("/usr/bin/ionice")))Collections.addAll(args,"/usr/bin/ionice","-c","3");
        Collections.addAll(args,job.java,"-Xms128m","-Xmx"+job.heap+"m","-XX:+IgnoreUnrecognizedVMOptions","-XX:ActiveProcessorCount=1","-XX:+UseSerialGC",
            "-Djava.awt.headless=true","-Duser.home="+root.resolve("home"),"-Djava.io.tmpdir="+root.resolve("tmp"),
            "-Dfml.doNotBackup=true","-Dfml.disableVersionCheck=true","-jar","forge.jar","nogui");
        ProcessBuilder pb=new ProcessBuilder(args).directory(root.toFile()).redirectErrorStream(true);
        for(String key:new String[]{"JAVA_TOOL_OPTIONS","_JAVA_OPTIONS","JDK_JAVA_OPTIONS"})pb.environment().remove(key);
        job.check();
        Process child=pb.start();running.add(child);
        BlockingQueue<String> events=new LinkedBlockingQueue<>();
        Deque<String> tail=new ArrayDeque<>();
        Thread log=new Thread(()->{
            try(BufferedReader reader=new BufferedReader(new InputStreamReader(child.getInputStream()))){
                String line;
                while((line=reader.readLine())!=null){
                    if(tail.size()>=12)tail.removeFirst();
                    tail.addLast(line);
                    if(line.contains("Done ("))events.offer("start");
                    if(line.contains("Finished generating"))events.offer("done");
                }
            }catch(IOException ignored){}
            finally{events.offer("exit");}
        },"MaiMap generator output");
        log.setDaemon(true);log.start();
        try(PrintWriter console=new PrintWriter(child.getOutputStream(),true)){
            await(events,"start",tail);
            int n=0;
            for(String batch:batches){
                job.check();
                console.println(batch);
                await(events,"done",tail);
                System.out.println("[MaiMap] "+root.getFileName()+" batch "+(++n)+"/"+batches.size());
                for(int remaining=job.pause;remaining>0;remaining-=500){
                    job.check();
                    Thread.sleep(Math.min(remaining,500));
                }
            }
            console.println("save-all flush");console.println("stop");
            if(!child.waitFor(180,TimeUnit.SECONDS)||child.exitValue()!=0)throw new IOException("Forge did not shut down cleanly");
        }finally{
            if(child.isAlive())child.destroyForcibly().waitFor();
            running.remove(child);log.join(2000);
        }
    }
    void await(BlockingQueue<String> messages,String expected,Deque<String> tail)throws Exception{
        long start=System.nanoTime();
        while(System.nanoTime()-start<TimeUnit.MINUTES.toNanos(15)){
            job.check();
            String event=messages.poll(1,TimeUnit.SECONDS);
            if(expected.equals(event))return;
            if("exit".equals(event))throw new IOException("Generator exited before "+expected+": "+String.join("\n",tail));
        }
        throw new IOException("Timed out waiting for Forge "+expected);
    }
    void render(Pregen.Area a,Models models)throws Exception{
        Path world=root.resolve("world"),saved=root.resolve("saved");
        remove(world);remove(saved);
        Files.createDirectories(world.resolve("region"));Files.createDirectories(saved.resolve("region"));
        for(String f:new String[]{"level.dat","jed_level.dat","DimensionalControlPreset.txt"})
            if(Files.exists(job.world.resolve(f)))copy(job.world.resolve(f),world.resolve(f));
        if(!job.identity.equals(Predictions.identity(Anvil.level(world))))throw new IOException("Source world changed during generation");
        int x0=(a.x-Surface.H)>>4,z0=(a.z-Surface.H)>>4,x1=(a.x+a.w+Surface.H-1)>>4,z1=(a.z+a.d+Surface.H-1)>>4;
        for(int z=z0>>5;z<=z1>>5;z++)for(int x=x0>>5;x<=x1>>5;x++){
            Path file=Anvil.region(job.world,x*32,z*32);
            if(Files.exists(file)){
                Path original=saved.resolve("region").resolve(file.getFileName());
                copy(file,original);copy(original,world.resolve("region").resolve(file.getFileName()));
            }
        }
        Map<Long,int[]> missing=new TreeMap<>();
        for(int z=z0;z<=z1;z++)for(int x=x0;x<=x1;x++){
            if(Anvil.timestamp(saved,x,z)>0)continue;
            long key=ArchiveUpdates.key(x>>4,z>>4);
            int[] r=missing.get(key);
            if(r==null)missing.put(key,new int[]{x,z,x,z});
            else {r[0]=Math.min(x,r[0]);r[1]=Math.min(z,r[1]);r[2]=Math.max(x,r[2]);r[3]=Math.max(z,r[3]);}
        }
        if(!missing.isEmpty()){
            tree(job.world.resolve("data"),world.resolve("data"),false);
            List<String> commands=new ArrayList<>();
            for(int[] r:missing.values()){
                int x=(r[0]+r[2])>>1,z=(r[1]+r[3])>>1;
                int side=2*(Math.max(r[2]-x,r[3]-z)+2)+1;
                commands.add("forge generate "+x*16+" 70 "+z*16+" "+side*side+" 0 100");
            }
            generate(commands);
        }
        Anvil.Tag rootTag=Anvil.level(world);
        if(!job.identity.equals(Predictions.identity(rootTag)))throw new IOException("Generated seed or block/biome IDs differ");
        WorldSource.Legacy source=new WorldSource.Legacy(world,rootTag);
        source.original=saved;
        for(int z=z0;z<=z1;z++)for(int x=x0;x<=x1;x++)
            if(Anvil.timestamp(world,x,z)==0)throw new IOException("Missing generated chunk "+x+","+z);
        Predictions.write(job,a,source,models,root.resolve("surface.tmp"));
        remove(world);remove(saved);
    }
    public void close()throws IOException{
        for(Process p:running)p.destroyForcibly();
        remove(root);
    }
}
