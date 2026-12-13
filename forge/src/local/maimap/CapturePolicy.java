package local.maimap;

/** Client scheduling only. The server continues to select saved terrain. */
final class CapturePolicy {
    // No chunk lookups or allocation in block and render callbacks. The 17x17
    // active window fits without collisions. Check the full key after movement.
    private final long[] keys=new long[1024],times=new long[1024];
    void clear(){java.util.Arrays.fill(times,0);}
    void changed(int bx,int bz,long now){
        for(int x=(bx-1)>>4;x<=(bx+1)>>4;x++)
            for(int z=(bz-1)>>4;z<=(bz+1)>>4;z++){
                int i=(x&31)+32*(z&31);
                keys[i]=((long)x<<32)|(z&0xffffffffL);
                times[i]=now;
            }
    }
    long at(int x,int z){
        int i=(x&31)+32*(z&31);
        return keys[i]==(((long)x<<32)|(z&0xffffffffL))?times[i]:0;
    }
    // Read the existing tick history as a hint only. No new work on server ticks.
    static int budget(long[] ticks){
        if(ticks==null)return 850000;
        long total=0;
        int count=0;
        for(long ns:ticks)if(ns>0){
            total+=Math.min(100000000L,ns);
            count++;
        }
        if(count<10)return 850000;
        if(total>=45000000L*count)return 0;
        return total>=35000000L*count?250000:850000;
    }
    static boolean enabled(String server,String folder,String connected){
        return !server.isEmpty()&&!folder.isEmpty()&&server.equalsIgnoreCase(connected);
    }
    static boolean due(long now,long started,long edit,long saved){
        long age=now-started;
        return age<0||age>=300000||age>=5000&&edit>started||age>=30000&&saved>started;
    }
    static boolean full(int faces,int rows){
        return faces>=20480||rows>=4096;
    }
}
