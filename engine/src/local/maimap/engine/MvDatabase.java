package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Thread-confined transaction over immutable snapshots. Keep a consistent
 * view until publication. Independent map_info/cache writes may interleave. */
final class MvDatabase implements AutoCloseable {
    final MvFiles store;
    private MvFiles.View base;
    private final MvFiles.Batch batch=new MvFiles.Batch();
    MvDatabase(Path file)throws IOException{
        store=MvFiles.at(file);
        store.initialize();
    }
    MvFiles.View view()throws IOException{
        if(base==null)base=store.read();
        return base;
    }
    byte[] get(String table,String key)throws IOException{
        Map<String,byte[]> edits=batch.edits.get(table);
        byte[] v=edits==null?null:edits.get(key);
        return v==null?view().get(table,key):v.length==0?null:v;
    }
    void put(String table,String key,byte[] value)throws IOException{
        view();
        batch.put(table,key,value);
    }
    void scan(String table,String prefix,MvFiles.Visitor visitor)throws IOException{
        TreeMap<String,byte[]> edits=batch.edits.get(table);
        if(edits==null){view().scan(table,prefix,visitor);return;}
        Map<String,byte[]> pending=new TreeMap<>();
        for(Map.Entry<String,byte[]> e:edits.tailMap(prefix).entrySet()){
            if(!e.getKey().startsWith(prefix))break;
            pending.put(e.getKey(),e.getValue());
        }
        view().scan(table,prefix,(k,v)->{if(!pending.containsKey(k))visitor.row(k,v);});
        for(Map.Entry<String,byte[]> e:pending.entrySet())if(e.getValue().length!=0)visitor.row(e.getKey(),e.getValue());
    }
    void commit()throws IOException{
        if(!batch.edits.isEmpty()){
            synchronized(store.transactions){
                publish();
            }
        }
        rollback();
    }
    private void publish()throws IOException{
        try(MvFiles.View now=store.read()){
            if(!now.version.equals(view().version)){
                for(String t:batch.edits.keySet())for(String k:batch.edits.get(t).keySet())
                    if(!Arrays.equals(base.get(t,k),now.get(t,k)))throw new IOException("Conflicting MV write to "+t);
            }
            store.commit(now.version,batch);
        }
    }
    void rollback(){
        batch.edits.clear();
        if(base!=null){base.close();base=null;}
    }
    public void close(){rollback();}
}
