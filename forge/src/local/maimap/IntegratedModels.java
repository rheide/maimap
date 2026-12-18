package local.maimap;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.client.multiplayer.WorldClient;
import javax.imageio.ImageIO;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/** Physical client only. Companion uploads are tied to the granting play connection. */
public final class IntegratedModels {
    private final Bridge bridge;
    private SaveJournal journal;
    private final String server=System.getProperty("maimap.captureServer","").trim();
    private final String share=System.getProperty("maimap.captureRendered","").trim();
    private final AtomicBoolean retry=new AtomicBoolean();
    private WorldClient listening;
    private final CapturePolicy edits=new CapturePolicy();
    private long started;
    private boolean remote,preferRefresh;
    private CaptureNetwork.Sender upload;
    private final Map<String,int[]> spriteData=new HashMap<>();
    private static final class Target {
        final String name;
        final boolean builtin;
        Target(Block block){
            name=block.getRegistryName().toString();
            builtin=block.getRegistryName().getResourceDomain().equals("minecraft");
        }
    }
    private final Map<Block,Target> targets=new IdentityHashMap<>();

    private void changed(int x,int z){
        if(listening!=null&&Minecraft.getMinecraft().isCallingFromMinecraftThread())
            edits.changed(x,z,System.currentTimeMillis());
    }
    private boolean matched(Minecraft mc){
        return mc.getIntegratedServer()==null&&
            mc.getCurrentServerData()!=null&&CapturePolicy.enabled(server,share,mc.getCurrentServerData().serverIP);
    }
    private Set<String> requests;
    private final Map<Chunk,Long> done=new WeakHashMap<>();
    private final Set<String> blendedSprites=new HashSet<>();
    private final Map<TextureAtlasSprite,String> sprites=new IdentityHashMap<>();
    private final ThreadPoolExecutor writer=new ThreadPoolExecutor(0,1,20,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(2),r->{Thread t=new Thread(r,"MaiMap client models");t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;});
    private final PassiveTiles observer=new PassiveTiles();
    private Chunk chunk;
    private Batch batch;
    private int cursor,delay;
    private boolean warned;

