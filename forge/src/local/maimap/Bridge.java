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
import net.minecraftforge.event.world.ChunkDataEvent;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

// Preserve the original registry ID in existing Forge saves.
@Mod(modid="surfaceatlas_bridge",name="MaiMap",version="0.1.0",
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
    private SaveJournal journal;
    // The bundled map reads disk saves directly. Never call a mod's packet
    // producer here, as it can fetch neighboring chunks from the world.
    private final boolean bundled=Bridge.class.getResource("/maimap-runtime.zip")!=null;

    @Mod.EventHandler
    public void ready(net.minecraftforge.fml.common.event.FMLServerStartedEvent event) {
        if(map!=null && overworld!=null)map.launch(overworld);
    }

    @Mod.EventHandler
    public void stopping(net.minecraftforge.fml.common.event.FMLServerStoppingEvent event) {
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
            MinecraftForge.EVENT_BUS.register(this);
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
                        journal=new SaveJournal(map.bridgeDir());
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
            if(!bundled)world.removeEventListener(this);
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

    @SubscribeEvent
    public void tick(TickEvent.ServerTickEvent event) {
        if (!bundled && event.phase == TickEvent.Phase.END && ++ticks % 20 == 0) flush();
    }

    // Sample the dimension provider itself. Both its period and the progression of
    // its world time can differ from the overworld, even on the same server tick.
    private static final class SunClock {
        final String session=UUID.randomUUID().toString();
        double previous,arc,rate;
        long dayTime,previousTimeStep,started;
        int samples,revision;
        boolean initialized,haveRate;
        void sample(World world, Path directory, SaveJournal journal) throws IOException {
            double angle=world.getCelestialAngle(0);
            if(!Double.isFinite(angle))return;
            long time=world.getWorldTime(),now=System.nanoTime(),step=time-dayTime;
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
            int dim=world.provider.getDimension();
            JsonObject signal=new JsonObject();
            signal.addProperty("dimension",dim);signal.addProperty("session",session);
            signal.addProperty("revision",revision);signal.addProperty("sampledAt",System.currentTimeMillis());
            signal.addProperty("angle",angle);signal.addProperty("turnsPerSecond",rate);
            signal.addProperty("hasSky",world.provider.hasSkyLight());
            if(journal!=null)journal.clock(dim,signal);
            else SaveJournal.writeClock(directory,dim,signal);
            started=now;samples=0;arc=0;
        }
    }

    @SubscribeEvent
    public void clock(TickEvent.WorldTickEvent event){
        if(event.phase!=TickEvent.Phase.END||event.world.isRemote||(bundled&&journal==null))return;
        try{clocks.computeIfAbsent(event.world,key->new SunClock()).sample(event.world,events.getParent(),journal);}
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
                Files.write(events,batch.toString().getBytes(StandardCharsets.UTF_8),
                            StandardOpenOption.CREATE,StandardOpenOption.APPEND);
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
    @Override public void markBlockRangeForRenderUpdate(int a,int b,int c,int d,int e,int f) {}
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
