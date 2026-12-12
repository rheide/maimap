package local.maimap;

import com.google.gson.Gson;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.io.IOException;
import java.nio.IntBuffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.util.*;
import net.minecraft.block.state.IBlockState;
import net.minecraft.block.Block;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.client.renderer.vertex.VertexFormatElement;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumBlockRenderType;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ScreenShotHelper;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.world.GameType;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.model.pipeline.LightUtil;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

/** Loads only in an explicitly enabled renderer client. Player clients need no bridge. */
public final class Capture {
    private static final Path ROOT = Paths.get("maimap-capture");
    private int ticks;
    private static WorldQuads dispatcher;
    private static final Set<String> exportedSprites = new HashSet<>();

    @SubscribeEvent
    public void reload(net.minecraftforge.client.event.TextureStitchEvent.Post event) {
        dispatcher=null;
        exportedSprites.clear();
    }

    // Resolve the same tint indices the baked model submits to Minecraft's block-color registry.
    // Only export colors that also work without world context and agree with live samples.
    private static void exportTints(Minecraft mc, Path path) throws IOException {
        Map<String,Object> result=new TreeMap<>();
        Map<String,Object> biomeTints=new TreeMap<>();
        net.minecraft.world.biome.Biome[] sampleBiome={null};
        net.minecraft.world.IBlockAccess sample=(net.minecraft.world.IBlockAccess)java.lang.reflect.Proxy.newProxyInstance(
            Capture.class.getClassLoader(),new Class[]{net.minecraft.world.IBlockAccess.class},
            (proxy,method,args)->method.getReturnType()==net.minecraft.world.biome.Biome.class?sampleBiome[0]:method.invoke(mc.world,args));
        Map<String,Object> variants=new TreeMap<>();
        net.minecraft.client.renderer.block.statemap.BlockStateMapper mapper=
            mc.getBlockRendererDispatcher().getBlockModelShapes().getBlockStateMapper();
        BlockPos origin=mc.player.getPosition();
        for (net.minecraft.block.Block block:net.minecraftforge.fml.common.registry.ForgeRegistries.BLOCKS) {
            Map<Integer,Object> states=new TreeMap<>();
            Map<Integer,String> locations=new TreeMap<>();
            Map<Integer,Object> biomeStates=new TreeMap<>();
            Map<IBlockState,ModelResourceLocation> mapped=mapper.getVariants(block);
            for(int meta=0;meta<16;meta++) {
                try {
                    IBlockState state=block.getStateFromMeta(meta);
                    if(block.getMetaFromState(state)!=meta)continue;
                    ModelResourceLocation location=mapped.get(state);
                    if(location!=null)locations.put(meta,location.toString());
                    if(!state.isFullCube())continue;
                    IBakedModel model=mc.getBlockRendererDispatcher().getModelForState(state);
                    Integer[] colors=new Integer[6];
                    boolean any=false;
                    Map<Integer,Integer[]> byBiome=new TreeMap<>();
                    Map<Integer,Map<Integer,Integer>> sampledIndices=new HashMap<>();
                    for(EnumFacing face:EnumFacing.values()) {
                        List<BakedQuad> quads=model.getQuads(state,face,0L);
                        if(quads.size()!=1 || !quads.get(0).hasTintIndex()) continue;
                        int index=quads.get(0).getTintIndex();
                        int rgb=mc.getBlockColors().colorMultiplier(state,null,null,index)&0xffffff;
                        if(!sampledIndices.containsKey(index)){
                            Map<Integer,Integer> palette=new TreeMap<>();
                            for(net.minecraft.world.biome.Biome biome:net.minecraft.world.biome.Biome.REGISTRY){
                                sampleBiome[0]=biome;
                                palette.put(net.minecraft.world.biome.Biome.getIdForBiome(biome),
                                    mc.getBlockColors().colorMultiplier(state,sample,origin,index)&0xffffff);
                            }
                            sampledIndices.put(index,palette);
                        }
                        Map<Integer,Integer> palette=sampledIndices.get(index);
                        if(palette.values().stream().anyMatch(c->c!=rgb))for(Map.Entry<Integer,Integer> entry:palette.entrySet())
                            byBiome.computeIfAbsent(entry.getKey(),key->new Integer[6])[face.ordinal()]=entry.getValue();
                        if(rgb==0xffffff) continue;
                        boolean stable=true;
                        for (int offset:new int[]{0,19,-31}) {
                            BlockPos pos=origin.add(offset,0,-offset);
                            if((mc.getBlockColors().colorMultiplier(state,mc.world,pos,index)&0xffffff)!=rgb) stable=false;
                        }
                        if(stable) { colors[face.ordinal()]=rgb; any=true; }
                    }
                    if(any) states.put(meta,colors);
                    if(!byBiome.isEmpty())biomeStates.put(meta,byBiome);
                } catch(RuntimeException ignored) { /* Model or color provider requires positional state. */ }
            }
            if(!biomeStates.isEmpty())biomeTints.put(block.getRegistryName().toString(),biomeStates);
            if(!locations.isEmpty())variants.put(block.getRegistryName().toString(),locations);
            if(!states.isEmpty())result.put(block.getRegistryName().toString(),states);
        }
        try{
            Files.write(path.resolveSibling("lightmap.json"),new Gson().toJson(WorldQuads.lightColors(mc)).getBytes(StandardCharsets.UTF_8));
        }catch(ReflectiveOperationException error){throw new IOException("Could not export the client lightmap",error);}
        Files.write(path.resolveSibling("biome-tints.json"),new Gson().toJson(biomeTints).getBytes(StandardCharsets.UTF_8));
        Path models=path.resolveSibling("state-models.json");
        Files.write(models,new Gson().toJson(variants).getBytes(StandardCharsets.UTF_8));
        Path temp=path.resolveSibling(path.getFileName()+".tmp");
        Files.write(temp,new Gson().toJson(result).getBytes(StandardCharsets.UTF_8));
        Files.move(temp,path,StandardCopyOption.REPLACE_EXISTING);
    }

