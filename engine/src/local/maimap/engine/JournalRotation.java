package local.maimap.engine;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Only the single map writer retires acknowledged bytes. The bridge locks
 * a stable sibling before opening the append path, never the replaced file. */
final class JournalRotation {
    static final long LIMIT=4L*1024*1024;
    static final int MAX_TAIL=256*1024;
    static final String HEADER="#maimap-journal-v1 ";
    private long retryAt;

    static String identity(Path path)throws IOException{
        try(RandomAccessFile f=new RandomAccessFile(path.toFile(),"r")){
            if(f.read()=='#'){
                f.seek(0);
                String line=f.readLine();
                if(line.startsWith(HEADER))return line;
            }
        }
        // Preserve offsets from headerless journals on first upgrade.
        Object key=Files.readAttributes(path,BasicFileAttributes.class).fileKey();
        return Objects.toString(key,path.toString());
    }

    static long resume(String saved,String current,long position,long size){
        if(position<0||position>size)return 0;
        // Legacy map_state recorded only the offset.
        if(saved==null&&!current.startsWith(HEADER))return position;
        return current.equals(saved)?position:0;
    }

    boolean retire(Path path,String source,long committed){
        if(committed<LIMIT||System.currentTimeMillis()<retryAt)return false;
        Path lock=path.resolveSibling("updates.lock");
        // Never rotate beneath an older bridge that does not coordinate writes.
        if(!Files.isRegularFile(lock,LinkOption.NOFOLLOW_LINKS))return false;
        try(FileChannel channel=FileChannel.open(lock,StandardOpenOption.WRITE);
            FileLock held=channel.tryLock()){
            if(held==null||!source.equals(identity(path)))return false;
            long tail=Files.size(path)-committed;
            if(tail<0||tail>MAX_TAIL)return false;
            byte[] unread=new byte[(int)tail];
            try(RandomAccessFile in=new RandomAccessFile(path.toFile(),"r")){
                in.seek(committed-1);
                if(in.read()!='\n')return false;
                in.readFully(unread);
            }
            // A new generation is distinguishable even if a crash leaves the
            // previous journal offset and the new file grows past that offset.
            Path tmp=path.resolveSibling("updates.rotate.tmp");
            Files.deleteIfExists(tmp);
            try{
                try(RandomAccessFile out=new RandomAccessFile(Files.createFile(tmp).toFile(),"rw")){
                    out.writeBytes(HEADER+UUID.randomUUID()+"\n");
                    out.write(unread);
                    out.getChannel().force(true);
                }
                Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            }finally{Files.deleteIfExists(tmp);}
            System.out.println("[MaiMap] Rotated journal after "+committed+" committed bytes, retained "+tail+" bytes");
            return true;
        }catch(OverlappingFileLockException busy){
            return false;
        }catch(IOException|UnsupportedOperationException failure){
            retryAt=System.currentTimeMillis()+60000;
            System.err.println("[MaiMap] Journal rotation deferred: "+failure);
            return false;
        }
    }
}
