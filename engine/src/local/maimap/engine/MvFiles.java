package local.maimap.engine;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.h2.mvstore.*;
import static local.maimap.engine.MvFormat.*;

/**
 * Readers share immutable stores, including across JVMs. One writer per database
 * publishes a complete list of runs by atomic rename. A background worker merges
 * equal-rank runs without copying the bulk database. A reader pins every file in
 * its chosen generation before reading any of its contents.
 */
final class MvFiles {
    static Path live(Path site){return site.resolveSibling(site.getFileName()+".mv");}
    static Path history(Path dir){return dir.resolve("timeline.mv");}
    static Path cache(Path site){return site.resolveSibling(site.getFileName()+"-cache.mv");}
    static boolean exists(Path file){return Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS);}
    static final Map<Path,MvFiles> stores=new ConcurrentHashMap<>();
    static MvFiles at(Path file){return stores.computeIfAbsent(file.toAbsolutePath().normalize(),MvFiles::new);}
    final Path base,head;
    final Map<Path,Part> opened=new HashMap<>();
    private List<Part> current=Collections.emptyList();
    private String generation;

    final Object transactions=new Object();
    private final Object writer=new Object();
    private static final java.util.concurrent.ExecutorService COMPACTOR=
        java.util.concurrent.Executors.newSingleThreadExecutor(task->{
            Thread thread=new Thread(task,"MaiMap MV compaction");
            thread.setDaemon(true);thread.setPriority(Thread.MIN_PRIORITY);return thread;
        });
    private boolean scheduled;
    private volatile IOException failure;
    private MvFiles(Path file){base=file;head=side(".head");}
    Path side(String suffix){return base.resolveSibling(base.getFileName()+suffix);}
    final class Part {
        final Path file;
        final MVStore db;
        int pins;
        final Map<String,MVMap<String,byte[]>> maps=new HashMap<>();
        Part(Path f)throws IOException{
            file=f;
            db=open(f,false,f.equals(base)?(base.endsWith("overworld.mv")?32:4):2);
            try{for(String name:db.getMapNames())maps.put(name,table(db,name));}
            catch(RuntimeException e){db.close();throw e;}
        }
        byte[] get(String name,String key){
            MVMap<String,byte[]> m=maps.get(name);
            return m==null?null:m.get(key);
        }
        void release(){if(--pins==0){opened.remove(file);db.close();}}
    }
    private String manifest()throws IOException{
        if(Files.notExists(head,LinkOption.NOFOLLOW_LINKS))return "";
        if(!exists(head)||Files.size(head)>4096)throw new IOException("Invalid MV manifest");
        String value=text(Files.readAllBytes(head));
        if(value.length()<65||(value.length()-32)%33!=0||!value.matches("[0-9a-f]+"))throw new IOException("Invalid MV manifest");
        return value;
    }
    private List<Path> files(String value){
        List<Path> result=new ArrayList<>();
        for(int pos=32;pos<value.length();pos+=33){
            result.add(side(".run."+value.substring(pos+1,pos+33)));
        }
        result.add(base);
        return result;
    }
    synchronized View read()throws IOException{
        for(int attempt=0;;attempt++){
            String id=manifest();
            if(!id.equals(generation)){
                List<Part> next=new ArrayList<>();
                try{
                    for(Path p:files(id)){
                        Part part=opened.get(p);
                        if(part==null){part=new Part(p);opened.put(p,part);}
                        part.pins++;next.add(part);
                    }
                }catch(IOException|RuntimeException race){
                    for(Part p:next)p.release();
                    if(attempt<5&&!manifest().equals(id))continue;
                    throw new IOException("Cannot pin MV generation",race);
                }
                for(Part p:current)p.release();
                current=next;generation=id;
            }
            return new View(current,id);
        }
    }
    synchronized void close(){
        for(Part p:current)p.release();
        current=Collections.emptyList();generation=null;
    }
    interface Visitor {void row(String key,byte[] value)throws IOException;}
    final class View implements AutoCloseable {
        private final List<Part> parts;
        final String version;
        private boolean closed;
        View(List<Part> parts,String version){
            this.parts=parts;this.version=version;
            for(Part p:parts)p.pins++;
        }
        public void close(){synchronized(MvFiles.this){
            if(!closed){closed=true;for(Part p:parts)p.release();}
        }}
        byte[] get(String name,String key){
            for(Part p:parts){
                byte[] value=p.get(name,key);
                if(value!=null)return value.length==0&&!p.file.equals(base)?null:value;
            }
            return null;
        }
        // Runs are newest first. The first shared immutable run starts an
        // unchanged logical suffix, even if its older neighbors were compacted.
        Set<Integer> changedScenes(String previous,int limit){
            Set<Integer> ids=new HashSet<>();
            if(token(previous).equals(token(version)))return ids;
            Set<String> known=new HashSet<>();
            for(int i=33;i<previous.length();i+=33)known.add(previous.substring(i,i+32));
            for(int i=0;i<count(version);i++){
                int pos=33+33*i;
                if(known.contains(version.substring(pos,pos+32)))break;
                for(String name:new String[]{"scenes","lods"}){
                    MVMap<String,byte[]> m=parts.get(i).maps.get(name);
                    if(m==null)continue;
                    if(m.sizeAsLong()>limit*8L)return null;
                    for(String key:m.keySet()){
                        ids.add((int)Long.parseUnsignedLong(key.substring(0,16),16));
                        if(ids.size()>limit)return null;
                    }
                }
            }
            return ids;
        }
        Rows rows(String name){return new Rows(parts,name,"",false);}
        void scan(String name,String prefix,Visitor visitor)throws IOException{
            merge(parts,name,prefix,false,visitor);
        }
    }
    static final class Position implements Comparable<Position>{
        final int rank;
        final Cursor<String,byte[]> cursor;
        String key;
        Position(MVMap<String,byte[]> map,String prefix,int rank){this.rank=rank;cursor=map.cursor(prefix);}
        public int compareTo(Position other){
            int c=key.compareTo(other.key);
            return c==0?Integer.compare(rank,other.rank):c;
        }
        void next(Queue<Position> q,String prefix){
            if(cursor.hasNext()&&(key=cursor.next()).startsWith(prefix))q.add(this);
        }
    }
    private void merge(List<Part> parts,String name,String prefix,boolean tombstones,Visitor visitor)throws IOException{
        Rows rows=new Rows(parts,name,prefix,tombstones);
        while(rows.next())visitor.row(rows.key,rows.value);
    }
    // Independent iterators allow a linear merge join of scenes and their LODs.
    final class Rows {
        private final List<Part> parts;
        private final String prefix;
        private final boolean tombstones;
        private final Queue<Position> q=new PriorityQueue<>();
        String key;
        byte[] value;
        Rows(List<Part> parts,String name,String prefix,boolean tombstones){
            this.parts=parts;this.prefix=prefix;this.tombstones=tombstones;
            for(int i=0;i<parts.size();i++){
                MVMap<String,byte[]> map=parts.get(i).maps.get(name);
                if(map!=null)new Position(map,prefix,i).next(q,prefix);
            }
        }
        boolean next(){
            while(!q.isEmpty()){
                Position pos=q.remove();
                boolean fresh=!pos.key.equals(key);
                key=pos.key;value=pos.cursor.getValue();
                pos.next(q,prefix);
                if(fresh&&(tombstones||value.length!=0||parts.get(pos.rank).file.equals(base)))return true;
            }
            return false;
        }
    }
    static String uuid(){return UUID.randomUUID().toString().replace("-","");}
    private static void syncDir(Path dir)throws IOException{
        if(File.separatorChar=='/')try(FileChannel c=FileChannel.open(dir,StandardOpenOption.READ)){c.force(true);}
    }
    /** Empty values in delta runs are reserved for deletions. */
    static final class Batch{
        final Map<String,TreeMap<String,byte[]>> edits=new TreeMap<>();
        void put(String table,String key,byte[] value){
            if(value!=null&&value.length==0)throw new IllegalArgumentException("Empty delta value");
            edits.computeIfAbsent(table,k->new TreeMap<>()).put(key,value==null?new byte[0]:value);
        }
    }
    // The first 32 characters identify a logical commit. Compaction changes
    // physical references only, so an in-flight writer remains valid.
    private static String token(String id){return id.isEmpty()?"":id.substring(0,32);}
    private static int count(String id){return id.isEmpty()?0:(id.length()-32)/33;}
    private static String runs(String id){return id.isEmpty()?"":id.substring(32);}
    private static int group(String id){
        for(int i=count(id)-4;i>=0;i--){
            int pos=32+33*i;
            char rank=id.charAt(pos);
            if(rank!='f'&&rank==id.charAt(pos+33)&&rank==id.charAt(pos+66)&&rank==id.charAt(pos+99))return i;
        }
        return -1;
    }
    // If the writer has queued enough recent runs, combine several base-four
    // carries in one pass. Never skip an intermediate rank with older inputs.
    private static int rank(String id,int i){return Character.digit(id.charAt(32+33*i),16);}
    private static final class Plan {
        final int first,end;
        final char output;
        Plan(String id,int start){
            int left=start,right=start+4,level=rank(id,start)+1;
            while(level<15){
                int older=0;
                while(older<3&&right+older<count(id)&&rank(id,right+older)==level)older++;
                int needed=3-older;
                int extra=0;
                // Each additional sibling needs four runs from the next lower rank.
                while(extra<4*needed&&left>extra&&rank(id,left-extra-1)==level-1)extra++;
                if(extra<4*needed||right+older-left+extra>16)break;
                left-=extra;right+=older;level++;
            }
            first=left;end=right;output=Character.forDigit(level,16);
        }
    }
    private void publish(Path file,String next)throws IOException{
        try(FileChannel f=FileChannel.open(file,StandardOpenOption.WRITE)){f.force(true);}
        syncDir(base.getParent());
        Path tmp=side(".next");
        Files.write(tmp,bytes(next),LinkOption.NOFOLLOW_LINKS,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING,StandardOpenOption.WRITE);
        try(FileChannel f=FileChannel.open(tmp,StandardOpenOption.WRITE)){f.force(true);}
        Files.move(tmp,head,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        syncDir(base.getParent());
    }
    private interface Write {void apply()throws IOException;}
    private void exclusive(Write task)throws IOException{
        synchronized(writer){
            try(FileChannel ch=FileChannel.open(side(".lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
                FileLock lock=ch.lock()){task.apply();}
        }
    }
    void initialize()throws IOException{
        if(exists(base))return;
        Files.createDirectories(base.getParent());
        exclusive(()->{
            if(exists(base))return;
            if(Files.exists(head)||Files.isSymbolicLink(base))throw new IOException("Missing or invalid MV base "+base);
            Path tmp=side(".init."+UUID.randomUUID());
            try{
                MvFormat.open(tmp,true,2).close();
                Files.move(tmp,base,StandardCopyOption.ATOMIC_MOVE);
                syncDir(base.getParent());
            }finally{Files.deleteIfExists(tmp);}
        });
    }
    void commit(String expected,Batch batch)throws IOException{
        if(batch.edits.isEmpty())return;
        // Wait only for enough space to publish. Draining the whole backlog
        // here used to put all outstanding compaction work on a single commit.
        if(count(expected)>=48){
            synchronized(writer){
                while(scheduled&&count(manifest())>=48){
                    try{writer.wait(100);}
                    catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
                }
            }
            if(count(manifest())>=48)drain();
        }
        exclusive(()->{
            String previous=manifest();
            if(!token(previous).equals(token(expected)))throw new IOException("Stale MV writer");
            if(count(previous)>=64)throw new IOException("MV maintenance backlog",failure);
            String id=uuid();
            Path file=side(".run."+id);
            try(MVStore db=open(file,true,8)){
                long pending=0;
                for(Map.Entry<String,TreeMap<String,byte[]>> table:batch.edits.entrySet()){
                    MVMap<String,byte[]> map=table(db,table.getKey());
                    for(Map.Entry<String,byte[]> e:table.getValue().entrySet()){
                        map.append(e.getKey(),e.getValue());
                        if((pending+=e.getValue().length+e.getKey().length()*2+96)>8*1024*1024){db.commit();pending=0;}
                    }
                }
                db.commit();db.sync();
            }
            String next=uuid()+"0"+id+runs(previous);
            publish(file,next);
            if(!scheduled&&group(next)>=0){
                scheduled=true;
                COMPACTOR.submit(()->{
                    try{drain();}
                    catch(IOException|RuntimeException e){
                        failure=new IOException("MV compaction failed",e);
                        System.err.println("[MaiMap] "+failure+": "+e);
                    }finally{synchronized(writer){scheduled=false;writer.notifyAll();}}
                });
            }
        });
    }
    // Operations in this section can be interrupted at any point. Only the last
    // rename makes the new storage visible. The writer lock never spans a merge.
    private final Object maintenance=new Object();
    void drain()throws IOException{
        synchronized(maintenance){
            try(FileChannel ch=FileChannel.open(side(".maintenance"),StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
                FileLock lock=ch.lock()){
                Path tmp=side(".compacting");
                Files.deleteIfExists(tmp);
                for(;;){
                    try(View v=read()){
                        int first=group(v.version);
                        if(first<0)break;
                        Plan plan=new Plan(v.version,first);
                        String old=v.version.substring(32+33*plan.first,32+33*plan.end);
                        List<Part> inputs=v.parts.subList(plan.first,plan.end);
                        try(MVStore db=open(tmp,true,8)){
                            Set<String> names=new TreeSet<>();
                            for(Part p:inputs)names.addAll(p.maps.keySet());
                            long[] pending={0};
                            for(String name:names){
                                MVMap<String,byte[]> map=table(db,name);
                                merge(inputs,name,"",true,(key,value)->{
                                    map.append(key,value);
                                    if((pending[0]+=value.length+key.length()*2+96)>8*1024*1024){db.commit();pending[0]=0;}
                                });
                            }
                            db.commit();db.sync();
                        }
                        exclusive(()->{
                            String now=manifest();
                            int at=now.indexOf(old,32);
                            if(at<0||(at-32)%33!=0)throw new IOException("Lost MV inputs");
                            String id=uuid();
                            Path file=side(".run."+id);
                            Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE);
                            publish(file,now.substring(0,at)+plan.output+id+now.substring(at+old.length()));
                            writer.notifyAll();
                        });
                    }
                    exclusive(()->{try(View v=read()){cleanup(v.version);}});
                }
                exclusive(()->{try(View v=read()){cleanup(v.version);}});
                failure=null;
            }
        }
    }
    private synchronized void cleanup(String id)throws IOException{
        Set<Path> keep=new HashSet<>(files(id));
        String prefix=base.getFileName()+".run.";
        try(DirectoryStream<Path> dir=Files.newDirectoryStream(base.getParent())){
            for(Path file:dir){
                String n=file.getFileName().toString();
                if(n.startsWith(prefix)&&n.substring(prefix.length()).matches("[0-9a-f]{32}")&&!keep.contains(file)&&!opened.containsKey(file)){
                    try{Files.deleteIfExists(file);}catch(AccessDeniedException pinned){/* Retry after Windows readers close. */}
                }
            }
        }
    }
}
