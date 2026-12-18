package local.maimap;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import com.google.gson.JsonObject;
import net.minecraft.network.play.server.SPacketUpdateTileEntity;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.network.PacketBuffer;
import net.minecraft.nbt.NBTTagCompound;
import io.netty.buffer.Unpooled;
import net.minecraft.nbt.CompressedStreamTools;
import java.util.*;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.SoundEvent;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.IWorldEventListener;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.event.world.BlockEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.event.world.ChunkDataEvent;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

// Preserve the original registry ID in existing Forge saves.
@Mod(modid="surfaceatlas_bridge",name="MaiMap",version="1.2.0",
     acceptableRemoteVersions="*",acceptedMinecraftVersions="[1.12.2]")
public final class Bridge implements IWorldEventListener {
    private final Map<String,Long> pending = new LinkedHashMap<>();
    private final Path events = Paths.get("maimap-bridge","updates.tsv");
    private final Map<String,Change> changes = new LinkedHashMap<>();
    private final Path stateEvents = events.resolveSibling("block-updates.jsonl");
    private final Map<World,SunClock> clocks=new WeakHashMap<>();
    private int ticks;
    private boolean warned;
    private java.io.File overworld;
    private MapService map;
    private boolean integrated;
    CaptureNetwork network;
    private volatile SaveJournal journal;
    private EditBuffer previews;
    private int editCount,playerCount;
    private final BlockPos[] playerPositions=new BlockPos[EditBuffer.PLAYERS];
    private World previewWorld;
    private Thread serverThread;
    interface ClientChange { void accept(int x,int z); }
    ClientChange clientChange;
    private boolean sampleModels,sampleTileRenderers;
    SaveJournal clientJournal(){return sampleModels?journal:null;}
    boolean sampleTiles(){return sampleTileRenderers;}
    // The bundled map reads disk saves directly. Never call a mod's packet
    // producer here, as it can fetch neighboring chunks from the world.
    private final boolean bundled=Bridge.class.getResource("/maimap.properties")!=null;

    @Mod.EventHandler
    public void commands(net.minecraftforge.fml.common.event.FMLServerStartingEvent event){
        if(!bundled)return;
        event.registerServerCommand(new net.minecraft.command.CommandBase(){
            public String getName(){return "maimap";}
            public String getUsage(net.minecraft.command.ICommandSender sender){return MapService.USAGE;}
            public int getRequiredPermissionLevel(){return 3;}
            public void execute(net.minecraft.server.MinecraftServer server,net.minecraft.command.ICommandSender sender,String[] args){
                boolean here=sender instanceof EntityPlayer&&sender.getEntityWorld().provider.getDimension()==0;
                BlockPos pos=here?sender.getPosition():null;
                String reply=map==null?"Map service unavailable.":map.command(args,
                    pos==null?null:pos.getX(),pos==null?null:pos.getY(),pos==null?null:pos.getZ());
                sender.sendMessage(new net.minecraft.util.text.TextComponentString("[MaiMap] "+reply));
            }
        });
    }

    @Mod.EventHandler
    public void ready(net.minecraftforge.fml.common.event.FMLServerStartedEvent event) {
        if(map!=null && overworld!=null)map.launch(overworld);
    }

    @Mod.EventHandler
    public void stopping(net.minecraftforge.fml.common.event.FMLServerStoppingEvent event) {
        if(previews!=null){previews.stop();previews=null;}
        previewWorld=null;playerCount=0;
        if(network!=null)network.stop();
        flush();
        if(map!=null)map.stop();
        map=null;overworld=null;
    }

    @Mod.EventHandler
    public void stopped(net.minecraftforge.fml.common.event.FMLServerStoppedEvent event) {
        if(journal!=null)journal.stop();
        journal=null;
        clocks.clear();
        savedTiles.clear();
        warned=false;
    }

