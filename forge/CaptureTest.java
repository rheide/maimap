package local.maimap;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import com.google.gson.*;

public class CaptureTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        check(!CapturePolicy.enabled("","dir",""));
        check(!CapturePolicy.enabled("host","dir","host:123"));
        check(!CapturePolicy.enabled("host","","host"));
        check(CapturePolicy.enabled("host","dir","HOST"));
        check(!CapturePolicy.due(2000,1000,1500,0));
        check(CapturePolicy.due(6100,1000,1500,0));
        check(CapturePolicy.due(31000,1000,0,1001));
        check(CapturePolicy.due(301000,1000,0,0));
        check(!CapturePolicy.due(30000,1000,0,0));
        long[] ticks=new long[100];
        check(CapturePolicy.budget(null)==850000&&CapturePolicy.budget(ticks)==850000);
        Arrays.fill(ticks,36000000L);check(CapturePolicy.budget(ticks)==250000);
        Arrays.fill(ticks,46000000L);check(CapturePolicy.budget(ticks)==0);
        Arrays.fill(ticks,5000000L);check(CapturePolicy.budget(ticks)==850000);
        CapturePolicy edits=new CapturePolicy();
        edits.changed(-16,15,7);
        check(edits.at(-1,0)==7&&edits.at(-2,0)==7&&edits.at(-1,1)==7&&edits.at(-2,1)==7);
        check(edits.at(31,0)==0&&edits.at(-1,-1)==0);
        edits.clear();check(edits.at(-1,0)==0);
        Path dir=Files.createTempDirectory(Paths.get("."),"bridge");
        Path rendered=Files.createDirectory(dir.resolve("rendered"));
        Path file=rendered.resolve("-5_6.json.gz");
        CapturePage original=new CapturePage();
        original.append(Arrays.asList(new Object[]{0,"test:block",0,"old"},new Object[]{1,"test:block",0,"keep"}),new BitSet());
        Files.write(file,original.finish(file,Collections.emptyList(),new BitSet()));
        CapturePage page=new CapturePage();
        BitSet skipped=new BitSet();skipped.set(1);
        List<Object> rows=new ArrayList<>();
        for(int i=0;i<10000;i++){
            if(i==1)continue;
            if(CapturePolicy.full(rows.size()*6,rows.size())){
                page.append(rows,skipped);rows.clear();skipped.clear();
            }
            rows.add(new Object[]{i,"test:block",0,i==2?Collections.emptyList():"fresh"});
        }
        byte[] data=page.finish(file,rows,skipped);
        try(Reader input=new InputStreamReader(new GZIPInputStream(new ByteArrayInputStream(data)),"UTF-8")){
            JsonArray parsed=new JsonParser().parse(input).getAsJsonArray();
            check(parsed.size()==10000);
            check(parsed.get(0).getAsJsonArray().get(3).getAsString().equals("fresh"));
            check(parsed.get(1).getAsJsonArray().get(3).getAsJsonArray().size()==0);
            check(parsed.get(9999).getAsJsonArray().get(3).getAsString().equals("keep"));
        }
        Files.write(file,data);
        check(Arrays.equals(data,page.finish(file,rows,skipped)));
        CaptureInbox.signal(rendered,-5,6);
        CaptureInbox.signal(rendered,-5,6);
        Files.createFile(rendered.resolve("ready/invalid"));
        SaveJournal journal=new SaveJournal(dir);
        journal.saved(0,-5,6,1234);
        journal.stop();
        check(Files.isRegularFile(dir.resolve("updates.lock")));
        check(Files.readAllLines(dir.resolve("updates.tsv")).equals(Arrays.asList("1234\t0\t-5\t6","0\t0\t-5\t6")));
        System.out.println("Capture batching, retries, scheduling and bridge checks passed");
    }
}
