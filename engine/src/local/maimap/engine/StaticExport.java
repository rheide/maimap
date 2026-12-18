package local.maimap.engine;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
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
    final Map<Integer,Integer> priorities=new HashMap<>();
    String lastPack;
    byte[] packed;
    static final String MEMBER="pack-[0-9a-f]{64}[.]bin#[0-9]+-[0-9]+";
    final List<JsonArray> palettes=new ArrayList<>();
    final Map<Integer,Integer> ids=new LinkedHashMap<>();


    // Live archives can contain hundreds of thousands of tiles. Read one
    // publication, retaining only the requested rectangle and its catalog.
    // Packed exports keep palettes separately in original tile order.
    final List<Integer> ordinals=new ArrayList<>();
    int tileCount;
    JsonArray selectTiles(JsonReader reader,int x,int z,int width)throws IOException{
        JsonArray keep=new JsonArray();
        reader.beginArray();
        while(reader.hasNext()){
            JsonObject tile=JsonParser.parseReader(reader).getAsJsonObject();
            int a=num(tile,"x"),b=num(tile,"z");
            if(a<(long)x+width&&b<(long)z+width&&(long)a+num(tile,"width")>x&&(long)b+num(tile,"depth")>z){
                keep.add(tile);
                ordinals.add(tileCount);
            }
            tileCount++;
        }
        reader.endArray();
        return keep;
    }
    JsonObject selected(Path path,int x,int z,int width)throws IOException{
        String tag="<script id=\"data\" type=\"application/json\">";
        JsonObject result=new JsonObject();
        JsonArray scenes=new JsonArray();
        result.add("scenes",scenes);
        try(BufferedReader in=Files.newBufferedReader(path)){
            for(int i=0;i<tag.length();){
                int c=in.read();
                if(c<0)throw new IOException("Missing map manifest");
                i=c==tag.charAt(i)?i+1:c=='<'?1:0;
            }
            JsonReader reader=new JsonReader(in);
            reader.beginObject();
            while(reader.hasNext()){
                String key=reader.nextName();
                if(key.equals("catalogFiles"))result.add(key,JsonParser.parseReader(reader));
                else if(key.equals("palettesGzip"))result.addProperty(key,reader.nextString());
                else if(key.equals("scenes")){
                    reader.beginArray();
                    while(reader.hasNext()){
                        if(scenes.size()!=0)throw new IOException("Expected a single scene");
                        JsonObject scene=new JsonObject();
                        scenes.add(scene);
                        reader.beginObject();
                        while(reader.hasNext()){
                            String field=reader.nextName();
                            switch(field){
                                case "tiles":scene.add(field,selectTiles(reader,x,z,width));break;
                                case "home":case "focusSpan":case "x":case "z":case "size":case "height":case "name":case "dimension":
                                    scene.add(field,JsonParser.parseReader(reader));break;
                                default:reader.skipValue();
                            }
                        }
                        reader.endObject();
                    }
                    reader.endArray();
                }else reader.skipValue();
            }
            reader.endObject();
        }
        return result;
    }

    StaticExport(Path source,Path output,String[] args)throws IOException{
        this(source,output,args,false);
    }
    // A camera footprint may extend beyond a published map.
    StaticExport(Path source,Path output,String[] args,boolean partial)throws IOException{
        this.source=source;this.output=output;
        Path index=source.resolve("index.html");
        int width=args.length==5?Integer.parseInt(args[4]):0;
        map=MapStore.visible(source)?MapStore.readMap(source,
            width>0?Math.subtractExact(Integer.parseInt(args[2]),width/2):0,
            width>0?Math.subtractExact(Integer.parseInt(args[3]),width/2):0,width):
            args.length==5?selected(index,Math.subtractExact(Integer.parseInt(args[2]),width/2),
            Math.subtractExact(Integer.parseInt(args[3]),width/2),width):manifest(index);
        if(!map.has("catalogFiles")||map.getAsJsonArray("scenes").size()!=1)
            throw new IOException("Expected a published single-scene MaiMap site with a paged catalog");
        scene=map.getAsJsonArray("scenes").get(0).getAsJsonObject();
        if(map.has("palettesGzip")){
            byte[] raw=Base64.getDecoder().decode(str(map,"palettesGzip",""));
            JsonArray palettes=JsonParser.parseString(text(unzip(raw))).getAsJsonArray();
            JsonArray tiles=scene.getAsJsonArray("tiles");
            if(palettes.size()!=(args.length==5?tileCount:tiles.size()))throw new IOException("Invalid tile palettes");
            for(int i=0;i<tiles.size();i++){
                JsonObject t=tiles.get(i).getAsJsonObject();
                t.add("palette",palettes.get(args.length==5?ordinals.get(i):i));
            }
        }
        int left=num(scene,"x"),top=num(scene,"z"),n=num(scene,"size");
        size=args.length==5?width:n;
        x=args.length==5?Math.subtractExact(Integer.parseInt(args[2]),size/2):left;
        z=args.length==5?Math.subtractExact(Integer.parseInt(args[3]),size/2):top;
        if(!partial&&(size<1||x<left||z<top||(long)x+size>left+n||(long)z+size>top+n))
            throw new IOException("Requested square lies outside the published map");
    }
    byte[] asset(String file)throws IOException{
        if(file.matches(MEMBER)){
            int hash=file.indexOf('#'),dash=file.lastIndexOf('-');
            String name=file.substring(0,hash);
            if(!name.equals(lastPack)){
                Path path=source.resolve(name);
                if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new IOException("Missing "+name);
                byte[] body=Files.readAllBytes(path);
                if(!name.equals("pack-"+hex(hash(body))+".bin"))throw new IOException("Digest mismatch: "+name);
                lastPack=name;packed=body;
            }
            int from=Integer.parseInt(file.substring(hash+1,dash)),end=Integer.parseInt(file.substring(dash+1));
            if(from>=end||end>packed.length)throw new IOException("Invalid member: "+file);
            return Arrays.copyOfRange(packed,from,end);
        }
        if(!file.matches(Web.ASSET)||!file.endsWith(".bin.gz"))
            throw new IOException("Invalid or missing map asset: "+file);
        byte[] bytes=Published.read(source.resolve(file));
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
                if(file.matches(MEMBER)){
                    String key=e.getKey();
                    if(!key.matches("[0-9]+|structure"))throw new IOException("Invalid level");
                    e.setValue(new JsonPrimitive(blob(output,key.equals("structure")?key:"lod-"+key,asset(file))));
                    continue;
                }
                if(!file.matches("(lod-[0-9]+|structure)-[0-9a-f]{64}\\.bin\\.gz"))throw new IOException("Invalid tile filename");
                if(!Files.exists(output.resolve(file)))Files.write(output.resolve(file),asset(file));
            }
        }else{
            out=new TileCrop(this,t,new Tile(left,top,width,depth)).crop();
            if(out==null)return null;
        }
        StaticPacks.prioritize(output,out,priorities);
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
        JsonObject view=obj("name",str(scene,"name","Surface"),"dimension",scene.get("dimension"),"x",x,"z",z,"size",size,
            "tiles",tiles,"ymin",low,"ymax",high,"minY",Math.min(low,0),"maxY",Math.max(high,256),
            "height",Math.max(low,Math.min(high,num(scene,"height"))),"focusSpan",Math.min(size,340));
        JsonObject catalog=new StaticCatalog(this,map.getAsJsonObject("catalogFiles")).build();
        new StaticPacks(output).pack(tiles,catalog);
        for(JsonElement t:tiles)t.getAsJsonObject().remove("palette");
        JsonObject data=obj("staticDemo",true,"packed",true,"scenes",Collections.singletonList(view),"catalogFiles",catalog);
        data.addProperty("palettesGzip",Base64.getEncoder().encodeToString(gzip(bytes(JSON.toJson(palettes)))));
        String html=Engine.template()
            .replace("/*DATASET*/",JSON.toJson(data).replace("<","\\u003c"));
        Files.write(output.resolve("index.html"),bytes(html));
        System.out.println("Exported "+size+" x "+size+" blocks, "+tiles.size()+" tiles, "+ids.size()+
            " materials, "+num(catalog,"imageCount")+" sprites");
    }
    public static void main(String[] args)throws Exception{
        if(args.length!=2&&args.length!=5)
            throw new IllegalArgumentException("Usage: --export SITE NEW_FOLDER [CENTER_X CENTER_Z SIZE]");
        Path src=Paths.get(args[0]).toRealPath(),dest=Paths.get(args[1]).toAbsolutePath().normalize();
        if(!MapStore.visible(src)&&!Files.isRegularFile(src.resolve("index.html")))src=src.resolve("overworld").toRealPath();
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
