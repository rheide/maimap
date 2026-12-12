package local.maimap;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPOutputStream;
import javax.imageio.ImageIO;
import com.google.gson.Gson;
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

/** Physical client only. Never request a chunk, change a block, or sample a remote server. */
public final class IntegratedModels {
    private final Bridge bridge;
    private SaveJournal journal;
    private WorldQuads dispatcher;
    private Set<String> requests;
    private final Map<Chunk,Long> done=new WeakHashMap<>();
    private final Map<TextureAtlasSprite,String> sprites=new IdentityHashMap<>();
    private final ThreadPoolExecutor writer=new ThreadPoolExecutor(0,1,20,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(4),r->{Thread t=new Thread(r,"MaiMap client models");t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;});
    private Chunk chunk;
    private Batch batch;
    private int cursor,delay;
    private boolean warned;

    public IntegratedModels(Bridge bridge){this.bridge=bridge;}
    @SubscribeEvent public void reload(net.minecraftforge.client.event.TextureStitchEvent.Post e){
        done.clear();sprites.clear();dispatcher=null;chunk=null;batch=null;
    }
    @SubscribeEvent public void tick(TickEvent.RenderTickEvent e){
        if(e.phase!=TickEvent.Phase.END)return;
        Minecraft mc=Minecraft.getMinecraft();
        SaveJournal current=bridge.clientJournal();
        if(journal!=current){
            journal=current;done.clear();sprites.clear();chunk=null;batch=null;dispatcher=null;
            delay=60;warned=false;
        }
        if(current==null||mc.world==null||mc.player==null||mc.getIntegratedServer()==null||
            mc.world.provider.getDimension()!=0||mc.isGamePaused()||delay-->0||writer.getQueue().remainingCapacity()==0)return;
        try{
            if(requests!=current.requests){requests=current.requests;done.clear();chunk=null;batch=null;sprites.clear();}
            if(dispatcher==null)dispatcher=new WorldQuads(mc);
            if(chunk!=null&&mc.world.getChunkProvider().getLoadedChunk(chunk.x,chunk.z)!=chunk){chunk=null;batch=null;sprites.clear();}
            if(chunk==null){
                int x=mc.player.chunkCoordX,z=mc.player.chunkCoordZ;
                long time=System.currentTimeMillis();
                for(int r=0;r<=8&&chunk==null;r++)for(int b=-r;b<=r&&chunk==null;b++)for(int a=-r;a<=r;a++){
                    if(Math.max(Math.abs(a),Math.abs(b))!=r)continue;
                    Chunk c=mc.world.getChunkProvider().getLoadedChunk(x+a,z+b);
                    if(c==null||!c.isLoaded())continue;
                    Long last=done.get(c);
                    if(last!=null&&(time-last<30000||current.lastSave(c.x,c.z)<=last))continue;
                    chunk=c;cursor=0;batch=new Batch(current,c.x,c.z);break;
                }
                if(chunk==null){delay=30;return;}
            }
            long deadline=System.nanoTime()+1500000;
            ExtendedBlockStorage[] sections=chunk.getBlockStorageArray();
            while(cursor<sections.length*4096){
                int p=cursor++;
                ExtendedBlockStorage section=sections[p>>12];
                if(section==null||section.isEmpty()){cursor=(p|4095)+1;continue;}
                int x=p&15,y=p>>8,z=(p>>4)&15;
                IBlockState s=section.get(x,y&15,z);
                Block block=s.getBlock();
                boolean builtin=block.getRegistryName()!=null&&block.getRegistryName().getResourceDomain().equals("minecraft");
                if(block.getRegistryName()!=null&&(!builtin||
                    (s.getRenderType()==net.minecraft.util.EnumBlockRenderType.MODEL&&
                     requests.contains(block.getRegistryName().toString())&&!block.hasTileEntity(s)))){
                    BlockPos pos=new BlockPos(chunk.x*16+x,y,chunk.z*16+z);
                    try{
                        List<Object> faces=dispatcher.build(mc,pos,s,batch);
                        TileEntity tile=chunk.getTileEntity(pos,Chunk.EnumCreateEntityType.CHECK);
                        if(!builtin&&tile!=null&&TileEntityRendererDispatcher.instance.getRenderer(tile)!=null){
                            if(bridge.sampleTiles()){
                                try{faces.addAll(SpecialQuads.capture(mc,tile,dispatcher,batch));}
                                catch(IOException unsupported){if(faces.isEmpty())continue;}
                            }else if(faces.isEmpty())continue;
                        }
                        // Match BlockStateContainer.getDataForNBT, including non-bijective metadata.
                        int saved=Block.BLOCK_STATE_IDS.get(s);
                        if(saved>=0&&faces.size()<=4096)batch.record(p,block.getRegistryName().toString(),saved&15,faces);
                    }catch(Exception|LinkageError error){
                        if(!warned){warned=true;System.err.println("[MaiMap] Client model skipped at "+pos+": "+error);}
                    }
                    if(System.nanoTime()>deadline)return;
                }
                if((cursor&1023)==0&&System.nanoTime()>deadline)return;
            }
            done.put(chunk,System.currentTimeMillis());
            writer.execute(batch);
            batch=null;chunk=null;
        }catch(Exception|LinkageError problem){
            if(!warned){warned=true;System.err.println("[MaiMap] Client renderer: "+problem);}
            chunk=null;batch=null;delay=120;sprites.clear();
        }
    }
    // Copy frame pixels while on the render thread. PNG encoding and all disk IO run on the writer.
    final class Batch extends HashSet<String> implements Runnable {
        final SaveJournal sink;
        final int x,z;
        final List<Object> rows=new ArrayList<>();
        final Map<String,int[]> pixels=new HashMap<>();
        int count;
        Batch(SaveJournal sink,int x,int z){this.sink=sink;this.x=x;this.z=z;}
        String sprite(TextureAtlasSprite s)throws IOException{
            String file=sprites.get(s);
            if(file!=null)return file;
            if(s.getIconName().equals("missingno"))throw new IOException("Missing atlas sprite");
            int w=s.getIconWidth(),h=s.getIconHeight();
            int[] src=s.getFrameCount()>0?s.getFrameTextureData(0)[0]:null;
            if(src==null)src=Capture.readAtlasSprite(s,w,h);
            file=image(src,w,h);sprites.put(s,file);
            return file;
        }
        String image(int[] src,int w,int h){
            int[] data=new int[1024];
            java.nio.ByteBuffer bytes=java.nio.ByteBuffer.allocate(4096);
            for(int i=0;i<1024;i++){
                int u=((i%32)*2+1)*w/64,v=((i/32)*2+1)*h/64;
                bytes.putInt(data[i]=src[v*w+u]);
            }
            String file=UUID.nameUUIDFromBytes(bytes.array())+".png";
            pixels.put(file,data);return file;
        }
        void record(int p,String name,int meta,List<Object> faces){
            if(count+faces.size()>24576)return;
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
                quads.add(new Object[]{side,face.get("png"),points,uv,"TRANSLUCENT".equals(face.get("layer")),null,face.get("litColors")});
            }
            rows.add(new Object[]{p,name,meta,quads});
        }
        public void run(){
            try{
                Path dir=sink.directory.resolve("rendered"),file=dir.resolve(x+"_"+z+".json.gz");
                if(rows.isEmpty()&&!Files.exists(file))return;
                Files.createDirectories(dir);
                for(Map.Entry<String,int[]> e:pixels.entrySet()){
                    Path png=dir.resolve(e.getKey());
                    if(Files.exists(png))continue;
                    BufferedImage image=new BufferedImage(32,32,BufferedImage.TYPE_INT_ARGB);
                    image.setRGB(0,0,32,32,e.getValue(),0,32);
                    ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                    ImageIO.write(image,"PNG",bytes);write(png,bytes.toByteArray());
                }
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                try(Writer out=new OutputStreamWriter(new GZIPOutputStream(bytes),"UTF-8")){
                    new Gson().toJson(rows,out);
                }
                byte[] compressed=bytes.toByteArray();
                if(Files.exists(file)&&Arrays.equals(compressed,Files.readAllBytes(file)))return;
                write(file,compressed);
                sink.rendered(x,z);
            }catch(IOException|RuntimeException error){System.err.println("[MaiMap] Cannot publish client models: "+error);}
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
