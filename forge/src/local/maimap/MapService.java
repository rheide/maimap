package local.maimap;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;


/** Dedicated and integrated server lifecycle and the java -jar entry point. No Minecraft linkage. */
public final class MapService {
    private static final String OS=System.getProperty("os.name").toLowerCase(Locale.ROOT);
    private static final boolean WINDOWS=OS.startsWith("windows");
    private static final String FORGE_ENGINE="/META-INF/libraries/maimap-engine.jar";
    private static final String NEO_ENGINE="/META-INF/jarjar/maimap-engine.jar";
    private final File config;
    private File save;
    private final Properties options=new Properties();
    private volatile Process child;
    private volatile boolean stopping;
    private Thread thread;

    private MapService(File file,File world) { config=file;save=world; }

    private void configure() throws IOException {
        Path path=config.toPath().toAbsolutePath();
        if (!Files.exists(path)) {
            Files.createDirectories(path.getParent());
            try(InputStream in=MapService.class.getResourceAsStream("/maimap.properties")) {
                Files.copy(in,path);
            }
        }
        String text=new String(Files.readAllBytes(path),StandardCharsets.UTF_8);
        // A Windows path such as C:\new\terrain must not acquire tabs or newlines.
        if(WINDOWS)text=text.replace('\\','/');
        options.load(new StringReader(text));
        String mode=options.getProperty("mode","hosted").trim();
        if (!mode.equals("bridge") && !mode.equals("hosted"))throw new IOException("Invalid mode in "+path);
        bridgeDir();
    }

    static MapService configured(File world,boolean integrated) throws IOException {
        MapService service=new MapService(new File("config/maimap.properties"),null);
        service.configure();
        if(integrated){
            service.options.setProperty("integrated","true");
            // Never write a map into the save, or share journals between saves.
            String id=UUID.nameUUIDFromBytes(world.getCanonicalPath().getBytes(StandardCharsets.UTF_8)).toString();
            String folder=world.getName().replaceAll("[^a-zA-Z0-9_-]","_");
            String key=folder.substring(0,Math.min(32,folder.length()))+"-"+id.substring(0,12);
            service.scope("dataDir","maimap",key);
            service.scope("bridgeDir","maimap-bridge",key);
            if(service.options.getProperty("clientJar","").trim().isEmpty()){
                File client=clientArchive();
                if(client!=null)service.options.setProperty("clientJar",client.getAbsolutePath());
            }
        }
        return service;
    }

    private void scope(String property,String fallback,String key){
        String root=options.getProperty(property,fallback).trim();
        if(root.isEmpty())throw new IllegalArgumentException("Empty "+property);
        options.setProperty(property,Paths.get(root,"singleplayer",key).toString());
    }

    private static File clientArchive(){
        try{
            URL asset=MapService.class.getResource("/assets/minecraft/textures/blocks/stone.png");
            if(asset==null)asset=MapService.class.getResource("/assets/minecraft/textures/block/stone.png");
            if(asset!=null && asset.getProtocol().equals("jar")){
                URL jar=((JarURLConnection)asset.openConnection()).getJarFileURL();
                if(jar.getProtocol().equals("file"))return new File(jar.toURI());
            }
        }catch(IOException | URISyntaxException e){System.err.println("[MaiMap] Client texture lookup failed: "+e);}
        return null;
    }

    Properties captureOptions(){return options;}
    boolean enabled(String key){return Boolean.parseBoolean(options.getProperty(key,"false").trim());}

    boolean trackPlayers(){
        int radius=Integer.parseInt(options.getProperty("playerRadius","0").trim());
        if(radius<0||radius>32)throw new IllegalArgumentException("playerRadius must be 0..32");
        return radius>0;
    }

    Path bridgeDir(){
        String path=options.getProperty("bridgeDir","maimap-bridge").trim();
        if(path.isEmpty())throw new IllegalArgumentException("Empty bridgeDir");
        return Paths.get(path).toAbsolutePath().normalize();
    }

    static final String USAGE="maimap status | restart | stop | start | cancel | mark <name> [| category] | markat <x> <y> <z> <name> [| category] | category <name> | <category or -> | unmark <name> | render [x z] <radius> | fill [x z] <radius>";
    private static final String PROGRESS="[MaiMap task] ";
    private volatile String progress="Starting";
    private volatile boolean transitioning;
    private boolean sending;
    private boolean retrying;
    private volatile boolean heapFailure;
    private static final int[] RETRY_SECONDS={5,15,60};

