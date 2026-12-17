package local.maimap.engine;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.sql.*;
import java.io.*;
import com.google.gson.JsonObject;
import static local.maimap.engine.IO.*;

public class HistoryTest {
    static void check(boolean value){if(!value)throw new AssertionError();}
    static String render(Connection c,String stamp)throws Exception{
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        Timeline.stream(c,stamp,out);
        return JSON.toJson(parse(text(out.toByteArray())));
    }
    public static void main(String[] args)throws Exception{
        Properties p=new Properties();
        check(!new History(p).enabled);
        p.setProperty("hourlyHistory","true");
        History h=new History(p);
        Instant now=Instant.parse("2026-12-12T12:34:56Z");
        check(h.bucket(now).equals(Instant.parse("2026-12-12T12:00:00Z")));
        List<String> dates=Arrays.asList("2020-01-02T00-00-00Z","2020-01-05T01-00-00Z",
            "2026-12-01T03-00-00Z","2026-12-01T04-00-00Z","2026-12-10T12-00-00Z","2026-12-10T13-00-00Z");
        check(h.expired(dates,h.bucket(now)).equals(Arrays.asList(dates.get(1),dates.get(3))));
        p.setProperty("keepDailyForever","true");
        check(new History(p).expired(dates,now).equals(Collections.singletonList(dates.get(3))));
        p.remove("keepDailyForever");
        p.setProperty("keepMonthlyMonths","6");
        check(new History(p).expired(dates,now).size()==3);
        p.setProperty("historyCleanup","false");
        check(new History(p).expired(dates,now).isEmpty());
        p.setProperty("snapshotIntervalMinutes","17");
        try{new History(p);throw new AssertionError();}catch(IllegalArgumentException expected){}
        p.setProperty("snapshotIntervalMinutes","15");
        Path dir=Files.createTempDirectory(Paths.get("."),"timeline");
        try(Web web=new Web(dir,dir,p)){
            JsonObject tile=obj("x",-128,"z",0,"files",obj("1","first"));
            JsonObject other=obj("x",0,"z",0,"files",obj("1","unchanged"));
            JsonObject overview=obj("x",0,"z",0,"files",obj("16","overview"));
            JsonObject manifest=obj("liveUpdates",true,"liveRevision","revision","surfaceFormat",1,
                "catalogFiles",obj("pages",new String[]{"page"},"sprites",new String[]{"sprite"}),
                "scenes",new Object[]{obj("wide",obj("16",new Object[]{overview}))});
            List<JsonObject> tiles=new ArrayList<>(Arrays.asList(tile,other));
            h=new History(p);
            h.timeline.publish(manifest,tiles);
            h.capture(web,now);
            String first=web.dates().get(0);
            h.capture(web,now.plusSeconds(900));
            check(web.dates().size()==1);
            h=new History(p);
            h.timeline.publish(manifest,tiles);
            h.capture(web,now.plusSeconds(1800));
            check(web.dates().size()==1);
            tile.getAsJsonObject("files").addProperty("1","updated");
            h.timeline.edited(0,tile,false);
            h.timeline.publish(manifest,tiles);
            h.capture(web,now.plusSeconds(2700));
            check(web.dates().size()==2);
            String second=web.dates().get(1);
            try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+web.history.resolve("timeline.sqlite"));
                Statement st=c.createStatement()){
                try(ResultSet result=st.executeQuery("SELECT count(*) FROM versions")){
                    check(result.next()&&result.getInt(1)==5);
                }
                check(render(c,first).contains("first")&&!render(c,first).contains("liveUpdates"));
                check(render(c,second).contains("updated")&&render(c,second).contains("overview"));
                Timeline.prune(web.history,Collections.singletonList(first));
                check(render(c,second).contains("unchanged"));
                Set<String> keep=new HashSet<>();Timeline.retain(web.history,keep);
                check(!keep.contains("first")&&keep.containsAll(Arrays.asList("updated","page","sprite","overview")));
                h.timeline.edited(0,tile,true);tiles.remove(tile);
                h.timeline.publish(manifest,tiles);
                h.capture(web,now.plusSeconds(3600));
                check(!render(c,web.dates().get(1)).contains("updated")&&render(c,second).contains("updated"));
            }
            p.setProperty("hourlyHistory","false");
            check(!new History(p).enabled);
            p.setProperty("historyEnabled","false");
            new History(p).capture(web,now.plusSeconds(3600));
            check(web.dates().size()==2);
        }
        System.out.println("Timeline checks passed");
    }
}
