package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import local.maimap.engine.Anvil.Tag;
import com.google.gson.JsonArray;

/** Scan saved tile links, including supports hidden inside merged or textured cubes. */
public final class AssemblyPlan {
    static long pack(int x,int y,int z){
        return ((long)x<<38)|((long)(y&4095)<<26)|(z&0x3ffffff);
    }
    static int x(long v){return (int)(v>>38);}
    static int z(long v){return (int)(v<<38>>38);}
    static int y(long v){return (int)(v<<26>>52);}
    static int slot(long v){return y(v)<<8|(z(v)&15)<<4|(x(v)&15);}
    static String page(long v){return (x(v)>>4)+" "+(z(v)>>4);}
    final Map<Long,Set<Long>> groups=new HashMap<>();
    void link(long from,long to){
        if(from==to||y(to)<0||y(to)>255||Math.abs(x(from)-x(to))>64||
            Math.abs(y(from)-y(to))>64||Math.abs(z(from)-z(to))>64)return;
        groups.computeIfAbsent(to,k->new HashSet<>()).add(from);
    }
    void visit(Tag t){
        int a=t.number("x",0),b=t.number("y",-1),c=t.number("z",0);
        if(b<0||b>255)return;
        long from=pack(a,b,c);
        for(Object o:t.values())if(o instanceof Long){
            long v=(Long)o;
            if(v==0)continue;
            link(from,v);
            link(from,pack(a+x(v),b+y(v),c+z(v)));
        }
    }
    interface Visitor { void visit(int x,int z,Tag level)throws IOException; }
    void scan(Path world)throws IOException{
        chunks(world,(x,z,level)->{
            for(Tag t:level.<Tag>list("TileEntities"))visit(t);
        });
    }
    static void chunks(Path world,Visitor visitor)throws IOException{
        Pattern pattern=Pattern.compile("r[.](-?[0-9]+)[.](-?[0-9]+)[.]mca");
        int count=0;
        try(DirectoryStream<Path> files=Files.newDirectoryStream(world.resolve("region"),"*.mca")){
            for(Path f:files){
                Matcher m=pattern.matcher(f.getFileName().toString());
                if(!m.matches())continue;
                int a=Integer.parseInt(m.group(1))*32,b=Integer.parseInt(m.group(2))*32;
                try(DataInputStream in=new DataInputStream(new BufferedInputStream(Files.newInputStream(f)))){
                    for(int i=0;i<1024;i++)if((in.readInt()>>>8)>=2){
                        Tag root=Anvil.chunk(world,a+i%32,b+i/32);
                        if(root!=null)visitor.visit(a+i%32,b+i/32,root.tag("Level"));
                    }
                }
                if(++count%200==0)System.err.println(count+" regions");
            }
        }
    }
    public static void main(String[] args)throws Exception{
        if(args.length<3||args.length>4)throw new IllegalArgumentException("Expected WORLD RENDERED NEW_QUEUE [EXISTING_QUEUE]");
        AssemblyPlan plan=new AssemblyPlan();
        Path world=Paths.get(args[0]),rendered=Paths.get(args[1]);
        plan.scan(world);
        WorldSource.Legacy source=(WorldSource.Legacy)WorldSource.open(world);
        Map<String,Set<Integer>> queue=new TreeMap<>();
        for(Map.Entry<Long,Set<Long>> e:plan.groups.entrySet()){
            if(e.getValue().size()<2)continue;
            long core=e.getKey();
            WorldSource.Chunk c=source.read(x(core)>>4,z(core)>>4);
            if(c==null||c.entities.stream().noneMatch(t->t.number("x",0)==x(core)&&
                t.number("y",-1)==y(core)&&t.number("z",0)==z(core)))continue;
            Map<String,Set<Integer>> pages=new TreeMap<>();
            e.getValue().add(core);
            for(long v:e.getValue())pages.computeIfAbsent(page(v),k->new TreeSet<>()).add(slot(v));
            int missing=0;
            for(Map.Entry<String,Set<Integer>> p:pages.entrySet()){
                Map<Integer,JsonArray> rows=PublishReplay.read(rendered.resolve(p.getKey().replace(' ','_')+".json.gz"));
                String[] pair=p.getKey().split(" ");
                WorldSource.Chunk chunk=source.read(Integer.parseInt(pair[0]),Integer.parseInt(pair[1]));
                if(chunk==null)continue;
                for(int i:p.getValue()){
                    WorldSource.Section section=chunk.sections.get(i>>12);
                    if(section==null||section.blocks[i&4095]==null)continue;
                    JsonArray row=rows.get(i);
                    if(!PublishReplay.matches(source,chunk,i,row)||
                        p.getKey().equals(page(core))&&i==slot(core)&&row.get(3).getAsJsonArray().size()==0)missing++;
                }
            }
            System.out.println(x(core)+" "+y(core)+" "+z(core)+" "+e.getValue().size()+" "+missing);
            if(missing>0)pages.forEach((k,v)->queue.computeIfAbsent(k,s->new TreeSet<>()).addAll(v));
        }
        // Merge only overlapping chunks in memory. A full visual audit
        // can have millions of unrelated placements.
        try(BufferedWriter out=Files.newBufferedWriter(Paths.get(args[2]),StandardOpenOption.CREATE_NEW)){
            if(args.length==4)try(BufferedReader existing=Files.newBufferedReader(Paths.get(args[3]))){
                for(String line;(line=existing.readLine())!=null;){
                    int end=line.indexOf(' ',line.indexOf(' ')+1);
                    Set<Integer> entries=end<0?null:queue.get(line.substring(0,end));
                    if(entries==null){out.write(line);out.newLine();}
                    else for(String pos:line.substring(end+1).split(" "))entries.add(Integer.parseInt(pos));
                }
            }
            for(Map.Entry<String,Set<Integer>> p:queue.entrySet()){
                out.write(p.getKey());
                for(int i:p.getValue())out.write(" "+i);
                out.newLine();
            }
        }
    }
}