    public IntegratedModels(Bridge bridge){this.bridge=bridge;}
    @SubscribeEvent public void reload(net.minecraftforge.client.event.TextureStitchEvent.Post e){
        observer.reset();
        done.clear();sprites.clear();spriteData.clear();blendedSprites.clear();chunk=null;batch=null;
    }
    @SubscribeEvent public void tick(TickEvent.RenderTickEvent e){
        if(e.phase==TickEvent.Phase.START){observer.start();return;}
        Minecraft mc=Minecraft.getMinecraft();
        SaveJournal current=bridge.clientJournal();
        CaptureNetwork.Sender granted=bridge.network==null?null:bridge.network.sender;
        if(granted!=null&&!granted.network.isChannelOpen()&&bridge.network.sender==granted)bridge.network.sender=null;
        if(!server.isEmpty()&&(mc.getCurrentServerData()==null||
                !server.equalsIgnoreCase(mc.getCurrentServerData().serverIP)))granted=null;
        if(mc.getIntegratedServer()!=null||mc.getConnection()==null||granted==null||
            granted.network!=mc.getConnection().getNetworkManager()||!granted.active())granted=null;
        boolean companion=current==null&&(granted!=null||matched(mc));
        WorldClient next=(companion||current!=null&&mc.getIntegratedServer()!=null)&&mc.world!=null&&
            mc.world.provider.getDimension()==0?mc.world:null;
        if(journal!=current||next!=listening||remote!=companion||upload!=granted){
            observer.reset();
            upload=granted;
            if(listening!=null)listening.removeEventListener(bridge);
            listening=next;remote=companion;edits.clear();
            bridge.clientChange=next==null?null:this::changed;
            if(next!=null){
                next.addEventListener(bridge);
                if(upload!=null)System.out.println("[MaiMap] Server authorized model capture over Forge");
                else if(remote)System.out.println("[MaiMap] Trusted Forge capture active for "+server);
            }
            journal=current;targets.clear();done.clear();sprites.clear();spriteData.clear();blendedSprites.clear();chunk=null;batch=null;
            delay=60;warned=false;
        }
        observer.finish(true);
        if(listening==null||mc.player==null||
            mc.world.provider.getDimension()!=0||mc.isGamePaused()||delay-->0||writer.getQueue().remainingCapacity()==0)return;
        try{
            Set<String> wanted=remote?Collections.emptySet():current.requests;
            if(retry.getAndSet(false)){
                done.clear();chunk=null;batch=null;sprites.clear();spriteData.clear();blendedSprites.clear();
                delay=300;return;
            }
            if(requests!=wanted){targets.clear();requests=wanted;done.clear();chunk=null;batch=null;sprites.clear();spriteData.clear();blendedSprites.clear();}
            int budget=CapturePolicy.budget(remote?null:mc.getIntegratedServer().tickTimeArray);
            if(budget==0){delay=10;return;}
            if(chunk!=null&&mc.world.getChunkProvider().getLoadedChunk(chunk.x,chunk.z)!=chunk){chunk=null;batch=null;sprites.clear();spriteData.clear();blendedSprites.clear();}
            long deadline=System.nanoTime()+budget;
            if(chunk==null){
                int x=mc.player.chunkCoordX,z=mc.player.chunkCoordZ;
                long time=System.currentTimeMillis();
                // Alternate fresh coverage and invalidations so a busy machine cannot starve outer chunks.
                Chunk oldest=null;
                long oldestStart=Long.MAX_VALUE;
                search: for(int r=0;r<=8;r++)for(int b=-r;b<=r;b++)for(int a=-r;a<=r;a++){
                    if(Math.max(Math.abs(a),Math.abs(b))!=r)continue;
                    Chunk c=mc.world.getChunkProvider().getLoadedChunk(x+a,z+b);
                    if(c==null||!c.isLoaded())continue;
                    Long last=done.get(c);
                    if(last!=null){
                        if(last<oldestStart&&CapturePolicy.due(time,last,edits.at(c.x,c.z),
                                remote?0:current.lastSave(c.x,c.z))){
                            oldest=c;oldestStart=last;
                        }
                    }else if(chunk==null)chunk=c;
                    if(chunk!=null&&(!preferRefresh||oldest!=null))break search;
                }
                if(oldest!=null&&(chunk==null||preferRefresh))chunk=oldest;
                preferRefresh=chunk!=oldest;
                if(chunk==null){delay=30;return;}
                started=time;cursor=0;batch=new Batch(current,chunk.x,chunk.z,new CapturePage());
            }

            ExtendedBlockStorage[] sections=chunk.getBlockStorageArray();
            while(cursor<sections.length*4096){
                if(CapturePolicy.full(batch.count,batch.rows.size())||upload!=null&&(batch.pixels.size()>=256||batch.count>=4096||batch.rows.size()>=512)){
                    if(observer.pending())return;
                    writer.execute(batch);
                    batch=new Batch(current,chunk.x,chunk.z,batch.page);
                    return;
                }
                if((cursor&1023)==0&&System.nanoTime()>deadline)return;
                int p=cursor++;
                ExtendedBlockStorage section=sections[p>>12];
                if(section==null||section.isEmpty()){cursor=(p|4095)+1;continue;}
                int x=p&15,y=p>>8,z=(p>>4)&15;
                IBlockState s=section.get(x,y&15,z);
                Block block=s.getBlock();
                Target target=targets.get(block);
                if(target==null){
                    if(block.getRegistryName()==null)continue;
                    target=new Target(block);
                    targets.put(block,target);
                }
                boolean builtin=target.builtin;
                if(upload!=null&&(builtin||!block.hasTileEntity(s)))continue;
                if(!builtin||requests.contains(target.name)&&
                    s.getRenderType()==net.minecraft.util.EnumBlockRenderType.MODEL&&!block.hasTileEntity(s)){
                    if(System.nanoTime()>deadline){cursor--;return;}
                    BlockPos pos=new BlockPos(chunk.x*16+x,y,chunk.z*16+z);
                    batch.skipped.set(p);
                    try{
                        TileEntity tile=builtin?null:chunk.getTileEntity(pos,Chunk.EnumCreateEntityType.CHECK);
                        if((upload!=null&&tile==null)||tile instanceof net.minecraft.tileentity.TileEntitySign)continue;
                        int saved=Block.BLOCK_STATE_IDS.get(s);
                        if(saved<0)continue;
                        boolean special=tile!=null&&TileEntityRendererDispatcher.instance.getRenderer(tile)!=null;
                        if(special&&!remote&&!bridge.sampleTiles())continue;
                        List<Object> faces=BakedCapture.build(mc,pos,s,batch);
                        if(special){
                            // Keep the old sample unless the game supplies a complete draw.
                            observer.request(tile,batch,p,target.name,saved&15,faces);
                            if(observer.full())return;
                        }else if(!faces.isEmpty())batch.record(p,target.name,saved&15,faces);
                    }catch(Exception|LinkageError error){
                        if(!warned){warned=true;System.err.println("[MaiMap] Client model skipped at "+pos+": "+error);}
                    }
                }
            }
            if(observer.pending())return;
            done.put(chunk,started);
            batch.last=true;
            writer.execute(batch);
            batch=null;chunk=null;
        }catch(Exception|LinkageError problem){
            if(!warned){warned=true;System.err.println("[MaiMap] Client renderer: "+problem);}
            observer.reset();chunk=null;batch=null;delay=120;sprites.clear();spriteData.clear();blendedSprites.clear();
        }
    }
    // Copy frame pixels while on the render thread. PNG encoding and all disk IO run on the writer.
    final class Batch extends HashSet<String> implements Runnable {
        final CapturePage page;
        final BitSet skipped=new BitSet();
        boolean last;
        final SaveJournal sink;
        final CaptureNetwork.Sender destination=upload;
        final int x,z;
        final List<Object> rows=new ArrayList<>();
        final Map<String,int[]> pixels=new HashMap<>();
        int count;
        Batch(SaveJournal sink,int x,int z,CapturePage page){this.page=page;this.sink=sink;this.x=x;this.z=z;}
        String sprite(TextureAtlasSprite s)throws IOException{
            String file=sprites.get(s);
            if(file!=null){
                if(destination!=null)pixels.put(file,spriteData.get(file));
                return file;
            }
            if(s.getIconName().equals("missingno"))throw new IOException("Missing atlas sprite");
            int w=s.getIconWidth(),h=s.getIconHeight();
            int[] src=s.getFrameCount()>0?s.getFrameTextureData(0)[0]:null;
            if(src==null){
                if(bridge!=null)throw new IOException("Sprite has no CPU pixels");
                // Only the separate offline replay fixture has no bridge.
                src=Capture.readAtlasSprite(s,w,h);
            }
            file=image(java.nio.IntBuffer.wrap(src),w,h);sprites.put(s,file);
            return file;
        }
        String image(java.nio.IntBuffer src,int w,int h){
            int[] data=new int[1024];
            java.nio.ByteBuffer bytes=java.nio.ByteBuffer.allocate(4096);
            for(int i=0;i<1024;i++){
                int u=((i%32)*2+1)*w/64,v=((i/32)*2+1)*h/64;
                bytes.putInt(data[i]=src.get(v*w+u));
            }
            String file=UUID.nameUUIDFromBytes(bytes.array())+".png";
            // A texture with no opaque pixels loses its glass entirely in the
            // cutout pass. Binary alpha and fully invisible masks stay cutouts.
            int maxAlpha=0;
            for(int pixel:data)maxAlpha=Math.max(maxAlpha,pixel>>>24);
            if(maxAlpha>0&&maxAlpha<255)blendedSprites.add(file);
            if(destination!=null){
                if(spriteData.size()>=512){sprites.clear();spriteData.clear();}
                spriteData.put(file,data);
            }
            pixels.put(file,data);return file;
        }
        void record(int p,String name,int meta,List<Object> faces){
            // Split before starting a block so even a 4096-quad model fits.
            count+=faces.size();
            List<Object> quads=new ArrayList<>();
            for(Object item:faces){
                Map<?,?> face=(Map<?,?>)item;
                float[][] v=(float[][])face.get("vertices"),points=new float[4][3],uv=new float[4][2];
                int side=Arrays.asList("east","west","up","down","south","north").indexOf(face.get("face"));
                for(int k=0;k<4;k++){
                    for(int j=0;j<5;j++){
                        if(!Float.isFinite(v[k][j]))return;
                        float value=Math.round(v[k][j]*4096f)/4096f;
                        if(j<3)points[k][j]=value;else uv[k][j-3]=value;
                    }
                }
                quads.add(new Object[]{side,face.get("png"),points,uv,"TRANSLUCENT".equals(face.get("layer"))||blendedSprites.contains(face.get("png")),null,face.get("litColors")});
            }
            rows.add(new Object[]{p,name,meta,quads});
            skipped.clear(p);
        }
        public void run(){
            try{
                if(page.failed)return;
                if(destination!=null){destination.upload(x,z,rows,pixels);return;}
                Path dir=sink==null?Paths.get(share):sink.directory.resolve("rendered");
                Path file=dir.resolve(x+"_"+z+".json.gz");
                if(sink==null){
                    if(!dir.isAbsolute()||!Files.isDirectory(dir))throw new IOException("Mount the absolute captureRendered folder first");
                }else Files.createDirectories(dir);
                for(Map.Entry<String,int[]> e:pixels.entrySet()){
                    Path png=dir.resolve(e.getKey());
                    if(Files.exists(png))continue;
                    BufferedImage image=new BufferedImage(32,32,BufferedImage.TYPE_INT_ARGB);
                    image.setRGB(0,0,32,32,e.getValue(),0,32);
                    ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                    ImageIO.write(image,"PNG",bytes);write(png,bytes.toByteArray());
                }
                if(!last){page.append(rows,skipped);return;}
                byte[] compressed=page.finish(file,rows,skipped);
                if(compressed==null)return;
                boolean same=Files.exists(file)&&Arrays.equals(compressed,Files.readAllBytes(file));
                Path pending=dir.resolve(x+"_"+z+".pending");
                if(same&&(sink!=null||!Files.exists(pending)))return;
                if(sink==null)Files.write(pending,new byte[0]);
                if(!same)write(file,compressed);
                if(sink!=null)sink.rendered(x,z);
                else{
                    CaptureInbox.signal(dir,x,z);
                    Files.deleteIfExists(pending);
                }
            }catch(IOException|RuntimeException error){
                page.failed=true;
                if(!retry.getAndSet(true))System.err.println("[MaiMap] Cannot publish client models: "+error);
            }
        }
        void write(Path file,byte[] data)throws IOException{
            Path tmp=Files.createTempFile(file.getParent(),"render-",".tmp");
            try{
                Files.write(tmp,data);
                Files.move(tmp,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            }finally{Files.deleteIfExists(tmp);}
        }
    }
}
