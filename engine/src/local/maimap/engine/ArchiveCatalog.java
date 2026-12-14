package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.zip.*;
import static local.maimap.engine.IO.*;

/** Keep published material numbers and captured geometry. Only append new models. */
final class ArchiveCatalog {
    final Path site;
    final WorldSource world;
    final Models models;
    final JsonObject catalog;
    final Map<String,Models.Material> billboards=new HashMap<>();
    final Set<Integer> registryIds=new HashSet<>();
    final Set<Integer> unresolved=new HashSet<>();
    final Map<String,Models.Material> known=new HashMap<>();
    final List<Integer> metadata=new ArrayList<>();
    final List<String> names=new ArrayList<>(),kinds=new ArrayList<>();
    final Map<Integer,JsonObject> surfaces=new HashMap<>();
    final Connection db;
    int rows,images;
    ArchiveCatalog(Path site,JsonObject catalog,WorldSource world,Models m,Connection db)throws Exception{
        this.site=site;this.world=world;this.catalog=catalog;this.db=db;models=m;
        Set<String> seenCaptures=new HashSet<>();
        for(JsonElement page:catalog.getAsJsonArray("pages")){
            byte[] raw=unzip(Files.readAllBytes(site.resolve(page.getAsString())));
            int n=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt();
            for(JsonElement e:JsonParser.parseString(new String(raw,4,n,"UTF-8")).getAsJsonArray()){
                JsonObject r=e.getAsJsonObject();
                String name=str(r,"name",""),kind=str(r,"kind","cube");
                int i=names.size();
                if("unresolved".equals(str(r,"source","")))unresolved.add(i);
                metadata.add(r.has("meta")?r.get("meta").getAsInt():0);names.add(name);kinds.add(kind);m.rows.add(null);
                if(kind.equals("captured")&&!"forge-registry".equals(str(r,"source",""))){
                    String key=name+"#"+metadata.get(i);
                    // Never generalize a placement when different captures exist.
                    if(!seenCaptures.add(key))billboards.remove(key);
                    else if(isBillboard(r))billboards.put(key,new Models.Material(i,kind));
                    if("forge".equals(str(r,"source","")))
                        m.materialIds.put(hex(hash(bytes(JSON.toJson(r)))),i);
                }
                if("forge-registry".equals(str(r,"source",""))){
                    registryIds.add(i);
                    known.put(name+"#"+str(r,"meta","0"),new Models.Material(i,kind,r.get("solid").getAsBoolean()));
                    m.materialIds.put(hex(hash(bytes(JSON.toJson(r)))),i);
                    surfaces.put(i,summary(r));
                }else if(!kind.equals("captured")&&!kind.equals("rail")){
                    known.putIfAbsent(name+"#"+str(r,"meta","0"),new Models.Material(i,kind));
                    surfaces.put(i,summary(r));
                }
            }
        }
        billboards.entrySet().removeIf(e->{
            Models.Material fallback=known.get(e.getKey());
            return fallback==null||!unresolved.contains(fallback.id);
        });
        known.putAll(billboards);
        rows=names.size();
        images=catalog.get("imageCount").getAsInt();
        try(Statement s=db.createStatement();ResultSet rs=s.executeQuery("SELECT images FROM catalog WHERE id=1")){
            if(!rs.next())throw new IOException("Missing catalog");
            for(JsonElement e:JsonParser.parseString(rs.getString(1)).getAsJsonArray()){
                JsonArray ref=e.getAsJsonArray();
                m.names.add(ref.get(0).getAsString());
                m.spriteIds.put(ref.get(1).getAsString(),m.images.size());m.images.add(null);
            }
            if(images!=m.images.size())throw new IOException("Published sprite count differs from archive");
        }
        m.published=this;
    }
    static boolean isBillboard(JsonObject row){
        if(!row.has("variants"))return false;
        JsonObject variants=row.getAsJsonObject("variants");
        if(variants.size()!=1||!variants.has("0"))return false;
        JsonArray faces=variants.getAsJsonArray("0");
        if(faces.size()!=1)return false;
        JsonArray q=faces.get(0).getAsJsonArray();
        if(q.size()<8||!q.get(7).isJsonArray())return false;
        JsonArray sprite=q.get(7).getAsJsonArray();
        if(sprite.size()!=2||sprite.get(1).getAsJsonArray().size()!=4)return false;
        JsonArray center=sprite.get(0).getAsJsonArray();
        for(JsonElement v:center)if(Math.abs(v.getAsDouble()-.5)>.001)return false;
        return center.size()==3;
    }
    static JsonObject summary(JsonObject row){
        JsonObject simple=obj();
        for(String key:new String[]{"name","kind","meta","faces","faceTints","textureVariants","biomeColors"})
            if(row.has(key))simple.add(key,row.get(key));
        return simple;
    }
    String name(WorldSource.State s){
        return world instanceof WorldSource.Legacy?((WorldSource.Legacy)world).registryNames.getOrDefault(s,s.name):s.name;
    }
    Models.Material find(WorldSource.State s){
        return known.get(name(s)+"#"+s.props.getOrDefault("meta","0"));
    }
    String name(int i){return i<names.size()?names.get(i):models.rows.get(i).get("name").getAsString();}
    String kind(int i){return i<kinds.size()?kinds.get(i):models.rows.get(i).get("kind").getAsString();}
    JsonObject summary(int i){
        if(i>=names.size())return summary(models.rows.get(i));
        return surfaces.get(i);
    }
    // MC01 stores [rows,sharedShapes] followed by binary lighting. Splice into
    // the first array without expanding historic captures into a second object graph.
    static byte[] append(byte[] old,List<JsonObject> added)throws IOException{
        byte[] extra=bytes(JSON.toJson(added));
        try(InputStream in=new BufferedInputStream(new GZIPInputStream(new ByteArrayInputStream(old)))){
            byte[] head=new byte[8];new DataInputStream(in).readFully(head);
            if(head[0]!='M'||head[1]!='C'||head[2]!='0'||head[3]!='1')throw new IOException("Unsupported material archive");
            ByteBuffer b=ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(4,b.getInt(4)+extra.length-1);
            ByteArrayOutputStream result=new ByteArrayOutputStream();
            try(OutputStream out=new BufferedOutputStream(new GZIPOutputStream(result))){
                out.write(head);int depth=0,c;boolean quote=false;
                while(true){
                    c=in.read();if(c<0)throw new EOFException();
                    if(quote&&c=='\\'){out.write(c);out.write(in.read());continue;}
                    if(c=='"')quote=!quote;
                    if(!quote&&c=='[')depth++;
                    if(!quote&&c==']'&&--depth==1)break;
                    out.write(c);
                }
                out.write(',');out.write(extra,1,extra.length-1);
                byte[] buf=new byte[65536];int n;
                while((n=in.read(buf))!=-1)out.write(buf,0,n);
            }
            return result.toByteArray();
        }
    }
    void flush()throws Exception{
        if(rows==models.rows.size())return;
        JsonArray pages=catalog.getAsJsonArray("pages"),sprites=catalog.getAsJsonArray("sprites");
        int size=catalog.get("pageSize").getAsInt();
        for(int i=rows;i<models.rows.size();){
            int end=Math.min(models.rows.size(),(i/size+1)*size);
            JsonArray page=new JsonArray();byte[] colors=new byte[0];
            if(i%size!=0){
                byte[] raw=unzip(Files.readAllBytes(site.resolve(pages.remove(pages.size()-1).getAsString())));
                int n=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt();
                page=JsonParser.parseString(new String(raw,4,n,"UTF-8")).getAsJsonArray();
                colors=Arrays.copyOfRange(raw,n+4,raw.length);
            }
            for(;i<end;i++)page.add(models.rows.get(i));
            byte[] json=bytes(JSON.toJson(page));
            pages.add(blob(site,"models",gzip(buffer(4+json.length+colors.length).putInt(json.length).put(json).put(colors).array())));
        }
        JsonArray refs;byte[] archive;
        try(Statement s=db.createStatement();ResultSet rs=s.executeQuery("SELECT materials,images FROM catalog WHERE id=1")){
            rs.next();refs=JsonParser.parseString(rs.getString(2)).getAsJsonArray();
            archive=append(rs.getBytes(1),models.rows.subList(rows,models.rows.size()));
        }
        if(!catalog.has("pngPages"))catalog.add("pngPages",new JsonArray());
        for(int i=images;i<models.images.size();){
            int page=i/64,end=Math.min(models.images.size(),(page+1)*64);
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            if(i%64!=0)sprites.remove(page);
            for(int j=page*64;j<end;j++){
                byte[] png=models.images.get(j);
                if(png==null){
                    String digest=refs.get(j).getAsJsonArray().get(1).getAsString();
                    if(!digest.matches("[a-f0-9]{64}"))throw new IOException("Invalid sprite digest");
                    try(Statement s=db.createStatement();ResultSet rs=s.executeQuery("SELECT body FROM blobs WHERE hash=x'"+digest+"'")){
                        if(!rs.next())throw new IOException("Missing sprite");png=rs.getBytes(1);
                    }
                }else if(j>=images){
                    byte[] key=hash(png);
                    try(PreparedStatement p=db.prepareStatement("INSERT OR IGNORE INTO blobs VALUES(?,?)")){
                        p.setBytes(1,key);p.setBytes(2,png);p.executeUpdate();
                    }
                    refs.add(JSON.toJsonTree(new String[]{models.names.get(j),hex(key)}));
                }
                out.write(buffer(4).putInt(png.length).array());out.write(png);
            }
            sprites.add(blob(site,"sprites",gzip(out.toByteArray())));
            JsonArray png=catalog.getAsJsonArray("pngPages");
            if(!png.contains(new JsonPrimitive(page)))png.add(page);
            i=end;
        }
        try(PreparedStatement p=db.prepareStatement("UPDATE catalog SET materials=?,images=? WHERE id=1")){
            p.setBytes(1,archive);p.setString(2,JSON.toJson(refs));p.executeUpdate();
        }
        // Repeated recapture can append thousands of lit meshes per publication.
        // The full JSON now lives in the catalog and immutable model pages.
        // Keep only what subsequent patches and overview rebuilds consult.
        for(int i=rows;i<models.rows.size();i++){
            JsonObject r=models.rows.get(i);
            names.add(str(r,"name",""));kinds.add(str(r,"kind","cube"));
            metadata.add(r.has("meta")?r.get("meta").getAsInt():0);
            surfaces.put(i,summary(r));
            models.rows.set(i,null);
        }
        rows=models.rows.size();images=models.images.size();catalog.addProperty("imageCount",images);
    }
}
