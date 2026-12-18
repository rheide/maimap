package local.maimap.engine;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import local.maimap.engine.WorldSource.*;
import local.maimap.engine.Models.Material;
import static local.maimap.engine.ArchiveUpdates.key;

/** Ephemeral hints for the hosted Overworld. Only the map writer reads the
 * saved world. No hint can allocate a catalog entry or touch a publication. */
final class LiveEdits {
    private static final int MAX_EDITS=256,MAX_CHUNKS=16;
    private static final long TTL=90000;
    final BlockingQueue<String> input=new ArrayBlockingQueue<>(8);
    final Map<Long,Edit> edits=new LinkedHashMap<>();
    // A save can complete while an edit is still waiting on the pipe.
    private final Map<Long,Long> watermarks=new LinkedHashMap<Long,Long>(256,.75f,true){
        protected boolean removeEldestEntry(Map.Entry<Long,Long> entry){return size()>8192;}
    };
    static boolean inside(com.google.gson.JsonObject t,int x,int z){
        if(t==null)return false;
        int dx=x-IO.num(t,"x"),dz=z-IO.num(t,"z");
        return dx>=0&&dz>=0&&dx<IO.num(t,"width")&&dz<IO.num(t,"depth");
    }
    interface Coverage {boolean contains(int x,int z);}
    Coverage covered=(x,z)->false;
    private boolean dirty;
    private long next,expire;
    private static long pos(int x,int y,int z){
        return ((long)x&0x3ffffff)<<38|((long)z&0x3ffffff)<<8|y;
    }
    static int unpackX(long p){return (int)(p>>38);}
    static int unpackZ(long p){return (int)(p<<30>>38);}
    static final class Edit {
        final int x,y,z,code;
        final long time;
        Edit(String row,long now){
            String[] fields=row.split(",");
            if(fields.length!=5)throw new IllegalArgumentException();
            time=Long.parseLong(fields[0]);
            x=Integer.parseInt(fields[1]);y=Integer.parseInt(fields[2]);z=Integer.parseInt(fields[3]);
            code=Integer.parseInt(fields[4]);
            if(Math.abs((long)x)>30000000||Math.abs((long)z)>30000000||y<0||y>255||
               code<0||code>1048575||time>now+1000||time<now-TTL)throw new IllegalArgumentException();
        }
    }
    void offer(String line){
        if(line.length()>4096||!input.offer(line)){input.clear();input.offer("reset");}
    }
    void accept(String line,long now){
        dirty=true;
        if(line.equals("reset")){edits.clear();return;}
        try{
            for(String row:line.split(" ")){
                Edit e=new Edit(row,now);
                if(!covered.contains(e.x,e.z)||watermarks.getOrDefault(key(e.x>>4,e.z>>4),0L)>e.time)continue;
                long p=pos(e.x,e.y,e.z);
                Edit previous=edits.get(p);
                if(previous==null||previous.time<=e.time)edits.put(p,e);
                if(edits.size()>MAX_EDITS){edits.clear();return;}
            }
        }catch(IllegalArgumentException bad){edits.clear();}
    }
    // Called only after committing the reread. A capture invalidation (stamp
    // zero) or a save preceding a newer edit must not retire that edit.
    void confirmed(Map<Long,Long> saved){
        for(Map.Entry<Long,Long> entry:saved.entrySet())
            watermarks.merge(entry.getKey(),entry.getValue(),Math::max);
        if(!edits.isEmpty()&&edits.values().removeIf(e->saved.getOrDefault(key(e.x>>4,e.z>>4),0L)>e.time))
            dirty=true;
    }
    boolean waitForWork(Engine app,Surface surface,long deadline)throws InterruptedException{
        long now=System.currentTimeMillis();
        if(!app.live||!(surface.world instanceof Legacy)||!Boolean.parseBoolean(app.options.getProperty("livePreviews","true")))
            return app.stop.await(Math.max(0,deadline-now),TimeUnit.MILLISECONDS);
        while(app.stop.getCount()!=0){
            now=System.currentTimeMillis();
            if(now>=expire&&!edits.isEmpty()){
                long cutoff=now-TTL;
                dirty|=edits.values().removeIf(e->e.time<=cutoff);
                expire=now+1000;
            }
            if(dirty&&now>=next){
                dirty=false;
                try{
                    app.web.changes.preview(render((Legacy)surface.world,surface.models));
                }catch(IOException|RuntimeException bad){
                    edits.clear();app.web.changes.preview("[]");
                }
                next=System.currentTimeMillis()+150;
            }
            long wait=Math.min(250,deadline-System.currentTimeMillis());
            if(wait<=0)return false;
            if(dirty)wait=Math.min(wait,Math.max(1,next-System.currentTimeMillis()));
            String line=input.poll(wait,TimeUnit.MILLISECONDS);
            if(line!=null){
                now=System.currentTimeMillis();
                for(int i=0;i<8&&line!=null;i++){
                    if(line.equals("saved"))deadline=Math.min(deadline,now+250);
                    else accept(line,now);
                    if(i<7)line=input.poll();
                }
            }
        }
        return true;
    }
    static final int[] DX={1,-1,0,0,0,0},DY={0,0,1,-1,0,0},DZ={0,0,0,0,1,-1};
    private final Map<Long,Chunk> chunks=new HashMap<>();
    private final Map<Long,State> overlay=new HashMap<>();
    private final Set<Long> cells=new LinkedHashSet<>();
    private void add(int x,int y,int z){
        if(y>=0&&y<=255&&covered.contains(x,z))cells.add(pos(x,y,z));
    }
    private State state(int x,int y,int z){
        if(y<0||y>255)return null;
        long p=pos(x,y,z);
        if(overlay.containsKey(p))return overlay.get(p);
        Chunk c=chunks.get(key(x>>4,z>>4));
        if(c==null)return null;
        Section sec=c.sections.get(y>>4);
        return sec==null?null:sec.blocks[((y&15)<<8)|((z&15)<<4)|(x&15)];
    }
    private static Material known(Models models,State s){
        if(s==null)return null;
        Material m=models.published==null?models.states.get(s.key):models.published.find(s);
        if(m==null||models.published!=null&&(m.id>=models.published.rows||models.published.unresolved.contains(m.id)))return null;
        return m;
    }
    private static boolean supported(Material m){
        return m!=null&&(!m.model||m.kind.equals("native")||m.kind.equals("pane")||
            m.kind.equals("fence")||m.kind.equals("wall")||m.kind.equals("captured"));
    }
    String render(Legacy world,Models models)throws IOException{
        if(edits.isEmpty())return "[]";
        try{
            Set<Long> needed=new HashSet<>();
            for(Edit e:edits.values()){
                for(int a=(e.x-2)>>4;a<=(e.x+2)>>4;a++)
                    for(int b=(e.z-2)>>4;b<=(e.z+2)>>4;b++)needed.add(key(a,b));
                if(needed.size()>MAX_CHUNKS){edits.clear();return "[]";}
            }
            Anvil.PreviewBudget budget=new Anvil.PreviewBudget();
            for(long k:needed){
                Chunk c=world.read((int)(k>>32),(int)k,budget);
                if(c!=null)chunks.put(k,c);
            }
            for(Edit e:edits.values()){
                Chunk c=chunks.get(key(e.x>>4,e.z>>4));
                if(c==null)continue;
                int column=((e.z&15)<<4)|(e.x&15);
                Section sec=c.sections.get(e.y>>4);
                if(e.y<c.roof[column]&&(sec==null||WorldSource.nibble(sec.sky,((e.y&15)<<8)|column)==0))continue;
                if(e.code!=0&&!world.ids.containsKey(e.code>>4))continue;
                State s=e.code==0?null:world.states.computeIfAbsent(e.code,world::resolve);
                if(e.code!=0&&(s==null||!supported(known(models,s))))continue;
                overlay.put(pos(e.x,e.y,e.z),s);
                add(e.x,e.y,e.z);
                for(int f=0;f<6;f++)add(e.x+DX[f],e.y+DY[f],e.z+DZ[f]);
            }
            List<int[]> rows=new ArrayList<>();
            for(long p:cells){
                int x=unpackX(p),z=unpackZ(p),y=(int)(p&255);
                State s=state(x,y,z);
                if(s==null){
                    if(overlay.containsKey(p))rows.add(new int[]{x,y,z,-1,0,0});
                    continue;
                }
                Material m=known(models,s);
                if(!supported(m)||!overlay.containsKey(p)&&m.kind.equals("captured"))continue;
                int visible=0,mask=0;
                for(int f=0;f<6;f++){
                    State n=state(x+DX[f],y+DY[f],z+DZ[f]);
                    Material neighbor=known(models,n);
                    if(n!=null&&neighbor==null)continue;
                    if(Surface.connected(m,neighbor))mask|=1<<f;
                    if(Surface.exposed(m,neighbor,false))visible|=1<<f;
                }
                rows.add(new int[]{x,y,z,m.id,m.model?(visible==0?0:64):visible,
                    m.model&&!m.kind.equals("captured")?Surface.connections(mask):0});
            }
            String json=IO.JSON.toJson(rows);
            if(json.length()>128*1024){edits.clear();return "[]";}
            return json;
        }finally{chunks.clear();cells.clear();overlay.clear();}
    }
}
