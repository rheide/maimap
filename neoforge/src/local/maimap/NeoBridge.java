package local.maimap;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkDataEvent;
import net.neoforged.neoforge.event.server.*;
import net.neoforged.neoforge.event.tick.LevelTickEvent;

/** Java 21 loader boundary. No chunk lookups, model baking or HTTP on the tick thread. */
@Mod("maimap")
public final class NeoBridge {
    private volatile SaveJournal journal;
    private MapService map;
    private SunClock clock;

    public NeoBridge(){
        var bus=NeoForge.EVENT_BUS;
        bus.addListener(this::commands);
        bus.addListener(this::start);
        bus.addListener(this::saved);
        bus.addListener(this::tick);
        bus.addListener(this::stopping);
        bus.addListener(this::stopped);
    }
    private void commands(net.neoforged.neoforge.event.RegisterCommandsEvent event){
        event.getDispatcher().register(net.minecraft.commands.Commands.literal("maimap")
            .requires(source->source.hasPermission(3))
            .executes(ctx->command(ctx.getSource(),"help"))
            .then(net.minecraft.commands.Commands.argument("request",com.mojang.brigadier.arguments.StringArgumentType.greedyString())
                .executes(ctx->command(ctx.getSource(),ctx.getArgument("request",String.class)))));
    }
    private int command(net.minecraft.commands.CommandSourceStack source,String request){
        var player=source.getPlayer();
        var pos=player!=null&&player.level().dimension()==Level.OVERWORLD?player.blockPosition():null;
        String reply=map==null?"Map service unavailable.":map.command(request.trim().split("\\s+"),
            pos==null?null:pos.getX(),pos==null?null:pos.getY(),pos==null?null:pos.getZ());
        source.sendSuccess(()->net.minecraft.network.chat.Component.literal("[MaiMap] "+reply),false);
        return 1;
    }
    private void start(ServerStartedEvent event){
        try{
            var server=event.getServer();
            var world=server.getWorldPath(LevelResource.ROOT).toFile().getCanonicalFile();
            map=MapService.configured(world,!server.isDedicatedServer());
            clock=new SunClock();
            journal=new SaveJournal(map.bridgeDir(),map.trackPlayers());
            map.launch(world);
        }catch(Exception e){System.err.println("[MaiMap] Unable to start map: "+e);}
    }
    private void saved(ChunkDataEvent.Save event){
        var sink=journal;
        if(sink==null||!(event.getLevel() instanceof ServerLevel level)||level.dimension()!=Level.OVERWORLD)return;
        var pos=event.getChunk().getPos();
        sink.saved(0,pos.x,pos.z,System.currentTimeMillis());
    }
    private void tick(LevelTickEvent.Post event){
        var sink=journal;
        if(sink==null||!(event.getLevel() instanceof ServerLevel level)||level.dimension()!=Level.OVERWORLD)return;
        if(sink.samplePlayers()){
            StringBuilder positions=new StringBuilder();
            for(var player:level.players()){
                var p=player.chunkPosition();
                positions.append(p.x).append('\t').append(p.z).append('\n');
            }
            sink.players(positions.toString());
        }
        try{
            clock.sample(level.getTimeOfDay(0),level.getDayTime(),0,level.dimensionType().hasSkyLight(),null,sink);
        }catch(java.io.IOException e){System.err.println("[MaiMap] Clock: "+e);}
    }
    private void stopping(ServerStoppingEvent event){
        if(map!=null)map.stop();
        map=null;
    }
    private void stopped(ServerStoppedEvent event){
        var sink=journal;
        journal=null;
        if(sink!=null)sink.stop();
    }
}
