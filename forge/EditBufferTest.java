package local.maimap;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class EditBufferTest {
    static void check(boolean value){if(!value)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        EditBuffer q=new EditBuffer();
        q.offer(-1,64,33,16,10);
        check(q.drain().equals("edit 10,-1,64,33,16"));
        for(int i=0;i<EditBuffer.LIMIT;i++)q.offer(i,100,-i,32,100);
        check(q.drain().split(" ").length==EditBuffer.LIMIT+1);
        for(int i=0;i<100000;i++)q.offer(i,40,-i,1,11);
        q.player(5231,68,-13581,33,50);
        check(q.drain()==null);
        check(q.players().equals("edit player 50,5231,68,-13581,33"));
        for(int n=0;n<100;n++){
            for(int i=0;i<1000;i++)q.player(i,68,0,0,51);
            check(q.players().split(" ").length==EditBuffer.PLAYERS+2&&q.players()==null);
        }
        // A blocked pipe must never block the producer or grow a queue.
        CountDownLatch blocked=new CountDownLatch(1),release=new CountDownLatch(1),recovered=new CountDownLatch(1);
        AtomicInteger lines=new AtomicInteger();
        q.start(line->{
            lines.incrementAndGet();
            if(line.equals("edit 3,1,2,3,16"))recovered.countDown();
            blocked.countDown();
            try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}
        });
        try{
            q.offer(0,0,0,1,1);
            check(blocked.await(3,TimeUnit.SECONDS));
            long start=System.nanoTime();
            for(int i=0;i<1000000;i++)q.offer(i,20,-i,16,2);
            long ns=System.nanoTime()-start;
            check(lines.get()==1);
            release.countDown();
            Thread.sleep(300);
            q.offer(1,2,3,16,3);
            check(recovered.await(3,TimeUnit.SECONDS));
            System.out.println("Bounded edit buffer: 1,000,000 offers behind a blocked writer in "+ns/1000+" us, no global reset");
        }finally{release.countDown();q.stop();}
    }
}
