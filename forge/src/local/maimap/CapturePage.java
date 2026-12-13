package local.maimap;

import com.google.gson.*;
import com.google.gson.stream.JsonReader;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** One chunk scan. Compress bounded batches on the single writer, publish only a complete scan. */
final class CapturePage {
    private static final Gson JSON=new Gson();
    private final List<byte[]> parts=new ArrayList<>();
    private final BitSet retry=new BitSet();
    boolean failed;

    void append(List<Object> rows,BitSet skipped)throws IOException{
        retry.or(skipped);
        if(rows.isEmpty())return;
        ByteArrayOutputStream buffer=new ByteArrayOutputStream();
        try(Writer out=new OutputStreamWriter(new GZIPOutputStream(buffer),"UTF-8")){
            for(Object row:rows){
                JSON.toJson(row,out);
                out.write('\n');
            }
        }
        parts.add(buffer.toByteArray());
    }

    // Keep previous observations only where the renderer was unavailable.
    // A successful empty geometry list is meaningful for multiblock supports.
    byte[] finish(Path previous,List<Object> tail,BitSet skipped)throws IOException{
        retry.or(skipped);
        ByteArrayOutputStream buffer=new ByteArrayOutputStream();
        try(Writer out=new OutputStreamWriter(new GZIPOutputStream(buffer),"UTF-8")){
            if(parts.isEmpty()&&retry.isEmpty()){
                if(tail.isEmpty()&&!Files.exists(previous))return null;
                JSON.toJson(tail,out);
            }else writeParts(previous,tail,out);
        }
        return buffer.toByteArray();
    }
    private void writeParts(Path previous,List<Object> tail,Writer out)throws IOException{
        out.write('[');
        boolean comma=false;
        for(byte[] part:parts){
            try(BufferedReader in=new BufferedReader(new InputStreamReader(
                    new GZIPInputStream(new ByteArrayInputStream(part)),"UTF-8"))){
                for(String line;(line=in.readLine())!=null;){
                    if(comma)out.write(',');
                    out.write(line);comma=true;
                }
            }
        }
        for(Object row:tail){
            if(comma)out.write(',');
            JSON.toJson(row,out);comma=true;
        }
        if(!retry.isEmpty()&&Files.isRegularFile(previous,LinkOption.NOFOLLOW_LINKS)){
            try(JsonReader in=new JsonReader(new InputStreamReader(
                    new GZIPInputStream(Files.newInputStream(previous)),"UTF-8"))){
                in.beginArray();
                JsonParser parser=new JsonParser();
                while(in.hasNext()){
                    JsonArray row=parser.parse(in).getAsJsonArray();
                    if(retry.get(row.get(0).getAsInt())){
                        if(comma)out.write(',');
                        JSON.toJson(row,out);comma=true;
                    }
                }
                in.endArray();
            }
        }
        out.write(']');
    }
}
