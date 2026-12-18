package local.maimap;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import com.google.gson.*;

public class CaptureTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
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
            if(rows.size()>=2048){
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
        SaveJournal journal=new SaveJournal(dir,false);
        check(!journal.samplePlayers());
        journal.saved(0,-5,6,1234);
        journal.stop();
        check(Files.isRegularFile(dir.resolve("updates.lock")));
        check(Files.readAllLines(dir.resolve("updates.tsv")).equals(Arrays.asList("1234\t0\t-5\t6","0\t0\t-5\t6")));
        System.out.println("Offline replay batching and bridge checks passed");
    }
}
