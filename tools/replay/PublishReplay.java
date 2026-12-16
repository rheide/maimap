package local.maimap.engine;

import java.util.*;
import java.nio.file.*;
import java.io.*;
import java.util.zip.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Merge selected successful captures from a trusted, isolated Forge fixture only. */
public final class PublishReplay {
    static Map<Integer,JsonArray> read(Path file)throws IOException{
        Map<Integer,JsonArray> rows=new TreeMap<>();
        if(Files.exists(file))try(InputStream in=new GZIPInputStream(Files.newInputStream(file))){
            for(JsonElement e:JSON.fromJson(new InputStreamReader(in,"UTF-8"),JsonArray.class)){
                JsonArray row=e.getAsJsonArray();rows.put(row.get(0).getAsInt(),row);
            }
        }
        return rows;
    }
    static void write(Path file,byte[] data)throws IOException{
        Path tmp=Files.createTempFile(file.getParent(),"repair",".tmp");
        try{
            Files.write(tmp,data);
            Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(tmp);}
    }
    static void signal(Path marker)throws IOException{
        try{Files.createFile(marker);}catch(FileAlreadyExistsException ignored){}
    }
    static boolean matches(WorldSource.Legacy world,WorldSource.Chunk c,int p,JsonArray row){
        if(c==null||row==null||p<0||p>65535)return false;
        WorldSource.Section s=c.sections.get(p>>12);
        WorldSource.State state=s==null?null:s.blocks[p&4095];
        return state!=null&&row.get(1).getAsString().equals(world.registryNames.get(state))&&
               row.get(2).getAsString().equals(state.props.get("meta"));
    }
    static void sprites(Path stage,Path dest,JsonArray faces)throws IOException{
        for(JsonElement e:faces){
            String png=e.getAsJsonArray().get(1).getAsString();
            if(!png.matches("[a-zA-Z0-9_-]+[.]png"))throw new IOException("Unsafe sprite path");
            if(!Files.exists(dest.resolve(png)))write(dest.resolve(png),Files.readAllBytes(stage.resolve(png)));
        }
    }
    static void defaults(Path stage,Path dest,String[] fields,WorldSource.Legacy world)throws IOException{
        Path file=dest.resolve("defaults.json.gz");
        Set<String> expected=new HashSet<>(Arrays.asList(fields).subList(2,fields.length));
        Map<String,JsonArray> rows=new TreeMap<>();
        for(JsonArray r:read(file).values())rows.put(r.get(1).getAsString()+"#"+r.get(2).getAsInt(),r);
        for(JsonArray r:read(stage.resolve("defaults.json.gz")).values()){
            String name=r.get(1).getAsString(),key=name+"#"+r.get(2).getAsInt();
            JsonArray faces=r.get(3).getAsJsonArray();
            if(!expected.remove(key)||!world.ids.containsValue(name)||faces.size()==0||faces.size()>4096)
                throw new IOException("Invalid default capture "+key);
            sprites(stage,dest,faces);
            rows.put(key,r);
        }
        if(!expected.isEmpty())throw new IOException("Missing default states "+expected);
        int index=0;
        for(JsonArray r:rows.values())r.set(0,new JsonPrimitive(index++));
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(Writer out=new OutputStreamWriter(new GZIPOutputStream(bytes),"UTF-8")){JSON.toJson(rows.values(),out);}
        write(file,bytes.toByteArray());
        System.out.println("Published "+rows.size()+" isolated default states for the next archive load");
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=4&&args.length!=5)throw new IllegalArgumentException("Expected WORLD QUEUE STAGING RENDERED [RESULTS]");
        WorldSource.Legacy world=(WorldSource.Legacy)WorldSource.open(Paths.get(args[0]),Paths.get(System.getProperty("maimap.replayRoot",args[0])));
        Path stage=Paths.get(args[2]).toRealPath(),dest=Paths.get(args[3]).toRealPath();
        if(Files.isSameFile(stage,dest))throw new IOException("Use separate staging");
        Path ready=Files.createDirectories(dest.resolve("ready"));
        int accepted=0,skipped=0,changed=0,supports=0;
        SupportProof proof=new SupportProof(world,stage);
        if(args.length==5)proof.observations(Paths.get(args[4]));
        boolean rerender=Boolean.getBoolean("maimap.areaRender");
        try(BufferedReader queue=Files.newBufferedReader(Paths.get(args[1]))){
            for(String line;(line=queue.readLine())!=null;){
                String[] fields=line.split(" ");
                if(line.startsWith("defaults isolated ")){defaults(stage,dest,fields,world);continue;}
                int x=Integer.parseInt(fields[0]),z=Integer.parseInt(fields[1]);
                String key=x+"_"+z;
                Path file=dest.resolve(key+".json.gz"),pending=dest.resolve(key+".repair-pending");
                if(Files.exists(pending)){signal(ready.resolve(key));Files.delete(pending);}
                Map<Integer,JsonArray> fresh=read(stage.resolve(file.getFileName()));
                if(fresh.isEmpty()){skipped+=fields.length-2;continue;}
                WorldSource.Chunk c=world.read(x,z);
                if(c==null){skipped+=fields.length-2;continue;}
                proof.current=fresh;
                Map<Integer,JsonArray> rows=read(file);
                boolean dirty=false;
                for(int i=2;i<fields.length;i++){
                    int p=Integer.parseInt(fields[i]);
                    JsonArray row=fresh.get(p);
                    if(!matches(world,c,p,row)){skipped++;continue;}
                    JsonArray faces=row.get(3).getAsJsonArray();
                    boolean blank=faces.size()==0;
                    if(faces.size()>4096||blank&&!proof.invisible(x,z,p,row)&&!proof.linked(x,z,p,row.get(1).getAsString())){skipped++;continue;}
                    if(row.equals(rows.get(p)))continue;
                    sprites(stage,dest,faces);
                    if(blank)supports++;
                    rows.put(p,row);dirty=true;accepted++;
                }
                if(!dirty)continue;
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                try(Writer out=new OutputStreamWriter(new GZIPOutputStream(bytes),"UTF-8")){JSON.toJson(rows.values(),out);}
                if(!rerender)signal(pending);
                write(file,bytes.toByteArray());
                if(!rerender){signal(ready.resolve(key));Files.delete(pending);}
                if(++changed%128==0){
                    System.out.println("Submitted "+changed+" chunks");
                    while(!rerender){
                        try(DirectoryStream<Path> dir=Files.newDirectoryStream(ready)){if(!dir.iterator().hasNext())break;}
                        Thread.sleep(1000);
                    }
                }
            }
        }
        System.out.println("Changed "+accepted+" placements in "+changed+" chunks, verified supports "+supports+", skipped "+skipped);
    }
}
