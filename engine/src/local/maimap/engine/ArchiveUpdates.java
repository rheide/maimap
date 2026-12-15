package local.maimap.engine;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Live writer for published archives with irregular tile origins and captured models. */
final class ArchiveUpdates implements AutoCloseable {
    final Engine app;
    final Path site,journal;
    final JsonObject data,scene;
    final Connection db;
    final Models models;
    final ArchiveCatalog catalog;
    final WorldSource world;
    final Surface surface;
    final Map<String,Integer> ids=new HashMap<>();
    final Map<String,JsonObject> tiles=new LinkedHashMap<>();
    final Map<Long,List<JsonObject>> bins=new HashMap<>();
    final Map<String,JsonObject> delta=new HashMap<>();
    final Map<Long,int[]> fingerprints=new LinkedHashMap<Long,int[]>(256,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<Long,int[]> e){return size()>8192;}
    };
    int lastId;
    long cursor;
    String identity;
    static long key(int x,int z){return ((long)x<<32)|(z&0xffffffffL);}
    static String key(JsonObject t){return t.get("x")+","+t.get("z");}
    static int[] palette(JsonObject t){return JSON.fromJson(t.get("palette"),int[].class);}
    ArchiveUpdates(Engine app,WorldSource world,JsonObject data)throws Exception{
        this.app=app;this.world=world;this.data=data;site=app.site;
        scene=data.getAsJsonArray("scenes").get(0).getAsJsonObject();
        journal=app.bridge.resolve("updates.tsv");
        Path archive=site.resolveSibling(site.getFileName()+".sqlite");
        if(!Files.isRegularFile(archive))throw new IOException("Missing map archive "+archive);
        Class.forName("org.sqlite.JDBC");
        db=DriverManager.getConnection("jdbc:sqlite:"+archive);
        try(Statement s=db.createStatement()){
            try(ResultSet r=s.executeQuery("PRAGMA application_id")){
                if(!r.next()||r.getInt(1)!=1396790321)throw new IOException("Unrecognized map archive");
            }
            Published.init(db);
            s.execute("CREATE TABLE IF NOT EXISTS live_publication(id INTEGER PRIMARY KEY,revision TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS map_journal(id INTEGER PRIMARY KEY,source TEXT,position INTEGER)");
            try(ResultSet r=s.executeQuery("SELECT source,position FROM map_journal WHERE id=1")){
                if(r.next()){identity=r.getString(1);cursor=r.getLong(2);}
            }
            try(ResultSet r=s.executeQuery("SELECT id,json_extract(meta,'$.x'),json_extract(meta,'$.z') FROM scenes")){
                while(r.next())ids.put(r.getInt(2)+","+r.getInt(3),r.getInt(1));
            }
            try(ResultSet r=s.executeQuery("SELECT revision FROM live_publication WHERE id=1")){
                if(r.next()){
                    String revision=r.getString(1);
                    JsonObject patch=parse(text(unzip(Published.read(db,site,revision))));
                    patch.getAsJsonObject("tiles").entrySet().forEach(e->delta.put(e.getKey(),e.getValue().getAsJsonObject()));
                    if(!revision.equals(str(data,"liveRevision",""))){
                        data.addProperty("liveRevision",revision);
                        data.add("catalogFiles",patch.get("catalogFiles"));
                        if(patch.has("wide"))scene.add("wide",patch.get("wide"));
                    }
                }
            }
        }
        for(int id:ids.values())lastId=Math.max(lastId,id);
        JsonArray all=scene.getAsJsonArray("tiles");
        // A commit can precede the atomic replacement of index.html.
        Set<String> missing=new HashSet<>(delta.keySet());
        for(JsonElement e:all)missing.remove(key(e.getAsJsonObject()));
        for(String k:missing)if(ids.containsKey(k))all.add(delta.get(k));
        for(int i=0;i<all.size();i++){
            JsonObject t=all.get(i).getAsJsonObject();
            String k=key(t);
            if(!ids.containsKey(k))throw new IOException("Missing scene "+k);
            if(delta.containsKey(k)){t=delta.get(k);all.set(i,t);}
            register(t);
        }
        if(!missing.isEmpty())expandBounds();
        models=new Models(app.server,app.options.getProperty("clientJar",""),world.version);
        app.web.meshCache.warmSprites(data.getAsJsonObject("catalogFiles"));
        catalog=new ArchiveCatalog(site,data.getAsJsonObject("catalogFiles"),world,models,db,app.web.liveIndex.grid);
        surface=new Surface(world,models);
        if(world instanceof WorldSource.Legacy)surface.samples=new RenderSamples(app.bridge,models);
        data.addProperty("liveUpdates",app.live);scene.addProperty("predict",false);
        db.setAutoCommit(false);
    }
    void expandBounds(){
        int x=num(scene,"x"),z=num(scene,"z"),size=num(scene,"size");
        int left=x,top=z,right=x+size,bottom=z+size;
        for(JsonObject t:tiles.values()){
            left=Math.min(left,num(t,"x"));top=Math.min(top,num(t,"z"));
            right=Math.max(right,num(t,"x")+num(t,"width"));
            bottom=Math.max(bottom,num(t,"z")+num(t,"depth"));
        }
        if(!scene.has("home"))scene.add("home",JSON.toJsonTree(new int[]{x+size/2,z+size/2}));
        scene.addProperty("x",left);scene.addProperty("z",top);
        scene.addProperty("size",Math.max(right-left,bottom-top));
        scene.addProperty("savedOnly",true);
    }
    void register(JsonObject t){
        tiles.put(key(t),t);
        int x=num(t,"x"),z=num(t,"z");
        for(int a=x>>7;a<=(x+num(t,"width")-1)>>7;a++)
            for(int b=z>>7;b<=(z+num(t,"depth")-1)>>7;b++)
                bins.computeIfAbsent(key(a,b),v->new ArrayList<>()).add(t);
    }
    void run()throws Exception{
        System.out.println("[MaiMap] Opened "+tiles.size()+" existing tiles for saved updates in "+site);
        if(app.drain){
            while(app.stop.getCount()!=0&&consume()){}
            return;
        }
        upgradeModels();
        if(app.stop.getCount()==0)return;
        publish();
        app.ready();
        while(!app.stop.await(app.areas.pending()?100:2000,TimeUnit.MILLISECONDS)){
            app.areas.batch(app,this);
            if(app.live){poll();expandNearby();}
            if(app.predictions!=null)consume();
            app.maintain();
        }
    }
    // The archive holds already exposed faces. Retain their local palette slots
    // (including overview samples) and convert only affected faces to instances.
    void upgradeModels()throws Exception{
        // Resolve repeated missing sprites once in the catalog. Their legacy
        // cube faces can be instanced on demand without rewriting terrain.
        JsonObject manifest=data.getAsJsonObject("catalogFiles"),sprites=obj();
        for(int id:catalog.unresolved){
            Models.Material m=catalog.billboards.get(catalog.name(id)+"#"+catalog.metadata.get(id));
            if(m!=null)sprites.addProperty(""+id,m.id);
        }
        catalog.spriteAliases.forEach((from,to)->sprites.addProperty(""+from,to));
        if(!sprites.equals(manifest.get("billboards"))&&(sprites.size()>0||manifest.has("billboards"))){
            manifest.add("billboards",sprites);
            revision(Collections.emptySet());db.commit();
        }
        if(catalog.unresolved.isEmpty())return;
        Map<Integer,Models.Material> replacements=new HashMap<>();
        Set<Integer> removed=new HashSet<>();
        if(surface.samples!=null){
            Map<String,Models.Material> defaults=surface.samples.defaults();
            for(int id:catalog.unresolved){
                String name=catalog.name(id),key=name+"#"+catalog.metadata.get(id);
                if(unregistered(name,((WorldSource.Legacy)world).ids))removed.add(id);
                Models.Material fallback=defaults.get(key);
                if(fallback!=null&&!catalog.billboards.containsKey(key)){
                    replacements.put(id,fallback);
                    Models.Material current=catalog.known.get(key);
                    if(current==null||catalog.unresolved.contains(current.id))catalog.known.put(key,fallback);
                }
            }
        }
        Set<String> changed=new LinkedHashSet<>();
        for(JsonObject t:tiles.values()){
            if(app.stop.getCount()==0){db.rollback();return;}
            int[] ids=palette(t);
            boolean dirty=false;
            BitSet instances=new BitSet();
            for(int i=0;i<ids.length;i++){
                int id=ids[i];
                if(!catalog.unresolved.contains(id))continue;
                if(removed.contains(id)){ids[i]=-1;dirty=true;continue;}
                String name=catalog.name(id);
                if(!replacements.containsKey(id)&&models.registry!=null&&!name.startsWith("minecraft:"))
                    replacements.put(id,models.registry.find(name,catalog.metadata.get(id)));
                Models.Material m=replacements.get(id);
                if(m==null)continue;
                ids[i]=m.id;dirty=true;
                if(m.model)instances.set(i);
            }
            if(!dirty)continue;
            // Preserve local indices where possible. Air has no palette slot.
            Map<Integer,Integer> unique=new LinkedHashMap<>();
            int[] remap=new int[ids.length];
            for(int i=0;i<ids.length;i++)
                remap[i]=ids[i]<0?-1:unique.computeIfAbsent(ids[i],k->unique.size());
            boolean compact=unique.size()!=ids.length;
            int sceneId=this.ids.get(key(t));
            JsonObject files=t.getAsJsonObject("files");
            if(!instances.isEmpty()||compact){
                boolean shared=files.get("1").equals(files.get("structure"));
                byte[] body=upgradeDetail(files,"1",instances,remap);
                if(body!=null){
                    byte[] digest=hash(body);
                    sql("UPDATE scenes SET hash=? WHERE id=?",digest,sceneId);
                }
                if(shared)files.add("structure",files.get("1"));
                else if(files.has("structure"))upgradeDetail(files,"structure",instances,remap);
            }
            if(compact){
                if(t.has("rails"))for(JsonElement rail:t.getAsJsonArray("rails")){
                    JsonArray r=rail.getAsJsonArray();
                    r.set(3,new JsonPrimitive(remap[r.get(3).getAsInt()]));
                }
                for(String layer:new ArrayList<>(files.keySet())){
                    if(!layer.matches("[0-9]+")||layer.equals("1"))continue;
                    byte[] raw=unzip(Published.read(db,site,str(files,layer,"")));
                    raw=remapGrid(raw,remap);
                    if(raw==null)continue;
                    byte[] body=gzip(raw),digest=hash(body);
                    files.addProperty(layer,Published.put(db,"lod-"+layer,body,digest));
                    sql("UPDATE lods SET hash=? WHERE scene=? AND step=?",digest,sceneId,Integer.parseInt(layer));
                }
            }
            t.add("palette",JSON.toJsonTree(unique.keySet()));
            saveMeta(t,sceneId);delta.put(key(t),t);changed.add(key(t));
            if(changed.size()>=256){publishUpgrades(changed);changed.clear();}
        }
        if(!changed.isEmpty())publishUpgrades(changed);
    }
    void publishUpgrades(Set<String> changed)throws Exception{
        revision(changed);db.commit();
        System.out.println("[MaiMap] Applied Forge models to "+changed.size()+" archive tiles");
    }
    static boolean unregistered(String name,Map<Integer,String> ids){
        if(!name.matches("unknown:(id|block)_[0-9]{1,5}"))return false;
        int id=Integer.parseInt(name.substring(name.indexOf('_')+1));
        return id<=65535&&!ids.containsKey(id);
    }
    static byte[] remapGrid(byte[] raw,int[] remap)throws IOException{
        if(raw.length<3||raw[0]!='L'||raw[2]==0)throw new IOException("Expected legacy LOD grid");
        ByteBuffer grid=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        boolean changed=false;
        int stride=raw[2]&255,n=((raw[1]&255)+stride-1)/stride,end=3+5*n*n;
        if(end>raw.length||(raw.length-end)%9!=0)throw new IOException("Invalid overview bands");
        for(int i=3;i<end;i+=5){
            int old=grid.getShort(i+1)&65535;
            if(old==0)continue;
            int next=remap[old-1]+1;
            if(old==next)continue;
            if(next==0)Arrays.fill(raw,i,i+5,(byte)0);
            else grid.putShort(i+1,(short)next);
            changed=true;
        }
        // Optional facade bands carry a zero-based index, unlike the grid.
        int out=end;
        for(int i=end;i<raw.length;i+=9){
            int old=grid.getShort(i+5)&65535,next=remap[old];
            if(next<0)continue;
            if(out!=i)System.arraycopy(raw,i,raw,out,9);
            if(old!=next){grid.putShort(out+5,(short)next);changed=true;}
            out+=9;
        }
        return out!=raw.length?Arrays.copyOf(raw,out):changed?raw:null;
    }
    byte[] upgradeDetail(JsonObject files,String layer,BitSet instances,int[] remap)throws IOException{
        List<int[]> rows=Detail.read(unzip(Published.read(db,site,str(files,layer,""))));
        boolean changed=convertInstances(rows,instances);
        changed|=rows.removeIf(r->remap[r[6]]<0);
        for(int[] r:rows){
            int id=remap[r[6]];
            if(r[6]!=id){r[6]=id;changed=true;}
        }
        if(!changed)return null;
        byte[] body=legacyRows(Tile.rawDetail(rows));
        files.addProperty(layer,Published.put(db,layer.equals("1")?"lod-1":"structure",body));
        return body;
    }
    static boolean convertInstances(List<int[]> rows,BitSet instances){
        Set<Integer> seen=new HashSet<>();
        List<int[]> added=new ArrayList<>();
        boolean changed=rows.removeIf(r->{
            if(!instances.get(r[6]))return false;
            int f=r[3];
            for(int j=0;j<r[5];j++)for(int i=0;i<r[4];i++){
                int[] v={r[0]+(f<2?0:i),r[1]+(f==2||f==3?0:j),r[2]+(f<2?i:f<4?j:0),6,1,1,r[6],0};
                if(seen.add(pos(v)))added.add(v);
            }
            return true;
        });
        rows.addAll(added);
        return changed;
    }
    void publish()throws IOException{
        publishIndex(site.resolve("index.html"),app.template,data);
        app.publication=data;app.archive=db;
        if(app.history.enabled)app.history.timeline.publish(data,tiles.values());
        if(data.has("liveRevision"))atomic(site.resolve("live-revision.json"),bytes(JSON.toJson(obj("revision",data.get("liveRevision")))));
    }
    void sql(String query,Object... args)throws SQLException{
        try(PreparedStatement p=db.prepareStatement(query)){
            for(int i=0;i<args.length;i++)p.setObject(i+1,args[i]);p.executeUpdate();
        }
    }
    // Use the previous writer's cursor on first attachment so only outstanding saves replay.
    void seek()throws Exception{
        String id=JournalRotation.identity(journal);
        if(id.equals(identity)&&Files.size(journal)>=cursor)return;
        Path offsets=site.resolveSibling(site.getFileName()+".live.sqlite");
        cursor=0;
        if(identity==null&&!id.startsWith(JournalRotation.HEADER)&&Files.exists(offsets)&&journal.getFileSystem().supportedFileAttributeViews().contains("unix")){
            try(Connection old=DriverManager.getConnection("jdbc:sqlite:file:"+offsets+"?mode=ro");
                PreparedStatement s=old.prepareStatement("SELECT offset FROM journal_offsets WHERE inode=?")){
                s.setLong(1,(Long)Files.getAttribute(journal,"unix:ino"));
                try(ResultSet r=s.executeQuery()){if(r.next()&&r.getLong(1)<=Files.size(journal))cursor=r.getLong(1);}
            }catch(SQLException missing){System.err.println("[MaiMap] Starting at journal origin: "+missing);}
        }
        identity=id;
    }
    void poll()throws Exception{
        if(!Files.isRegularFile(journal))return;
        seek();
        if(app.rotation.retire(journal,identity,cursor))return;
        Map<Long,Long> pending=new LinkedHashMap<>();
        long end=cursor,now=System.currentTimeMillis();
        try(RandomAccessFile f=new RandomAccessFile(journal.toFile(),"r")){
            f.seek(cursor);
            for(int i=0;i<8192&&pending.size()<128;i++){
                String line=f.readLine();if(line==null)break;
                long next=f.getFilePointer();f.seek(next-1);if(f.read()!='\n')break;
                String[] fields=line.split("\t");
                if(fields.length>=4&&fields[1].equals("0"))try{
                    long stamp=Long.parseLong(fields[0]);
                    int x=Integer.parseInt(fields[2]),z=Integer.parseInt(fields[3]);
                    if(now-stamp<1200)break;
                    long saved=Anvil.timestamp(world.path,x,z);
                    if(saved<stamp&&now-stamp<20000)break;
                    if(saved>0)pending.merge(key(x,z),stamp,Math::min);
                }catch(NumberFormatException ignored){}
                end=next;
            }
        }
        if(end==cursor)return;
        Map<String,BitSet> dirty=new LinkedHashMap<>();
        Map<Long,WorldSource.Chunk> chunks=new HashMap<>();
        for(long k:pending.keySet()){
            int cx=(int)(k>>32),cz=(int)k;
            WorldSource.Chunk chunk;
            try{chunk=world.read(cx,cz);}catch(IOException e){fingerprints.clear();System.err.println("[MaiMap] Retrying saved region: "+e);return;}
            if(chunk==null)continue;
            chunks.put(k,chunk);
            int[] hashes=new int[256];
            // Tile renderers can change without any state or metadata change.
            if(surface.samples!=null){
                if(pending.get(k)==0){
                    surface.samples.invalidate(cx,cz);
                    fingerprints.remove(k);
                }
                Path file=surface.samples.folder.resolve(cx+"_"+cz+".json.gz");
                if(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))
                    Arrays.fill(hashes,Files.getLastModifiedTime(file).toInstant().hashCode());
            }
            for(Map.Entry<Integer,WorldSource.Section> e:chunk.sections.entrySet()){
                WorldSource.State[] states=e.getValue().blocks;
                for(int j=0;j<states.length;j++)if(states[j]!=null){
                    int column=j&255;
                    hashes[column]=31*hashes[column]+states[j].key.hashCode()+((e.getKey()*16+(j>>8))*65537);
                }
            }
            int[] last=fingerprints.put(k,hashes);
            for(int i=0;i<256;i++){
                if(last!=null&&last[i]==hashes[i])continue;
                int x=cx*16+(i&15),z=cz*16+(i>>4);
                for(JsonObject t:bins.getOrDefault(key(x>>7,z>>7),Collections.emptyList())){
                    int a=x-num(t,"x"),b=z-num(t,"z");
                    if(a>=0&&b>=0&&a<num(t,"width")&&b<num(t,"depth"))
                        dirty.computeIfAbsent(key(t),v->new BitSet()).set(a+b*128);
                }
            }
        }
        Set<String> changed=new LinkedHashSet<>();
        for(Map.Entry<String,BitSet> e:dirty.entrySet()){
            if(app.stop.getCount()==0)return;
            String k=e.getKey();JsonObject t=tiles.get(k);
            if(update(t,e.getValue(),chunks)){changed.add(k);delta.put(k,t);}
        }
        if(!changed.isEmpty())revision(changed);
        sql("INSERT OR REPLACE INTO map_journal VALUES(1,?,?)",identity,end);
        db.commit();cursor=end;
        if(!changed.isEmpty()){
            publish();
            System.out.println("[MaiMap] Published "+changed.size()+" changed tiles "+data.get("liveRevision"));
        }
    }
    void flushCatalog()throws Exception{
        catalog.flush();
        if(surface.samples!=null)surface.samples.pendingFaces=0;
    }
    void revision(Set<String> changed)throws Exception{
        flushCatalog();
        if(app.history.enabled)for(String k:changed)app.history.timeline.edited(0,tiles.get(k),false);
        if(!changed.isEmpty()&&scene.has("wide"))new WideUpdate(this).refresh(changed);
        JsonObject patch=obj("tiles",delta,"catalogFiles",data.get("catalogFiles"));
        if(scene.has("wide"))patch.add("wide",scene.get("wide"));
        byte[] body=bytes(JSON.toJson(patch));
        String revision="live-"+hex(hash(body))+".json.gz";
        Published.revision(db,revision,gzip(body));
        sql("INSERT OR REPLACE INTO live_publication VALUES(1,?)",revision);
        data.addProperty("liveRevision",revision);
    }
    // Existing irregular tiles may contain captured models. Fill only uncovered rectangles.
    static List<int[]> subtract(List<int[]> areas,JsonObject t){
        List<int[]> out=new ArrayList<>();
        for(int[] a:areas){
            int x=num(t,"x"),z=num(t,"z");
            int l=Math.max(x,a[0]),r=Math.min(x+num(t,"width"),a[2]);
            int u=Math.max(z,a[1]),b=Math.min(z+num(t,"depth"),a[3]);
            if(r<=l||b<=u){out.add(a);continue;}
            if(a[0]<l)out.add(new int[]{a[0],a[1],l,a[3]});
            if(a[2]>r)out.add(new int[]{r,a[1],a[2],a[3]});
            if(a[1]<u)out.add(new int[]{l,a[1],r,u});
            if(a[3]>b)out.add(new int[]{l,b,r,a[3]});
        }
        return out;
    }
    void expandNearby()throws Exception{
        Nearby around=app.nearby;
        if(!around.refresh(0,0))return;
        Set<String> changed=new LinkedHashSet<>();
        Iterator<Long> it=around.pending.iterator();
        for(int n=0;n<128&&changed.size()<8&&it.hasNext()&&app.stop.getCount()!=0;n++){
            long k=it.next();it.remove();
            fillCell((int)(k>>32),(int)k,changed,null);
        }
        publishChanges(changed);
    }
    void fillCell(int x,int z,Set<String> changed,AreaRender.Job job)throws Exception{
        Nearby around=app.nearby;
        List<int[]> gaps=Collections.singletonList(new int[]{x,z,x+128,z+128});
        for(JsonObject old:bins.getOrDefault(key(x>>7,z>>7),Collections.emptyList()))
            gaps=subtract(gaps,old);
        if(gaps.isEmpty())return;
        Tile real;
        try{
            for(int j=z;j<z+128&&!gaps.isEmpty();j+=16)for(int i=x;i<x+128;i+=16)
                if(!around.saved(i>>4,j>>4))gaps=subtract(gaps,obj("x",i,"z",j,"width",16,"depth",16));
            if(gaps.isEmpty())return;
            real=surface.extract(x,z,128,128);
        }catch(IOException e){
            AreaRender.readFailure(job,x,z,e);
            return;
        }
        if(real!=null)insertAreas(gaps,real,changed);
    }
    void publishChanges(Set<String> changed)throws Exception{
        if(!changed.isEmpty()){
            expandBounds();revision(changed);db.commit();publish();
        }
    }
    void insertAreas(List<int[]> areas,Tile source,Set<String> changed)throws Exception{
        for(int[] r:areas){
            Tile piece=new Tile(r[0],r[1],r[2]-r[0],r[3]-r[1]);
            Predictions.fill(piece,source);
            if(!piece.rows.isEmpty())insert(piece,changed);
        }
    }
    boolean consume()throws Exception{
        Path file=app.predictions.next();if(file==null)return false;
        Set<String> changed=new LinkedHashSet<>();
        app.predictions.read(file,models,t->{
            List<int[]> areas=Collections.singletonList(new int[]{t.x,t.z,t.x+t.width,t.z+t.depth});
            for(int a=t.x>>7;a<=(t.x+t.width-1)>>7;a++)
                for(int b=t.z>>7;b<=(t.z+t.depth-1)>>7;b++)
                    for(JsonObject old:bins.getOrDefault(key(a,b),Collections.emptyList()))
                        areas=subtract(areas,old);
            if(areas.isEmpty())return;
            Tile real=surface.extract(t.x,t.z,t.width,t.depth);
            if(real!=null){Predictions.fill(real,t);t=real;}
            insertAreas(areas,t,changed);
        });
        if(!changed.isEmpty()){
            expandBounds();
            revision(changed);
            db.commit();
        }
        publish();
        app.overlays();
        Predictions.finish(file);
        return true;
    }
    void insert(Tile tile,Set<String> changed)throws Exception{
        int id=++lastId;
        tile.encode();
        JsonObject meta=tile.metadata(),files=obj();
        BitSet full=new BitSet();full.set(0,128*128);
        for(Map.Entry<Integer,byte[]> e:tile.levels.entrySet()){
            int step=e.getKey();
            byte[] body;
            if(step==1)body=legacyDetail(e.getValue());
            else{
                byte[] grid=new byte[3+5*(128/step)*(128/step)];
                grid[0]='L';grid[1]=(byte)128;grid[2]=(byte)step;
                body=overlay(grid,unzip(e.getValue()),full,step);
            }
            byte[] digest=hash(body);
            files.addProperty(""+step,Published.put(db,"lod-"+step,body,digest));
            if(step==1)sql("INSERT INTO scenes VALUES(?,?,?)",id,JSON.toJson(meta),digest);
            else sql("INSERT INTO lods VALUES(?,?,?)",id,step,digest);
        }
        meta.add("files",files);
        meta.addProperty("liveVersion",hex(hash(bytes(JSON.toJson(meta)))));
        String k=key(meta);
        ids.put(k,id);register(meta);delta.put(k,meta);changed.add(k);
        scene.getAsJsonArray("tiles").add(meta);
    }
    public void close()throws Exception{
        try{db.rollback();}finally{db.close();models.close();}
    }

    static int pos(int[] r){return r[1]*16384+r[2]*128+r[0];}
    boolean rebuild(JsonObject t,AreaRender.Job job)throws Exception{
        return update(t,new BitSet(),Collections.emptyMap(),job);
    }
    boolean update(JsonObject t,BitSet mask,Map<Long,WorldSource.Chunk> chunks)throws Exception{
        return update(t,mask,chunks,null);
    }
    private boolean update(JsonObject t,BitSet mask,Map<Long,WorldSource.Chunk> chunks,AreaRender.Job job)throws Exception{
        int x=num(t,"x"),z=num(t,"z"),w=num(t,"width"),d=num(t,"depth");
        Tile fresh;
        int[] palette=palette(t);
        try{fresh=surface.extract(x,z,w,d,TrackPlacements.read(t,palette,catalog));}
        catch(IOException e){
            if(job==null)throw e;
            AreaRender.readFailure(job,x,z,e);
            return false;
        }
        if(fresh==null)return false;
        JsonObject files=t.getAsJsonObject("files");
        Tile old=new Tile(x,z,w,d);
        for(int m:palette)old.palette.put(m,old.palette.size());
        Detail.expand(Detail.read(unzip(Published.read(db,site,str(files,"1","")))),old,0,0,palette);
        int[] next=fresh.palette.keySet().stream().mapToInt(Integer::intValue).toArray();
        Map<Integer,int[]> before=new HashMap<>();
        BitSet changed=new BitSet();
        // A manual refresh replaces only columns backed by a saved chunk.
        if(job!=null){
            for(int c=0;c<fresh.covered.length;c++)if(fresh.covered[c])changed.set(c);
        }
        for(int[] r:old.rows){
            int c=pos(r)&16383;
            if(before.put(pos(r),r)!=null||!mask.get(c)||!fresh.covered[c])continue;
            int wx=x+r[0],wz=z+r[2];
            WorldSource.Chunk chunk=chunks.get(key(wx>>4,wz>>4));
            WorldSource.Section section=chunk.sections.get(r[1]>>4);
            WorldSource.State actual=section==null?null:section.blocks[((r[1]&15)<<8)|((wz&15)<<4)|(wx&15)];
            int m=palette[r[6]];
            if(actual==null||!catalog.name(m).equals(catalog.name(actual))){
                changed.set(c);continue;
            }
            Integer observed=fresh.observed.get(pos(r));
            if(observed!=null){
                if(observed!=m)changed.set(c);
                continue;
            }
            Models.Material known=catalog.find(actual);
            if(known!=null&&m!=known.id&&!matches(m,known.id))changed.set(c);
        }
        for(int[] r:fresh.rows){
            int c=pos(r)&16383;if(!mask.get(c)||before.containsKey(pos(r))||catalog.unresolved.contains(next[r[6]]))continue;
            // New placements above the exposed surface, or in an open span.
            if(fresh.observed.containsKey(pos(r))||r[1]>old.heights[c]||r[3]==2&&r[1]>0&&before.containsKey(pos(r)-16384))changed.set(c);
        }
        if(changed.isEmpty())return false;
        BitSet patch=new BitSet();
        for(int c=changed.nextSetBit(0);c>=0;c=changed.nextSetBit(c+1)){
            int a=c%128,b=c/128;
            for(int j=Math.max(0,b-1);j<=Math.min(d-1,b+1);j++)
                for(int i=Math.max(0,a-1);i<=Math.min(w-1,a+1);i++)if(fresh.covered[i+j*128])patch.set(i+j*128);
        }
        Tile merged=new Tile(x,z,w,d);
        merged.palette.putAll(old.palette);
        Arrays.fill(merged.covered,true);
        Set<Integer> visible=new HashSet<>();
        for(int[] r:fresh.rows)visible.add(pos(r));
        for(int[] r:old.rows){
            int c=pos(r)&16383;
            if(!patch.get(c)||(!changed.get(c)&&r[3]==6&&!visible.contains(pos(r))))copy(merged,r,palette[r[6]],r[7]);
        }
        Set<Integer> retained=new HashSet<>();
        for(int[] r:fresh.rows){
            int c=pos(r)&16383;if(!patch.get(c))continue;
            int m=next[r[6]],aux=r[7];
            if(catalog.unresolved.contains(m)&&!before.containsKey(pos(r)))continue;
            int[] prior=before.get(pos(r));
            if(prior!=null&&!fresh.observed.containsKey(pos(r))&&matches(palette[prior[6]],m)){
                int original=palette[prior[6]];
                String kind=catalog.kind(original);
                if(kind.equals("captured")||kind.equals("rail")||kind.equals("space glass")){
                    if(retained.add(pos(r)))copy(merged,prior,original,prior[7]);
                    continue;
                }
                m=original;
                if(!kind.equals("pane")&&!kind.equals("fence")&&!kind.equals("wall"))aux=prior[7];
            }
            copy(merged,r,m,aux);
        }
        saveMerged(t,merged,patch,fresh);
        return true;
    }
    void saveMerged(JsonObject t,Tile merged,BitSet patch,Tile fresh)throws Exception{
        JsonObject files=t.getAsJsonObject("files");
        if(merged.rows.isEmpty()){merged.min=0;merged.max=0;}
        JsonArray rails=new JsonArray();
        int[] mergedIds=merged.palette.keySet().stream().mapToInt(Integer::intValue).toArray();
        for(int[] r:merged.rows)if(r[3]==6&&catalog.kind(mergedIds[r[6]]).equals("rail"))
            rails.add(JSON.toJsonTree(new int[]{r[0],r[1],r[2],r[6]}));
        if(rails.size()>0)t.add("rails",rails);else t.remove("rails");
        t.add("palette",JSON.toJsonTree(mergedIds));t.addProperty("ymin",merged.min);t.addProperty("ymax",merged.max+1);
        // The track pass owns these instances. Sample the ground beneath
        // them for coarse terrain instead of extruding a placeholder.
        if(rails.size()>0)merged.resampleTops(slot->catalog.kind(mergedIds[slot]).equals("rail"));
        merged.encode();
        int id=ids.get(key(t));
        for(Map.Entry<Integer,byte[]> e:merged.levels.entrySet()){
            int step=e.getKey();byte[] body=e.getValue();
            if(step==1)body=legacyDetail(body);
            else body=overlay(unzip(Published.read(db,site,str(files,""+step,""))),unzip(body),patch,step);
            byte[] digest=hash(body);
            files.addProperty(""+step,Published.put(db,"lod-"+step,body,digest));
            if(step==1)sql("UPDATE scenes SET hash=? WHERE id=?",digest,id);
            else sql("INSERT OR REPLACE INTO lods VALUES(?,?,?)",id,step,digest);
        }
        // Opening hints select detail, never fabricate geometry. Preserve older
        // hints in partially refreshed tiles and include newly exposed spans.
        if(!fresh.spans.isEmpty()){
            if(t.has("openSpans"))for(JsonElement entry:t.getAsJsonArray("openSpans")){
                JsonArray r=entry.getAsJsonArray();
                int key=r.get(0).getAsInt()/16+r.get(1).getAsInt()/16*8;
                fresh.spans.merge(key,r.get(2).getAsInt(),Math::max);
            }
            t.add("openSpans",fresh.metadata().get("openSpans"));
        }
        if(files.has("structure"))files.add("structure",files.get("1"));
        saveMeta(t,id);
        // Keep transient geometry bounded even when a single batch covers
        // many dense tiles. The surrounding transaction stays atomic.
        if(surface.samples!=null&&surface.samples.pendingFaces>=32768)flushCatalog();
    }
    void saveMeta(JsonObject t,int id)throws SQLException{
        t.remove("liveVersion");
        t.addProperty("liveVersion",hex(hash(bytes(JSON.toJson(t)))));
        JsonObject meta=t.deepCopy();meta.remove("files");meta.remove("layered");
        sql("UPDATE scenes SET meta=? WHERE id=?",JSON.toJson(meta),id);
    }
    boolean matches(int a,int b){
        if(a==b)return true;
        if(catalog.registryIds.contains(a))return false;
        if(!catalog.name(a).equals(catalog.name(b)))return false;
        String kind=catalog.kind(a);
        return kind.equals("rail")||kind.equals("captured");
    }
    static void copy(Tile target,int[] r,int m,int aux){target.face(r[0],r[1],r[2],r[3],m,aux);}
    static byte[] legacyDetail(byte[] body)throws IOException{
        return legacyRows(unzip(body));
    }
    static byte[] legacyRows(byte[] raw)throws IOException{
        int n=(raw.length-1)/15;
        byte[] result=new byte[n*10+1];result[0]='S';
        int j=1;
        for(int i:new int[]{0,1,5,6,7,8,9,10,13,14}){
            System.arraycopy(raw,1+i*n,result,j,n);j+=n;
        }
        for(int i:new int[]{2,3,4,11,12})for(int k=1+i*n;k<=n+i*n;k++)
            if(raw[k]!=0)throw new IOException("Archive cannot encode signed height or large palette");
        return gzip(result);
    }
    static byte[] overlay(byte[] old,byte[] grid,BitSet mask,int step)throws IOException{
        if(old[0]!='L')throw new IOException("Expected legacy LOD grid");
        ByteBuffer b=ByteBuffer.wrap(old).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer g=ByteBuffer.wrap(grid).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=mask.nextSetBit(0);i>=0;i=mask.nextSetBit(i+1)){
            int cell=i%128/step+i/128/step*(128/step),p=3+cell*5,q=3+cell*10;
            b.put(p,g.get(q));b.putShort(p+1,(short)g.getInt(q+4));b.putShort(p+3,g.getShort(q+8));
        }
        return gzip(old);
    }
}