    boolean previewEnabled(){
        return hosted()&&Boolean.parseBoolean(options.getProperty("liveUpdates","true"))
            &&Boolean.parseBoolean(options.getProperty("livePreviews","true"))
            &&!enabled("readOnly");
    }
    void preview(String line){
        Process p=child;
        if(p==null||!p.isAlive())return;
        try{send(p,line);}catch(IOException ignored){} // The saved journal is independent.
    }
    private static void send(Process process,String line)throws IOException{
        OutputStream pipe=process.getOutputStream();
        byte[] bytes=(line+"\n").getBytes(StandardCharsets.US_ASCII);
        synchronized(pipe){pipe.write(bytes);pipe.flush();}
    }
    private boolean hosted(){return options.getProperty("mode","hosted").trim().equals("hosted");}

    private static Thread background(String name,Runnable action){
        Thread t=new Thread(action,"MaiMap "+name);
        t.setDaemon(true);
        t.start();
        return t;
    }
    synchronized void launch(File world) {
        if(!hosted()||stopping)return;
        save=world;
        progress=Boolean.parseBoolean(options.getProperty("readOnly","false"))?"Read only":"Starting";
        child=null;
        thread=background("supervisor",this::supervise);
    }
    private void supervise(){
        int failures=0;
        while(!stopping){
            long began=System.nanoTime();
            heapFailure=false;
            String reason;
            try{
                int code=run();
                reason="Map process exited with status "+code;
            }catch(Exception e){reason="Map process failed: "+e;}
            synchronized(this){
                if(stopping||transitioning)return;
                if(heapFailure)reason+=" (Java heap exhausted, processMemoryMiB="+options.getProperty("processMemoryMiB","512")+")";
                if(System.nanoTime()-began>=TimeUnit.MINUTES.toNanos(10))failures=0;
                if(failures==RETRY_SECONDS.length||child!=null&&child.isAlive()){
                    progress=reason+". Automatic recovery stopped. Check logs and use maimap restart.";
                    System.err.println("[MaiMap] "+progress);
                    return;
                }
                int delay=RETRY_SECONDS[failures++];
                progress=reason+". Restart "+failures+"/"+RETRY_SECONDS.length+" in "+delay+" seconds.";
                System.err.println("[MaiMap] "+progress);
                retrying=true;
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(delay);
                try{
                    while(!stopping&&!transitioning){
                        long remaining=until-System.nanoTime();
                        if(remaining<=0)break;
                        TimeUnit.NANOSECONDS.timedWait(this,remaining);
                    }
                }catch(InterruptedException e){Thread.currentThread().interrupt();return;}
                finally{retrying=false;}
                if(stopping||transitioning)return;
                progress="Restarting";
            }
        }
    }

