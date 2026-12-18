package local.maimap.engine;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

public final class JournalRotationTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory(Paths.get("."),"journal");
        Path log=dir.resolve("updates.tsv"),lock=dir.resolve("updates.lock");
        long offset=JournalRotation.LIMIT;
        String unread="0\t0\t13\t-20\n12345\t0\t-7";
        try(RandomAccessFile f=new RandomAccessFile(log.toFile(),"rw")){
            f.seek(offset-1);f.writeBytes("\n"+unread);
        }
        String old=JournalRotation.identity(log);
        JournalRotation rotation=new JournalRotation();
        check(JournalRotation.resume(null,old,offset,Files.size(log))==offset);
        check(!rotation.retire(log,old,offset)); // old bridge
        try(FileChannel writer=FileChannel.open(lock,StandardOpenOption.CREATE,StandardOpenOption.WRITE);
            FileLock held=writer.lock()){
            check(!rotation.retire(log,old,offset));
        }
        check(!rotation.retire(log,old,offset-1));
        check(!rotation.retire(log,old,offset+1)); // not a complete line
        check(!rotation.retire(log,"unrelated",offset));
        Files.write(dir.resolve("updates.rotate.tmp"),bytes("interrupted previous attempt"));
        check(rotation.retire(log,old,offset));
        String next=JournalRotation.identity(log);
        check(!next.equals(old));
        Files.write(log,bytes("\t14\n"),StandardOpenOption.APPEND);
        check(text(Files.readAllBytes(log)).equals(next+"\n"+unread+"\t14\n"));
        // Restart with a stale journal offset, even after the file has regrown.
        check(JournalRotation.resume(old,next,offset,offset+5)==0);
        check(JournalRotation.resume(null,next,offset,offset+5)==0);
        check(JournalRotation.resume(next,next,offset,offset+5)==offset);
        try(RandomAccessFile f=new RandomAccessFile(log.toFile(),"rw")){
            f.seek(offset-1);f.writeBytes("\n");
            f.setLength(offset+JournalRotation.MAX_TAIL+1);
            check(!rotation.retire(log,next,offset));
            f.setLength(offset);
        }
        check(rotation.retire(log,next,offset));
        check(!JournalRotation.identity(log).equals(next));
        check(Files.readAllLines(log).size()==1);
        System.out.println("Journal rotation, legacy migration, locking, unread tails and crash recovery passed");
    }
}
