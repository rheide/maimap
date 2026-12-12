package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** UTC time buckets. Retention thresholds are ages from now, not extra durations. */
final class History {
    static final DateTimeFormatter STAMP=DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH-mm-ss'Z'",Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT).withZone(ZoneOffset.UTC);
    final boolean enabled,cleanup;
    final int minutes,hours,days,months;
    private Instant last;

    History(Properties p){
        enabled=flag(p,p.containsKey("historyEnabled")?"historyEnabled":"hourlyHistory",true);
        cleanup=flag(p,"historyCleanup",true);
        minutes=setting(p,"snapshotIntervalMinutes",60,1,1440);
        if(1440%minutes!=0)throw new IllegalArgumentException("snapshotIntervalMinutes must divide 1440 evenly");
        hours=setting(p,"keepHourlyHours",48,1,876000);
        days=setting(p,"keepDailyDays",30,0,36500);
        months=setting(p,"keepMonthlyMonths",0,0,1200);
    }
    static boolean flag(Properties p,String key,boolean fallback){
        String value=p.getProperty(key,String.valueOf(fallback)).trim();
        if(!value.equalsIgnoreCase("true")&&!value.equalsIgnoreCase("false"))
            throw new IllegalArgumentException("Expected true or false for "+key);
        return Boolean.parseBoolean(value);
    }
    static int setting(Properties p,String key,int def,int min,int max){
        int value=Integer.parseInt(p.getProperty(key,""+def).trim());
        if(value<min||value>max)throw new IllegalArgumentException(key+" must be "+min+".."+max);
        return value;
    }
    Instant bucket(Instant now){
        long seconds=minutes*60L;
        return Instant.ofEpochSecond(Math.floorDiv(now.getEpochSecond(),seconds)*seconds);
    }
    List<String> expired(List<String> sorted,Instant now){
        List<String> drop=new ArrayList<>();
        if(!enabled||!cleanup)return drop;
        Instant recent=now.minusSeconds(hours*3600L);
        Instant daily=now.minusSeconds(days*86400L);
        Instant oldest=now.atZone(ZoneOffset.UTC).minusMonths(months).toInstant();
        Set<String> keptDays=new HashSet<>(),keptMonths=new HashSet<>();
        for(String date:sorted){
            Instant when=Instant.from(STAMP.parse(date));
            if(!when.isBefore(recent))continue;
            if(!when.isBefore(daily)){
                if(!keptDays.add(date.substring(0,10)))drop.add(date);
            }else if((months>0&&when.isBefore(oldest))||!keptMonths.add(date.substring(0,7)))drop.add(date);
        }
        // Never expire the only remaining recovery point during a long outage.
        if(!sorted.isEmpty())drop.remove(sorted.get(sorted.size()-1));
        return drop;
    }
    void capture(Web web,Instant now)throws IOException{
        if(!enabled)return;
        Instant start=bucket(now);
        if(start.equals(last))return;
        Files.createDirectories(web.history);
        List<String> dates=web.dates();
        String stamp=STAMP.format(start);
        // Earlier writers used the actual first save time rather than the bucket boundary.
        boolean present=false;
        for(String date:dates)if(bucket(Instant.from(STAMP.parse(date))).equals(start)){present=true;break;}
        if(!present){
            JsonObject snapshot=manifest(web.site.resolve("index.html"));
            snapshot.remove("liveUpdates");snapshot.remove("liveRevision");
            byte[] body=gzip(bytes(JSON.toJson(snapshot)));
            Path dest=web.history.resolve(stamp+".json.gz");
            boolean linked=false;
            if(!dates.isEmpty()){
                Path previous=web.history.resolve(dates.get(dates.size()-1)+".json.gz");
                if(Files.isRegularFile(previous,LinkOption.NOFOLLOW_LINKS)&&Files.size(previous)==body.length&&
                   Arrays.equals(body,Files.readAllBytes(previous))){
                    try{Files.createLink(dest,previous);linked=true;}
                    catch(IOException|UnsupportedOperationException ignored){ /* Filesystem lacks hard links. */ }
                }
            }
            if(!linked)atomic(dest,body);
            dates.add(stamp);Collections.sort(dates);
        }
        for(String old:expired(dates,start))Files.deleteIfExists(web.history.resolve(old+".json.gz"));
        last=start;
    }
}
