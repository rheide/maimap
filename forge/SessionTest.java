package local.maimap;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;

/** Run from a fresh temporary directory. No Forge classes or game files needed. */
public class SessionTest {
    public static void main(String[] args) throws Exception {
        Path cfg=Files.createDirectory(Paths.get("config")).resolve("maimap.properties");
        int port;
        try(ServerSocket socket=new ServerSocket(0)){port=socket.getLocalPort();}
        String properties="port="+port+"\nbind=127.0.0.1\n";
        Files.write(cfg,properties.getBytes("UTF-8"));
        Set<Path> journals=new HashSet<>();
        for(String name:new String[]{"First game","Second game"}){
            File world=Files.createDirectory(Paths.get(name)).toFile();
            MapService service=MapService.configured(world,true);
            if(!journals.add(service.bridgeDir()))throw new AssertionError("Shared journal");
            service.launch(world);
            try{
                URL url=new URL("http://127.0.0.1:"+port+"/");
                for(int n=0;;n++){
                    HttpURLConnection conn=(HttpURLConnection)url.openConnection();
                    conn.setReadTimeout(3000);
                    try{
                        if(conn.getResponseCode()!=503)throw new AssertionError("Expected waiting page");
                        break;
                    }catch(ConnectException e){
                        if(n>=150)throw e;
                        Thread.sleep(100);
                    }finally{conn.disconnect();}
                }
                if(world.list().length!=0)throw new AssertionError("Save modified");
            }finally{service.stop();}
        }
        try(java.util.stream.Stream<Path> maps=Files.list(Paths.get("maimap","singleplayer"))){
            if(maps.count()!=2)throw new AssertionError("Maps must be separate");
        }
        Files.write(cfg,("mode=bridge\n"+properties).getBytes("UTF-8"));
        MapService bridge=MapService.configured(new File("world"),false);
        if(!bridge.bridgeDir().equals(Paths.get("maimap-bridge").toAbsolutePath()))
            throw new AssertionError("Dedicated bridge changed");
        bridge.launch(new File("world"));
        bridge.stop();
        System.out.println("MaiMap session checks passed");
    }
}
