package local.surfaceatlas;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Map;
import java.util.concurrent.*;

/** Coalesce saved chunk coordinates and clock samples without waiting for disk on game ticks. */
final class SaveJournal {
    private final Path directory;
    private final ConcurrentMap<String,Long> chunks=new ConcurrentHashMap<>();
    private final ConcurrentMap<Integer,JsonObject> clocks=new ConcurrentHashMap<>();
    private final ScheduledExecutorService writer=Executors.newSingleThreadScheduledExecutor(task->{
        Thread t=new Thread(task,"Maimap journal");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private boolean warned;

    SaveJournal(Path directory){
        this.directory=directory;
        writer.scheduleWithFixedDelay(this::flush,1,1,TimeUnit.SECONDS);
    }

    void saved(int dimension,int x,int z,long timestamp){
        chunks.put(dimension+"\t"+x+"\t"+z,timestamp);
    }

    void clock(int dimension,JsonObject sample){
        clocks.put(dimension,sample);
    }

    static void writeClock(Path directory,int dimension,JsonObject signal)throws IOException{
        Files.createDirectories(directory);
        Path path=directory.resolve("clock-"+dimension+".json"),tmp=path.resolveSibling(path.getFileName()+".tmp");
        Files.write(tmp,signal.toString().getBytes(StandardCharsets.UTF_8));
        Files.move(tmp,path,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
    }

    private void flush(){
        try{
            if(!chunks.isEmpty()){
                Files.createDirectories(directory);
                Map<String,Long> batch=new java.util.HashMap<>(chunks);
                StringBuilder lines=new StringBuilder();
                batch.forEach((key,time)->lines.append(time).append('\t').append(key).append('\n'));
                Files.write(directory.resolve("updates.tsv"),lines.toString().getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE,StandardOpenOption.APPEND);
                batch.forEach((key,time)->chunks.remove(key,time));
            }
            for(Map.Entry<Integer,JsonObject> sample:clocks.entrySet()){
                writeClock(directory,sample.getKey(),sample.getValue());
                clocks.remove(sample.getKey(),sample.getValue());
            }
            warned=false;
        }catch(IOException | RuntimeException e){
            if(!warned)System.err.println("[Maimap] Journal write failed, will retry: "+e);
            warned=true;
        }
    }

    void stop(){
        writer.execute(this::flush);
        writer.shutdown();
        try{
            if(!writer.awaitTermination(3,TimeUnit.SECONDS))
                System.err.println("[Maimap] Journal still draining at shutdown");
        }catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
}
