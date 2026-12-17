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
    final Map<Integer,Integer> spriteAliases=new HashMap<>();
    final Set<Integer> registryIds=new HashSet<>();
    final Set<Integer> unresolved=new HashSet<>();
    final Map<String,Models.Material> known=new HashMap<>();
    final List<Integer> metadata=new ArrayList<>();
    final List<String> names=new ArrayList<>(),kinds=new ArrayList<>();
    final Map<Integer,JsonObject> surfaces=new HashMap<>();
    final Connection db;
    final GridMaterials grid;
    int rows,images;
    ArchiveCatalog(Path site,JsonObject catalog,WorldSource world,Models m,Connection db)throws Exception{
        this(site,catalog,world,m,db,null);
    }
    ArchiveCatalog(Path site,JsonObject catalog,WorldSource world,Models m,Connection db,GridMaterials grid)throws Exception{
        this.grid=grid;this.site=site;this.world=world;this.catalog=catalog;this.db=db;models=m;
        Set<String> conflicts=new HashSet<>();
        Map<String,JsonArray> sprites=new HashMap<>(),fixed=new HashMap<>();
        Map<String,Integer> fixedIds=new HashMap<>();
        ArchiveIndex index=grid==null?null:new ArchiveIndex(site,catalog.getAsJsonArray("pages"));
        for(JsonElement page:catalog.getAsJsonArray("pages")){
            String id=page.getAsString();
            JsonArray entries=index==null?null:index.get(id,grid);
            if(entries==null){
                byte[] raw=unzip(Published.read(db,site,id));
                int n=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt();
                JsonArray full=JsonParser.parseString(new String(raw,4,n,"UTF-8")).getAsJsonArray();
                project(id,full,raw,4+n);
                entries=lookupRows(full);
                if(index!=null)index.put(id,entries,grid.get(id));
            }
            for(JsonElement e:entries){
                JsonObject r=e.getAsJsonObject();
                String name=str(r,"name",""),kind=str(r,"kind","cube");
                int i=names.size();
                if("unresolved".equals(str(r,"source","")))unresolved.add(i);
                metadata.add(r.has("meta")?r.get("meta").getAsInt():0);names.add(name);kinds.add(kind);m.rows.add(null);
                if(kind.equals("captured")&&!"forge-registry".equals(str(r,"source",""))){
                    String key=name+"#"+metadata.get(i);
                    // A replay can freeze a camera-facing sprite at the test
                    // camera angle. Only reconcile it with an independently
                    // proven billboard of the same registry state and shape.
                    if(!conflicts.contains(key)){
                        JsonArray q=singleQuad(r);
                        if(isBillboard(r)){
                            if(sprites.put(key,q)!=null)conflicts.add(key);
                            billboards.put(key,new Models.Material(i,kind));
                        }else if(q==null||!"forge".equals(str(r,"source",""))||fixed.put(key,q)!=null)
                            conflicts.add(key);
                        else fixedIds.put(key,i);
                    }
                    if("forge".equals(str(r,"source","")))
                        m.materialIds.put(r.get("digest").getAsString(),i);
                }
                if("forge-registry".equals(str(r,"source",""))){
                    registryIds.add(i);
                    known.put(name+"#"+str(r,"meta","0"),new Models.Material(i,kind,r.get("solid").getAsBoolean()));
                    m.materialIds.put(r.get("digest").getAsString(),i);
                    surfaces.put(i,summary(r));
                }else if(!kind.equals("captured")&&!kind.equals("rail")){
                    known.putIfAbsent(str(r,"derivedKey",name+"#"+str(r,"meta","0")),new Models.Material(i,kind));
                    surfaces.put(i,summary(r));
                }
            }
        }
        billboards.entrySet().removeIf(e->{
            Models.Material fallback=known.get(e.getKey());
            String key=e.getKey();
            if(fallback==null||!unresolved.contains(fallback.id)||conflicts.contains(key))return true;
            if(!fixed.containsKey(key))return false;
            if(!sameSprite(sprites.get(key),fixed.get(key)))return true;
            spriteAliases.put(fixedIds.get(key),e.getValue().id);
            return false;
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
        if(index!=null)index.save();
        m.published=this;
    }
    static JsonArray lookupRows(JsonArray full){
        JsonArray entries=new JsonArray();
        for(JsonElement e:full){
            JsonObject r=e.getAsJsonObject();
            String kind=str(r,"kind","cube"),source=str(r,"source","");
            boolean registry=source.equals("forge-registry"),capture=kind.equals("captured");
            JsonObject row=registry||(!capture&&!kind.equals("rail"))?summary(r):obj();
            for(String key:new String[]{"name","kind","meta","source","solid","derivedKey"})
                if(r.has(key))row.add(key,r.get(key));
            if(capture&&!registry&&singleQuad(r)!=null)row.add("variants",r.get("variants"));
            if(registry||(capture&&source.equals("forge")))row.addProperty("digest",hex(hash(bytes(JSON.toJson(r)))));
            entries.add(row);
        }
        return entries;
    }
    static JsonArray singleQuad(JsonObject row){
        if(!row.has("variants"))return null;
        JsonObject v=row.getAsJsonObject("variants");
        if(v.size()!=1||!v.has("0"))return null;
        JsonArray faces=v.getAsJsonArray("0");
        return faces.size()==1?faces.get(0).getAsJsonArray():null;
    }
    static boolean sameSprite(JsonArray dynamic,JsonArray fixed){
        if(fixed.size()<4||!dynamic.get(3).equals(fixed.get(3)))return false;
        JsonArray uv=dynamic.get(7).getAsJsonArray().get(1).getAsJsonArray();
        JsonArray xyz=fixed.get(2).getAsJsonArray();
        if(xyz.size()!=4)return false;
        double[] center=new double[3];
        for(int i=0;i<4;i++){
            JsonArray v=xyz.get(i).getAsJsonArray();
            for(int a=0;a<3;a++)center[a]+=v.get(a).getAsDouble()*.25;
            for(int j=0;j<i;j++)
                if(Math.abs(distance(uv,i,j,2)-distance(xyz,i,j,3))>.002)return false;
        }
        for(double c:center)if(Math.abs(c-.5)>.001)return false;
        return true;
    }
    static double distance(JsonArray points,int i,int j,int axes){
        double length=0;
        for(int a=0;a<axes;a++){
            double d=points.get(i).getAsJsonArray().get(a).getAsDouble()-points.get(j).getAsJsonArray().get(a).getAsDouble();
            length+=d*d;
        }
        return Math.sqrt(length);
    }
    static boolean isBillboard(JsonObject row){
        JsonArray q=singleQuad(row);
        if(q==null||q.size()<8||!q.get(7).isJsonArray())return false;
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
        if(world instanceof WorldSource.Legacy&&s.props.containsKey("lower"))return known.get(s.key);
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
    // RFC 1952 streams can contain consecutive gzip members. Keep the MC01
    // header, immutable rows and trailing geometry separately compressed so a
    // bulk repair need not reinflate and recompress every prior model per batch.
    // Only offsets and a content digest persist in memory. A rollback or a
    // different input automatically rebuilds the offsets.
    final Splice splice=new Splice();
    static final class Splice {
        private byte[] digest,header;
        private int rowsAt,tailAt;
        byte[] append(byte[] old,List<JsonObject> added)throws IOException{
            if(added.isEmpty())return old;
            if(header==null||!Arrays.equals(hash(old),digest))index(old);
            byte[] extra=bytes(JSON.toJson(added));
            byte[] next=header.clone();
            ByteBuffer b=ByteBuffer.wrap(next).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(4,Math.addExact(b.getInt(4),extra.length-1));
            extra[0]=',';
            ByteArrayOutputStream out=new ByteArrayOutputStream(old.length);
            out.write(gzip(next));
            int start=out.size();
            if(prefix==null)out.write(old,rowsAt,tailAt-rowsAt);
            else out.write(prefix);
            try(GZIPOutputStream zip=new GZIPOutputStream(out)){
                zip.write(extra,0,extra.length-1);
            }
            int tail=out.size();
            if(prefix==null)out.write(old,tailAt,old.length-tailAt);
            else out.write(suffix);
            byte[] result=out.toByteArray();
            header=next;rowsAt=start;tailAt=tail;digest=hash(result);
            prefix=suffix=null;
            return result;
        }
        private byte[] prefix,suffix;
        private void index(byte[] old)throws IOException{
            digest=null;
            try(InputStream in=new GZIPInputStream(new ByteArrayInputStream(old),65536)){
                byte[] head=new byte[8];new DataInputStream(in).readFully(head);
                if(head[0]!='M'||head[1]!='C'||head[2]!='0'||head[3]!='1')throw new IOException("Unsupported material archive");
                ByteArrayOutputStream rows=new ByteArrayOutputStream(old.length),tail=new ByteArrayOutputStream();
                try(GZIPOutputStream body=new GZIPOutputStream(rows,65536);
                    GZIPOutputStream rest=new GZIPOutputStream(tail,65536)){
                    byte[] buf=new byte[65536];int depth=0,n;
                    boolean quote=false,escape=false,found=false;
                    while((n=in.read(buf))!=-1){
                        if(found){rest.write(buf,0,n);continue;}
                        int i=0;
                        for(;i<n;i++){
                            int c=buf[i];
                            if(escape){escape=false;continue;}
                            if(quote&&c==92){escape=true;continue;}
                            if(c=='"')quote=!quote;
                            if(quote)continue;
                            if(c=='[')depth++;
                            if(c==']'&&--depth==1){found=true;break;}
                        }
                        body.write(buf,0,i);
                        if(found)rest.write(buf,i,n-i);
                    }
                    if(!found)throw new EOFException("Missing end of material array");
                }
                header=head;prefix=rows.toByteArray();suffix=tail.toByteArray();
            }
        }
    }
    private void project(String name,JsonArray rows,byte[] raw,int offset){
        if(grid!=null)try{grid.add(name,rows,raw,offset);}
        catch(IOException|RuntimeException bad){System.err.println("[MaiMap] Using full materials for "+name+": "+bad);}
    }
    void flush()throws Exception{
        if(rows==models.rows.size())return;
        JsonArray pages=catalog.getAsJsonArray("pages"),sprites=catalog.getAsJsonArray("sprites");
        int size=catalog.get("pageSize").getAsInt();
        for(int i=rows;i<models.rows.size();){
            int end=Math.min(models.rows.size(),(i/size+1)*size);
            JsonArray page=new JsonArray();byte[] colors=new byte[0];
            if(i%size!=0){
                byte[] raw=unzip(Published.read(db,site,pages.remove(pages.size()-1).getAsString()));
                int n=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt();
                page=JsonParser.parseString(new String(raw,4,n,"UTF-8")).getAsJsonArray();
                colors=Arrays.copyOfRange(raw,n+4,raw.length);
            }
            for(;i<end;i++)page.add(models.rows.get(i));
            byte[] json=bytes(JSON.toJson(page));
            String name=Published.put(db,"models",gzip(buffer(4+json.length+colors.length).putInt(json.length).put(json).put(colors).array()));
            pages.add(name);
            project(name,page,colors,0);
        }
        JsonArray refs;byte[] archive;
        try(Statement s=db.createStatement();ResultSet rs=s.executeQuery("SELECT materials,images FROM catalog WHERE id=1")){
            rs.next();refs=JsonParser.parseString(rs.getString(2)).getAsJsonArray();
            archive=splice.append(rs.getBytes(1),models.rows.subList(rows,models.rows.size()));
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
            sprites.add(Published.put(db,"sprites",gzip(out.toByteArray())));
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