    @Mod.EventHandler
    public void start(FMLInitializationEvent event) {
        integrated=event.getSide().isClient();
        if (!integrated || (bundled && !Boolean.getBoolean("maimap.capture"))) {
            if(bundled)network=new CaptureNetwork();
            MinecraftForge.EVENT_BUS.register(this);
            if(integrated)try{
                if(Boolean.getBoolean("maimap.exportModels"))
                    MinecraftForge.EVENT_BUS.register(Class.forName("local.maimap.ForgeCatalog").newInstance());
                MinecraftForge.EVENT_BUS.register(Class.forName("local.maimap.IntegratedModels")
                    .getConstructor(Bridge.class).newInstance(this));
            }catch(ReflectiveOperationException|LinkageError error){
                System.err.println("[MaiMap] Client model capture unavailable: "+error);
            }
            return;
        }
        if (Boolean.getBoolean("maimap.capture")) {
            try {
                MinecraftForge.EVENT_BUS.register(Class.forName("local.maimap.Capture").newInstance());
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Failed to start MaiMap capture",failure);
            }
        }
    }

    @SubscribeEvent
    public void load(WorldEvent.Load event) {
        World world = event.getWorld();
        if (!world.isRemote) {
            if(!bundled)world.addEventListener(this);
            if(world.provider.getDimension()==0 && overworld==null){
                overworld=world.getSaveHandler().getWorldDirectory();
                if(bundled){
                    try{
                        map=MapService.configured(overworld,integrated);
                        sampleModels=integrated&&map.enabled("clientModels");
                        sampleTileRenderers=sampleModels&&map.enabled("clientTileRenderers");
                        journal=new SaveJournal(map.bridgeDir(),map.trackPlayers());
                        journal.trackModels=sampleModels;
                        if(map.previewEnabled()){
                            serverThread=Thread.currentThread();
                            previewWorld=world;
                            previews=new EditBuffer();
                            journal.afterSave=previews::saved;
                            previews.start(map::preview);
                            world.addEventListener(this);
                        }
                        if(!integrated&&network!=null)network.start(new CaptureWire.Policy(map.captureOptions()),map.bridgeDir());
                        System.out.println("[MaiMap] Bridge directory: "+map.bridgeDir());
                    }catch(IOException | RuntimeException e){
                        map=null;
                        System.err.println("[MaiMap] Bridge disabled: "+e);
                    }
                }
            }
        }
    }

    @SubscribeEvent
    public void unload(WorldEvent.Unload event) {
        World world = event.getWorld();
        if (!world.isRemote) {
            if(!bundled||world.provider.getDimension()==0)world.removeEventListener(this);
            flush();
        }
    }

    // Some mods only mark the tile dirty. Compare the data Forge already
    // serialized for the disk write, without loading chunks or querying models.
    private final Map<Chunk,Integer> savedTiles = new WeakHashMap<>();

    @SubscribeEvent
    public void saved(ChunkDataEvent.Save event) {
        if (event.getWorld().isRemote) return;
        Chunk chunk=event.getChunk();
        if(bundled){
            if(journal!=null)journal.saved(event.getWorld().provider.getDimension(),chunk.x,chunk.z,System.currentTimeMillis());
            return;
        }
        NBTTagCompound data=event.getData().getCompoundTag("Level");
        int hash=data.getTagList("TileEntities",10).hashCode();
        synchronized (pending) {
            Integer previous=savedTiles.put(chunk,hash);
            if (previous==null && data.getTagList("TileEntities",10).tagCount()==0) return;
            if (previous==null || previous!=hash)
                pending.put(event.getWorld().provider.getDimension()+"\t"+chunk.x+"\t"+chunk.z,System.currentTimeMillis());
        }
    }

