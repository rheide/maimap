package local.maimap;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.*;
import net.minecraft.client.renderer.*;
import net.minecraft.client.multiplayer.*;
import net.minecraft.nbt.*;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.*;
import net.minecraft.world.chunk.*;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/** Private 1.12.2 capture fixture. Read existing chunks only, never request them from a server. */
public final class SavedReplay {
    private static SavedReplay job;
    static boolean recording;
    public static boolean compiled(boolean actual){return actual||recording;}
    public static void draw(int list,Object part,float scale){
        if(!recording){GlStateManager.callList(list);return;}
        for(ModelBox box:((ModelRenderer)part).cubeList)box.render(Tessellator.getInstance().getBuffer(),scale);
    }
    final Path source=Paths.get(System.getProperty("maimap.replaySource"));
    final Path root=Paths.get("maimap-capture");
    final Map<Integer,String> names=new HashMap<>();
    final Map<Integer,IBlockState> states=new HashMap<>();
    final LinkedHashMap<Long,Chunk> recent=new LinkedHashMap<>(32,.75f,true);
    final Map<Long,byte[][]> metadata=new HashMap<>();
    final IntegratedModels models=new IntegratedModels(null);
    final WorldQuads terrain;
    BufferedReader queue;
    PrintWriter log;
    String next;
    SavedReplay(Minecraft mc)throws Exception{
        terrain=new WorldQuads(mc);
        try(InputStream input=Files.newInputStream(Paths.get(System.getProperty("maimap.replayRoot",source.toString())).resolve("level.dat"))){
            NBTTagList ids=CompressedStreamTools.readCompressed(input).getCompoundTag("FML").getCompoundTag("Registries").getCompoundTag("minecraft:blocks").getTagList("ids",10);
            for(int i=0;i<ids.tagCount();i++){
                NBTTagCompound pair=ids.getCompoundTagAt(i);
                names.put(pair.getInteger("V"),pair.getString("K"));
            }
        }
        if(names.isEmpty())throw new IOException("Missing save registry");
    }
    static int nibble(byte[] b,int i){return b.length==0?0:(b[i>>1]>>((i&1)*4))&15;}
    // Rebuild server-side connection caches in a detached, read-only neighborhood.
    // The save tag and the client initial update tag can be entirely different.
    static final class Mirror extends net.minecraft.world.World {
        final WorldClient source;
        final Map<BlockPos,TileEntity> copies=new HashMap<>();
        Mirror(WorldClient source){
            super(new net.minecraft.world.storage.SaveHandlerMP(),source.getWorldInfo(),source.provider,new net.minecraft.profiler.Profiler(),false);
            this.source=source;
        }
        protected IChunkProvider createChunkProvider(){return null;}
        protected boolean isChunkLoaded(int x,int z,boolean empty){return source.getChunkProvider().getLoadedChunk(x,z)!=null;}
        public Chunk getChunkFromChunkCoords(int x,int z){return source.getChunkFromChunkCoords(x,z);}
        public boolean setBlockState(BlockPos p,IBlockState s,int flags){return false;}
        public TileEntity getTileEntity(BlockPos p){
            if(copies.containsKey(p))return copies.get(p);
            copies.put(p.toImmutable(),null);
            TileEntity client=source.getTileEntity(p);
            if(client==null)return null;
            NBTTagCompound tag=client.writeToNBT(new NBTTagCompound());
            for(int i=1;i<=4;i++)tag.removeTag("Text"+i);
            TileEntity tile=TileEntity.create(this,tag);
            if(tile!=null){tile.setWorld(this);copies.put(p.toImmutable(),tile);}
            return tile;
        }
        void sync(TileEntity client){
            // The default Forge handler just reloads the original save data. Avoid
            // replaying server callbacks for those tiles or scheduling server ticks.
            try{
                if(client.getClass().getMethod("handleUpdateTag",NBTTagCompound.class).getDeclaringClass()==TileEntity.class)return;
            }catch(NoSuchMethodException|LinkageError ignored){
                // Reflection resolves unrelated signatures too, including optional
                // APIs absent from this pack. Still try the normal baked model.
                return;
            }
            BlockPos p=client.getPos();
            TileEntity server=getTileEntity(p);
            if(server==null)return;
            refresh(p);
            NBTTagCompound tag=server.getUpdateTag();
            for(int i=1;i<=4;i++)tag.removeTag("Text"+i);
            client.handleUpdateTag(tag);
        }
        void refresh(BlockPos p){
            IBlockState state=getBlockState(p);
            for(net.minecraft.util.EnumFacing direction:net.minecraft.util.EnumFacing.values()){
                BlockPos other=p.offset(direction);
                state.neighborChanged(this,p,getBlockState(other).getBlock(),other);
            }
        }
    }

