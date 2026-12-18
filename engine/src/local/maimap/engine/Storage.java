package local.maimap.engine;

import java.io.*;
import java.sql.*;
import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** The coordinator owns the only JDBC connection. Terrain and published names commit together. */
final class Storage implements AutoCloseable {
    final Path site;
    Timeline timeline;
    final Connection db;
    final Models models;
    final TreeMap<Integer,JsonObject> tiles=new TreeMap<>();
    JsonObject settings;
    Storage(Path site,Models models,JsonObject defaults)throws Exception{
        this.site=site;this.models=models;
        Path file=site.resolveSibling(site.getFileName()+".sqlite");
        boolean existing=Files.exists(file);
        Class.forName("org.sqlite.JDBC");
        db=DriverManager.getConnection("jdbc:sqlite:"+file);
        try(Statement s=db.createStatement()){
            s.execute("PRAGMA foreign_keys=ON");
            Published.init(db);
            if(existing&&hasSchema(db)){
                try(ResultSet r=s.executeQuery("PRAGMA application_id")){
                    if(!r.next()||r.getInt(1)!=1396790321)throw new IOException("Unknown database");
                }
                try(ResultSet r=s.executeQuery("SELECT settings FROM map_state")){
                    if(!r.next())throw new IOException("Missing map settings");
                    settings=parse(r.getString(1));
                    if(!settings.get("world").equals(defaults.get("world")))throw new IOException("Different save. Use a fresh dataDir.");
                }
                restore(s);
            }else{
                settings=defaults;
                db.setAutoCommit(false);
                s.execute("PRAGMA application_id=1396790321");
                s.execute("CREATE TABLE scenes(id INTEGER PRIMARY KEY,meta TEXT NOT NULL,hash BLOB REFERENCES blobs)");
                s.execute("CREATE TABLE lods(scene INTEGER REFERENCES scenes,step INTEGER,hash BLOB REFERENCES blobs,PRIMARY KEY(scene,step))");
                s.execute("CREATE TABLE catalog(id INTEGER PRIMARY KEY,materials TEXT,images TEXT)");
                s.execute("CREATE INDEX scene_body ON scenes(hash)");
                s.execute("CREATE INDEX lod_body ON lods(hash)");
                s.execute("CREATE TABLE map_state(settings TEXT)");
                sql("INSERT INTO map_state VALUES(?)",JSON.toJson(settings));
                db.commit();
            }
        }
        db.setAutoCommit(false);
    }
    static boolean hasSchema(Connection c)throws SQLException{
        try(Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='scenes'")){return r.next();}
    }
    void restore(Statement s)throws Exception{
        try(ResultSet r=s.executeQuery("SELECT id,meta,hash FROM scenes")){
            while(r.next()){
                JsonObject t=parse(r.getString(2));
                t.add("files",obj("1",name(1,r.getBytes(3))));
                tiles.put(r.getInt(1),t);
            }
        }
        try(ResultSet r=s.executeQuery("SELECT scene,step,hash FROM lods")){
            while(r.next())tiles.get(r.getInt(1)).getAsJsonObject("files").addProperty(r.getString(2),name(r.getInt(2),r.getBytes(3)));
        }
        try(ResultSet r=s.executeQuery("SELECT materials,images FROM catalog WHERE id=1")){
            if(!r.next())return;
            for(JsonElement row:JsonParser.parseString(r.getString(1)).getAsJsonArray()){
                String key=JSON.toJson(row);
                if(str(row.getAsJsonObject(),"source","").startsWith("forge"))key=hex(hash(bytes(key)));
                models.materialIds.put(key,models.rows.size());
                models.rows.add(row.getAsJsonObject());
            }
            try(PreparedStatement p=db.prepareStatement("SELECT body FROM blobs WHERE hash=?")){
                for(JsonElement item:JsonParser.parseString(r.getString(2)).getAsJsonArray()){
                    JsonArray ref=item.getAsJsonArray();
                    String key=ref.get(1).getAsString();
                    byte[] digest=new byte[32];
                    for(int i=0;i<32;i++)digest[i]=(byte)Integer.parseInt(key.substring(i*2,i*2+2),16);
                    p.setBytes(1,digest);
                    try(ResultSet b=p.executeQuery()){
                        if(!b.next())throw new IOException("Missing sprite");
                        models.spriteIds.put(key,models.images.size());
                        models.names.add(ref.get(0).getAsString());models.images.add(b.getBytes(1));
                    }
                }
            }
        }
    }
    static String name(int step,byte[] hash){return "lod-"+step+"-"+hex(hash)+".bin.gz";}
    void sql(String query,Object... args)throws SQLException{
        try(PreparedStatement s=db.prepareStatement(query)){
            for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);
            s.executeUpdate();
        }
    }
    byte[] put(byte[] body)throws SQLException{
        byte[] key=hash(body);
        sql("INSERT OR IGNORE INTO blobs VALUES(?,?)",key,body);
        return key;
    }
    void save(int id,Tile t)throws Exception{
        sql("DELETE FROM lods WHERE scene=?",id);
        sql("DELETE FROM scenes WHERE id=?",id);
        if(timeline!=null&&tiles.containsKey(id))timeline.edited(0,tiles.get(id),true);
        if(t==null){tiles.remove(id);return;}
        JsonObject meta=t.metadata(),files=obj();
        for(Map.Entry<Integer,byte[]> level:t.levels.entrySet()){
            int step=level.getKey();
            byte[] key=hash(level.getValue());
            files.addProperty(""+step,Published.put(db,"lod-"+step,level.getValue(),key));
            if(step==1)sql("INSERT INTO scenes VALUES(?,?,?)",id,JSON.toJson(meta),key);
            else sql("INSERT INTO lods VALUES(?,?,?)",id,step,key);
        }
        meta.add("files",files);
        meta.addProperty("liveVersion",hex(hash(bytes(JSON.toJson(meta)))));
        MapStore.metadata(db,id,meta);
        tiles.put(id,meta);
        if(timeline!=null)timeline.edited(0,meta,false);
    }
    JsonObject commit()throws Exception{
        JsonObject files=catalog();db.commit();return files;
    }
    JsonObject catalog()throws Exception{
        List<String> pages=new ArrayList<>(),sprites=new ArrayList<>();
        List<String[]> refs=new ArrayList<>();
        for(int i=0;i<models.rows.size();i+=512){
            byte[] json=bytes(JSON.toJson(models.rows.subList(i,Math.min(i+512,models.rows.size()))));
            pages.add(Published.put(db,"models",gzip(buffer(4+json.length).putInt(json.length).put(json).array())));
        }
        for(int i=0;i<models.images.size();i+=64){
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            for(int j=i;j<Math.min(i+64,models.images.size());j++){
                byte[] png=models.images.get(j);
                out.write(buffer(4).putInt(png.length).array());out.write(png);
                refs.add(new String[]{models.names.get(j),hex(put(png))});
            }
            sprites.add(Published.put(db,"sprites",gzip(out.toByteArray())));
        }
        sql("INSERT OR REPLACE INTO catalog VALUES(1,?,?)",JSON.toJson(models.rows),JSON.toJson(refs));
        sql("UPDATE map_state SET settings=?",JSON.toJson(settings));
        return obj("pageSize",512,"pages",pages,"sprites",sprites,"imageCount",models.images.size(),"rgba",false);
    }
    public void close()throws SQLException{try{db.rollback();}finally{db.close();}}
}
