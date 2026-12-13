package local.maimap;

import java.io.File;
import java.nio.file.*;
import java.lang.reflect.Field;

/** Run only in an empty test directory. Terminate our own waiting map process. */
public class RecoveryTest {
    static Process await(MapService service,Process previous)throws Exception{
        Field field=MapService.class.getDeclaredField("child");field.setAccessible(true);
        for(int i=0;i<200;i++){
            Process current=(Process)field.get(service);
            if(current!=null&&current!=previous&&current.isAlive())return current;
            Thread.sleep(100);
        }
        throw new AssertionError(service.command(new String[]{"status"},null,null,null));
    }
    public static void main(String[] args)throws Exception{
        File world=Files.createDirectory(Paths.get("world")).toFile();
        Path config=Files.createDirectory(Paths.get("config")).resolve("maimap.properties");
        Files.write(config,"mode=hosted\nwebEnabled=false\nprocessMemoryMiB=256\n".getBytes("UTF-8"));
        MapService service=MapService.configured(world,false);
        try{
            service.launch(world);
            Process first=await(service,null);
            Thread.sleep(800);first.destroyForcibly();
            Process second=await(service,first);
            Thread.sleep(800);
            if(!second.isAlive())throw new AssertionError("Recovery failed");
            service.command(new String[]{"stop"},null,null,null);
            Thread.sleep(6500);
            if(!service.command(new String[]{"status"},null,null,null).startsWith("Stopped"))
                throw new AssertionError("Manual stop restarted");
            System.out.println("Recovery and intentional stop passed");
        }finally{service.stop();}
    }
}
