package local.maimap;

import io.netty.buffer.*;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.*;
import net.minecraft.network.play.client.CPacketCustomPayload;
import net.minecraft.network.play.server.SPacketCustomPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.network.*;
import net.minecraftforge.fml.common.network.handshake.NetworkDispatcher;
import static local.maimap.CaptureWire.*;

/** Forge 1.12 multiplayer companion. No HTTP endpoint and no client-only class references. */
public final class CaptureNetwork {
    static final String CHANNEL="MaiMapModels1";
    static final int GRANT=1,STOP=2,OFFER=3,WANT=4,IMAGE=5,DATA=6,DONE=7,RETRY=8;
    final Map<NetworkManager,Receiver> peers=new ConcurrentHashMap<>();
    final ThreadPoolExecutor worker=new ThreadPoolExecutor(0,1,20,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(128),r->{Thread t=new Thread(r,"MaiMap incoming models");t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;});
    volatile Sender sender;
    Policy policy;
    Path folder;
    int ticks;

    CaptureNetwork(){NetworkRegistry.INSTANCE.newEventDrivenChannel(CHANNEL).register(this);}
    void start(Policy policy,Path folder){
        ticks=0;this.policy=policy;this.folder=folder.resolve("rendered");
    }
    void stop(){
        peers.clear();worker.getQueue().clear();policy=null;
    }
    static boolean hasClient(NetworkManager network){
        NetworkDispatcher dispatcher=NetworkDispatcher.get(network);
        return dispatcher!=null&&dispatcher.getModList()!=null&&dispatcher.getModList().containsKey("surfaceatlas_bridge");
    }
    boolean allowed(MinecraftServer server,EntityPlayerMP player){
        return player.dimension==0&&policy.allows(player.getUniqueID(),
            server.getPlayerList().getOppedPlayers().getPermissionLevel(player.getGameProfile())>0);
    }
    void tick(){
        if(policy==null||!policy.enabled)return;
        MinecraftServer server=FMLCommonHandler.instance().getMinecraftServerInstance();
        if(server==null)return;
        if(!server.isServerInOnlineMode()&&!policy.offline){
            if(ticks++==0)System.out.println("[MaiMap] Client capture disabled on offline server. See clientCaptureAllowOffline.");
            return;
        }
        if(++ticks%20==0){
            for(EntityPlayerMP player:server.getPlayerList().getPlayers()){
                NetworkManager network=player.connection.netManager;
                if(!peers.containsKey(network)&&network.isChannelOpen()&&allowed(server,player)&&hasClient(network)){
                    Receiver peer=new Receiver(network,player,folder,policy.rate);
                    peers.put(network,peer);
                    System.out.println("[MaiMap] Authorized companion "+player.getUniqueID()+" ("+(policy.rate/1024)+" KiB/s)");
                    peer.reply(GRANT,ByteBuffer.allocate(4).putInt(policy.rate).array());
                }
            }
        }
        for(Receiver peer:peers.values()){
            NetworkManager network=peer.network;
            if(!network.isChannelOpen()||peer.player.connection.player!=peer.player||peer.failed||
                    (peer.check!=null||ticks%20==0)&&!allowed(server,peer.player)){
                peers.remove(network);
                if(network.isChannelOpen())peer.reply(STOP,new byte[0]);
            }else if(peer.check!=null){
                try{peer.validate();}catch(RuntimeException|LinkageError error){peer.fail(error);}
            }
        }
    }
    static PacketBuffer frame(int kind,byte[] bytes){
        PacketBuffer packet=new PacketBuffer(Unpooled.buffer(1+bytes.length));
        packet.writeByte(kind);packet.writeBytes(bytes);return packet;
    }
    @SubscribeEvent public void incoming(FMLNetworkEvent.ServerCustomPacketEvent event){
        Receiver peer=peers.get(event.getManager());
        if(peer==null||peer.failed)return;
        ByteBuf payload=event.getPacket().payload();
        int n=payload.readableBytes();
        if(n<2||n>16384||!peer.budget.take(n+24)){peer.failed=true;return;}
        byte[] bytes=new byte[n];payload.getBytes(payload.readerIndex(),bytes);
        try{worker.execute(()->{
            if(!peer.active())return;
            try{peer.receive(ByteBuffer.wrap(bytes));}
            catch(IOException|RuntimeException e){peer.fail(e);}
        });}catch(RejectedExecutionException full){peer.failed=true;}
    }
    @SubscribeEvent public void response(FMLNetworkEvent.ClientCustomPacketEvent event){
        NetworkManager network=event.getManager();
        ByteBuf b=event.getPacket().payload();
        if(b.readableBytes()<1||b.readableBytes()>128)return;
        int op=b.readUnsignedByte();
        if(op==GRANT&&b.readableBytes()==4){
            int rate=b.readInt();
            if(rate>=1024&&rate<=2097152&&Boolean.parseBoolean(System.getProperty("maimap.clientCapture","true")))
                sender=new Sender(network,rate);
            return;
        }
        Sender s=sender;
        if(s==null||s.network!=network)return;
        if(op==STOP){sender=null;return;}
        if(op!=WANT&&op!=DONE&&op!=RETRY)return;
        byte[] msg=new byte[1+b.readableBytes()];msg[0]=(byte)op;b.readBytes(msg,1,msg.length-1);
        s.responses.offer(msg);
    }
    final class Sender {
        final NetworkManager network;
        final Budget budget;
        final BlockingQueue<byte[]> responses=new ArrayBlockingQueue<>(2);
        final int fragment;
        Sender(NetworkManager network,int rate){
            this.network=network;budget=new Budget(rate);fragment=Math.min(12000,Math.max(512,rate/8));
        }
        boolean active(){return sender==this&&network.isChannelOpen();}
        void send(int op,byte[] data)throws IOException,InterruptedException{
            while(active()&&!budget.take(data.length+32))Thread.sleep(10);
            if(!active())throw new EOFException();
            network.sendPacket(new CPacketCustomPayload(CHANNEL,frame(op,data)));
        }
        byte[] waitForReply()throws IOException,InterruptedException{
            for(int i=0;i<150&&active();i++){
                byte[] answer=responses.poll(100,TimeUnit.MILLISECONDS);
                if(answer!=null)return answer;
            }
            if(sender==this)sender=null;
            throw new IOException("Capture acknowledgement timed out");
        }
        void upload(int x,int z,List<Object> rows,Map<String,int[]> pixels)throws IOException{
            if(rows.isEmpty()||!active())return;
            Map<UUID,Integer> ids=new LinkedHashMap<>();
            byte[] bytes=encode(rows,ids);
            ByteBuffer offer=ByteBuffer.allocate(44+ids.size()*16);
            offer.putInt(x).putInt(z).putInt(bytes.length).put(hash(bytes));
            for(UUID id:ids.keySet())offer.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
            try{
                send(OFFER,offer.array());
                byte[] reply=waitForReply();
                if(reply[0]==DONE)return;
                require(reply[0]==WANT);
                BitSet needed=BitSet.valueOf(Arrays.copyOfRange(reply,1,reply.length));
                for(Map.Entry<UUID,Integer> e:ids.entrySet())if(needed.get(e.getValue())){
                    int[] image=pixels.get(e.getKey()+".png");require(image!=null);
                    ByteBuffer raw=ByteBuffer.allocate(4096);raw.asIntBuffer().put(image);
                    send(IMAGE,raw.array());
                }
                for(int i=0;i<bytes.length;i+=fragment)
                    send(DATA,Arrays.copyOfRange(bytes,i,Math.min(bytes.length,i+fragment)));
                // Moving out of view while a page was in flight is normal.
                byte ack=waitForReply()[0];
                require(ack==DONE||ack==RETRY);
            }catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
        }
    }
    final class Receiver {
        final NetworkManager network;
        final EntityPlayerMP player;
        final Path dir;
        final Budget budget;
        final List<UUID> ids=new ArrayList<>();
        final Map<UUID,byte[]> images=new HashMap<>();
        final BitSet need=new BitSet();
        final Map<Path,byte[]> seen=new LinkedHashMap<Path,byte[]>(){
            protected boolean removeEldestEntry(Map.Entry<Path,byte[]> e){return size()>512;}
        };
        volatile boolean failed,busy;
        volatile List<Row> check;
        int x,z,cursor;
        byte[] expected,signature;
        ByteBuffer buffer;
        Path file;
        Receiver(NetworkManager network,EntityPlayerMP player,Path dir,int rate){
            this.network=network;this.player=player;this.dir=dir;budget=new Budget(rate,2);
        }
        boolean active(){return !failed&&peers.get(network)==this&&network.isChannelOpen();}
        void reply(int kind,byte[] bytes){network.sendPacket(new SPacketCustomPayload(CHANNEL,frame(kind,bytes)));}
        void fail(Throwable e){
            failed=true;
            System.err.println("[MaiMap] Stopped capture from "+player.getUniqueID()+": "+e);
        }
        void receive(ByteBuffer msg)throws IOException{
            int kind=msg.get()&255;
            require(!busy);
            if(kind==OFFER){
                require(buffer==null&&msg.remaining()>=60&&(msg.remaining()-44)%16==0&&(msg.remaining()-44)/16<=SPRITES);
                signature=hash(msg.array());
                x=msg.getInt();z=msg.getInt();int n=msg.getInt();
                require(n>0&&n<=MAX&&Math.abs((long)x)<=1875000&&Math.abs((long)z)<=1875000);
                file=dir.resolve(x+"_"+z+".json.gz");
                if(Arrays.equals(seen.get(file),signature)&&Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)){reply(DONE,new byte[0]);return;}
                expected=new byte[32];msg.get(expected);
                ids.clear();images.clear();need.clear();
                while(msg.hasRemaining()){
                    UUID id=new UUID(msg.getLong(),msg.getLong());
                    if(!Files.isRegularFile(dir.resolve(id+".png"),LinkOption.NOFOLLOW_LINKS))need.set(ids.size());
                    ids.add(id);
                }
                buffer=ByteBuffer.allocate(n);
                reply(WANT,need.toByteArray());return;
            }
            require(buffer!=null);
            if(kind==IMAGE){
                require(!need.isEmpty()&&msg.remaining()==4096);
                int index=need.nextSetBit(0);need.clear(index);
                byte[] raw=new byte[4096];msg.get(raw);
                require(UUID.nameUUIDFromBytes(raw).equals(ids.get(index)));
                images.put(ids.get(index),raw);return;
            }
            require(kind==DATA&&need.isEmpty()&&msg.remaining()<=buffer.remaining());
            buffer.put(msg);
            if(buffer.hasRemaining())return;
            require(Arrays.equals(hash(buffer.array()),expected));
            List<Row> rows=decode(buffer.array(),ids);buffer=null;
            busy=true;cursor=0;check=rows;
        }
        // Server thread only. Never ask a provider to load or generate chunks.
        void validate(){
            List<Row> rows=check;
            Chunk chunk=player.getServerWorld().getChunkProvider().getLoadedChunk(x,z);
            if(chunk==null||!player.getServerWorld().getPlayerChunkMap().isPlayerWatchingChunk(player,x,z)){
                check=null;busy=false;reply(RETRY,new byte[0]);return;
            }
            int end=Math.min(cursor+64,rows.size());
            while(cursor<end){
                Row row=rows.get(cursor);
                BlockPos p=new BlockPos(x*16+(row.p&15),row.p>>8,z*16+((row.p>>4)&15));
                IBlockState state=chunk.getBlockState(p);
                Block block=state.getBlock();
                if(!block.hasTileEntity(state)||block.getRegistryName()==null||!row.name.equals(block.getRegistryName().toString())||
                        (Block.BLOCK_STATE_IDS.get(state)&15)!=row.meta)rows.set(cursor,null);
                cursor++;
            }
            if(cursor<rows.size())return;
            check=null;
            try{worker.execute(()->{
                if(!active())return;
                try{
                    int size=rows.size();rows.removeIf(Objects::isNull);
                    Files.createDirectories(dir);
                    if(!rows.isEmpty()){
                        for(Map.Entry<UUID,byte[]> image:images.entrySet())sprite(dir,image.getKey(),image.getValue());
                        if(active()&&merge(file,rows))CaptureInbox.signal(dir,x,z);
                        if(rows.size()==size)seen.put(file,signature);
                    }
                    images.clear();busy=false;reply(DONE,new byte[0]);
                }catch(IOException|RuntimeException e){fail(e);}
            });}catch(RejectedExecutionException full){failed=true;}
        }
    }
}
