package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** One-time import under the map writer lock. Never used by HTTP readers. */
final class MapMigration {
    static void run(Path site)throws IOException{
        history(site);
        Path index=site.resolve("index.html"),database=Published.database(site);
        if(!Files.isRegularFile(index,LinkOption.NOFOLLOW_LINKS))return;
        if(!Files.isRegularFile(database,LinkOption.NOFOLLOW_LINKS))throw new IOException("Missing map database for "+site);
        if(MapStore.visible(site))return;
        try{
            Class.forName("org.sqlite.JDBC");
            try(Connection db=DriverManager.getConnection("jdbc:sqlite:"+database);Statement s=db.createStatement()){
                try(ResultSet r=s.executeQuery("PRAGMA application_id")){
                    if(!r.next()||r.getInt(1)!=1396790321)throw new IOException("Unrecognized map database");
                }
                JsonObject data=manifest(index);
                if(data.has("staticDemo"))throw new IOException("Static exports are read only");
                JsonObject scene=data.getAsJsonArray("scenes").get(0).getAsJsonObject();
                clean(scene);
                MapStore.init(db);
                db.setAutoCommit(false);
                try{
                    Map<String,JsonObject> tiles=new HashMap<>();
                    for(JsonElement e:scene.getAsJsonArray("tiles")){
                        JsonObject tile=e.getAsJsonObject();
                        if(tiles.put(ArchiveUpdates.key(tile),tile)!=null)throw new IOException("Duplicate tile");
                    }
                    if(!data.has("surfaceFormat")){
                        MapStore.put(db,"irregular",bytes("1"));
                        try(ResultSet r=s.executeQuery("SELECT revision FROM live_publication WHERE id=1")){
                            if(r.next()){
                                String revision=r.getString(1);
                                JsonObject patch=parse(text(unzip(Published.read(db,site,revision))));
                                patch.getAsJsonObject("tiles").entrySet().forEach(e->tiles.put(e.getKey(),e.getValue().getAsJsonObject()));
                                data.addProperty("liveRevision",revision);
                                data.add("catalogFiles",patch.get("catalogFiles"));
                                if(patch.has("wide"))scene.add("wide",patch.get("wide"));
                            }
                        }
                        s.execute("DROP TABLE IF EXISTS live_publication");
                        s.execute("DROP TABLE IF EXISTS imported_regions");
                        s.execute("UPDATE catalog SET materials=NULL WHERE id=1");
                    }
                    // Abort before retiring the old publication if the database cannot
                    // reconstruct the same detail files for every tile.
                    MapStore.tiles(db,current->{
                        JsonObject expected=tiles.get(ArchiveUpdates.key(current));
                        if(expected==null)throw new IOException("Unknown tile "+ArchiveUpdates.key(current));
                        JsonObject files=current.getAsJsonObject("files");
                        for(Map.Entry<String,JsonElement> ref:expected.getAsJsonObject("files").entrySet())
                            if(ref.getKey().matches("[0-9]+")&&!ref.getValue().equals(files.get(ref.getKey())))
                                throw new IOException("LOD mismatch at "+ArchiveUpdates.key(current));
                    });
                    try(PreparedStatement update=db.prepareStatement("UPDATE scenes SET meta=? WHERE id=?");
                        ResultSet r=s.executeQuery("SELECT id,meta FROM scenes")){
                        while(r.next()){
                            String meta=r.getString(2);
                            JsonObject t=tiles.remove(ArchiveUpdates.key(parse(meta)));
                            if(t==null)throw new IOException("Unpublished tile "+r.getInt(1));
                            String json=MapStore.metadata(t);
                            if(!json.equals(meta)){
                                update.setString(1,json);update.setInt(2,r.getInt(1));update.executeUpdate();
                            }
                        }
                    }
                    if(!tiles.isEmpty())throw new IOException("Incomplete publication");
                    for(String name:new String[]{"dimension.txt","places.json","structures.json.gz","unused.tsv"}){
                        Path f=site.resolve(name);
                        if(Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS))MapStore.put(db,name,Files.readAllBytes(f));
                    }
                    Path marker=site.resolveSibling(site.getFileName()+".world-id");
                    if(Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS))MapStore.put(db,"identity",Files.readAllBytes(marker));
                    MapStore.publish(db,data);
                    db.commit();
                }catch(Exception e){db.rollback();throw e;}
            }
        }catch(SQLException|ClassNotFoundException e){throw new IOException("Cannot migrate "+site,e);}
        retire(site,index);
        for(String name:new String[]{"dimension.txt","places.json","structures.json.gz","unused.tsv","live-revision.json","model-index-v1.bin"})
            retire(site,site.resolve(name));
        retire(site,site.resolveSibling(site.getFileName()+".world-id"));
    }
    static void history(Path site)throws IOException{
        Path dir=site.resolve("snapshots");
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))return;
        List<Path> files=new ArrayList<>();
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(dir)){
            for(Path f:stream)if(Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS)&&
                f.getFileName().toString().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}-[0-9]{2}-[0-9]{2}Z\\.(json\\.gz|html)"))files.add(f);
        }
        if(files.isEmpty())return;
        files.sort(Collections.reverseOrder());
        try(Connection c=Timeline.open(dir,true);Statement s=c.createStatement()){
            s.execute("CREATE TABLE IF NOT EXISTS frames(stamp TEXT PRIMARY KEY)");
            HistoryRow.prepare(c,site);
            HistoryDetail.schema(s);
            c.setAutoCommit(false);
            try(PreparedStatement row=c.prepareStatement(HistoryRow.INSERT);
                PreparedStatement frame=c.prepareStatement("INSERT INTO frames VALUES(?)");
                PreparedStatement has=c.prepareStatement("SELECT 1 FROM frames WHERE stamp=?")){
                try(PreparedStatement update=c.prepareStatement("UPDATE versions SET body=? WHERE k='header' AND since=?");
                    ResultSet rows=s.executeQuery("SELECT since,body FROM versions WHERE k='header'")){
                    while(rows.next()){
                        String original=HistoryRow.decode(rows.getBytes(2));
                        JsonObject data=parse(original);
                        clean(data.getAsJsonArray("scenes").get(0).getAsJsonObject());
                        String body=JSON.toJson(data);
                        if(original.equals(body))continue;
                        update.setBytes(1,HistoryRow.encode(body));update.setString(2,rows.getString(1));update.executeUpdate();
                    }
                }
                for(Path f:files){
                    String name=f.getFileName().toString();
                    if(name.endsWith(".html"))continue;
                    String date=name.substring(0,20);
                    has.setString(1,date);
                    try(ResultSet r=has.executeQuery()){if(r.next())continue;}
                    String end;
                    try(ResultSet r=s.executeQuery("SELECT min(since) FROM versions")){r.next();end=r.getString(1);}
                    if(end!=null&&date.compareTo(end)>=0)throw new IOException("Overlapping history "+date);
                    JsonObject data=parse(text(unzip(Files.readAllBytes(f))));
                    JsonObject scene=data.getAsJsonArray("scenes").get(0).getAsJsonObject();
                    clean(scene);
                    importTiles(row,"0",scene.remove("tiles").getAsJsonArray(),date,end);
                    if(scene.has("wide"))for(Map.Entry<String,JsonElement> level:scene.getAsJsonObject("wide").entrySet()){
                        importTiles(row,level.getKey(),level.getValue().getAsJsonArray(),date,end);
                        level.setValue(new JsonArray());
                    }
                    HistoryRow.insert(row,"header",date,end,JSON.toJson(data),null);
                    frame.setString(1,date);frame.executeUpdate();
                }
                c.commit();
            }catch(Exception e){c.rollback();throw e;}
        }catch(SQLException e){throw new IOException(e);}
        for(Path f:files)retire(site,f);
    }
    static void importTiles(PreparedStatement row,String level,JsonArray tiles,String date,String end)throws SQLException,IOException{
        for(JsonElement e:tiles){
            JsonObject t=e.getAsJsonObject();
            HistoryRow.insert(row,level+":"+ArchiveUpdates.key(t),date,end,JSON.toJson(t),t);
        }
    }
    static void retire(Path site,Path f)throws IOException{
        if(!Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS))return;
        Path backup=site.resolveSibling(site.getFileName()+".pre-1.1.5");
        if(Files.isSymbolicLink(backup))throw new IOException("Invalid migration directory");
        Files.createDirectories(backup);
        Files.move(f,backup.resolve(f.getFileName()));
    }
    static void clean(JsonObject scene){
        for(String k:new String[]{"predictedChunks","coreBounds","predict"})scene.remove(k);
    }
}
