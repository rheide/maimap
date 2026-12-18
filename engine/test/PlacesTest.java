package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;
import static local.maimap.engine.Anvil.Tag;

public final class PlacesTest {
    static String encode(String name){return Base64.getEncoder().encodeToString(bytes(name));}
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory(Paths.get("."),"places");
        Places marks=new Places(dir);
        String name=encode("North <Station>");
        check(marks.apply("mark "+name+" 1 70 -3").startsWith("Added"));
        check(new Places(dir).apply("mark "+encode("north <Station>")+" 1 82 -4").startsWith("Moved"));
        try{marks.apply("mark "+name+" 1 2 30000001");throw new AssertionError();}
        catch(IOException expected){}
        check(text(MapStore.read(dir,"places.json")).contains("\"y\":82"));
        String group=encode("Rail Stations");
        check(marks.apply("category "+name+" "+group).startsWith("Updated"));
        check(text(MapStore.read(dir,"places.json")).contains("\"y\":82"));
        marks.apply("mark "+name+" 3 90 -9");
        check(text(MapStore.read(dir,"places.json")).contains("\"category\":\"Rail Stations\""));
        check(marks.apply("category "+encode("missing")+" "+group).startsWith("Placemark not found"));
        try{marks.apply("category "+name+" "+encode("invalid\nname"));throw new AssertionError();}
        catch(IOException expected){}
        marks.apply("category "+name+" "+encode("-"));
        check(!text(MapStore.read(dir,"places.json")).contains("category"));
        marks.apply("mark "+name+" 3 90 -9 "+group);
        check(text(MapStore.read(dir,"places.json")).contains("Rail Stations"));
        marks.apply("unmark "+name);
        check(text(MapStore.read(dir,"places.json")).equals("[]"));

        Tag start=new Tag(),a=new Tag(),b=new Tag();
        start.put("ChunkX",-1);start.put("ChunkZ",2);
        a.put("BB",new int[]{-11,30,32,-1,40,43});
        b.put("BB",new int[]{-6,40,44,2,50,52});
        start.put("Children",Arrays.asList(a,b));
        Structures.Point p=Structures.point("Village",start);
        check(p.x==-5&&p.y==40&&p.z==42);
        p.predicted=true;
        ByteArrayOutputStream buf=new ByteArrayOutputStream();
        DataOutputStream out=new DataOutputStream(buf);
        byte[] body=bytes(JSON.toJson(Collections.singletonList(p)));
        out.writeByte(2);out.writeInt(body.length);out.write(body);
        Structures index=new Structures(dir);
        Predictions.readStructures(new DataInputStream(new ByteArrayInputStream(buf.toByteArray())),index);
        check(index.points.get(p.key()).predicted);
        start.put("BB",new int[]{-4,60,32,2,70,48});
        index.add(Structures.point("Village",start));index.add(p);
        index.publish();
        Structures restored=new Structures(dir);restored.restore();
        check(restored.points.size()==1&&!restored.points.get(p.key()).predicted&&restored.points.get(p.key()).y==65);
        String[] pieces={"TeDP","TeJP","TeSH","Iglu"},labels={"desert_pyramid","jungle_temple","witch_hut","igloo"};
        for(int i=0;i<pieces.length;i++){
            a.put("id",pieces[i]);Structures.Point site=Structures.point("Temple",start);
            check(labels[i].equals(site.subtype)&&!site.verified);
        }
        a.put("id","SHPR");Structures.Point hold=Structures.point("Stronghold",start);
        check(hold.sampleX==-6&&hold.sampleY==35&&hold.sampleZ==37);
        Set<Long> frames=new HashSet<>();
        for(int i=-1;i<=1;i++)for(int sign:new int[]{-2,2}){
            frames.add(ArchiveUpdates.key(-16+i,32+sign));
            frames.add(ArchiveUpdates.key(-16+sign,32+i));
        }
        check(StructureEvidence.ring(frames,-16,32));
        frames.remove(ArchiveUpdates.key(-14,32));frames.add(ArchiveUpdates.key(-16,32));
        check(!StructureEvidence.ring(frames,-16,32));
        start.put("id","INVALID");check(Structures.point("Village",start)==null);
        System.out.println("Placemark and structure tests passed");
    }
}