    // Never wait on the worker, a pipe or disk from the Minecraft command thread.
    synchronized String command(String[] words,Integer x,Integer y,Integer z){
        if(words.length==0||words[0].equals("help"))return USAGE;
        if(!hosted())return "Bridge mode. Manage the separate map process on its host.";
        if(stopping||save==null)return "Map server is not available.";
        if(transitioning)return "Map process is changing state. Check maimap status shortly.";
        Process p=child;
        Thread supervisor=thread;
        boolean running=p!=null&&p.isAlive();
        String verb=words[0].toLowerCase(Locale.ROOT);
        if(words.length==1&&verb.equals("status")){
            if(!running)return retrying||progress.contains("recovery stopped")?progress:
                supervisor!=null&&supervisor.isAlive()?"Starting":"Stopped. Use maimap restart.";
            return "Running. "+progress;
        }
        if(sending)return "Sending the previous request. Try again shortly.";
        if(words.length==1&&(verb.equals("restart")||verb.equals("stop")||verb.equals("start"))){
            if(verb.equals("start")&&running)return "Map is already running.";
            if(verb.equals("stop")&&!running&&!retrying)return "Map is already offline or starting.";
            if(supervisor!=null&&supervisor.isAlive()&&!running&&!retrying)return "Map process is starting or stopping.";
            transitioning=true;notifyAll();
            background("lifecycle",()->{
                try{
                    if(p!=null&&p.isAlive())p.getOutputStream().close();
                    if(supervisor!=null)supervisor.join();
                    synchronized(this){
                        transitioning=false;
                        if(!stopping&&!verb.equals("stop"))launch(save);
                    }
                }catch(Exception e){System.err.println("[MaiMap] Map process change failed: "+e);}
                finally{synchronized(this){transitioning=false;}}
            });
            return "Map "+verb+" requested. Check maimap status.";
        }
        if(!running)return "Map process is offline. Use maimap restart.";
        if(Boolean.parseBoolean(options.getProperty("readOnly","false")))return "This map is read-only.";
        String request;
        if(verb.equals("mark")||verb.equals("markat")||verb.equals("unmark")||verb.equals("category")){
            boolean remove=verb.equals("unmark"),explicit=verb.equals("markat");
            int start=explicit?4:1;
            if(words.length<=start)return USAGE;
            if(explicit)try{
                x=Integer.valueOf(words[1]);y=Integer.valueOf(words[2]);z=Integer.valueOf(words[3]);
            }catch(NumberFormatException invalid){return USAGE;}
            String name=String.join(" ",Arrays.copyOfRange(words,start,words.length)).trim();
            boolean categorize=verb.equals("category");
            String category=null;
            int separator=remove?-1:name.indexOf('|');
            if(separator>=0){
                category=name.substring(separator+1).trim();
                name=name.substring(0,separator).trim();
                if(category.isEmpty()||category.length()>64||category.indexOf('|')>=0||category.chars().anyMatch(Character::isISOControl))
                    return "Use a category of 1 to 64 characters or - to clear it.";
            }else if(categorize)return "Use maimap category <name> | <category or ->";
            if(name.isEmpty()||name.length()>80||name.chars().anyMatch(Character::isISOControl))
                return "Use a placemark name of 1 to 80 characters.";
            if(!remove&&!categorize){
                if(x==null||y==null||z==null)return "Use maimap markat X Y Z <name> for an overworld location.";
                if(Math.abs((long)x)>30000000||Math.abs((long)z)>30000000||Math.abs((long)y)>32768)return "Coordinates outside range.";
            }
            String encoded=Base64.getEncoder().encodeToString(name.getBytes(StandardCharsets.UTF_8));
            String suffix=category==null?"":" "+Base64.getEncoder().encodeToString(category.getBytes(StandardCharsets.UTF_8));
            request=remove?"unmark "+encoded:categorize?"category "+encoded+suffix:"mark "+encoded+" "+x+" "+y+" "+z+suffix;
        }else if(verb.equals("cancel")&&words.length==1)request=verb;
        else if((verb.equals("render")||verb.equals("fill"))&&(words.length==2||words.length==4)){
            try{
                if(words.length==4){x=Integer.valueOf(words[1]);z=Integer.valueOf(words[2]);}
                if(x==null||z==null)return "Specify overworld X Z and radius in blocks.";
                int radius=Integer.parseInt(words[words.length-1]);
                if(radius<0||radius>4096||Math.abs((long)x)+radius>30000000||Math.abs((long)z)+radius>30000000)
                    return "Use a radius of 0 to 4096 blocks within ±30,000,000 blocks.";
                request=verb+" "+x+" "+z+" "+radius;
            }catch(NumberFormatException invalid){return USAGE;}
        }else return USAGE;
        sending=true;
        background("command",()->{
            try{
                send(p,request);
            }catch(IOException e){progress="Could not send command. Check the server log.";System.err.println("[MaiMap] "+e);}
            finally{synchronized(this){sending=false;}}
        });
        if(request.startsWith("mark ")||request.startsWith("unmark ")||request.startsWith("category "))return "Placemark request sent. Check maimap status.";
        return "Requested "+request+". Check maimap status.";
    }


