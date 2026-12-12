package local.maimap;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

// Sample the dimension provider itself. Both its period and the progression of
// its world time can differ from the overworld, even on the same server tick.
final class SunClock {
    final String session=UUID.randomUUID().toString();
    double previous,arc,rate;
    long dayTime,previousTimeStep,started;
    int samples,revision;
    boolean initialized,haveRate;
    void sample(double angle,long time,int dim,boolean sky, Path directory, SaveJournal journal) throws IOException {
        if(!Double.isFinite(angle))return;
        long now=System.nanoTime(),step=time-dayTime;
        double turn=angle-previous;
        turn-=Math.floor(turn+.5);
        boolean jump=initialized && ((Math.abs(step-previousTimeStep)>100 && step!=0) ||
            (Math.abs(turn)>.04 && Math.abs(turn)>10*Math.abs(rate)/20));
        if(!initialized||jump){
            started=now;samples=0;arc=0;rate=0;haveRate=false;
            if(jump)revision++;
        }else{arc+=turn;samples++;}
        boolean publish=!initialized||jump||samples>=100;
        initialized=true;previous=angle;dayTime=time;previousTimeStep=step;
        if(!publish)return;
        if(samples>0){
            double measured=arc*1e9/Math.max(1L,now-started);
            rate=measured==0||!haveRate?measured:(rate*.35+measured*.65);haveRate=true;
        }
        JsonObject signal=new JsonObject();
        signal.addProperty("dimension",dim);signal.addProperty("session",session);
        signal.addProperty("revision",revision);signal.addProperty("sampledAt",System.currentTimeMillis());
        signal.addProperty("angle",angle);signal.addProperty("turnsPerSecond",rate);
        signal.addProperty("hasSky",sky);
        if(journal!=null)journal.clock(dim,signal);
        else SaveJournal.writeClock(directory,dim,signal);
        started=now;samples=0;arc=0;
    }
}
