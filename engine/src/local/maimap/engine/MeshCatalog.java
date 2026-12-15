package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static local.maimap.engine.IO.*;

/** Read only the materials referenced by a job and their shared geometry.
 * The small LRU contains source bytes, never a second copy of the atlas. */
final class MeshCatalog {
    final Path site;
    final StaticExport archive;
    final JsonObject files;
    final int pageSize,images;
    final Map<Integer,Integer> aliases=new HashMap<>();
    final Map<String,byte[]> pages=new LinkedHashMap<>(16,.75f,true);
    final Map<Integer,Model> models=new HashMap<>();
    int retained;

    MeshCatalog(Path site,JsonObject files){
        this(site,files,null);
    }
    MeshCatalog(Path site,JsonObject files,StaticExport archive){
        this.archive=archive;
        this.site=site;this.files=files;
        pageSize=num(files,"pageSize");images=num(files,"imageCount");
        if(files.has("billboards"))files.getAsJsonObject("billboards").entrySet().forEach(
            e->aliases.put(Integer.parseInt(e.getKey()),e.getValue().getAsInt()));
    }

    // The viewer identifies a publication by its batched asset URLs.
    String digest(){
        JsonObject batched=files.deepCopy();
        batch(batched,"pages","models","mesh1",4);
        batch(batched,"sprites","sprites",files.has("rgba")&&files.get("rgba").getAsBoolean()?"sprites":"atlas1",8);
        if(!aliases.isEmpty())batched.add("billboards",JSON.toJsonTree(new TreeMap<>(aliases)));
        return hex(hash(bytes(JSON.toJson(batched))));
    }
    static void batch(JsonObject catalog,String field,String prefix,String route,int size){
        JsonArray names=catalog.getAsJsonArray(field);
        Map<String,List<Integer>> positions=new LinkedHashMap<>();
        for(int i=0;i<names.size();i++){
            String name=names.get(i).getAsString();
            if(name.matches(prefix+"-[a-f0-9]{64}[.]bin[.]gz"))
                positions.computeIfAbsent(name.substring(prefix.length()+1,name.length()-7),k->new ArrayList<>()).add(i);
        }
        List<String> keys=new ArrayList<>(positions.keySet());
        for(int i=0;i+1<keys.size();i+=size){
            List<String> part=keys.subList(i,Math.min(i+size,keys.size()));
            String url="batch/"+route+"/"+String.join("-",part);
            for(int j=0;j<part.size();j++)for(int slot:positions.get(part.get(j)))names.set(slot,new JsonPrimitive(url+"#"+j));
        }
    }
    byte[] asset(String name)throws IOException{
        byte[] raw=pages.get(name);
        if(raw!=null)return raw;
        if(archive==null&&!name.matches("(models|lod-[124]|structure)-[0-9a-f]{64}[.]bin[.]gz"))throw new IOException("Unknown asset");
        try(InputStream in=new GZIPInputStream(new ByteArrayInputStream(archive==null?Published.read(site.resolve(name)):archive.asset(name)))){
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            byte[] b=new byte[32768];
            for(int n;(n=in.read(b))!=-1;){
                if(out.size()+n>32*1024*1024)throw new IOException("Large asset");
                out.write(b,0,n);
            }
            raw=out.toByteArray();
        }
        pages.put(name,raw);retained+=raw.length;
        Iterator<byte[]> it=pages.values().iterator();
        while(retained>32*1024*1024){retained-=it.next().length;it.remove();}
        return raw;
    }
    void load(Collection<Integer> requested)throws IOException{
        TreeSet<Integer> need=new TreeSet<>(requested);
        need.removeAll(models.keySet());
        while(!need.isEmpty()){
            int page=need.first()/pageSize;
            byte[] raw=asset(files.getAsJsonArray("pages").get(page).getAsString());
            ByteBuffer buf=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            JsonArray rows=StaticCatalog.header(buf,page,pageSize,need,false);
            List<Integer> refs=new ArrayList<>();
            while(!need.isEmpty()&&need.first()/pageSize==page){
                int id=need.pollFirst();
                JsonObject row=rows.get(id%pageSize).getAsJsonObject();
                if(row.has("geometryRef"))refs.add(num(row,"geometryRef"));
                byte[] light=null;
                if(row.has("lightRange")){
                    JsonArray r=row.getAsJsonArray("lightRange");
                    int start=buf.position()+r.get(0).getAsInt(),length=r.get(1).getAsInt();
                    if(start<buf.position()||length<0||length>raw.length-start)throw new IOException("Invalid light range");
                    light=Arrays.copyOfRange(raw,start,start+length);
                }else if(row.has("packedColors")&&!str(row,"packedColors","").isEmpty())
                    light=Base64.getDecoder().decode(str(row,"packedColors",""));
                models.put(id,new Model(id,row,light));
            }
            for(int ref:refs)if(!models.containsKey(ref))need.add(ref);
        }
    }
    static JsonElement at(JsonElement a,int i){
        if(a==null||a.isJsonNull())return null;
        JsonElement v=a.isJsonObject()?a.getAsJsonObject().get(""+i):
            i>=0&&i<a.getAsJsonArray().size()?a.getAsJsonArray().get(i):null;
        return v==null||v.isJsonNull()?null:v;
    }
    static double[] vector(JsonElement e){
        if(e==null)return null;
        JsonArray a=e.getAsJsonArray();double[] v=new double[a.size()];
        for(int i=0;i<v.length;i++)v[i]=a.get(i).getAsDouble();
        return v;
    }
    static final double[] WHITE={1,1,1};
    static final double[][] LEAF={{.51,.74,.36},{.72,.73,.36},{.43,.65,.48},{.40,.55,.30}};
    static final class Surface {
        final int tex;
        final double alpha;
        final double[] tint;
        Surface(int tex,double[] tint,double alpha){this.tex=tex;this.tint=tint;this.alpha=alpha;}
    }
    final class Model {
        final JsonObject row;
        final String kind,name;
        final int id,meta,ctm,source;
        final byte[] light;
        JsonArray projection;
        final Map<Integer,Surface> colors=new HashMap<>();
        Model(int id,JsonObject r,byte[] light){
            this.id=id;row=r;this.light=light;
            kind=str(r,"kind","cube");name=str(r,"name","");
            meta=r.has("meta")?num(r,"meta"):0;ctm=r.has("ctm")?num(r,"ctm"):-1;
            source=r.has("geometryRef")?num(r,"geometryRef"):id;
            projection=r.getAsJsonArray("overviewFaces");
        }
        boolean captured(){return kind.equals("captured")||kind.equals("space glass");}
        boolean glass(){return kind.equals("glass")||kind.equals("pane")||kind.equals("space glass");}
        JsonArray variant(int i){return models.get(source).row.getAsJsonObject("variants").getAsJsonArray(""+i);}
        Surface surface(int f,int aux,boolean grid){
            int key=aux*16+f+(grid?8:0);
            Surface s=colors.get(key);
            if(s!=null)return s;
            JsonElement v=at(row.get("textureVariants"),aux);
            if(v==null)v=at(row.get("faces"),f);
            int tex=v==null?-1:v.getAsInt();
            if(grid&&tex<0&&kind.equals("captured")){
                if(projection==null&&variant(0)!=null){
                    JsonObject src=obj("variants",models.get(source).row.get("variants"));
                    if(light!=null)src.add("lightRange",JSON.toJsonTree(new int[]{0,light.length}));
                    projection=GridMaterials.project(src,light,0);
                }
                JsonElement face=at(projection,f);
                if(face!=null){
                    s=new Surface(at(face,0).getAsInt(),vector(at(face,1)),at(face,2).getAsDouble());
                    colors.put(key,s);return s;
                }
            }
            double[] tint=WHITE;
            if(kind.equals("leaf")||kind.equals("plant")&&(name.contains("grass")||name.contains("fern"))||
                    name.equals("minecraft:grass")&&f==2)tint=LEAF[aux&3];
            double alpha=1;
            JsonElement rgb=at(at(row.get("biomeColors"),aux),f);
            if(kind.equals("water")){
                alpha=.999;
                JsonElement color=at(row.get("lightmap"),aux-256);
                if(color!=null)tint=color(color.getAsInt());
            }
            if(kind.equals("space glass"))alpha=.75;
            if(kind.equals("glass")||kind.equals("pane")&&name.contains("glass"))alpha=.65;
            JsonElement face=at(row.get("faceTints"),f);
            if(rgb!=null)tint=color(rgb.getAsInt());
            else if(face!=null)tint=vector(face);
            s=new Surface(tex>=0?tex:images,tint,alpha);
            colors.put(key,s);return s;
        }
        double[] color(int rgb){return new double[]{(rgb>>16&255)/255.,(rgb>>8&255)/255.,(rgb&255)/255.};}
    }
}
