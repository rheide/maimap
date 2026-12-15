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
        boolean remove=a[0].equals("unmark"),categorize=a[0].equals("category");
        if(remove?a.length!=2:categorize?a.length!=3:!a[0].equals("mark")||(a.length!=5&&a.length!=6))throw new IOException("Invalid mark");
        String name=text(Base64.getDecoder().decode(a[1])).trim();
        if(name.isEmpty()||name.length()>80||name.chars().anyMatch(Character::isISOControl))throw new IOException("Invalid name");
        String category=null;
        if(categorize||a.length==6){
            category=text(Base64.getDecoder().decode(a[a.length-1])).trim();
            if(category.isEmpty()||category.length()>64||category.indexOf('|')>=0||category.chars().anyMatch(Character::isISOControl))
                throw new IOException("Invalid category");
        }
        JsonArray marks=new JsonArray();
        JsonObject pin=new JsonObject();
        boolean found=false;
        if(Files.exists(file,LinkOption.NOFOLLOW_LINKS)){
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)>4194304)throw new IOException("Invalid places file");
            for(JsonElement e:JsonParser.parseString(text(Files.readAllBytes(file))).getAsJsonArray()){
                if(name.equalsIgnoreCase(e.getAsJsonObject().get("name").getAsString())){found=true;pin=e.getAsJsonObject();}
                else marks.add(e);
            }
        }
        if((remove||categorize)&&!found)return "Placemark not found: "+name;
        if(!remove&&!categorize){
            if(marks.size()>=4096)return "Placemark limit reached.";
            int x=Integer.parseInt(a[2]),y=Integer.parseInt(a[3]),z=Integer.parseInt(a[4]);
            if(Math.abs((long)x)>30000000||Math.abs((long)z)>30000000||Math.abs((long)y)>32768)throw new IOException("Coordinates outside range");
            pin.addProperty("name",name);pin.addProperty("x",x);pin.addProperty("y",y);pin.addProperty("z",z);
        }
        if(!remove){
            if("-".equals(category))pin.remove("category");
            else if(category!=null)pin.addProperty("category",category);
            marks.add(pin);
        }
        byte[] output=bytes(JSON.toJson(marks));
        if(output.length>4194304)throw new IOException("Places file too large");
        atomic(file,output);
        if(categorize)return "Updated category for placemark "+name;
        return (remove?"Removed ":found?"Moved ":"Added ")+"placemark "+name;
    }
}
