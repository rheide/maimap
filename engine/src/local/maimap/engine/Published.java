package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import static local.maimap.engine.IO.*;

/** Only names explicitly published by the map writer are accessible over HTTP.
 * A terrain URL and its scene reference share the very same compressed blob. */
final class Published {
    private static final String LOOKUP="SELECT body FROM published JOIN blobs USING(hash) WHERE name=?";
    private static final String REVISION="SELECT body FROM revisions WHERE name=?";
    static Path database(Path site){return site.resolveSibling(site.getFileName()+".sqlite");}

    static void init(Connection db)throws SQLException{
        try(Statement s=db.createStatement()){
            s.execute("PRAGMA busy_timeout=30000");
            s.execute("PRAGMA journal_mode=WAL");
            s.getResultSet().close();
            MapStore.init(db);
            s.execute("CREATE TABLE IF NOT EXISTS blobs(hash BLOB PRIMARY KEY,body BLOB NOT NULL) WITHOUT ROWID");
            s.execute("CREATE TABLE IF NOT EXISTS published(name TEXT PRIMARY KEY,hash BLOB NOT NULL REFERENCES blobs) WITHOUT ROWID");
            s.execute("CREATE TABLE IF NOT EXISTS revisions(name TEXT UNIQUE NOT NULL,body BLOB NOT NULL)");
        }
    }
    static String put(Connection db,String prefix,byte[] body)throws IOException{
        return put(db,prefix,body,hash(body));
    }
    static String put(Connection db,String prefix,byte[] body,byte[] digest)throws IOException{
        String name=prefix+"-"+hex(digest)+".bin.gz";
        try(PreparedStatement b=db.prepareStatement("INSERT OR IGNORE INTO blobs VALUES(?,?)");
            PreparedStatement p=db.prepareStatement("INSERT OR IGNORE INTO published VALUES(?,?)")){
            b.setBytes(1,digest);b.setBytes(2,body);b.executeUpdate();
            p.setString(1,name);p.setBytes(2,digest);p.executeUpdate();
        }catch(SQLException e){throw new IOException(e);}
        return name;
    }
    // Each patch is cumulative. A lagging tab can jump straight to the latest one.
    static void revision(Connection db,String name,byte[] data)throws SQLException{
        try(PreparedStatement p=db.prepareStatement("INSERT OR REPLACE INTO revisions VALUES(?,?)")){
            p.setString(1,name);p.setBytes(2,data);p.executeUpdate();
        }
        try(Statement s=db.createStatement()){
            s.executeUpdate("DELETE FROM revisions WHERE rowid NOT IN (SELECT rowid FROM revisions ORDER BY rowid DESC LIMIT 4)");
        }
    }
    private static byte[] select(PreparedStatement p,String name)throws SQLException{
        p.setString(1,name);
        try(ResultSet r=p.executeQuery()){return r.next()?r.getBytes(1):null;}
    }
    static byte[] read(Connection db,Path site,String name)throws IOException{
        if(!AssetCleanup.ASSET.matcher(name).matches())throw new IOException("Invalid asset name");
        Path path=site.resolve(name);
        if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return Files.readAllBytes(path);
        try(PreparedStatement p=db.prepareStatement(name.startsWith("live-")?REVISION:LOOKUP)){
            byte[] b=select(p,name);
            if(b==null)throw new FileNotFoundException(name);
            return b;
        }catch(SQLException e){throw new IOException(e);}
    }

    static Connection open(Path file)throws SQLException{
        try{Class.forName("org.sqlite.JDBC");}
        catch(ClassNotFoundException e){throw new SQLException("SQLite JDBC unavailable",e);}
        return DriverManager.getConnection("jdbc:sqlite:"+file.toAbsolutePath().toUri()+"?mode=ro&busy_timeout=10000");
    }
    private static final class Reader implements AutoCloseable {
        final Connection db;
        final PreparedStatement lookup,revision;
        Reader(Path file)throws SQLException{
            db=open(file);
            try{
                lookup=db.prepareStatement(LOOKUP);
                revision=db.prepareStatement(REVISION);
            }catch(SQLException e){db.close();throw e;}
        }
        public void close(){try{db.close();}catch(SQLException ignored){}}
    }
    // Short independent reads. Never hold a cursor while streaming to a browser.
    private static final Map<Path,ArrayBlockingQueue<Reader>> pools=new HashMap<>();
    static synchronized void close(Path site){
        ArrayBlockingQueue<Reader> pool=pools.remove(database(site).toAbsolutePath().normalize());
        if(pool!=null)for(Reader r:pool)r.close();
    }
    static byte[] find(Path site,String name)throws IOException{
        if(!AssetCleanup.ASSET.matcher(name).matches())return null;
        Path file=database(site).toAbsolutePath().normalize();
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return null;
        ArrayBlockingQueue<Reader> pool;
        synchronized(Published.class){pool=pools.computeIfAbsent(file,k->new ArrayBlockingQueue<>(4));}
        Reader r=pool.poll();
        try{
            if(r==null)r=new Reader(file);
            return select(name.startsWith("live-")?r.revision:r.lookup,name);
        }catch(SQLException e){
            if(r!=null){r.close();r=null;}
            throw new IOException(e);
        }finally{
            if(r!=null)synchronized(Published.class){
                if(pools.get(file)!=pool||!pool.offer(r))r.close();
            }
        }
    }
    static byte[] read(Path path)throws IOException{
        if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return Files.readAllBytes(path);
        byte[] b=find(path.getParent(),path.getFileName().toString());
        if(b==null)throw new FileNotFoundException(path.toString());
        return b;
    }
    static void inventory(Path site,Set<String> names)throws IOException{
        Path file=database(site);
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return;
        try(Connection db=open(file);Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT name FROM published")){
            while(r.next())names.add(r.getString(1));
        }catch(SQLException e){throw new IOException(e);}
    }
}