    private int run(String... command) throws Exception {
        Path root=Files.createTempDirectory("maimap-");
        try {
            Path engine=root.resolve("maimap-engine.jar");
            String resource=MapService.class.getResource(FORGE_ENGINE)!=null?FORGE_ENGINE:NEO_ENGINE;
            try(InputStream in=MapService.class.getResourceAsStream(resource)){
                if(in==null)throw new IOException("Missing map engine");
                Files.copy(in,engine);
            }
            int heap=Integer.parseInt(options.getProperty("processMemoryMiB",command.length>0&&command[0].equals("pregen")?"1536":"512").trim());
            if(heap<256)throw new IOException("processMemoryMiB must be at least 256");
            String java=Paths.get(System.getProperty("java.home"),"bin",WINDOWS?"java.exe":"java").toString();
            // Some Prism instances ship Java 8u51, before ActiveProcessorCount.
            // Keep the CPU hint optional. Extraction still has an explicit pool limit.
            List<String> args=new ArrayList<>(Arrays.asList(java,"-Xmx"+heap+"m",
                "-XX:+IgnoreUnrecognizedVMOptions","-XX:+ExitOnOutOfMemoryError","-XX:ActiveProcessorCount=2",
                "-Djava.awt.headless=true","-jar",engine.toString()));
            // Large Java 8 hosts otherwise use throughput GC, which can
            // stop every HTTP handler for seconds during a catalog rebuild.
            // Leave explicit collector choices and the game JVM untouched.
            if(heap>=2048&&"1.8".equals(System.getProperty("java.specification.version"))
                    &&!String.valueOf(System.getenv("JAVA_TOOL_OPTIONS")).contains("GC")
                    &&!String.valueOf(System.getenv("_JAVA_OPTIONS")).contains("GC")
                    &&System.getProperty("java.vm.name","").contains("Server VM"))
                args.add(1,"-XX:+UseG1GC");
            Collections.addAll(args,command);
            for(String key:options.stringPropertyNames())args.add(key+"="+options.getProperty(key).trim());
            if(save!=null){args.add("server=.");args.add("world="+save.getCanonicalPath());args.add("waitForSave=true");}
            ProcessBuilder builder=new ProcessBuilder(args);
            builder.redirectErrorStream(true);
            if(save==null)builder.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            synchronized(this){
                if(stopping)return 0;
                child=builder.start();
            }
            // javaw has no inherited console. Drain on the supervisor, off the game thread.
            if(save!=null)try(BufferedReader lines=new BufferedReader(new InputStreamReader(child.getInputStream()))){
                String line;
                while((line=lines.readLine())!=null){
                    if(line.contains("OutOfMemoryError"))heapFailure=true;
                    if(line.startsWith(PROGRESS))progress=line.substring(PROGRESS.length());
                    System.out.println(line);
                }
            }
            return child.waitFor();
        } finally {
            Files.walkFileTree(root,new SimpleFileVisitor<Path>(){
                @Override public FileVisitResult visitFile(Path p,BasicFileAttributes a)throws IOException{
                    // A Windows worker can still be unloading its DLLs at shutdown.
                    for(int n=0;;n++){
                        try{Files.delete(p);break;}
                        catch(FileSystemException e){
                            if(!WINDOWS || n>=20)throw e;
                            try{Thread.sleep(50);}catch(InterruptedException stop){Thread.currentThread().interrupt();throw e;}
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path p,IOException e)throws IOException{
                    if(e!=null)throw e;
                    return visitFile(p,null);
                }
            });
        }
    }

    void stop() {
        Process p;
        synchronized(this){stopping=true;p=child;notifyAll();}
        try {
            if(p!=null){
                p.getOutputStream().close();
                if(!p.waitFor(6,TimeUnit.SECONDS))p.destroy();
            }
            if(thread!=null && thread!=Thread.currentThread())thread.join(2000);
        }catch(InterruptedException e){Thread.currentThread().interrupt();}
        catch(IOException e){System.err.println("[MaiMap] "+e);}
    }

    public static void main(String[] args)throws Exception {
        if(args.length>0&&(args[0].equals("--screenshot")||args[0].equals("--export")||args[0].equals("--export-models")||args[0].equals("pregen"))){
            MapService app=new MapService(null,null);
            app.thread=Thread.currentThread();
            Runtime.getRuntime().addShutdownHook(new Thread(app::stop));
            int result=app.run(args);
            app.thread=null;
            if(result!=0)System.exit(result);
            return;
        }
        if(args.length>1 || (args.length==1 && args[0].equals("--help"))){
            System.out.println("Usage: java -jar maimap.jar [config/maimap.properties]");
            System.out.println("       java -jar maimap.jar pregen --help");
            System.out.println("       java -jar maimap.jar --screenshot --site SITE [--help]");
            System.out.println("       java -jar maimap.jar --export-models INPUT_ZIP NEW_DIRECTORY [NAMESPACE]");
            System.out.println("       java -jar maimap.jar --export SITE NEW_FOLDER [CENTER_X CENTER_Z SIZE]");return;
        }
        MapService app=new MapService(new File(args.length==0?"config/maimap.properties":args[0]),null);
        app.configure();
        app.thread=Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(app::stop));
        int result=app.run();
        app.thread=null;
        if(result!=0)System.exit(result);
    }
}
