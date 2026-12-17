package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;
import local.maimap.engine.WorldSource.State;

/** Bake resource-pack JSON into the viewer's generic textured faces and quads. */
final class Models implements Closeable {
    final Map<String,ZipFile> files=new HashMap<>();
    final List<ZipFile> archives=new ArrayList<>();
    final Map<String,JsonObject> cache=new HashMap<>();
    final Map<String,Integer> textures=new HashMap<>();
    final Map<String,Material> states=new HashMap<>();
    final List<JsonObject> rows=new ArrayList<>();
    final List<byte[]> images=new ArrayList<>();
    final List<String> names=new ArrayList<>();
    final Map<String,Integer> materialIds=new HashMap<>(),spriteIds=new HashMap<>();
    final boolean legacy;
    ArchiveCatalog published;
    ForgeModels registry;
    static final List<String> SIDES=Arrays.asList("east","west","up","down","south","north");
    static final int[][] CORNERS={{1,3,7,5},{0,2,6,4},{2,3,7,6},{0,1,5,4},{4,5,7,6},{0,1,3,2}};
    // Two intersecting upright sprite planes have no horizontal surface.
    // Sampling their transparent texture as the ground punches holes in grids.
    static boolean crossed(JsonObject row){
        if(row.has("solid")&&row.get("solid").getAsBoolean())return false;
        JsonArray quads=row.getAsJsonArray("quads");
        if(quads==null&&row.has("variants"))quads=row.getAsJsonObject("variants").getAsJsonArray("0");
        if(quads==null||quads.size()!=4)return false;
        int directions=0;
        for(JsonElement q:quads){
            JsonArray points=q.getAsJsonArray().get(2).getAsJsonArray();
            double[] first=values(points.get(0));
            int direction=0;
            boolean vertical=false;
            for(JsonElement pt:points){
                double[] p=values(pt);
                double x=p[0]-first[0],z=p[2]-first[2];
                if(Math.abs(x)<.001&&Math.abs(z)<.001){
                    if(Math.abs(p[1]-first[1])>.1)vertical=true;
                    continue;
                }
                if(Math.abs(Math.abs(x)-Math.abs(z))>.001||Math.abs(x)<.1)return false;
                direction|=x*z>0?1:2;
            }
            if(!vertical||direction==0||direction==3)return false;
            directions|=direction;
        }
        return directions==3;
    }
    static final class Material {
        final int id;
        final String kind;
        final boolean model,solid;
        Material(int id,String kind){this(id,kind,kind.equals("cube"));}
        Material(int id,String kind,boolean opaque){
            this.id=id;this.kind=kind;
            model=!Arrays.asList("cube","leaf","glass","water","lava").contains(kind);
            solid=opaque;
        }
    }
    Models(Path server,String client,String version)throws IOException{
        legacy=version.equals("1.12.2");
        Path home=Paths.get(System.getProperty("user.home"));
        if(!client.isEmpty())add(Paths.get(client));
        else{
            Path prism=Paths.get("libraries/com/mojang/minecraft",version,"minecraft-"+version+"-client.jar");
            Path roaming=Paths.get(System.getenv().getOrDefault("APPDATA",home.toString()));
            for(Path file:Arrays.asList(roaming.resolve(".minecraft/versions/"+version+"/"+version+".jar"),
                roaming.resolve("PrismLauncher").resolve(prism),home.resolve(".local/share/PrismLauncher").resolve(prism),
                home.resolve(".var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher").resolve(prism))){
                if(Files.isRegularFile(file)){add(file);break;}
            }
        }
        for(Path dir:Arrays.asList(server.resolve("mods"),server.resolve("mods").resolve(version))){
            if(!Files.isDirectory(dir))continue;
            try(DirectoryStream<Path> list=Files.newDirectoryStream(dir,"*.jar")){
                List<Path> sorted=new ArrayList<>();list.forEach(sorted::add);Collections.sort(sorted);
                for(Path file:sorted)add(file);
            }
        }
        Path pack=server.resolve("maimap-models.zip");
        if(legacy&&Files.isRegularFile(pack))try{registry=new ForgeModels(this,pack);}
        catch(IOException e){System.err.println("[MaiMap] Cannot load "+pack+": "+e);}
    }
    void add(Path path)throws IOException{
        ZipFile z=new ZipFile(path.toFile());archives.add(z);
        z.stream().map(ZipEntry::getName).filter(n->n.startsWith("assets/")&&(n.endsWith(".json")||n.endsWith(".png"))).forEach(n->files.put(n,z));
    }
    public void close()throws IOException{for(ZipFile z:archives)z.close();}
    byte[] readFile(String path)throws IOException{
        ZipFile file=files.get(path);return read(file.getInputStream(file.getEntry(path)));
    }
    static String path(String name,String dir,String suffix){
        int i=name.indexOf(':');
        return "assets/"+(i<0?"minecraft":name.substring(0,i))+"/"+dir+"/"+name.substring(i+1)+suffix;
    }
    JsonObject doc(String key)throws IOException{
        if(cache.containsKey(key))return cache.get(key);
        JsonObject json=new JsonObject();
        if(files.containsKey(key)){
            try{json=parse(text(readFile(key)));}catch(JsonParseException|IllegalStateException ignored){}
        }
        cache.put(key,json);return json;
    }
    int image(String name)throws IOException{
        String file=path(name,"textures",".png");
        if(!files.containsKey(file))return -1;
        return textures.containsKey(file)?textures.get(file):addImage(file,readFile(file));
    }
    int addImage(String file,byte[] png){
        if(!textures.containsKey(file)){
            String digest=hex(hash(png));
            if(!spriteIds.containsKey(digest)){
                spriteIds.put(digest,images.size());names.add(file);images.add(png);
            }
            textures.put(file,spriteIds.get(digest));
        }
        return textures.get(file);
    }
    static boolean match(JsonObject when,State s){
        for(Map.Entry<String,JsonElement> e:when.entrySet()){
            String k=e.getKey();
            if(k.equals("OR")||k.equals("AND")){
                boolean or=k.equals("OR"),ok=!or;
                for(JsonElement term:e.getValue().getAsJsonArray()){
                    if(match(term.getAsJsonObject(),s)==or){ok=or;break;}
                }
                if(!ok)return false;
            }else{
                String value=e.getValue().getAsString();
                boolean neg=value.startsWith("!");
                if(Arrays.asList(value.substring(neg?1:0).split("\\|")).contains(s.prop(k))==neg)return false;
            }
        }
        return true;
    }
    static boolean keyMatches(String key,State s){
        if(key.isEmpty()||key.equals("normal"))return true;
        for(String pair:key.split(",")){
            int i=pair.indexOf('=');
            if(i<0||!s.prop(pair.substring(0,i)).equals(pair.substring(i+1)))return false;
        }
        return true;
    }
    List<JsonElement> select(State s)throws IOException{
        JsonObject doc=doc(path(s.name,"blockstates",".json"));
        List<JsonElement> choices=new ArrayList<>();
        if(doc.has("variants")){
            JsonElement first=null;
            for(Map.Entry<String,JsonElement> e:doc.getAsJsonObject("variants").entrySet()){
                if(first==null)first=e.getValue();
                if(keyMatches(e.getKey(),s)){choices.add(e.getValue());break;}
            }
            if(choices.isEmpty()&&first!=null)choices.add(first);
        }
        if(doc.has("multipart"))for(JsonElement part:doc.getAsJsonArray("multipart")){
            JsonObject obj=part.getAsJsonObject();
            if(!obj.has("when")||match(obj.getAsJsonObject("when"),s))choices.add(obj.get("apply"));
        }
        return choices;
    }
    static void rotate(double[] v,int axis,double angle,double[] origin){
        if(angle==0)return;
        int a=(axis+1)%3,b=(axis+2)%3;
        double x=v[a]-origin[a],y=v[b]-origin[b],r=Math.toRadians(angle);
        v[a]=origin[a]+x*Math.cos(r)-y*Math.sin(r);
        v[b]=origin[b]+x*Math.sin(r)+y*Math.cos(r);
    }
    static final double[] CENTER={8,8,8};
    static int side(int f,int rx,int ry){
        double[] v={8,8,8};v[f/2]+=(f%2==0?1:-1);
        rotate(v,0,-rx,CENTER);rotate(v,1,-ry,CENTER);
        for(int i=0;i<3;i++)if(Math.abs(v[i]-8)>.5)return i*2+(v[i]<8?1:0);
        return f;
    }
    static double[] values(JsonElement e){return JSON.fromJson(e,double[].class);}
    boolean bake(JsonObject pick,int[] faces,JsonArray quads,Set<String> particles)throws IOException{
        String model=str(pick,"model","");
        if(legacy&&!model.isEmpty()&&!model.substring(model.indexOf(':')+1).startsWith("block/")&&
            !files.containsKey(path(model,"models",".json")))
            model=model.substring(0,model.indexOf(':')+1)+"block/"+model.substring(model.indexOf(':')+1);
        Map<String,String> textures=new HashMap<>();JsonArray elements=null;
        for(int depth=0;!model.isEmpty()&&depth<16;depth++){
            JsonObject m=doc(path(model,"models",".json"));
            if(m.has("textures"))m.getAsJsonObject("textures").entrySet().forEach(e->textures.putIfAbsent(e.getKey(),e.getValue().getAsString()));
            if(elements==null)elements=m.getAsJsonArray("elements");
            model=str(m,"parent","");
        }
        String particle=textures.getOrDefault("particle","");
        for(int i=0;i<16&&particle.startsWith("#");i++)particle=textures.getOrDefault(particle.substring(1),"");
        if(!particle.isEmpty())particles.add(particle);
        if(elements==null)return false;
        int rx=pick.has("x")?pick.get("x").getAsInt():0,ry=pick.has("y")?pick.get("y").getAsInt():0;
        boolean simple=elements.size()==1;
        for(JsonElement elem:elements){
            JsonObject e=elem.getAsJsonObject();
            double[] a=values(e.get("from")),b=values(e.get("to"));
            JsonObject rot=e.getAsJsonObject("rotation");
            for(int i=0;i<3;i++)if(a[i]!=0||b[i]!=16||rot!=null)simple=false;
            if(!e.has("faces"))continue;
            for(Map.Entry<String,JsonElement> entry:e.getAsJsonObject("faces").entrySet()){
                int f=SIDES.indexOf(entry.getKey());if(f<0)continue;
                JsonObject face=entry.getValue().getAsJsonObject();
                String name=str(face,"texture","");
                for(int i=0;i<16&&name.startsWith("#");i++)name=textures.getOrDefault(name.substring(1),"");
                int tex=image(name);if(tex<0)continue;
                int out=side(f,rx,ry);faces[out]=tex;
                double[][] pts=new double[4][3],uv=new double[4][2];
                int shift=face.has("rotation")?face.get("rotation").getAsInt()/90:0;
                double[] box=face.has("uv")?values(face.get("uv")):null;
                for(int j=0;j<4;j++){
                    double[] v=pts[j];
                    for(int k=0;k<3;k++)v[k]=((CORNERS[f][j]>>k&1)==0?a:b)[k];
                    int u=f<2?2:0,t=f==2||f==3?2:1;
                    boolean flipU=f==0||f==5,flipV=f!=2;
                    double x=flipU?16-v[u]:v[u],y=flipV?16-v[t]:v[t];
                    if(box!=null){
                        x=box[((CORNERS[f][j]>>u&1)==1)^flipU?2:0];
                        y=box[((CORNERS[f][j]>>t&1)==1)^flipV?3:1];
                    }
                    uv[(j-shift+4)%4]=new double[]{x/16,y/16};
                    if(rot!=null)rotate(v,"xyz".indexOf(rot.get("axis").getAsString()),rot.get("angle").getAsDouble(),values(rot.get("origin")));
                    rotate(v,0,-rx,CENTER);rotate(v,1,-ry,CENTER);
                    for(int k=0;k<3;k++)v[k]/=16;
                }
                quads.add(JSON.toJsonTree(new Object[]{out,tex,pts,uv}));
            }
        }
        return simple;
    }
    synchronized Material resolve(State s)throws IOException{
        if(s==null)return null;
        Material prev=states.get(s.key);if(prev!=null)return prev;
        if(published!=null){
            Material known=published.find(s);
            if(known!=null){states.put(s.key,known);return known;}
        }
        if(registry!=null&&!s.name.startsWith("minecraft:")&&!s.prop("meta").isEmpty()){
            Material found=registry.find(s.name,Integer.parseInt(s.prop("meta")));
            if(found!=null){states.put(s.key,found);return found;}
        }
        String name=s.name.substring(s.name.indexOf(':')+1);
        boolean water=name.equals("water")||name.equals("flowing_water");
        boolean lava=name.equals("lava")||name.equals("flowing_lava");
        boolean pane=name.endsWith("glass_pane")||name.equals("iron_bars");
        String kind=water?"water":lava?"lava":name.contains("leaves")?"leaf":pane?"pane":name.contains("glass")?"glass":"cube";
        int[] faces={-1,-1,-1,-1,-1,-1};
        JsonArray quads=new JsonArray();
        List<JsonElement> picks=select(s);
        // In 1.12 a registry name need not be its blockstate resource path.
        // Prefer the game's baked mesh over guessing a cube from a PNG.
        if(legacy&&picks.isEmpty()&&kind.equals("cube")&&!s.prop("meta").isEmpty()){
            int meta=Integer.parseInt(s.prop("meta"));
            if(registry!=null&&s.name.startsWith("minecraft:")&&!s.name.equals("minecraft:double_plant")){
                Material found=registry.find(s.name,meta);
                if(found!=null){states.put(s.key,found);return found;}
            }
            String resource=null;
            SortedMap<String,String> props=new TreeMap<>(s.props);
            if(s.name.equals("minecraft:double_plant")){
                int species=meta<8?meta:Integer.parseInt(props.getOrDefault("lower","0"));
                if(species<6)resource="sunflower syringa double_grass double_fern double_rose paeonia".split(" ")[species];
                props.put("half",meta<8?"lower":"upper");
            }else if(s.name.equals("minecraft:tallgrass")&&meta<3){
                resource=new String[]{"dead_bush","tall_grass","fern"}[meta];
            }
            if(resource!=null)picks=select(new State("minecraft:"+resource,props));
        }
        Set<String> particles=new LinkedHashSet<>();
        boolean cube=picks.size()==1;
        for(JsonElement p:picks){
            if(p==null)continue;
            if(p.isJsonArray()){if(p.getAsJsonArray().size()==0)continue;p=p.getAsJsonArray().get(0);}
            if(p.isJsonObject())cube&=bake(p.getAsJsonObject(),faces,quads,particles);
        }
        if(legacy&&s.name.startsWith("minecraft:")&&name.endsWith("_fence"))kind="fence";
        else if(legacy&&s.name.startsWith("minecraft:")&&name.endsWith("_wall"))kind="wall";
        else if(!cube&&quads.size()>0&&(!legacy||!pane)&&!water&&!lava)kind="native";
        String texture=water?"water_still":lava?"lava_still":name;
        int fallback=-1;
        for(int i:faces)if(i>=0){fallback=i;break;}
        if(fallback<0)fallback=image(s.name.substring(0,s.name.indexOf(':')+1)+(legacy?"blocks/":"block/")+texture);
        String source=quads.size()>0?"model":fallback>=0?"texture":"unresolved";
        if(fallback<0)for(String particle:particles){
            fallback=image(particle);
            if(fallback>=0){source="particle";break;}
        }
        for(int i=0;i<6;i++)if(faces[i]<0)faces[i]=fallback;
        JsonObject row=obj("name",s.name,"stateKey",s.key,"kind",kind,"faces",faces,"meta",s.prop("meta").isEmpty()?0:Integer.parseInt(s.prop("meta")));
        if(legacy&&s.props.containsKey("lower"))row.addProperty("derivedKey",s.key);
        if(!source.equals("model"))row.addProperty("source",source);
        if(kind.equals("native"))row.add("quads",quads);
        if(legacy&&kind.equals("native")&&(s.name.equals("minecraft:tallgrass")&&!s.prop("meta").equals("0")||
                s.name.equals("minecraft:double_plant")&&Arrays.asList("2","3").contains(s.props.getOrDefault("lower",s.prop("meta"))))){
            row.add("faceTints",JSON.toJsonTree(Collections.nCopies(6,new double[]{.51,.74,.36})));
        }
        if(water&&!legacy){
            double[] tint={.247,.463,.894};
            row.add("faceTints",JSON.toJsonTree(new Object[]{tint,tint,tint,tint,tint,tint}));
        }
        if(name.equals("grass_block"))row.add("faceTints",JSON.toJsonTree(new Object[]{null,null,new double[]{.51,.74,.36},null,null,null}));
        String key=JSON.toJson(row);
        Integer id=materialIds.get(key);
        if(id==null){id=rows.size();materialIds.put(key,id);rows.add(row);}
        Material m=new Material(id,kind);
        states.put(s.key,m);return m;
    }
}
