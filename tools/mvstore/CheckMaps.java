package local.maimap.engine;
import com.google.gson.*;
import java.util.*;
import java.security.*;
import java.nio.file.*;
import java.sql.*;
import java.io.*;
import static local.maimap.engine.IO.*;
/** Compare the reader's projection against the normalized release SQLite copy. */
public class CheckMaps {
    static void check(boolean ok)throws IOException{if(!ok)throw new IOException("Map mismatch");}
    static class Fingerprint{
        MessageDigest d;
        Fingerprint()throws Exception{d=MessageDigest.getInstance("SHA-256");}
        void tile(JsonObject tile){d.update(bytes(JSON.toJson(tile)));}
    }
    static Connection open(Path file)throws SQLException{
        return DriverManager.getConnection("jdbc:sqlite:"+file.toAbsolutePath().toUri()+"?mode=ro");
    }
    interface Visitor {void tile(JsonObject t)throws IOException;}
    static void tiles(Connection c,Visitor visitor)throws SQLException,IOException{
        try(Statement a=c.createStatement();Statement b=c.createStatement();
            ResultSet rows=a.executeQuery("SELECT id,meta,hash FROM scenes ORDER BY id");
            ResultSet levels=b.executeQuery("SELECT scene,step,hash FROM lods ORDER BY scene,step")){
            boolean more=levels.next();
            while(rows.next()){
                int id=rows.getInt(1);
                JsonObject t=parse(rows.getString(2));
                JsonObject files=t.has("files")?t.getAsJsonObject("files"):new JsonObject();
                byte[] hash=rows.getBytes(3);
                if(hash!=null)files.addProperty("1",Storage.name(1,hash));
                while(more&&levels.getInt(1)==id){
                    int step=levels.getInt(2);
                    files.addProperty(""+step,Storage.name(step,levels.getBytes(3)));
                    more=levels.next();
                }
                t.add("files",files);
                visitor.tile(t);
            }
            if(more)throw new IOException("Orphaned LOD row");
        }
    }
    static void compare(Path src,Path dst)throws Exception{
        Fingerprint a=new Fingerprint(),b=new Fingerprint();
        try(Connection c=open(src.resolveSibling(src.getFileName()+".sqlite"));MvFiles.View v=MvFiles.at(MvFiles.live(dst)).read()){
            tiles(c,a::tile);MvRead.tiles(v,b::tile);
            check(Arrays.equals(a.d.digest(),b.d.digest()));
        }
        Path history=src.resolve("snapshots"),copy=dst.resolve("snapshots");
        List<String> before=new ArrayList<>(),after=new ArrayList<>();
        Path timeline=history.resolve("timeline.sqlite");
        if(Files.exists(timeline))try(Connection db=open(timeline);Statement st=db.createStatement();ResultSet rs=st.executeQuery("SELECT stamp FROM frames")){
            while(rs.next())before.add(rs.getString(1));
        }
        Timeline.dates(copy,after);
        Collections.sort(before);Collections.sort(after);check(before.equals(after));
        int total=0;
        if(before.isEmpty()){System.out.println(dst.getFileName()+" matches, no frames");return;}
        try(Connection db=open(timeline);MvFiles.View v=MvFiles.at(MvFiles.history(copy)).read()){
            for(String stamp:after){
                Map<String,byte[]> expected=new HashMap<>();
                try(PreparedStatement p=db.prepareStatement("SELECT k,body FROM versions WHERE since<=? AND (until IS NULL OR until>?)")){
                    p.setString(1,stamp);p.setString(2,stamp);
                    try(ResultSet r=p.executeQuery()){
                        while(r.next()){expected.put(r.getString(1),hash(r.getBytes(2)));total++;}
                    }
                }
                MvRead.history(v,stamp,"",(key,body,box,region)->check(Arrays.equals(expected.remove(key),hash(body))));
                check(expected.isEmpty());
            }
            try(Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT name,digest FROM details ORDER BY name LIMIT 8")){
                while(r.next()){
                    String name=r.getString(1);
                    byte[] actual=HistoryDetail.restore(copy,name);
                    check(actual!=null&&Arrays.equals(r.getBytes(2),hash(unzip(actual))));
                }
            }
        }
        System.out.println(dst.getFileName()+" matches, "+after.size()+" frames, "+total+" version checks");
        Published.close(src);Published.close(dst);
    }
    public static void main(String[] args)throws Exception{
        Path source=Paths.get(args[0]),dest=Paths.get(args[1]);
        compare(source.resolve("overworld"),dest.resolve("overworld"));
        if(!Files.isDirectory(dest.resolve("overworld-dimensions")))return;
        try(DirectoryStream<Path> ds=Files.newDirectoryStream(dest.resolve("overworld-dimensions"))){
            for(Path p:ds)if(Files.isDirectory(p))compare(source.resolve(dest.relativize(p)),p);
        }
    }
}
