package local.maimap;

import java.io.IOException;
import java.nio.file.*;
import java.util.function.BiConsumer;

/** Only the server journal appends updates.tsv. The trusted companion shares rendered/ only. */
final class CaptureInbox {
    static void signal(Path rendered,int x,int z)throws IOException{
        Path ready=Files.createDirectories(rendered.resolve("ready"));
        try{Files.createFile(ready.resolve(x+"_"+z));}
        catch(FileAlreadyExistsException coalesced){}
    }
    static void drain(Path rendered,BiConsumer<Integer,Integer> accept)throws IOException{
        Path ready=rendered.resolve("ready");
        if(!Files.isDirectory(ready,LinkOption.NOFOLLOW_LINKS))return;
        try(DirectoryStream<Path> files=Files.newDirectoryStream(ready)){
            int remaining=128;
            for(Path file:files){
                String name=file.getFileName().toString();
                if(!name.matches("-?[0-9]{1,7}_-?[0-9]{1,7}")||
                   !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))continue;
                String[] pair=name.split("_");
                if(Files.deleteIfExists(file))accept.accept(Integer.valueOf(pair[0]),Integer.valueOf(pair[1]));
                if(--remaining==0)break;
            }
        }
    }
}
