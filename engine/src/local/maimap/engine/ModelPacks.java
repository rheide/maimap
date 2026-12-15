package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

/** Export self-contained registry packs, never position captures or a server's mod list. */
final class ModelPacks {
    static final String FORMAT="maimap-forge-1.12.2-v1";
    static final String NS="[a-z0-9_][a-z0-9_.-]{0,127}";
    static byte[] read(ZipFile zip,String path,int limit)throws IOException{
        ZipEntry e=zip.getEntry(path);
        if(e==null)throw new IOException("Missing Forge asset "+path);
        return read(zip,e,limit);
    }
    static byte[] read(ZipFile zip,ZipEntry e,int limit)throws IOException{
        if(e.getSize()<0||e.getSize()>limit)throw new IOException("Invalid Forge asset "+e.getName());
        try(DataInputStream in=new DataInputStream(zip.getInputStream(e))){
            byte[] b=new byte[(int)e.getSize()];in.readFully(b);return b;
        }
    }
    static void put(ZipOutputStream out,String path,byte[] content)throws IOException{
        ZipEntry entry=new ZipEntry(path);entry.setTime(0);
        out.putNextEntry(entry);out.write(content);out.closeEntry();
    }
    static void export(Path source,Path dest,String selected)throws IOException{
        try(ZipFile zip=new ZipFile(source.toFile())){
            if(!FORMAT.equals(text(read(zip,"format",64))))throw new IOException("Unsupported model export");
            Map<String,String> versions=new HashMap<>();
            if(zip.getEntry("mods.tsv")!=null)for(String line:text(read(zip,"mods.tsv",1024*1024)).split("\\r?\\n")){
                String[] parts=line.split("\\t");
                if(parts.length>=2)versions.put(parts[0],parts[1]);
            }
            SortedMap<String,List<String>> files=new TreeMap<>();
            for(Enumeration<? extends ZipEntry> it=zip.entries();it.hasMoreElements();){
                ZipEntry entry=it.nextElement();
                String path=entry.getName();
                if(!path.startsWith("models/")||entry.isDirectory())continue;
                String[] parts=path.split("/",3);
                if(parts.length!=3||!parts[1].matches(NS)||!parts[2].matches("[a-z0-9_./-]+/[0-9]+[.]json")||
                   path.contains("/./")||path.contains("/../")||path.contains("//"))throw new IOException("Invalid model path "+path);
                if(selected==null||parts[1].equals(selected))
                    files.computeIfAbsent(parts[1],k->new ArrayList<>()).add(path);
            }
            if(files.isEmpty())throw new IOException("No matching models");
            Files.createDirectory(dest);
            for(Map.Entry<String,List<String>> group:files.entrySet()){
                String mod=group.getKey();
                List<String> paths=group.getValue();Collections.sort(paths);
                SortedSet<String> sprites=new TreeSet<>();
                Path tmp=Files.createTempFile(dest,"pack-",".tmp");
                try{
                    try(ZipOutputStream out=new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))){
                        put(out,"format",bytes(FORMAT));
                        put(out,"pack.json",bytes(JSON.toJson(obj("namespace",mod,"version",versions.getOrDefault(mod,""),
                            "minecraft","1.12.2","kind","registry","models",paths.size()))));
                        for(String path:paths){
                            byte[] body=read(zip,path,4*1024*1024);
                            JsonObject model=parse(text(body));
                            if(!path.equals("models/"+str(model,"name","").replace(':','/')+"/"+num(model,"meta")+".json"))
                                throw new IOException("Inconsistent model "+path);
                            for(JsonElement q:model.getAsJsonArray("quads")){
                                String id=q.getAsJsonArray().get(1).getAsString();
                                if(!id.matches("[a-f0-9-]{36}"))throw new IOException("Invalid sprite reference");
                                sprites.add("sprites/"+id+".png");
                            }
                            put(out,path,body);
                        }
                        for(String path:sprites)put(out,path,read(zip,path,65536));
                    }
                    Files.move(tmp,dest.resolve(mod+".zip"));
                }finally{Files.deleteIfExists(tmp);}
                System.out.println(mod+": "+paths.size()+" models, "+sprites.size()+" sprites");
            }
        }
    }
    static void main(String[] args)throws IOException{
        if(args.length<3||args.length>4)throw new IOException("Usage: --export-models INPUT_ZIP NEW_DIRECTORY [NAMESPACE]");
        export(Paths.get(args[1]),Paths.get(args[2]),args.length==4?args[3]:null);
    }
}
