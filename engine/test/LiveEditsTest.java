package local.maimap.engine;

import java.io.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

public class LiveEditsTest {
    static void check(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        LiveEdits q=new LiveEdits();
        long now=System.currentTimeMillis(),chunk=ArchiveUpdates.key(-1,-2);
        String placement=now+",-1,64,-17,16";
        q.accept(placement,now);
        check(q.edits.isEmpty());
        q.covered=(x,z)->true;
        q.accept(placement+" "+(now+2)+",-1,64,-17,0",now+2);
        q.accept(placement,now+2);
        check(q.edits.size()==1&&q.edits.values().iterator().next().code==0);
        long packed=q.edits.keySet().iterator().next();
        check(LiveEdits.unpackX(packed)==-1&&LiveEdits.unpackZ(packed)==-17);
        q.confirmed(Collections.singletonMap(chunk,0L));
        q.confirmed(Collections.singletonMap(chunk,now+1));
        check(q.edits.size()==1);
        q.confirmed(Collections.singletonMap(chunk,now+3));
        check(q.edits.isEmpty());
        q.accept(placement,now+4);
        check(q.edits.isEmpty());
        for(int i=0;i<257;i++)q.accept(now+","+i+",65,0,1",now);
        check(q.edits.size()==256&&q.edits.values().iterator().next().x==1);
        for(int i=0;i<10000;i++)q.offer(placement);
        check(q.input.size()==8&&!q.input.contains("reset"));
        q.accept("reset",now);
        // A busy region must not wipe a small build somewhere else.
        for(int i=0;i<30;i++)q.accept(now+","+(15+i%5)+",69,"+(-35+i/5)+",22",now);
        StringJoiner spread=new StringJoiner(" ");
        for(int i=0;i<20;i++)spread.add(now+","+(1028+16*i)+",130,4,16");
        q.accept(spread.toString(),now);
        q.accept("bad",now);
        check(q.edits.size()==30);
        for(int i=30;i<57;i++)q.accept(now+","+(15+i%5)+",69,"+(-35+i/5)+",22",now);
        check(q.edits.size()==57);
        // Independent valid batches share a fixed read budget across passes.
        for(String row:spread.toString().split(" "))q.accept(row,now);
        Set<Long> needed=new HashSet<>();
        List<LiveEdits.Edit> first=q.select(needed);
        check(needed.size()<=16&&first.size()>=57&&first.size()<77);
        for(LiveEdits.Edit e:first)e.pending=false;
        needed.clear();
        List<LiveEdits.Edit> rest=q.select(needed);
        check(needed.size()<=16&&first.size()+rest.size()==77);
        for(LiveEdits.Edit e:rest)e.pending=false;
        q.accept(now+",16,69,-35,0",now);
        for(LiveEdits.Edit e:q.edits.values())
            check(e.pending==(Math.abs(e.x-16)+Math.abs(e.z+35)<=2));
        q.accept("reset",now);
        q.accept(placement,now+100000);
        check(q.edits.isEmpty());
        // A player building across a chunk boundary while machines are
        // saturating both the pipe and the edit table.
        q.input.clear();
        StringJoiner build=new StringJoiner(" ","player ","");
        for(int i=0;i<34;i++)build.add(now+","+(10+i%14)+",68,"+(-16+i/14)+",33");
        q.offer(build.toString());
        for(int i=0;i<100;i++)q.offer(now+","+(i+200)+",78,0,16");
        check(q.input.size()==8&&q.input.contains(build.toString()));
        q.accept(q.input.remove(),now);
        for(int i=0;i<400;i++)q.accept(now+","+(i+300)+",78,4,16",now);
        needed.clear();
        check(q.select(needed).stream().filter(e->e.player).count()==34&&needed.size()<=16);
        q.accept(now+",10,68,-16,0",now);
        check(q.edits.values().stream().filter(e->e.player&&e.code==33).count()==34);
        q.accept("player "+(now+1)+",10,68,-16,0",now+1);
        check(q.edits.values().stream().anyMatch(e->e.player&&e.code==0));
        q.confirmed(Collections.singletonMap(ArchiveUpdates.key(0,-1),now+2));
        check(q.edits.values().stream().noneMatch(e->e.player&&e.x<16));
        Anvil.PreviewBudget budget=new Anvil.PreviewBudget();
        budget.remaining=160;
        byte[] nbt={10,0,0,7,0,1,65,0,0,1,0,0};
        try{Anvil.read(new ByteArrayInputStream(nbt),budget);throw new AssertionError();}
        catch(IOException expected){check(expected.getMessage().contains("array"));}
        LiveFeed feed=new LiveFeed();
        byte[] pointer=bytes("{\"revision\":\"two\"}");
        Map<String,JsonObject> tiles=new HashMap<>();
        tiles.put("0,0",obj("x",0));tiles.put("128,0",obj("x",128));
        feed.stage("one","two",Collections.singleton("0,0"),tiles,obj("tiles",tiles));
        check(!parse(text(feed.response(pointer,"since=one"))).has("patch"));
        feed.committed();
        feed.preview("[[1,2,3,4,5,0]]");
        JsonObject result=parse(text(feed.response(pointer,"since=one")));
        check(result.getAsJsonObject("patch").getAsJsonObject("tiles").size()==1);
        check(result.getAsJsonArray("edits").size()==1);
        check(!parse(text(feed.response(pointer,"since=zero"))).has("patch"));
        check(!parse(text(feed.response(pointer,"since=two"))).has("patch"));
        System.out.println("Edit order, save reconciliation, overflow, decode limits and incremental delivery passed");
    }
}