    private boolean openedFixture;
    private String pendingScreenshot;
    private int screenshotAt;

    // Only available in an explicitly configured standalone render worker.
    private void fixture(Minecraft mc) throws IOException {
        String world = System.getProperty("maimap.fixture");
        if (world==null) return;
        if (!openedFixture && mc.currentScreen instanceof GuiMainMenu) {
            openedFixture=true;
            mc.launchIntegratedServer(world,world,null);
            return;
        }
        if (mc.player==null||mc.getIntegratedServer()==null) return;
        if (pendingScreenshot!=null && ticks>=screenshotAt) {
            ScreenShotHelper.saveScreenshot(mc.mcDataDir,pendingScreenshot,mc.displayWidth,mc.displayHeight,mc.getFramebuffer());
            pendingScreenshot=null;
        }
        Path view=ROOT.resolve("capture-view.txt");
        if (pendingScreenshot!=null||!Files.isRegularFile(view)) return;
        String[] v=new String(Files.readAllBytes(view),StandardCharsets.UTF_8).trim().split("\\s+");
        if (v.length!=6||!v[0].matches("[a-zA-Z0-9_-]+")) throw new IOException("Invalid fixture camera");
        double x=Double.parseDouble(v[1]),y=Double.parseDouble(v[2]),z=Double.parseDouble(v[3]);
        float yaw=Float.parseFloat(v[4]),pitch=Float.parseFloat(v[5]);
        mc.getIntegratedServer().addScheduledTask(()->{
            // A reproducible daylight reference for screenshot and vertex-light captures.
            net.minecraft.world.WorldServer fixtureWorld=mc.getIntegratedServer().getWorld(0);
            fixtureWorld.getGameRules().setOrCreateGameRule("doDaylightCycle","false");
            fixtureWorld.getGameRules().setOrCreateGameRule("doWeatherCycle","false");
            fixtureWorld.setWorldTime(6000L);
            fixtureWorld.getWorldInfo().setRaining(false);
            fixtureWorld.getWorldInfo().setThundering(false);
            fixtureWorld.setRainStrength(0);
            fixtureWorld.setThunderStrength(0);
            for(EntityPlayerMP player:mc.getIntegratedServer().getPlayerList().getPlayers()){
                player.setGameType(GameType.SPECTATOR);
                player.connection.setPlayerLocation(x,y,z,yaw,pitch);
            }
        });
        mc.gameSettings.hideGUI=true;
        mc.displayGuiScreen(null);
        pendingScreenshot=v[0]+".png";
        screenshotAt=ticks+120;
        Files.delete(view);
    }

