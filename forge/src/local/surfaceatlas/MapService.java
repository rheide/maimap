package local.surfaceatlas;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;

/** Dedicated-server lifecycle and the java -jar entry point. No Minecraft linkage. */
public final class MapService {
    private static final String PAYLOAD="/maimap-runtime.zip";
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
        try(Reader in=Files.newBufferedReader(path,StandardCharsets.UTF_8)){options.load(in);}
        String mode=options.getProperty("mode","hosted").trim();
        if (!mode.equals("bridge") && !mode.equals("hosted"))throw new IOException("Invalid mode in "+path);
        bridgeDir();
    }

    static MapService configured() throws IOException {
        MapService service=new MapService(new File("config/maimap.properties"),null);
        service.configure();
        return service;
    }

    Path bridgeDir(){
        String path=options.getProperty("bridgeDir","surface-atlas").trim();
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
                    if(!stopping)System.err.println("[Maimap] Map process exited with status "+code);
                }catch(Exception e){System.err.println("[Maimap] Cannot start map: "+e);}
            },"Maimap supervisor");
            thread.setDaemon(true);
            thread.start();
        } catch(Exception e) {System.err.println("[Maimap] "+e);}
    }

    private int run() throws Exception {
        Path root=Files.createTempDirectory(Paths.get(".").toAbsolutePath().normalize(),".maimap-runtime-");
        try {
            try(ZipInputStream in=new ZipInputStream(new BufferedInputStream(MapService.class.getResourceAsStream(PAYLOAD)))) {
                ZipEntry entry;
                while((entry=in.getNextEntry())!=null){
                    if(stopping)return 0;
                    Path dest=root.resolve(entry.getName()).normalize();
                    if(!dest.startsWith(root))throw new IOException("Invalid bundle path");
                    Files.createDirectories(dest.getParent());
                    Files.copy(in,dest);
                }
            }
            File executable=root.resolve("bin/python3").toFile();
            if(!executable.setExecutable(true,true))throw new IOException("Cannot run embedded interpreter");
            List<String> args=new ArrayList<>(Arrays.asList(executable.toString(),"-E","-s","-B",root.resolve("host.py").toString()));
            for(String key:options.stringPropertyNames())args.add(key+"="+options.getProperty(key).trim());
            if(save!=null){args.add("server=.");args.add("world="+save.getCanonicalPath());}
            ProcessBuilder builder=new ProcessBuilder(args);
            builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.INHERIT);
            builder.environment().keySet().removeIf(k->k.startsWith("PYTHON"));
            builder.environment().put("MALLOC_ARENA_MAX","2");
            builder.environment().put("PYTHONNOUSERSITE","1");
            builder.environment().put("PYTHONDONTWRITEBYTECODE","1");
            synchronized(this){
                if(stopping)return 0;
                child=builder.start();
            }
            return child.waitFor();
        } finally {
            Files.walkFileTree(root,new SimpleFileVisitor<Path>(){
                @Override public FileVisitResult visitFile(Path p,BasicFileAttributes a)throws IOException{
                    Files.delete(p);return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult postVisitDirectory(Path p,IOException e)throws IOException{
                    Files.delete(p);return FileVisitResult.CONTINUE;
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
        catch(IOException e){System.err.println("[Maimap] "+e);}
    }

    public static void main(String[] args)throws Exception {
        if(args.length>1 || (args.length==1 && args[0].equals("--help"))){
            System.out.println("Usage: java -jar maimap.jar [config/maimap.properties]");return;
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
