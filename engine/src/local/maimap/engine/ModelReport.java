package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Only count materials referenced by the current publication, never retired catalog entries. */
final class ModelReport {
    static void write(Engine app){
        Storage store=app.store;
        Set<Integer> used=new TreeSet<>();
        for(JsonObject t:store.tiles.values())for(JsonElement id:t.getAsJsonArray("palette"))used.add(id.getAsInt());
        SortedMap<String,Set<String>> report=new TreeMap<>();
        for(int id:used){
            JsonObject m=store.models.rows.get(id);
            String name=str(m,"name","unknown");
            String state=str(m,"stateKey",name+"{meta="+str(m,"meta","0")+"}");
            report.computeIfAbsent(state,k->new TreeSet<>()).add(str(m,"source","model"));
        }
        StringBuilder text=new StringBuilder("state\tactive model sources\n");
        report.forEach((name,sources)->text.append(name).append('\t').append(String.join(",",sources)).append('\n'));
        Path site=store.site;
        try{atomic(site.resolveSibling(site.getFileName()+"-models.tsv"),bytes(text.toString()));}
        catch(IOException e){System.err.println("[MaiMap] Model report unavailable: "+e);}
    }
}