    @Override
    public void notifyBlockUpdate(World world, BlockPos pos, IBlockState oldState, IBlockState newState, int flags) {
        if(world.isRemote){if(clientChange!=null)clientChange.accept(pos.getX(),pos.getZ());return;}
        if(bundled){
            EditBuffer queue=previews;
            if(queue==null||oldState==newState||Thread.currentThread()!=serverThread)return;
            // Stop even doing the state lookup for the rest of a bulk tick.
            if(editCount>=EditBuffer.LIMIT){
                if(editCount==EditBuffer.LIMIT){editCount++;queue.discard();}
                return;
            }
            editCount++;
            queue.offer(pos.getX(),pos.getY(),pos.getZ(),
                net.minecraft.block.Block.BLOCK_STATE_IDS.get(newState),System.currentTimeMillis());
            return;
        }
        boolean stateChanged = !oldState.equals(newState);
        if (!stateChanged && !newState.getBlock().hasTileEntity(newState)) return;
        int dimension = world.provider.getDimension();
        synchronized (pending) {
            pending.put(dimension+"\t"+(pos.getX()>>4)+"\t"+(pos.getZ()>>4),System.currentTimeMillis());
            if (!bundled) changes.put(dimension+"/"+pos.toLong(),new Change(world,pos.toImmutable(),newState));
        }
    }

    private static final class Change {
        final World world;
        final BlockPos pos;
        final IBlockState state;
        Change(World world, BlockPos pos, IBlockState state) {
            this.world=world;
            this.pos=pos;
            this.state=state;
        }

        JsonObject describe() {
            JsonObject update = new JsonObject();
            update.addProperty("dimension",world.provider.getDimension());
            update.addProperty("x",pos.getX());
            update.addProperty("y",pos.getY());
            update.addProperty("z",pos.getZ());
            update.addProperty("state",state.toString());
            if (!state.getBlock().hasTileEntity(state)) return update;
            update.addProperty("tileChanged",true);
            try {
                Chunk loaded=world.getChunkProvider().getLoadedChunk(pos.getX()>>4,pos.getZ()>>4);
                TileEntity tile=loaded==null?null:loaded.getTileEntity(pos,Chunk.EnumCreateEntityType.CHECK);
                if(tile instanceof net.minecraft.tileentity.TileEntitySign)return update;
                SPacketUpdateTileEntity packet = tile == null ? null : tile.getUpdatePacket();
                if (packet == null) {
                    update.addProperty("needsRefresh",true);
                } else {
                    PacketBuffer wire = new PacketBuffer(Unpooled.buffer());
                    try {
                        packet.writePacketData(wire);
                        wire.readBlockPos();
                        update.addProperty("tilePacketType",wire.readUnsignedByte());
                        NBTTagCompound tag=wire.readCompoundTag();
                        if (tag != null) {
                            ByteArrayOutputStream payload=new ByteArrayOutputStream();
                            CompressedStreamTools.writeCompressed(tag,payload);
                            update.addProperty("tileNbtGzip",Base64.getEncoder().encodeToString(payload.toByteArray()));
                        }
                    } finally { wire.release(); }
                }
            } catch (RuntimeException | IOException failure) {
                update.addProperty("needsRefresh",true);
            }
            return update;
        }
    }

