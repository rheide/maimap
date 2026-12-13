package local.maimap.engine;

import java.util.*;
import com.google.gson.JsonObject;
import static local.maimap.engine.ArchiveUpdates.key;
import static local.maimap.engine.IO.num;

/** Single manual job on the existing writer. The pipe reader only posts requests. */
final class AreaRender {
    static final class Job {
        final boolean fill;
        final int x,z,radius;
        final Set<String> visited=new HashSet<>();
        volatile boolean cancelled;
        int left,top,cols,total,done,written,errors;

        Job(String verb,int x,int z,int radius){
            if(!verb.equals("render")&&!verb.equals("fill")||radius<0||radius>4096||
                Math.abs((long)x)+radius>30000000||Math.abs((long)z)+radius>30000000)
                throw new IllegalArgumentException();
            this.x=x;this.z=z;this.radius=radius;fill=verb.equals("fill");
        }
        void grid(int ox,int oz){
            left=(x-radius-ox)>>7;top=(z-radius-oz)>>7;
            cols=((x+radius-ox)>>7)-left+1;
            total=cols*(((z+radius-oz)>>7)-top+1);
        }
        String summary(){
            return (fill?"fill ":"render ")+x+" "+z+" "+radius+" | "+done+"/"+total+
                " grid cells, "+written+" tiles written"+(errors==0?"":", "+errors+" read failures (see server log)");
        }
    }
    static void readFailure(Job job,int x,int z,java.io.IOException e){
        if(job!=null)job.errors++;
        System.err.println("[MaiMap] Cannot read saved terrain near "+x+", "+z+": "+e);
    }
    private volatile Job job;
    boolean pending(){return job!=null;}
    static void report(String text){System.out.println("[MaiMap task] "+text);}
    synchronized void request(String line){
        if(line.equals("cancel")){
            if(job==null)report("No active area render.");
            else{job.cancelled=true;report("Cancellation requested.");}
            return;
        }
        if(job!=null){report("An area render is already active. Cancel it first.");return;}
        String[] args=line.split(" ");
        try{
            if(args.length!=4)throw new IllegalArgumentException();
            job=new Job(args[0],Integer.parseInt(args[1]),Integer.parseInt(args[2]),Integer.parseInt(args[3]));
            report("Queued "+line);
        }catch(IllegalArgumentException e){report("Invalid render request.");}
    }
    synchronized void ready(){if(job==null)report("Ready.");}

    void batch(Engine app,ArchiveUpdates archive)throws Exception{
        Job current=job;
        if(current==null)return;
        int ox=archive==null?app.x:0,oz=archive==null?app.z:0;
        if(current.total==0)current.grid(ox,oz);
        app.nearby.regions.clear();
        Set<String> changed=new LinkedHashSet<>();
        int writes=current.written;
        // Limit work between journal polls and avoid publishing once per tile.
        for(int n=0;n<128&&current.done<current.total&&current.written-writes<16;n++){
            if(current.cancelled||app.stop.getCount()==0)break;
            int i=current.left+current.done%current.cols,j=current.top+current.done/current.cols;
            int x=ox+i*128,z=oz+j*128;
            if(archive==null){
                if(app.nearby.renderCell(x,z,current.fill,current))current.written++;
            }else{
                if(!current.fill){
                    for(JsonObject t:archive.bins.getOrDefault(key(i,j),Collections.emptyList())){
                        if(current.cancelled||app.stop.getCount()==0)break;
                        int a=num(t,"x"),b=num(t,"z");
                        if(a>current.x+current.radius||b>current.z+current.radius||
                           a+num(t,"width")<=current.x-current.radius||b+num(t,"depth")<=current.z-current.radius)continue;
                        String k=key(t);
                        if(current.visited.add(k)&&archive.rebuild(t,current)){
                            changed.add(k);archive.delta.put(k,t);
                        }
                    }
                }
                if(!current.cancelled)archive.fillCell(x,z,changed,current);
                current.written=writes+changed.size();
            }
            current.done++;
        }
        if(current.written>writes){
            if(archive==null)app.publish();
            else archive.publishChanges(changed);
        }
        synchronized(this){
            boolean finished=current.cancelled||current.done==current.total;
            report((current.cancelled?"Cancelled ":finished?"Completed ":"Working ")+current.summary());
            if(finished)job=null;
        }
    }
}
