package local.maimap;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Lossy hints only. Never block a game tick behind the map process. */
final class EditBuffer {
    static final int LIMIT=64;
    private final int[] rows=new int[LIMIT*4],copy=new int[LIMIT*4];
    private final long[] times=new long[LIMIT],stamps=new long[LIMIT];
    private final AtomicBoolean busy=new AtomicBoolean();
    private volatile boolean overflow;
    private final AtomicBoolean saved=new AtomicBoolean();
    void saved(){saved.set(true);}
    private int size;
    private final ScheduledExecutorService sender=Executors.newSingleThreadScheduledExecutor(r->{
        Thread t=new Thread(r,"MaiMap edit hints");
        t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;
    });
    void start(Consumer<String> send){
        sender.scheduleWithFixedDelay(()->{
            String line=drain();
            if(line!=null)send.accept(line);
            if(saved.getAndSet(false))send.accept("edit saved");
        },125,125,TimeUnit.MILLISECONDS);
    }
    void stop(){sender.shutdownNow();}
    void discard(){overflow=true;}
    void offer(int x,int y,int z,int state,long now){
        if(overflow||state<0)return;
        if(!busy.compareAndSet(false,true))return;
        try{
            if(size==LIMIT){overflow=true;return;}
            int offset=4*size;
            rows[offset]=x;rows[offset+1]=y;rows[offset+2]=z;rows[offset+3]=state;
            times[size++]=now;
        }finally{busy.set(false);}
    }
    String drain(){
        if(!busy.compareAndSet(false,true))return null;
        int count;
        try{
            count=size;size=0;
            // This batch is incomplete. Never reset unrelated previews.
            if(overflow){overflow=false;return null;}
            if(count==0)return null;
            System.arraycopy(rows,0,copy,0,4*count);
            System.arraycopy(times,0,stamps,0,count);
        }finally{busy.set(false);}
        StringBuilder batch=new StringBuilder("edit");
        for(int i=0;i<count;i++){
            batch.append(' ').append(stamps[i]);
            for(int j=0;j<4;j++)batch.append(',').append(copy[i*4+j]);
        }
        return batch.toString();
    }
}
