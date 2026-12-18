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
        // At most seven sparse rows. No decoded chunk survives a refresh.
        boolean pending=true,player;
        final List<int[]> rows=new ArrayList<>(7);
        void include(Set<Long> needed){
            for(int a=(x-2)>>4;a<=(x+2)>>4;a++)
                for(int b=(z-2)>>4;b<=(z+2)>>4;b++)needed.add(key(a,b));
        }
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
        if(line.length()>4096)return;
        if(!input.offer(line)&&!line.equals("saved")){
            // A slow publication must not let background ticks push player
            // actions out of the pipe queue. One producer, one consumer.
            for(String old:input)if(!old.startsWith("player ")&&input.remove(old))break;
            if(!input.offer(line)&&line.startsWith("player ")){
                input.poll();input.offer(line);
            }
        }
    }
    private void invalidate(Edit changed){
        dirty=true;
        // Each hint owns its block and adjacent faces. Those faces in turn
        // depend on states up to two blocks away, including across chunks.
        for(Edit e:edits.values())
            if(Math.abs(changed.x-e.x)+Math.abs(changed.y-e.y)+Math.abs(changed.z-e.z)<=2)
                e.pending=true;
    }
    void accept(String line,long now){
        if(line.equals("reset")){edits.clear();dirty=true;return;}
        boolean player=line.startsWith("player ");
        if(player)line=line.substring(7);
        Map<Long,Edit> batch=new LinkedHashMap<>();
        Set<Long> needed=new HashSet<>();
        try{
            for(String row:line.split(" ")){
                Edit e=new Edit(row,now);
                if(!covered.contains(e.x,e.z)||watermarks.getOrDefault(key(e.x>>4,e.z>>4),0L)>e.time)continue;
                long p=pos(e.x,e.y,e.z);
                Edit previous=batch.getOrDefault(p,edits.get(p));
                if(previous!=null&&(previous.time>e.time||previous.time==e.time&&previous.player&&!player))continue;
                e.player=player||previous!=null&&previous.player;
                e.include(needed);
                if(!player&&needed.size()>MAX_CHUNKS||batch.size()>=64)return;
                batch.put(p,e);
            }
        }catch(IllegalArgumentException bad){return;}
        for(Map.Entry<Long,Edit> entry:batch.entrySet()){
            Edit old=edits.remove(entry.getKey()),e=entry.getValue();
            if(old==null&&edits.size()==MAX_EDITS){
                // Prefer replacing a background hint, even if the player
                // started a build before a machine or a fluid ticked.
                Edit victim=null;
                for(Edit candidate:edits.values())if(!candidate.player){victim=candidate;break;}
                if(victim==null){
                    if(!e.player)continue;
                    victim=edits.values().iterator().next();
                }
                edits.remove(pos(victim.x,victim.y,victim.z));
                invalidate(victim);
            }
            edits.put(entry.getKey(),e);
            invalidate(e);
        }
    }
    private void retire(java.util.function.Predicate<Edit> done){
        Iterator<Edit> it=edits.values().iterator();
        while(it.hasNext()){
            Edit e=it.next();
            if(done.test(e)){it.remove();invalidate(e);}
        }
    }
    // Called only after committing the reread. A capture invalidation (stamp
    // zero) or a save preceding a newer edit must not retire that edit.
    void confirmed(Map<Long,Long> saved){
        for(Map.Entry<Long,Long> entry:saved.entrySet())
            watermarks.merge(entry.getKey(),entry.getValue(),Math::max);
        if(saved.isEmpty()||edits.isEmpty())return;
        retire(e->saved.getOrDefault(key(e.x>>4,e.z>>4),0L)>e.time);
        // A save may also include changes for which there was no hint.
        Set<Long> halo=new HashSet<>();
        for(Edit e:edits.values()){
            halo.clear();e.include(halo);
            if(!Collections.disjoint(halo,saved.keySet())){e.pending=true;dirty=true;}
        }
    }
    boolean waitForWork(Engine app,Surface surface,long deadline)throws InterruptedException{
        long now=System.currentTimeMillis();
        if(!app.live||!(surface.world instanceof Legacy)||!Boolean.parseBoolean(app.options.getProperty("livePreviews","true")))
            return app.stop.await(Math.max(0,deadline-now),TimeUnit.MILLISECONDS);
        while(app.stop.getCount()!=0){
            now=System.currentTimeMillis();
            if(now>=expire&&!edits.isEmpty()){
                long cutoff=now-TTL;
                retire(e->e.time<=cutoff);
                expire=now+1000;
            }
            if(dirty&&now>=next){
                dirty=false;
                try{
                    app.web.changes.preview(render((Legacy)surface.world,surface.models));
                }catch(RuntimeException bad){
                    System.err.println("[MaiMap] Skipping preview refresh: "+bad);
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
    private final Map<Long,List<Edit>> cells=new LinkedHashMap<>();
    private void add(Edit owner,int x,int y,int z){
        if(y>=0&&y<=255&&covered.contains(x,z))
            cells.computeIfAbsent(pos(x,y,z),k->new ArrayList<>()).add(owner);
    }
    private String snapshot(){
        Map<Long,int[]> result=new LinkedHashMap<>();
        for(Edit e:edits.values())for(int[] row:e.rows)
            result.put(pos(row[0],row[1],row[2]),row);
        String json=IO.JSON.toJson(result.values());
        return json.length()<=128*1024?json:"[]";
    }
    // Separate small batches may collectively exceed the per-refresh limit.
    // Defer excess work without removing already published rows.
    List<Edit> select(Set<Long> needed){
        List<Edit> selected=new ArrayList<>();
        for(int pass=0;pass<2;pass++)for(Edit e:edits.values())if(e.pending&&e.player==(pass==0)){
            Set<Long> extra=new HashSet<>();
            e.include(extra);
            extra.removeAll(needed);
            if(needed.size()+extra.size()>MAX_CHUNKS){dirty=true;continue;}
            needed.addAll(extra);
            selected.add(e);
        }
        return selected;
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
    String render(Legacy world,Models models){
        if(edits.isEmpty())return "[]";
        try{
            Set<Long> needed=new LinkedHashSet<>();
            List<Edit> selected=select(needed);
            Anvil.PreviewBudget budget=new Anvil.PreviewBudget();
            Set<Long> read=new HashSet<>();
            List<Edit> ready=new ArrayList<>();
            for(Edit e:selected){
                e.pending=false;
                e.rows.clear();
                Set<Long> halo=new LinkedHashSet<>();
                e.include(halo);
                try{
                    for(long k:halo)if(read.add(k)){
                        Chunk c=world.read((int)(k>>32),(int)k,budget);
                        if(c!=null)chunks.put(k,c);
                    }
                    ready.add(e);
                }catch(IOException|RuntimeException bad){
                    // Skip this edit and leave later ones pending. Stop here
                    // because an unsuccessful decode may exhaust the budget.
                    dirty=true;
                    break;
                }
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
            }
            for(Edit e:ready){
                if(!overlay.containsKey(pos(e.x,e.y,e.z)))continue;
                add(e,e.x,e.y,e.z);
                for(int f=0;f<6;f++)add(e,e.x+DX[f],e.y+DY[f],e.z+DZ[f]);
            }
            for(long p:cells.keySet()){
                int x=unpackX(p),z=unpackZ(p),y=(int)(p&255);
                State s=state(x,y,z);
                if(s==null){
                    if(overlay.containsKey(p))for(Edit e:cells.get(p))e.rows.add(new int[]{x,y,z,-1,0,0});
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
                // Bit 7 marks a neighbor face refresh. The saved viewer
                // mesh may have a richer position-specific model here.
                int flags=(m.model?(visible==0?0:64):visible)|(overlay.containsKey(p)?0:128);
                for(Edit e:cells.get(p))e.rows.add(new int[]{x,y,z,m.id,flags,
                    m.model&&!m.kind.equals("captured")?Surface.connections(mask):0});
            }
            return snapshot();
        }finally{chunks.clear();cells.clear();overlay.clear();}
    }
}
