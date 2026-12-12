package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import static local.maimap.engine.IO.*;

/** Export a single published revision. No server, write lock, database or save required. */
public final class StaticExport {
    final Path source,output;
    final JsonObject map,scene;
    final int x,z,size;
    final List<JsonArray> palettes=new ArrayList<>();
    final Map<Integer,Integer> ids=new LinkedHashMap<>();


    StaticExport(Path source,Path output,String[] args)throws IOException{
        this.source=source;this.output=output;
        map=manifest(source.resolve("index.html"));
        if(!map.has("catalogFiles")||map.getAsJsonArray("scenes").size()!=1)
            throw new IOException("Expected a published single-scene MaiMap site with a paged catalog");
        scene=map.getAsJsonArray("scenes").get(0).getAsJsonObject();
        int left=num(scene,"x"),top=num(scene,"z"),n=num(scene,"size");
        size=args.length==5?Integer.parseInt(args[4]):n;
        x=args.length==5?Math.subtractExact(Integer.parseInt(args[2]),size/2):left;
        z=args.length==5?Math.subtractExact(Integer.parseInt(args[3]),size/2):top;
        if(size<1||x<left||z<top||(long)x+size>left+n||(long)z+size>top+n)
            throw new IOException("Requested square lies outside the published map");
    }
    byte[] asset(String file)throws IOException{
        if(!file.matches(Web.ASSET)||!file.endsWith(".bin.gz")||
           !Files.isRegularFile(source.resolve(file),LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid or missing map asset: "+file);
        byte[] bytes=Files.readAllBytes(source.resolve(file));
        if(!file.endsWith("-"+hex(hash(bytes))+".bin.gz"))throw new IOException("Digest mismatch: "+file);
        return bytes;
    }
    JsonObject tile(JsonObject t)throws IOException{
        int tx=num(t,"x"),tz=num(t,"z"),w=num(t,"width"),d=num(t,"depth");
        int left=Math.max(x,tx),top=Math.max(z,tz);
        int width=Math.min(x+size,tx+w)-left,depth=Math.min(z+size,tz+d)-top;
        if(width<=0||depth<=0)return null;
        JsonObject out;
        if(width==w&&depth==d){
            out=obj();
            for(String key:new String[]{"x","z","width","depth","columns","ymin","ymax","palette","rails","layered","openSpans","files"})
                if(t.has(key))out.add(key,t.get(key));
            for(Map.Entry<String,JsonElement> e:out.getAsJsonObject("files").entrySet()){
                String file=e.getValue().getAsString();
                if(!file.matches("(lod-[0-9]+|structure)-[0-9a-f]{64}\\.bin\\.gz"))throw new IOException("Invalid tile filename");
                if(!Files.exists(output.resolve(file)))Files.write(output.resolve(file),asset(file));
            }
        }else{
            out=new TileCrop(this,t,new Tile(left,top,width,depth)).crop();
            if(out==null)return null;
        }
        JsonArray palette=new JsonArray();
        for(JsonElement local:out.getAsJsonArray("palette"))
            palette.add(ids.computeIfAbsent(local.getAsInt(),key->ids.size()));
        out.add("palette",palette);palettes.add(palette);
        return out;
    }
    void build()throws IOException{
        JsonArray tiles=new JsonArray();
        int low=Integer.MAX_VALUE,high=Integer.MIN_VALUE;
        for(JsonElement original:scene.getAsJsonArray("tiles")){
            JsonObject t=tile(original.getAsJsonObject());
            if(t==null)continue;
            tiles.add(t);
            low=Math.min(low,num(t,"ymin"));high=Math.max(high,num(t,"ymax"));
        }
        if(tiles.size()==0)throw new IOException("No published terrain in this area");
        JsonObject view=obj("name","Surface","dimension",num(scene,"dimension"),"x",x,"z",z,"size",size,
            "tiles",tiles,"ymin",low,"ymax",high,"minY",Math.min(low,0),"maxY",Math.max(high,256),
            "height",Math.max(low,Math.min(high,num(scene,"height"))),"focusSpan",Math.min(size,340));
        JsonObject catalog=new StaticCatalog(this,map.getAsJsonObject("catalogFiles")).build();
        JsonObject data=obj("staticDemo",true,"scenes",Collections.singletonList(view),"catalogFiles",catalog);
        String html=text(read(StaticExport.class.getResourceAsStream("/viewer.html")))
            .replace("/*VIEWER*/",text(read(StaticExport.class.getResourceAsStream("/viewer.js"))))
            .replace("/*DATASET*/",JSON.toJson(data).replace("<","\\u003c"));
        Files.write(output.resolve("index.html"),bytes(html));
        System.out.println("Exported "+size+" x "+size+" blocks, "+tiles.size()+" tiles, "+ids.size()+
            " materials, "+num(catalog,"imageCount")+" sprites");
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=2&&args.length!=5)
            throw new IllegalArgumentException("Usage: --export SITE NEW_FOLDER [CENTER_X CENTER_Z SIZE]");
        Path src=Paths.get(args[0]).toRealPath(),dest=Paths.get(args[1]).toAbsolutePath().normalize();
        if(!Files.isRegularFile(src.resolve("index.html")))src=src.resolve("overworld").toRealPath();
        if(Files.exists(dest,LinkOption.NOFOLLOW_LINKS))throw new IOException("Choose a new output directory: "+dest);
        Files.createDirectories(dest.getParent());
        if(dest.getParent().toRealPath().startsWith(src))throw new IOException("Export outside the published site");
        Path temp=Files.createTempDirectory(dest.getParent(),".maimap-export-");
        try{
            new StaticExport(src,temp,args).build();
            Files.move(temp,dest);
            System.out.println("Static site: "+dest);
        }finally{
            if(Files.exists(temp)){
                try(Stream<Path> entries=Files.list(temp)){
                    for(Path p:(Iterable<Path>)entries::iterator)Files.delete(p);
                }
                Files.delete(temp);
            }
        }
    }
}