    // Forge fires both events before other handlers finish. Only remember
    // coordinates here. A cancelled placement or a replaced block must not
    // turn into a guessed placement or air.
    @SubscribeEvent(priority=EventPriority.LOWEST)
    public void playerPlace(BlockEvent.EntityPlaceEvent event){
        if(event.getEntity() instanceof EntityPlayer)rememberPlayerEdit(event);
    }
    @SubscribeEvent(priority=EventPriority.LOWEST)
    public void playerBreak(BlockEvent.BreakEvent event){rememberPlayerEdit(event);}
    private void rememberPlayerEdit(BlockEvent event){
        if(previews==null||event.getWorld()!=previewWorld||Thread.currentThread()!=serverThread||
                playerCount==playerPositions.length)return;
        playerPositions[playerCount++]=event.getPos().toImmutable();
    }
    private void samplePlayerEdits(){
        long now=System.currentTimeMillis();
        for(int i=0;i<playerCount;i++){
            BlockPos pos=playerPositions[i];playerPositions[i]=null;
            Chunk c=previewWorld.getChunkProvider().getLoadedChunk(pos.getX()>>4,pos.getZ()>>4);
            if(c!=null)previews.player(pos.getX(),pos.getY(),pos.getZ(),
                net.minecraft.block.Block.BLOCK_STATE_IDS.get(c.getBlockState(pos)),now);
        }
        playerCount=0;
    }

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if(playerCount!=0&&event.phase==TickEvent.Phase.END)samplePlayerEdits();
        if(event.phase==TickEvent.Phase.START)editCount=0;
        if(network!=null&&!integrated&&event.phase==TickEvent.Phase.END)network.tick();
        if (!bundled && event.phase == TickEvent.Phase.END && ++ticks % 20 == 0) flush();
    }

    @SubscribeEvent
    public void clock(TickEvent.WorldTickEvent event){
        if(event.phase!=TickEvent.Phase.END||event.world.isRemote||(bundled&&journal==null))return;
        if(journal!=null&&event.world.provider.getDimension()==0&&journal.samplePlayers()){
            StringBuilder positions=new StringBuilder();
            for(EntityPlayer p:event.world.playerEntities)
                positions.append((int)Math.floor(p.posX/16)).append('\t').append((int)Math.floor(p.posZ/16)).append('\n');
            journal.players(positions.toString());
        }
        try{clocks.computeIfAbsent(event.world,key->new SunClock()).sample(event.world.getCelestialAngle(0),event.world.getWorldTime(),
            event.world.provider.getDimension(),event.world.provider.hasSkyLight(),events.getParent(),journal);}
        catch(IOException failure){if(!warned){System.err.println("[MaiMap] "+failure);warned=true;}}
    }

    private void flush() {
        synchronized (pending) {
            if (pending.isEmpty()) return;
            StringBuilder batch = new StringBuilder();
            long now = System.currentTimeMillis();
            for (Map.Entry<String,Long> entry : pending.entrySet())
                batch.append(entry.getValue()).append('\t').append(entry.getKey()).append('\n');
            try {
                Files.createDirectories(events.getParent());
                SaveJournal.append(events,batch.toString().getBytes(StandardCharsets.UTF_8));
                StringBuilder states = new StringBuilder();
                for (Change change : changes.values()) {
                    JsonObject update = change.describe();
                    update.addProperty("time",now);
                    states.append(update).append('\n');
                }
                if (!bundled) Files.write(stateEvents,states.toString().getBytes(StandardCharsets.UTF_8),
                            StandardOpenOption.CREATE,StandardOpenOption.APPEND);
                changes.clear();
                pending.clear();
                warned = false;
            } catch (IOException failure) {
                if (!warned) System.err.println("[MaiMap] "+failure);
                warned = true;
            }
        }
    }

    @Override public void notifyLightSet(BlockPos p) {}
    @Override public void markBlockRangeForRenderUpdate(int a,int b,int c,int d,int e,int f) {
        // Mods can invalidate the client mesh directly without replacing the state.
        if(clientChange!=null&&d-a<=2&&e-b<=2&&f-c<=2)
            clientChange.accept((a+d)>>1,(c+f)>>1);
    }
    @Override public void playSoundToAllNearExcept(EntityPlayer p,SoundEvent s,SoundCategory c,double x,double y,double z,float v,float f) {}
    @Override public void playRecord(SoundEvent s,BlockPos p) {}
    @Override public void spawnParticle(int i,boolean b,double x,double y,double z,double a,double c,double d,int... extra) {}
    @Override public void spawnParticle(int i,boolean b,boolean c,double x,double y,double z,double a,double d,double e,int... extra) {}
    @Override public void onEntityAdded(Entity entity) {}
    @Override public void onEntityRemoved(Entity entity) {}
    @Override public void broadcastSound(int i,BlockPos p,int d) {}
    @Override public void playEvent(EntityPlayer player,int i,BlockPos p,int d) {}
    @Override public void sendBlockBreakProgress(int i,BlockPos p,int d) {}
}
