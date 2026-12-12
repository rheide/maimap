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
    private static final String PAYLOAD="/maimap-engine.jar";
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

    boolean enabled(String key){return Boolean.parseBoolean(options.getProperty(key,"true").trim());}

    Path bridgeDir(){
        String path=options.getProperty("bridgeDir","maimap-bridge").trim();
        if(path.isEmpty())throw new IllegalArgumentException("Empty bridgeDir");
        return Paths.get(path).toAbsolutePath().normalize();
    }

    void launch(File world) {
        if(!options.getProperty("mode","hosted").trim().equals("hosted"))return;
        save=world;
        try {
            thread=new Thread(()->{
                try {
                    int code=run();
                    if(!stopping)System.err.println("[MaiMap] Map process exited with status "+code);
                }catch(Exception e){System.err.println("[MaiMap] Cannot start map: "+e);}
            },"MaiMap supervisor");
            thread.setDaemon(true);
            thread.start();
        } catch(Exception e) {System.err.println("[MaiMap] "+e);}
    }

    private int run(String... command) throws Exception {
        String arch=System.getProperty("os.arch");
        if((!WINDOWS && !OS.startsWith("linux")) ||
           !(arch.equalsIgnoreCase("amd64") || arch.equalsIgnoreCase("x86_64")))
            throw new IOException("MaiMap requires an x86-64 Linux or Windows JVM");
        Path root=Files.createTempDirectory("maimap-");
        try {
            Path engine=root.resolve("maimap-engine.jar");
            try(InputStream in=MapService.class.getResourceAsStream(PAYLOAD)){
                if(in==null)throw new IOException("Missing map engine");
                Files.copy(in,engine);
            }
            int heap=Integer.parseInt(options.getProperty("processMemoryMiB",command.length>0&&command[0].equals("pregen")?"1536":"768").trim());
            if(heap<256)throw new IOException("processMemoryMiB must be at least 256");
            String java=Paths.get(System.getProperty("java.home"),"bin",WINDOWS?"java.exe":"java").toString();
            // Some Prism instances ship Java 8u51, before ActiveProcessorCount.
            // Keep the CPU hint optional. Extraction still has an explicit pool limit.
            List<String> args=new ArrayList<>(Arrays.asList(java,"-Xmx"+heap+"m",
                "-XX:+IgnoreUnrecognizedVMOptions","-XX:ActiveProcessorCount=2",
                "-Djava.awt.headless=true","-Dorg.sqlite.tmpdir="+root,"-jar",engine.toString()));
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
                while((line=lines.readLine())!=null)System.out.println(line);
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
        synchronized(this){stopping=true;p=child;}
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
        if(args.length>0&&(args[0].equals("--export")||args[0].equals("pregen"))){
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
