package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Lazy, registry-name-based lookup. No numeric IDs or client classes cross this boundary. */
final class ForgeModels {
    final ZipFile base;
    final Map<String,ZipFile> packs=new TreeMap<>();
    final Models models;
    final String version;
    final Map<String,Models.Material> cache=new HashMap<>();
    static ForgeModels open(Models models,Path path)throws IOException{
        if(!Files.isRegularFile(path)&&!Files.isDirectory(path.resolveSibling("maimap-models")))return null;
        ForgeModels result=new ForgeModels(models,path);
        return result.base==null&&result.packs.isEmpty()?null:result;
    }
    private ForgeModels(Models models,Path path)throws IOException{
        this.models=models;
        base=Files.isRegularFile(path)?openZip(path,null):null;
        Path folder=path.resolveSibling("maimap-models");
        if(Files.isDirectory(folder))try(DirectoryStream<Path> stream=Files.newDirectoryStream(folder,"*.zip")){
            for(Path file:stream){
                String name=file.getFileName().toString();
                String namespace=name.substring(0,name.length()-4);
                if(!namespace.matches(ModelPacks.NS)||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))continue;
                try{packs.put(namespace,openZip(file,namespace));}
                catch(IOException|RuntimeException e){System.err.println("[MaiMap] Skipping pack "+file+": "+e);}
            }
        }
        String digest=base==null?"":digest(base);
        // Keep the original identifier when no overrides are installed.
        for(Map.Entry<String,ZipFile> p:packs.entrySet())
            digest=hex(hash(bytes(digest+"\n"+p.getKey()+":"+digest(p.getValue()))));
        version=digest;
    }
    private String digest(ZipFile zip){
        return hex(hash(bytes(zip.stream().map(e->e.getName()+":"+e.getCrc()).sorted().collect(java.util.stream.Collectors.joining("\n")))));
    }
    private ZipFile openZip(Path path,String namespace)throws IOException{
        ZipFile zip=new ZipFile(path.toFile());
        try{
            if(!ModelPacks.FORMAT.equals(text(ModelPacks.read(zip,"format",64))))throw new IOException("Unsupported model export");
            if(namespace!=null){
                JsonObject info=parse(text(ModelPacks.read(zip,"pack.json",4096)));
                if(!namespace.equals(str(info,"namespace",""))||!"registry".equals(str(info,"kind",""))||
                    !"1.12.2".equals(str(info,"minecraft","")))throw new IOException("Wrong pack type, namespace or Minecraft version");
            }
        }catch(IOException|RuntimeException e){zip.close();throw e;}
        models.archives.add(zip);return zip;
    }
    // Full faces with default UVs can use MaiMap's greedy terrain path.
    static boolean full(int f,JsonArray points,JsonArray uv){
        int corners=0;
        for(int j=0;j<4;j++){
            double[] xyz=Models.values(points.get(j)),st=Models.values(uv.get(j));
            if(xyz[f/2]!=(1-f%2))return false;
            double u=xyz[f<2?2:0],v=xyz[f==2||f==3?2:1];
            if((u!=0&&u!=1)||(v!=0&&v!=1))return false;
            corners|=1<<(int)(u+2*v);
            if(Math.abs(st[0]-(f==0||f==5?1-u:u))>.002||Math.abs(st[1]-(f==2?v:1-v))>.002)return false;
        }
        return corners==15;
    }
    // Unculled BakedQuads can omit their nominal side. Recover it from
    // the dominant normal of the wound vertices, including triangle quads.
    static int normal(JsonArray points)throws IOException{
        double[] n=new double[3];
        for(int i=0;i<4;i++){
            double[] a=Models.values(points.get(i)),b=Models.values(points.get((i+1)%4));
            for(int j=0;j<3;j++)n[j]+=(a[(j+1)%3]-b[(j+1)%3])*(a[(j+2)%3]+b[(j+2)%3]);
        }
        int axis=0;
        for(int j=1;j<3;j++)if(Math.abs(n[j])>Math.abs(n[axis]))axis=j;
        if(!(Math.abs(n[axis])>0))throw new IOException("Degenerate unculled quad");
        return 2*axis+(n[axis]<0?1:0);
    }
    Models.Material find(String name,int meta){
        String key=name+"#"+meta;
        if(!cache.containsKey(key)){
            Models.Material material=null;
            try{material=load(name,meta);}
            catch(IOException|RuntimeException e){System.err.println("[MaiMap] Skipping invalid model "+key+" ("+e+")");}
            cache.put(key,material);
        }
        return cache.get(key);
    }
    private Models.Material load(String name,int meta)throws IOException{
        String path="models/"+name.replace(':','/')+"/"+meta+".json";
        int colon=name.indexOf(':');
        ZipFile zip=colon>0?packs.getOrDefault(name.substring(0,colon),base):base;
        if(zip==null||zip.getEntry(path)==null)return null;
        JsonObject model=parse(text(ModelPacks.read(zip,path,4*1024*1024)));
        if(!name.equals(str(model,"name",""))||meta!=num(model,"meta"))throw new IOException("Wrong block at "+path);
        JsonArray quads=model.getAsJsonArray("quads");
        if(quads.size()==0||quads.size()>4096)return null;
        boolean solid=model.get("solid").getAsBoolean(),cube=solid&&quads.size()==6,layered=false;
        int[] faces={-1,-1,-1,-1,-1,-1};
        for(JsonElement item:quads){
            JsonArray q=item.getAsJsonArray();
            int side=q.get(0).getAsInt();String file=q.get(1).getAsString();
            if(side==-1){side=normal(q.get(2).getAsJsonArray());q.set(0,new JsonPrimitive(side));}
            if(side<0||side>5||!file.matches("[a-f0-9-]{36}")||q.get(2).getAsJsonArray().size()!=4||q.get(3).getAsJsonArray().size()!=4)
                throw new IOException("Bad Forge quad in "+path);
            String sprite="sprites/"+file+".png";
            Integer tex=models.textures.get(sprite);
            if(tex==null)tex=models.addImage(sprite,ModelPacks.read(zip,sprite,65536));
            if(cube&&(faces[side]!=-1||!full(side,q.get(2).getAsJsonArray(),q.get(3).getAsJsonArray())))cube=false;
            if(faces[side]<0)faces[side]=tex;
            q.set(1,new JsonPrimitive(tex));
            int color=q.get(5).getAsInt();
            if(q.get(4).getAsBoolean()||(color&0xffffff)!=0xffffff)layered=true;
            q.set(5,JSON.toJsonTree(new double[]{((color>>16)&255)/255.,((color>>8)&255)/255.,(color&255)/255.}));
        }
        for(int i=0;i<6;i++)if(faces[i]<0)faces[i]=quads.get(0).getAsJsonArray().get(1).getAsInt();
        String kind=layered?"captured":cube?"cube":"native";
        JsonObject row=obj("name",name,"meta",meta,"source","forge-registry","kind",kind,"faces",faces,"solid",solid);
        if(layered)row.add("variants",obj("0",quads));
        else if(!cube)row.add("quads",quads);
        String digest=hex(hash(bytes(JSON.toJson(row))));
        Integer id=models.materialIds.get(digest);
        if(id==null){
            id=models.rows.size();
            models.materialIds.put(digest,id);models.rows.add(row);
        }
        Models.Material material=new Models.Material(id,kind,solid);
        if(models.published!=null){
            models.published.registryIds.add(id);
            models.published.known.put(name+"#"+meta,material);
        }
        return material;
    }
}
