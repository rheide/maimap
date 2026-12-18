package local.maimap.engine;
import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;
import static local.maimap.engine.HistoryTest.check;

public class HistoryCleanupTest {
    static byte[] rows(int fields){
        int count=8192;
        byte[] raw=new byte[1+count*fields];
        new Random(100).nextBytes(raw);raw[0]=(byte)(fields==10?'S':'J');
        for(int i=0;i<count;i++){
            raw[i+1]=(byte)(i%128);
            raw[i+1+(fields==10?2:5)*count]=(byte)(i/128);
        }
        return raw;
    }
    static void put(Timeline timeline,Path history,String date,JsonObject data,JsonObject tile,String name)throws Exception{
        tile.getAsJsonObject("files").addProperty("1",name);
        timeline.edited(0,tile,false);
        timeline.publish(data,Collections.singletonList(tile));
        check(timeline.capture(history,date));
    }
    public static void main(String[] args)throws Exception{
        for(int fields:new int[]{10,15}){
            byte[] a=rows(fields),b=a.clone();b[11111]++;
            HistoryDetail base=new HistoryDetail(a);
            byte[] patch=new HistoryDetail(b).diff(base);
            check(patch.length<gzip(b).length/5&&Arrays.equals(base.restore(patch),b));
        }
        Path dir=Files.createTempDirectory(Paths.get("."),"gc"),history=Files.createDirectory(dir.resolve("snapshots"));
        String first="2026-11-01T00-00-00Z",second="2026-11-02T00-00-00Z",third="2026-11-03T00-00-00Z";
        String old=blob(dir,"models",gzip(bytes("old"))),wide=blob(dir,"lod-256",gzip(bytes("wide")));
        String stale="live-"+hex(hash(bytes("stale")))+".json.gz";
        atomic(dir.resolve(stale),gzip(bytes("{}")));
        atomic(history.resolve("2026-10-10T00-00-00Z.json.gz"),gzip(bytes(JSON.toJson(obj("catalogFiles",obj("pages",new String[]{old},"sprites",new JsonArray()),"scenes",Collections.singletonList(obj("tiles",new JsonArray())))))));
        MapMigration.history(dir);
        byte[] raw=rows(10);
        String a=blob(dir,"lod-1",gzip(raw));
        raw[10003]++;
        byte[] bdata=raw.clone();
        String b=blob(dir,"lod-1",gzip(raw));
        raw[30101]++;
        String c=blob(dir,"lod-1",gzip(raw));
        JsonObject tile=LiveIndexTest.tile(-512,a);
        JsonObject data=obj("catalogFiles",obj("pages",new JsonArray(),"sprites",new JsonArray()),
            "scenes",Collections.singletonList(obj("tiles",new JsonArray(),"wide",obj("256",Collections.singletonList(LiveIndexTest.tile(0,wide))))));
        data.getAsJsonArray("scenes").get(0).getAsJsonObject().getAsJsonArray("tiles").add(tile);
        Timeline timeline=new Timeline();
        put(timeline,history,first,data,tile,a);
        put(timeline,history,second,data,tile,b);
        put(timeline,history,third,data,tile,c);
        Timeline.prune(history,Collections.singletonList(first));
        long now=System.currentTimeMillis();
        for(int i=0;i<2;i++){
            AssetCleanup job=new AssetCleanup(dir,Collections.emptyList());job.scan();
            check(job.finish(data,now+i*AssetCleanup.DAY,null)==i*2);
        }
        for(String kept:new String[]{a,c,old,wide})check(Files.exists(dir.resolve(kept)));
        check(!Files.exists(dir.resolve(b))&&!Files.exists(dir.resolve(stale)));
        check(Arrays.equals(unzip(HistoryDetail.restore(history,b)),bdata));
        check(LiveIndex.batch(dir,"batch/lod-1/"+a.substring(6,70)+"-"+b.substring(6,70))!=null);
        try(Connection db=Timeline.open(history,false)){
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            Timeline.stream(db,second,out,true);
            JsonObject packed=parse(text(out.toByteArray()));
            String key=packed.getAsJsonArray("regions").get(0).getAsString().split("/")[2];
            check(text(unzip(Timeline.region(history,second,key))).contains(b));
            check(!text(out.toByteArray()).contains(b));
        }
        Timeline.prune(history,Collections.singletonList(second));
        check(HistoryDetail.restore(history,b)==null);
        // Even an unused file can share a digest with a current archive resource.
        try(Connection db=DriverManager.getConnection("jdbc:sqlite::memory:");Statement sql=db.createStatement()){
            sql.execute("CREATE TABLE scenes(hash BLOB)");
            sql.execute("CREATE TABLE lods(hash BLOB)");
            sql.execute("CREATE TABLE catalog(images TEXT)");
            sql.execute("CREATE TABLE blobs(hash BLOB PRIMARY KEY)");
            Published.init(db);
            db.setAutoCommit(false);
            AssetCleanup test=new AssetCleanup(dir,Collections.emptyList());
            for(int i=0;i<4;i++){
                String filename=blob(dir,"lod-2",gzip(bytes("retired"+i)));
                String digest=filename.substring(6,70);
                sql.execute("INSERT INTO blobs VALUES(x'"+digest+"')");
                if(i==0)sql.execute("INSERT INTO scenes VALUES(x'"+digest+"')");
                if(i==1)sql.execute("INSERT INTO lods VALUES(x'"+digest+"')");
                if(i==2)sql.execute("INSERT INTO catalog VALUES(json_array(json_array('sprite','"+digest+"')))");
                test.unused.add(filename);test.previous.put(filename,now);
            }
            check(test.finish(data,System.currentTimeMillis()+AssetCleanup.DAY,db)==4);
            try(ResultSet r=sql.executeQuery("SELECT count(*) FROM blobs")){check(r.next()&&r.getInt(1)==3);}
        }
        System.out.println("History geometry, region, pruning and cleanup checks passed");
    }
}