    @SubscribeEvent
    public void tick(TickEvent.ClientTickEvent event) {
        if (event.phase!=TickEvent.Phase.END || ++ticks%10!=0) return;
        Minecraft minecraft = Minecraft.getMinecraft();
        try { fixture(minecraft); } catch (Exception error) { System.err.println("[MaiMap] "+error); }
        RailPaths.poll(minecraft,ROOT);
        Path tintRequest=ROOT.resolve("tint-request");
        if(minecraft.player!=null && Files.isRegularFile(tintRequest)) {
            try { exportTints(minecraft,ROOT.resolve("block-tints.json"));Files.delete(tintRequest); }
            catch(IOException failure) { System.err.println("[MaiMap] "+failure); }
        }
        Path request = ROOT.resolve("capture-request.txt");
        if (minecraft.world==null || !Files.isRegularFile(request)) return;
        List<Object> result = new ArrayList<>();
        Set<String> textures = new HashSet<>();
        List<BlockPos> staged = new ArrayList<>();
        try {
            List<String> positions = Files.readAllLines(request,StandardCharsets.UTF_8);
            if (positions.size()>129) throw new IOException("At most 128 positions per batch");
            if (!positions.isEmpty() && positions.get(0).equals("snapshot")) {
                applySnapshot(minecraft,ROOT.resolve("capture-snapshot.txt"),staged);
                positions.remove(0);
            }
            for (String line : positions) {
                String[] coordinates = line.trim().split("\\s+");
                BlockPos pos = new BlockPos(Integer.parseInt(coordinates[0]),
                    Integer.parseInt(coordinates[1]),Integer.parseInt(coordinates[2]));
                if (!minecraft.world.isBlockLoaded(pos)) throw new IOException("Requested position is outside loaded chunks");
                result.add(block(minecraft,pos,textures));
            }
            publish(new Gson().toJson(result));
        } catch (Exception failure) {
            try { publish(new Gson().toJson(Collections.singletonMap("error",failure.toString()))); }
            catch (IOException error) { System.err.println("[MaiMap] "+error); }
        } finally {
            // A client-only tile must never tick after the fixture server
            // restores its own block state, including after a partial batch.
            for (BlockPos pos:staged) minecraft.world.removeTileEntity(pos);
            try { Files.deleteIfExists(request); } catch (IOException error) { System.err.println("[MaiMap] "+error); }
        }
    }

    // Stage a saved neighborhood in the private client world before asking Forge
    // for extended states. Never apply these packets to the integrated server.
    private static void applySnapshot(Minecraft mc, Path path, List<BlockPos> staged) throws IOException {
        if (System.getProperty("maimap.fixture")==null || mc.getIntegratedServer()==null)
            throw new IOException("A private fixture is required");
        List<String> lines=Files.readAllLines(path,StandardCharsets.UTF_8);
        for (String line:lines) {
            String[] fields=line.split(" ");
            BlockPos pos=new BlockPos(Integer.parseInt(fields[0]),Integer.parseInt(fields[1]),Integer.parseInt(fields[2]));
            if (!mc.world.isBlockLoaded(pos)) throw new IOException("Unloaded snapshot position "+pos);
            Block block=Block.getBlockFromName(fields[3]);
            if (block==null) throw new IOException("Unknown snapshot block "+fields[3]);
            IBlockState state=block.getStateFromMeta(Integer.parseInt(fields[4]));
            if (state.getBlock().hasTileEntity(state) || fields.length==6) staged.add(pos);
            // Staged states are read synchronously. Skip client rerender
            // notifications and observer updates for this temporary data.
            mc.world.setBlockState(pos,state,4|16);
            if (mc.world.getBlockState(pos).getBlock()!=block)
                throw new IOException("Snapshot block did not load at "+pos);
            if (fields.length==6) {
                NBTTagCompound tag=CompressedStreamTools.readCompressed(
                    new java.io.ByteArrayInputStream(Base64.getDecoder().decode(fields[5])));
                TileEntity tile=mc.world.getTileEntity(pos);
                if (!pos.equals(new BlockPos(tag.getInteger("x"),tag.getInteger("y"),tag.getInteger("z"))))
                    throw new IOException("Invalid tile at "+pos);
                // A client chunk may have the new block before its tile update
                // arrives. Recreate that instance from the matching saved type.
                if (tile==null) {
                    tile=TileEntity.create(mc.world,tag);
                    if (tile==null) throw new IOException("Missing tile type at "+pos);
                    mc.world.setTileEntity(pos,tile);
                } else tile.readFromNBT(tag);
            }
        }
    }

