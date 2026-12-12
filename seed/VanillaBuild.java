package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import java.util.stream.Stream;
import static local.maimap.engine.IO.*;

/** Assemble the optional offline vanilla explorer without bundling Minecraft. */
public final class VanillaBuild {
    static Path src,work;
    static String source(String name)throws IOException{return Files.readString(src.resolve(name));}
    static void run(String... command)throws Exception{
        if(new ProcessBuilder(command).inheritIO().start().waitFor()!=0)
            throw new IOException("Failed: "+command[0]);
    }
    static void verify(Path file,String digest)throws IOException{
        if(!hex(hash(Files.readAllBytes(file))).equals(digest))throw new IOException("Digest mismatch: "+file);
    }
    static void add(ZipOutputStream jar,String name,byte[] content)throws IOException{
        ZipEntry e=new ZipEntry(name);e.setTime(315532800000L);
        jar.putNextEntry(e);jar.write(content);jar.closeEntry();
    }
    static void agent(Path guest,Path asm,String javac)throws Exception{
        Path classes=Files.createDirectory(work.resolve("agent"));
        run(javac,"--release","8","-proc:none","-cp",asm.toString(),"-d",classes.toString(),src.resolve("seed/SeedAgent.java").toString());
        try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(guest.resolve("seed-agent.jar")));
            ZipFile lib=new ZipFile(asm.toFile());Stream<Path> entries=Files.list(classes)){
            add(out,"META-INF/MANIFEST.MF",bytes("Manifest-Version: 1.0\nPremain-Class: SeedAgent\n\n"));
            for(Path p:(Iterable<Path>)entries.sorted()::iterator)add(out,p.getFileName().toString(),Files.readAllBytes(p));
            for(ZipEntry entry:Collections.list(lib.entries()))
                if(entry.getName().endsWith(".class"))add(out,entry.getName(),read(lib.getInputStream(entry)));
        }
    }
    static void bundle(Path cache,Path output)throws Exception{
        Path vm=work.resolve("package");
        run("bsdtar","-xf",cache.resolve("v86.tgz").toString(),"-C",work.toString(),
            "package/build/v86.wasm","package/build/libv86.js","package/LICENSE");
        Map<String,Path> files=new LinkedHashMap<>();
        files.put("bios",cache.resolve("bios"));files.put("vga",cache.resolve("vgabios"));
        files.put("kernel",cache.resolve("kernel"));files.put("initrd.gz",work.resolve("initrd.gz"));
        files.put("wasm",vm.resolve("build/v86.wasm"));files.put("v86-LICENSE",vm.resolve("LICENSE"));
        JsonObject index=obj();long offset=0;
        for(Map.Entry<String,Path> f:files.entrySet()){
            long size=Files.size(f.getValue());index.add(f.getKey(),JSON.toJsonTree(new long[]{offset,size}));offset+=size;
        }
        String signature="public-v1-"+hex(hash(Files.readAllBytes(files.get("initrd.gz"))));
        JsonObject meta=obj("profile","vanilla","publicVanilla",true,"version","1.12.2","generator","DEFAULT",
            "settings","","features",true,"signature",signature);
        byte[] json=bytes(JSON.toJson(obj("metadata",meta,"files",index)));
        Files.createDirectories(output);
        try(OutputStream out=Files.newOutputStream(output.resolve("runtime.maimap"))){
            out.write(bytes("MAIMAP01"));out.write(buffer(4).putInt(json.length).array());out.write(json);
            for(Path path:files.values())Files.copy(path,out);
        }
        String form=source("seed/form.html").split("</style>",2)[0]+"</style>"+source("seed/public-form.html");
        String worker=Files.readString(vm.resolve("build/libv86.js"))+"\n"+
            source("seed/worker.js").replace("/*GUEST_SCRIPT*/",JSON.toJson(source("seed/guest.sh")));
        String scripts=source("viewer.js").replace("init().catch(fail);","")+"\n"+source("seed/official.js")+
            "\n"+source("seed/sampling.js")+"\n"+source("seed/explorer.js");
        String page=source("viewer.html").replace("<header>",form+"<header>")
            .replace("/*DATASET*/","{\"scenes\":[],\"materials\":[],\"images\":[],\"seedMode\":true,\"publicVanilla\":true}")
            .replace("/*VIEWER*/",scripts).replace("/*WORKER_BASE64*/",Base64.getEncoder().encodeToString(bytes(worker)));
        Files.writeString(output.resolve("index.html"),page);
    }
    public static void main(String[] args)throws Exception{
        src=Paths.get(args[0]);work=Paths.get(args[1]);
        Map<String,String> options=new HashMap<>();
        for(int i=2;i<args.length;i+=2){
            if(i+1>=args.length||!Arrays.asList("--asm","--output","--cache","--javac").contains(args[i]))
                throw new IllegalArgumentException("Unknown or incomplete option "+args[i]);
            options.put(args[i],args[i+1]);
        }
        if(!options.containsKey("--asm")||!options.containsKey("--output"))
            throw new IllegalArgumentException("Provide --asm ASM_JAR --output FOLDER");
        Path asm=Paths.get(options.get("--asm")).toAbsolutePath();
        verify(asm,"254b82bec9da4f8efbc8b1f93ab2b87f7465227a82b36cf3d05d9e77a0e8dd2e");
        Path cache=Paths.get(options.getOrDefault("--cache",System.getProperty("user.home")+"/.cache/maimap/runtime")).toAbsolutePath();
        Files.createDirectories(cache);
        Path guest=Files.createDirectory(work.resolve("j"));
        for(Map.Entry<String,JsonElement> item:parse(source("seed/runtime.lock.json")).entrySet()){
            JsonObject spec=item.getValue().getAsJsonObject();
            Path file=cache.resolve(item.getKey());
            String digest=spec.get("sha256").getAsString();
            if(!Files.exists(file)){
                Path tmp=work.resolve(item.getKey());
                run("curl","-fsSL","--retry","2","-o",tmp.toString(),spec.get("url").getAsString());
                verify(tmp,digest);Files.copy(tmp,file);
            }
            verify(file,digest);
            if(item.getKey().endsWith(".apk"))run("bsdtar","--no-same-owner","-xf",file.toString(),"-C",guest.toString());
        }
        for(String dir:new String[]{"game","exchange","tmp","dev","proc","sys"})Files.createDirectories(guest.resolve(dir));
        Files.createSymbolicLink(guest.resolve("bin/sh"),Paths.get("busybox.static"));
        Files.writeString(guest.resolve("etc/hosts"),"127.0.0.1 localhost maimap (none)\n");
        Files.copy(src.resolve("seed/guest.sh"),guest.resolve("start"));
        agent(guest,asm,options.getOrDefault("--javac","javac"));
        run("bash","-ec","set -o pipefail; cd \"$1\"; find j -exec touch -h -d @0 {} +; "+
            "find j -print0 | LC_ALL=C sort -z | cpio --reproducible --owner=0:0 --null --quiet -o -H newc | gzip -n1 >initrd.gz","bash",work.toString());
        bundle(cache,Paths.get(options.get("--output")));
    }
}
