package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArraySet;
import static local.maimap.engine.IO.*;

/** One committed transition for connected tabs. The normal revision file
 * remains the catch-up path for a reader that skipped a publication. */
final class LiveFeed {
    final Set<TileStream> listeners=new CopyOnWriteArraySet<>();
    private volatile String preview="[]";
    private volatile Patch last;
    private Patch staged;
    private static final class Patch {
        final String from,to,json;
        Patch(String from,String to,String json){this.from=from;this.to=to;this.json=json;}
    }
    void stage(String from,String to,Collection<String> changed,Map<String,JsonObject> tiles,JsonObject patch){
        staged=null;
        if(changed.isEmpty()||changed.size()>128||from.isEmpty())return;
        JsonObject updates=new JsonObject();
        for(String k:changed)updates.add(k,tiles.get(k));
        JsonObject small=new JsonObject();
        small.add("tiles",updates);
        for(String k:new String[]{"catalogFiles","wide"})if(patch.has(k))small.add(k,patch.get(k));
        String body=JSON.toJson(small);
        if(body.length()<=4*1024*1024)staged=new Patch(from,to,body);
    }
    void committed(){
        last=staged;staged=null;
        signal();
    }
    void preview(String json){
        if(!json.equals(preview)){preview=json;signal();}
    }
    private void signal(){for(TileStream listener:listeners)listener.changed();}
    byte[] response(byte[] pointer,String query)throws IOException{
        String rev=pointer==null?"":str(parse(text(pointer)),"revision","");
        Patch patch=last;
        boolean incremental=patch!=null&&("since="+patch.from).equals(query)&&patch.to.equals(rev);
        return bytes("{\"revision\":"+JSON.toJson(rev)+",\"edits\":"+preview+
            (incremental?",\"patch\":"+patch.json:"")+"}");
    }
}
