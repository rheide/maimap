package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** The hosted writer alone edits placemarks. Readers only see atomic JSON files. */
final class Places {
    final Path file;
    final ArrayBlockingQueue<String> requests=new ArrayBlockingQueue<>(128);
    Places(Path site){file=site.resolve("places.json");}

    void request(String line){
        if(!requests.offer(line))AreaRender.report("Placemark queue full. Try again shortly.");
    }
    void flush(){
        String line;
        while((line=requests.poll())!=null){
            try{AreaRender.report(apply(line));}
            catch(IOException|RuntimeException bad){
                System.err.println("[MaiMap] Cannot update placemarks: "+bad);
                AreaRender.report("Placemark update failed. Check the map log.");
            }
        }
    }
    String apply(String request)throws IOException{
        String[] a=request.split(" ");
        boolean remove=a[0].equals("unmark");
        if((!remove&&!a[0].equals("mark"))||a.length!=(remove?2:5))throw new IOException("Invalid mark");
        String name=text(Base64.getDecoder().decode(a[1])).trim();
        if(name.isEmpty()||name.length()>80||name.chars().anyMatch(Character::isISOControl))throw new IOException("Invalid name");
        JsonArray marks=new JsonArray();
        boolean found=false;
        if(Files.exists(file,LinkOption.NOFOLLOW_LINKS)){
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)>4194304)throw new IOException("Invalid places file");
            for(JsonElement e:JsonParser.parseString(text(Files.readAllBytes(file))).getAsJsonArray()){
                if(name.equalsIgnoreCase(e.getAsJsonObject().get("name").getAsString()))found=true;
                else marks.add(e);
            }
        }
        if(remove&&!found)return "Placemark not found: "+name;
        if(!remove){
            if(marks.size()>=4096)return "Placemark limit reached.";
            int x=Integer.parseInt(a[2]),y=Integer.parseInt(a[3]),z=Integer.parseInt(a[4]);
            if(Math.abs((long)x)>30000000||Math.abs((long)z)>30000000||Math.abs((long)y)>32768)throw new IOException("Coordinates outside range");
            marks.add(obj("name",name,"x",x,"y",y,"z",z));
        }
        atomic(file,bytes(JSON.toJson(marks)));
        return (remove?"Removed ":found?"Moved ":"Added ")+"placemark "+name;
    }
}
