package local.maimap.engine;

import java.io.IOException;
import java.nio.file.*;
import static local.maimap.engine.IO.*;

/** Called under the writer lock, before publishing or modifying an existing archive. */
final class SaveIdentity {
    private static String identity(Path path)throws IOException{
        // level.dat is replaced every save. Use the directory itself to detect
        // recreating a world with the same seed. Do not write to Minecraft files.
        Object id=path.getFileSystem().supportedFileAttributeViews().contains("unix")
            ?Files.getAttribute(path,"unix:ino"):Files.getAttribute(path,"creationTime");
        return path.toRealPath()+"|"+id;
    }

    static String fingerprint(Path save,Long seed)throws IOException{
        if(seed==null)throw new IOException("Cannot verify save identity. Missing world seed in level.dat.");
        return hex(hash(bytes("maimap-v1|"+identity(save)+"|"+seed)));
    }

    static String confirmation(Path database,String fingerprint)throws IOException{
        return hex(hash(bytes(identity(database)+"|"+fingerprint)));
    }

    static void verify(Path site,Path save,Long seed,String approval)throws IOException{
        Path marker=site.resolveSibling(site.getFileName()+".world-id");
        Path database=site.resolveSibling(site.getFileName()+".sqlite");
        String expected=fingerprint(save,seed);
        byte[] saved=MapStore.read(site,"identity");
        if(saved!=null){
            if(!expected.equals(text(saved)))throw new IOException("Save identity mismatch. Use fresh dataDir and bridgeDir for a replacement world.");
            return;
        }
        if(!Files.notExists(marker,LinkOption.NOFOLLOW_LINKS)){
            if(!Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS)||Files.size(marker)!=64||
                    !expected.equals(text(Files.readAllBytes(marker))))
                throw new IOException("Save identity mismatch. Use fresh dataDir and bridgeDir for a replacement world.");
            return;
        }
        boolean existing=Files.exists(database,LinkOption.NOFOLLOW_LINKS)||
            Files.exists(site.resolveSibling(site.getFileName()+"-dimensions"));
        try(DirectoryStream<Path> entries=Files.newDirectoryStream(site)){
            existing|=entries.iterator().hasNext();
        }
        if(existing){
            if(!Files.isRegularFile(database,LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Missing original map database. Restore the complete archive or use a fresh dataDir.");
            String required=confirmation(database,expected);
            if(!required.equals(approval))
                throw new IOException("Unverified existing map. Only if this archive belongs to this save, set adoptExistingMap="+required+" and restart. Otherwise use fresh dataDir and bridgeDir.");
        }
        MapStore.write(site,"identity",bytes(expected));
    }
}