    private static Map<String,Object> block(Minecraft mc,BlockPos pos,Set<String> textures) throws IOException {
        IBlockState stored = mc.world.getBlockState(pos);
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("position",new int[]{pos.getX(),pos.getY(),pos.getZ()});
        result.put("block",String.valueOf(stored.getBlock().getRegistryName()));
        result.put("renderType",stored.getRenderType().name());
        List<Object> faces = new ArrayList<>();
        result.put("quads",faces);
        if (Boolean.getBoolean("maimap.worldquads")) {
            try {
                if (dispatcher==null) dispatcher=new WorldQuads(mc);
                // Let the installed terrain dispatcher handle registered render types.
                faces.addAll(dispatcher.build(mc,pos,stored,textures));
                // A baked frame can coexist with moving or translucent tile geometry.
                if(stored.getBlock().hasTileEntity(stored))
                    faces.addAll(SpecialQuads.capture(mc,mc.world.getTileEntity(pos),dispatcher,textures));
                return result;
            } catch (ReflectiveOperationException failure) {throw new IOException("Cannot read the 1.12.2 terrain atlas",failure);}
        }
        if (stored.getRenderType()!=EnumBlockRenderType.MODEL) return result;
        IBlockState actual = stored.getActualState(mc.world,pos);
        IBakedModel model = mc.getBlockRendererDispatcher().getModelForState(actual);
        IBlockState extended = actual.getBlock().getExtendedState(actual,mc.world,pos);
        EnumFacing[] sides = Arrays.copyOf(EnumFacing.values(),7);
        try {
            for (BlockRenderLayer layer : BlockRenderLayer.values()) {
                if (!actual.getBlock().canRenderInLayer(actual,layer)) continue;
                ForgeHooksClient.setRenderLayer(layer);
                for (EnumFacing side : sides) {
                    if (side!=null && !actual.shouldSideBeRendered(mc.world,pos,side)) continue;
                    for (BakedQuad quad : model.getQuads(extended,side,MathHelper.getPositionRandom(pos))) {
                        faces.add(quad(mc,actual,pos,layer,quad,textures));
                    }
                }
            }
        } finally { ForgeHooksClient.setRenderLayer(null); }
        return result;
    }

    static String spriteFile(TextureAtlasSprite sprite,Set<String> textures) throws IOException {
        if(textures instanceof IntegratedModels.Batch)return ((IntegratedModels.Batch)textures).sprite(sprite);
        String spriteName = sprite.getIconName();
        String file = UUID.nameUUIDFromBytes(spriteName.getBytes(StandardCharsets.UTF_8))+".png";
        if (textures.add(file) && !exportedSprites.contains(file)) {
            int[] pixels=sprite.getFrameCount()>0 ? sprite.getFrameTextureData(0)[0] : null;
            int w=sprite.getIconWidth(),h=sprite.getIconHeight();
            if(pixels==null)pixels=readAtlasSprite(sprite,w,h);
            BufferedImage image=new BufferedImage(w,h,BufferedImage.TYPE_INT_ARGB);
            image.setRGB(0,0,w,h,pixels,0,w);
            ImageIO.write(image,"PNG",ROOT.resolve(file).toFile());
            exportedSprites.add(file);
        }
        return file;
    }