    static boolean inset(List<Object> faces){
        if(faces.isEmpty())return false;
        for(Object face:faces){
            float[][] vertices=(float[][])((Map<?,?>)face).get("vertices");
            for(float[] v:vertices)for(int i=0;i<3;i++)
                if(v[i]<=.001f||v[i]>=.999f)return false;
        }
        return true;
    }
    NBTTagCompound read(int x,int z)throws IOException{
        Path file=source.resolve("region/r."+(x>>5)+"."+(z>>5)+".mca");
        if(!Files.isRegularFile(file))return null;
        try(RandomAccessFile in=new RandomAccessFile(file.toFile(),"r")){
            in.seek(4*((x&31)+(z&31)*32));
            int header=in.readInt();
            if(header==0)return null;
            in.seek((header>>>8)*4096L);
            int size=in.readInt(),codec=in.read();
            if(size<2||size>(header&255)*4096-4||codec<1||codec>2)throw new IOException("Invalid chunk header");
            byte[] data=new byte[size-1];in.readFully(data);
            InputStream raw=new ByteArrayInputStream(data);
            try(DataInputStream reader=new DataInputStream(codec==1?new GZIPInputStream(raw):new InflaterInputStream(raw))){
                NBTTagCompound level=CompressedStreamTools.read(reader,new NBTSizeTracker(67108864L)).getCompoundTag("Level");
                if(level.getInteger("xPos")!=x||level.getInteger("zPos")!=z)throw new IOException("Mismatched chunk");
                return level;
            }
        }
    }
    Chunk chunk(WorldClient world,int x,int z)throws IOException{
        long key=ChunkPos.asLong(x,z);
        if(recent.containsKey(key))return recent.get(key);
        NBTTagCompound level=read(x,z);
        Chunk c=new Chunk(world,x,z);
        byte[][] saved=new byte[16][];
        if(level!=null){
            byte[] biome=level.getByteArray("Biomes");
            if(biome.length==256)System.arraycopy(biome,0,c.getBiomeArray(),0,256);
            NBTTagList sections=level.getTagList("Sections",10);
            for(int j=0;j<sections.tagCount();j++){
                NBTTagCompound s=sections.getCompoundTagAt(j);
                int sy=s.getInteger("Y");
                byte[] ids=s.getByteArray("Blocks"),add=s.getByteArray("Add"),extra=s.getByteArray("Add2"),meta=s.getByteArray("Data");
                if(sy<0||sy>15||ids.length!=4096)throw new IOException("Invalid section");
                saved[sy]=meta;
                ExtendedBlockStorage store=new ExtendedBlockStorage(sy*16,true);
                for(int i=0;i<4096;i++){
                    int id=(ids[i]&255)|(nibble(add,i)<<8)|(nibble(extra,i)<<12);
                    if(id==0)continue;
                    int m=nibble(meta,i),k=id*16+m;
                    IBlockState state=states.get(k);
                    if(state==null){
                        String name=names.get(id);
                        Block block=name==null?null:Block.getBlockFromName(name);
                        if(block==null)continue;
                        states.put(k,state=block.getStateFromMeta(m));
                    }
                    store.set(i&15,i>>8,(i>>4)&15,state);
                }
                if(s.getByteArray("BlockLight").length==2048)store.setBlockLight(new NibbleArray(s.getByteArray("BlockLight")));
                if(s.getByteArray("SkyLight").length==2048)store.setSkyLight(new NibbleArray(s.getByteArray("SkyLight")));
                c.getBlockStorageArray()[sy]=store;
            }
            NBTTagList tiles=level.getTagList("TileEntities",10);
            for(int j=0;j<tiles.tagCount();j++){
                NBTTagCompound tag=tiles.getCompoundTagAt(j);
                for(int l=1;l<=4;l++)tag.removeTag("Text"+l);
                TileEntity te=TileEntity.create(world,tag);
                if(te!=null){te.setWorld(world);te.validate();c.getTileEntityMap().put(te.getPos(),te);}
            }
        }
        recent.put(key,c);
        metadata.put(key,saved);
        while(recent.size()>36){
            Long oldest=recent.keySet().iterator().next();
            metadata.remove(oldest);recent.remove(oldest);
        }
        return c;
    }
    @SuppressWarnings("unchecked")
    void render(Minecraft mc)throws Exception{
        String[] h=next.split(" ");
        boolean defaults="defaults".equals(h[0]);
        int x=defaults?0:Integer.parseInt(h[0]),z=defaults?0:Integer.parseInt(h[1]);
        if(defaults&&(h.length>18||!"isolated".equals(h[1])))throw new IOException("Invalid sample request");
        if(defaults){
            Path dir=Paths.get(System.getProperty("maimap.captureRendered"));
            if(Files.exists(dir.resolve("0_0.json.gz"))||Files.exists(dir.resolve("defaults.json.gz")))
                throw new IOException("Use an empty staging directory");
        }
        Map<Long,Chunk> map=(Map<Long,Chunk>)WorldQuads.field(ChunkProviderClient.class,"chunkMapping","field_73236_b").get(mc.world.getChunkProvider());
        Map<Long,Chunk> old=new HashMap<>();
        List<TileEntity> loaded=new ArrayList<>();
        CapturePage page=new CapturePage();
        IntegratedModels.Batch batch=models.new Batch(null,x,z,page);
        try{
            for(int i=x-1;i<=x+1;i++)for(int j=z-1;j<=z+1;j++){
                Long key=ChunkPos.asLong(i,j);
                Chunk c=defaults?new Chunk(mc.world,i,j):chunk(mc.world,i,j);
                old.put(key,map.put(key,c));
            }
            if(defaults){
                // Default, unconfigured states for older generated terrain that
                // has no saved tile NBT. Never attach these to a saved position.
                ExtendedBlockStorage storage=new ExtendedBlockStorage(80,true);
                byte[][] saved=new byte[16][];
                saved[5]=new byte[2048];
                for(int i=2;i<h.length;i++){
                    String[] state=h[i].split("#");
                    Block block=Block.getBlockFromName(state[0]);
                    int meta=Integer.parseInt(state[1]);
                    if(block==null||meta<0||meta>15)throw new IOException("Invalid default state");
                    int a=2+4*((i-2)%4),b=2+4*((i-2)/4),p=(80<<8)|(b<<4)|a;
                    storage.set(a,0,b,block.getStateFromMeta(meta));
                    saved[5][(p&4095)>>1]=(byte)meta;
                    h[i]=Integer.toString(p);
                }
                metadata.put(0L,saved);
                map.get(0L).getBlockStorageArray()[5]=storage;
            }
            Mirror mirror=defaults?null:new Mirror(mc.world);
            Set<Integer> failedSync=new HashSet<>();
            // Forge calls onLoad only after the chunk provider can resolve
            // neighboring tiles. Dynamic screens can allocate their model here.
            for(int i=2;i<h.length;i++){
                int p=Integer.parseInt(h[i]);
                BlockPos pos=new BlockPos(16*x+(p&15),p>>8,16*z+((p>>4)&15));
                TileEntity tile=map.get(ChunkPos.asLong(x,z)).getTileEntityMap().get(pos);
                try{
                    if(tile==null){
                        // A saved block can lack its tile tag. Exercise the normal
                        // client creation and initial update path in the fixture only.
                        IBlockState state=mc.world.getBlockState(pos);
                        if(!state.getBlock().hasTileEntity(state))continue;
                        tile=mc.world.getTileEntity(pos);
                        if(tile==null)continue;
                        NBTTagCompound update=tile.getUpdateTag();
                        for(int line=1;line<=4;line++)update.removeTag("Text"+line);
                        tile.handleUpdateTag(update);
                    }
                    tile.onLoad();loaded.add(tile);
                    if(mirror!=null)try{mirror.sync(tile);}catch(Exception|LinkageError e){failedSync.add(p);log.println("sync-error "+x+" "+z+" "+p+" "+e.getClass().getName());}
                }
                catch(Exception|LinkageError e){log.println("load-error "+x+" "+z+" "+p+" "+e.getClass().getName());}
            }
            for(int i=2;i<h.length;i++){
                int p=Integer.parseInt(h[i]);
                if(failedSync.contains(p))continue;
                BlockPos pos=new BlockPos(16*x+(p&15),p>>8,16*z+((p>>4)&15));
                IBlockState state=mc.world.getBlockState(pos);
                String name=state.getBlock().getRegistryName().toString();
                if(name.equals("minecraft:air")){log.println("missing "+x+" "+z+" "+p);continue;}
                try{
                    List<Object> faces=terrain.build(mc,pos,state,batch);
                    if(state.getBlock().hasTileEntity(state)){
                        // A private network packet can carry connections missing from
                        // the initial update tag. Ask the same Forge dispatcher for
                        // the detached neighbor state. Never synthesize extensions.
                        if(mirror!=null&&inset(faces)){
                            try{
                                mirror.refresh(pos);
                                List<Object> candidate=terrain.build(mc,pos,state,batch,mirror);
                                if(!candidate.isEmpty()&&!inset(candidate))faces=candidate;
                            }catch(Exception|LinkageError problem){
                                log.println("connection-error "+x+" "+z+" "+p+" "+problem);
                                continue;
                            }
                        }
                        recording=true;
                        try{faces.addAll(SpecialQuads.capture(mc,mc.world.getTileEntity(pos),terrain,batch));}
                        catch(Exception|LinkageError problem){
                            Throwable cause=problem;
                            while(cause.getCause()!=null&&cause.getCause()!=cause)cause=cause.getCause();
                            log.println("renderer "+x+" "+z+" "+p+" "+name+" "+cause.getClass().getName()+" "+(cause.getStackTrace().length>0?cause.getStackTrace()[0]:""));
                            if(faces.isEmpty())throw problem;
                        }
                        finally{recording=false;}
                    }
                    if(faces.isEmpty()){
                        TileEntity te=state.getBlock().hasTileEntity(state)?mc.world.getTileEntity(pos):null;
                        boolean renderer=te!=null&&net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher.instance.getRenderer(te)!=null;
                        log.println("empty "+x+" "+z+" "+p+" "+state.getRenderType()+" "+renderer);
                    }
                    if(faces.size()>4096)FacePairs.compact(faces);
                    // Forge can alias several saved metadata values to one state.
                    // Match the same saved nibble that the archive writer checks.
                    int meta=nibble(metadata.get(ChunkPos.asLong(x,z))[p>>12],p&4095);
                    log.println(x+" "+z+" "+p+" "+name+" "+meta+" "+faces.size());
                    if(faces.size()>4096)continue;
                    batch.record(p,name,meta,faces);
                    if(batch.count>=16384){batch.run();batch=models.new Batch(null,x,z,page);}
                }catch(Exception|LinkageError e){log.println("failed "+x+" "+z+" "+p+" "+name+" "+e);}
            }
        }finally{
            for(TileEntity t:loaded)try{t.onChunkUnload();}
                catch(Exception|LinkageError e){log.println("unload-error "+x+" "+z+" "+e.getClass().getName());}
            if(defaults){recent.remove(0L);metadata.remove(0L);}
            old.forEach((k,c)->{if(c==null)map.remove(k);else map.put(k,c);});
        }
        batch.last=true;batch.run();log.flush();
        if(defaults){
            Path dir=Paths.get(System.getProperty("maimap.captureRendered"));
            Files.move(dir.resolve("0_0.json.gz"),dir.resolve("defaults.json.gz"));
        }
    }
    static void tick(Minecraft mc){
        if(System.getProperty("maimap.replaySource")==null||System.getProperty("maimap.fixture")==null||
            mc.world==null||mc.getIntegratedServer()==null||mc.player==null)return;
        try{
            if(job==null)job=new SavedReplay(mc);
            if(job.queue==null){
                Path file=job.root.resolve("replay.txt");
                if(!Files.exists(file))return;
                // The player can exist several ticks before the first lightmap.
                // Leave the request pending until WorldQuads can capture it.
                if((WorldQuads.lightColors(mc)[255]&0xffffff)==0)return;
                Files.move(file,job.root.resolve("active.txt"),StandardCopyOption.REPLACE_EXISTING);
                job.queue=Files.newBufferedReader(job.root.resolve("active.txt"));
                job.log=new PrintWriter(Files.newBufferedWriter(job.root.resolve("replay.log"),StandardOpenOption.CREATE,StandardOpenOption.APPEND));
                job.next=job.queue.readLine();
            }
            long deadline=System.nanoTime()+100000000L;
            while(job.next!=null&&System.nanoTime()<deadline){
                try{job.render(mc);}catch(Exception|LinkageError e){job.log.println("error "+job.next+" "+e);job.log.flush();}
                job.next=job.queue.readLine();
            }
            if(job.next==null){
                job.log.println("done");job.log.close();job.queue.close();job.queue=null;
                Files.delete(job.root.resolve("active.txt"));
            }
        }catch(Exception e){System.err.println("[MaiMap replay] "+e);}
    }
}
