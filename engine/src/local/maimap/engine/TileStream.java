package local.maimap.engine;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import static local.maimap.engine.IO.hex;

/** Read-only protocol. Clients name existing cache entries, never their contents.
 * One sender owns all mutable transfer offsets. Browser acknowledgements limit
 * queued TCP bytes, so an obsolete view can be abandoned between frames. */
final class TileStream {
    private static final int BLOCK=60*1024, WINDOW=12;
    private final Web site;
    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final Map<Integer,Job> jobs=new LinkedHashMap<>();
    private int outstanding;
    private boolean stopped,subscribed,notice;
    void changed(){synchronized(jobs){notice=true;jobs.notifyAll();}}
    private long lastRefill=System.nanoTime();
    private int credits=512;

    private static final class Job {
        final int id;
        final String hash;
        final boolean model;
        Job(int id,String hash,boolean model){this.id=id;this.hash=hash;this.model=model;}
    }
    TileStream(Web site,Socket socket,InputStream in)throws IOException{
        this.site=site;this.socket=socket;
        this.in=new DataInputStream(in);
        this.out=new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(),65536));
    }
    void run(Executor threads)throws IOException{
        threads.execute(()->{
            try{send();}
            catch(IOException ignored){}
            catch(InterruptedException e){Thread.currentThread().interrupt();}
            finally{try{socket.close();}catch(IOException ignored){}}
        });
        try{
            for(;;){
                int op=in.readUnsignedByte(),n=in.readUnsignedByte();
                // Single masked binary commands, or standard control frames.
                if((n&128)==0||(n&127)>125||(op!=130&&op!=136&&op!=137&&op!=138))return;
                byte[] mask=new byte[4],message=new byte[n&127];
                in.readFully(mask);in.readFully(message);
                for(int i=0;i<message.length;i++)message[i]^=mask[i&3];
                if(op==136){control(136,new byte[0]);return;}
                if(op==137){control(138,message);continue;}
                if(op==130&&!command(message))return;
            }
        }finally{site.changes.listeners.remove(this);synchronized(jobs){stopped=true;jobs.notifyAll();}}
    }
    private synchronized void control(int op,byte[] bytes)throws IOException{
        out.writeByte(op);out.writeByte(bytes.length);out.write(bytes);out.flush();
    }
    private boolean command(byte[] data){
        synchronized(jobs){
            if(data.length==1&&data[0]==5&&!subscribed){
                subscribed=true;site.changes.listeners.add(this);return true;
            }
            if(data.length==1&&data[0]==4&&outstanding>0){
                outstanding--;jobs.notifyAll();return true;
            }
            if(data.length<5)return false;
            ByteBuffer b=ByteBuffer.wrap(data);
            int op=b.get(),id=b.getInt();
            if(op==3&&data.length==5){jobs.remove(id);jobs.notifyAll();return true;}
            if(!((op==1&&data.length==37)||(op==2&&data.length==38&&(data[37]&255)<32)))return false;
            long now=System.nanoTime();
            if(now-lastRefill>=1000000000L){credits=512;lastRefill=now;}
            if(--credits<0||jobs.size()>=48||jobs.containsKey(id))return false;
            jobs.put(id,new Job(id,hex(Arrays.copyOfRange(data,5,data.length)),op==2));
            jobs.notifyAll();return true;
        }
    }
    private void send()throws IOException,InterruptedException{
        while(true){
            Job job;
            synchronized(jobs){
                while(!stopped&&!notice&&(jobs.isEmpty()||outstanding>=WINDOW))jobs.wait();
                if(stopped)return;
                if(notice){notice=false;job=null;}
                else{
                    job=jobs.values().iterator().next();
                    for(Job j:jobs.values())if(j.model){job=j;break;}
                }
            }
            if(job==null){frame(0,new byte[0],0,0);continue;}
            byte[] member;
            if(job.model){
                LiveIndex.Batch batch=LiveIndex.plan(site.site,"batch/parts1/"+job.hash,site.meshCache,site.liveIndex);
                member=batch==null?null:batch.memory[0];
            }else member=site.browserCache.get(job.hash,-1,8388608);
            if(member==null||member.length<=1)member=new byte[0];
            int pos=0;
            do{
                int size=Math.min(BLOCK,member.length-pos);
                synchronized(jobs){
                    while(!stopped&&jobs.get(job.id)==job&&outstanding>=WINDOW)jobs.wait();
                    if(stopped)return;
                    if(jobs.get(job.id)!=job)break;
                    if(pos+size==member.length)jobs.remove(job.id);
                    outstanding++;
                }
                frame(job.id,member,pos,size);
                pos+=size;
            }while(pos<member.length);
        }
    }
    private synchronized void frame(int id,byte[] bytes,int pos,int size)throws IOException{
        out.writeByte(130);
        if(size+8<126)out.writeByte(size+8);
        else{out.writeByte(126);out.writeShort(size+8);}
        out.writeInt(id);out.writeInt(bytes.length);out.write(bytes,pos,size);out.flush();
    }
}