    static int[] readAtlasSprite(TextureAtlasSprite sprite,int width,int height) throws IOException {
        // Runtime-generated sprites can exist solely on the stitched GPU atlas.
        int previous=GlStateManager.glGetInteger(0x8CA6); // GL_FRAMEBUFFER_BINDING
        int framebuffer=OpenGlHelper.glGenFramebuffers();
        try {
            OpenGlHelper.glBindFramebuffer(OpenGlHelper.GL_FRAMEBUFFER,framebuffer);
            OpenGlHelper.glFramebufferTexture2D(OpenGlHelper.GL_FRAMEBUFFER,OpenGlHelper.GL_COLOR_ATTACHMENT0,
                0x0DE1,Minecraft.getMinecraft().getTextureMapBlocks().getGlTextureId(),0);
            if(OpenGlHelper.glCheckFramebufferStatus(OpenGlHelper.GL_FRAMEBUFFER)!=OpenGlHelper.GL_FRAMEBUFFER_COMPLETE)
                throw new IOException("Cannot read stitched atlas for "+sprite.getIconName());
            IntBuffer data=ByteBuffer.allocateDirect(width*height*4).order(ByteOrder.nativeOrder()).asIntBuffer();
            GlStateManager.glReadPixels(sprite.getOriginX(),sprite.getOriginY(),width,height,0x80E1,0x8367,data);
            int[] pixels=new int[width*height];data.get(pixels);return pixels;
        } finally {
            OpenGlHelper.glBindFramebuffer(OpenGlHelper.GL_FRAMEBUFFER,previous);
            OpenGlHelper.glDeleteFramebuffers(framebuffer);
        }
    }

    private static Map<String,Object> quad(Minecraft mc,IBlockState state,BlockPos pos,
          BlockRenderLayer layer,BakedQuad quad,Set<String> textures) throws IOException {
        TextureAtlasSprite sprite = quad.getSprite();
        String spriteName = sprite.getIconName();
        String file=spriteFile(sprite,textures);
        Map<String,Object> out = new LinkedHashMap<>();
        out.put("layer",layer.name());out.put("sprite",spriteName);out.put("png",file);
        out.put("face",quad.getFace().getName());
        out.put("tint",quad.hasTintIndex()?mc.getBlockColors().colorMultiplier(state,mc.world,pos,quad.getTintIndex()):0xffffff);
        out.put("vertices",vertices(quad,sprite));
        return out;
    }
    static List<float[]> vertices(BakedQuad quad,TextureAtlasSprite sprite) {
        List<float[]> vertices = new ArrayList<>();
        VertexFormat format = quad.getFormat();
        for (int i=0;i<4;i++) {
            float[] vertex=new float[5];
            for (int e=0;e<format.getElementCount();e++) {
                VertexFormatElement element = format.getElement(e);
                float[] decoded=new float[4];
                if (element.getUsage()==VertexFormatElement.EnumUsage.POSITION) {
                    LightUtil.unpack(quad.getVertexData(),decoded,format,i,e);
                    System.arraycopy(decoded,0,vertex,0,3);
                } else if (element.getUsage()==VertexFormatElement.EnumUsage.UV && element.getIndex()==0) {
                    LightUtil.unpack(quad.getVertexData(),decoded,format,i,e);
                    vertex[3]=(decoded[0]-sprite.getMinU())/(sprite.getMaxU()-sprite.getMinU());
                    vertex[4]=(decoded[1]-sprite.getMinV())/(sprite.getMaxV()-sprite.getMinV());
                }
            }
            vertices.add(vertex);
        }
        return vertices;
    }

    private static void publish(String data) throws IOException {
        Path temp = ROOT.resolve("capture-result.tmp");
        Files.write(temp,data.getBytes(StandardCharsets.UTF_8));
        Files.move(temp,ROOT.resolve("capture-result.json"),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
    }
}
