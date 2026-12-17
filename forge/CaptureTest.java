package local.maimap;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import com.google.gson.*;

public class CaptureTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static void companion()throws Exception{
        Properties options=new Properties();
        UUID id=UUID.randomUUID();
        CaptureWire.Policy policy=new CaptureWire.Policy(options);
        check(!policy.offline&&policy.rate==256*1024&&!policy.allows(id,true)&&!policy.allows(id,false));
        options.setProperty("clientCapture","true");
        check(!new CaptureWire.Policy(options).allows(id,true));
        options.setProperty("clientCaptureTrustOps","true");
        check(new CaptureWire.Policy(options).allows(id,true));
        options.setProperty("clientCaptureTrustOps","false");
        options.setProperty("clientCaptureTrustedPlayers"," "+id);
        options.setProperty("clientCaptureAllowOffline","true");
        options.setProperty("clientCaptureBandwidthKiB","32");
        policy=new CaptureWire.Policy(options);
        check(policy.offline&&policy.rate==32768&&policy.allows(id,false)&&!policy.allows(UUID.randomUUID(),true));
        options.setProperty("clientCapture","false");
        check(!new CaptureWire.Policy(options).allows(id,true));
        CaptureWire.Budget budget=new CaptureWire.Budget(1024);
        check(budget.take(budget.burst)&&!budget.take(10000));
        byte[] pixels=new byte[4096];
        UUID sprite=UUID.nameUUIDFromBytes(pixels);
        Path dir=Files.createTempDirectory("companion");
        Path page=dir.resolve("0_0.json.gz");
        try{
            CaptureWire.sprite(dir,sprite,pixels);
            pixels[0]=42;
            try{CaptureWire.sprite(dir,sprite,pixels);throw new AssertionError();}catch(IOException expected){}
            Map<UUID,Integer> ids=new LinkedHashMap<>();
            float[][] vertices=new float[4][3];
            Object[] face={0,sprite+".png",vertices,new float[4][2],false,null,new float[4][3]};
            Object[] block={3,"example:machine",2,Collections.singletonList(face)};
            byte[] bytes=CaptureWire.encode(Collections.singletonList(block),ids);
            List<CaptureWire.Row> rows=CaptureWire.decode(bytes,new ArrayList<>(ids.keySet()));
            check(rows.size()==1&&rows.get(0).meta==2&&rows.get(0).p==3);
            check(CaptureWire.merge(page,rows)&&!CaptureWire.merge(page,rows));
            block[0]=5;
            check(CaptureWire.merge(page,CaptureWire.decode(CaptureWire.encode(Collections.singletonList(block),ids),new ArrayList<>(ids.keySet()))));
            try(Reader reader=new InputStreamReader(new GZIPInputStream(Files.newInputStream(page)),"UTF-8")){
                check(new JsonParser().parse(reader).getAsJsonArray().size()==2);
            }
            vertices[1][2]=Float.NaN;
            try{
                CaptureWire.decode(CaptureWire.encode(Collections.singletonList(block),ids),new ArrayList<>(ids.keySet()));
                throw new AssertionError();
            }catch(IOException expected){}
        }finally{
            Files.deleteIfExists(page);Files.deleteIfExists(dir.resolve(sprite+".png"));Files.deleteIfExists(dir);
        }
    }
    public static void main(String[] args)throws Exception{
        companion();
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
        SaveJournal journal=new SaveJournal(dir,false);
        check(!journal.samplePlayers());
        journal.saved(0,-5,6,1234);
        journal.stop();
        check(Files.isRegularFile(dir.resolve("updates.lock")));
        check(Files.readAllLines(dir.resolve("updates.tsv")).equals(Arrays.asList("1234\t0\t-5\t6","0\t0\t-5\t6")));
        System.out.println("Capture batching, retries, scheduling and bridge checks passed");
    }
}
