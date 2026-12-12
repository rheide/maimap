package local.maimap.engine;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static local.maimap.engine.IO.*;

public class HistoryTest {
    static void check(boolean value){if(!value)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        Properties p=new Properties();
        History h=new History(p);
        Instant now=Instant.parse("2026-12-12T12:34:56Z");
        check(h.bucket(now).equals(Instant.parse("2026-12-12T12:00:00Z")));
        List<String> dates=Arrays.asList("2020-01-02T00-00-00Z","2020-01-05T01-00-00Z",
            "2026-12-01T03-00-00Z","2026-12-01T04-00-00Z","2026-12-10T12-00-00Z","2026-12-10T13-00-00Z");
        check(h.expired(dates,h.bucket(now)).equals(Arrays.asList(dates.get(1),dates.get(3))));
        p.setProperty("keepMonthlyMonths","6");
        check(new History(p).expired(dates,now).size()==3);
        p.setProperty("historyCleanup","false");
        check(new History(p).expired(dates,now).isEmpty());
        p.setProperty("snapshotIntervalMinutes","17");
        try{new History(p);throw new AssertionError();}catch(IllegalArgumentException expected){}
        p.setProperty("snapshotIntervalMinutes","15");
        Path dir=Files.createTempDirectory(Paths.get("."),"timeline");
        try(Web web=new Web(dir,dir,p)){
            Files.write(dir.resolve("index.html"),bytes("<script id=\"data\" type=\"application/json\">{\"liveUpdates\":true,\"scenes\":[]}</script>"));
            h=new History(p);
            h.capture(web,now);
            new History(p).capture(web,now.plusSeconds(60));
            h.capture(web,now.plusSeconds(900));
            check(web.dates().equals(Arrays.asList("2026-12-12T12-30-00Z","2026-12-12T12-45-00Z")));
            for(String date:web.dates())
                check(!parse(text(unzip(Files.readAllBytes(web.history.resolve(date+".json.gz"))))).has("liveUpdates"));
            p.setProperty("hourlyHistory","false");
            check(!new History(p).enabled);
            p.setProperty("historyEnabled","false");
            new History(p).capture(web,now.plusSeconds(3600));
            check(web.dates().size()==2);
        }
        System.out.println("Timeline checks passed");
    }
}
