package local.maimap;

import com.google.gson.Gson;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import javax.imageio.ImageIO;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.renderer.block.model.*;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.util.*;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.WorldType;
import net.minecraft.world.biome.Biome;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.ModContainer;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.registry.ForgeRegistries;

/** One-shot, opt-in export from the client at the main menu. No world or placement required. */
public final class ForgeCatalog {
    private final Gson json=new Gson();
    private final Map<TextureAtlasSprite,String> sprites=new IdentityHashMap<>();
    private final Set<String> written=new HashSet<>();
    private final StringBuilder report=new StringBuilder("name\tmeta\trender\ttile\tstatus\tquads\tmodel\n");
    private final Iterator<Block> blocks=ForgeRegistries.BLOCKS.iterator();
    private ZipOutputStream zip;
    private int processed;
    private boolean finished;
    private static final Path TEMP=Paths.get("maimap-models.zip.tmp"),OUTPUT=Paths.get("maimap-models.zip");
    @SubscribeEvent public void tick(TickEvent.ClientTickEvent event){
        if(finished||event.phase!=TickEvent.Phase.END)return;
        Minecraft mc=Minecraft.getMinecraft();
        if(!(mc.currentScreen instanceof GuiMainMenu)||mc.world!=null)return;
        try{
            if(zip==null){
                zip=new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(TEMP)));
                zip.setLevel(2);
                StringBuilder mods=new StringBuilder("id\tversion\tjar\n");
                for(ModContainer m:Loader.instance().getActiveModList())
                    mods.append(m.getModId()).append('\t').append(m.getVersion()).append('\t').append(m.getSource()==null?"":m.getSource().getName()).append('\n');
                write("mods.tsv",mods.toString().getBytes(StandardCharsets.UTF_8));
            }
            long deadline=System.nanoTime()+35000000;
            while(blocks.hasNext()){
                export(mc,blocks.next());
                if(++processed%500==0)System.out.println("[MaiMap] Inspected "+processed+" blocks");
                if(System.nanoTime()>deadline)return;
            }
            write("coverage.tsv",report.toString().getBytes(StandardCharsets.UTF_8));
            write("format", "maimap-forge-1.12.2-v1".getBytes(StandardCharsets.UTF_8));
            zip.close();finished=true;
            Files.move(TEMP,OUTPUT,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            System.out.println("[MaiMap] Exported "+processed+" registered blocks to "+OUTPUT.toAbsolutePath());
        }catch(Exception|LinkageError error){
            finished=true;
            if(zip!=null)try{zip.close();}catch(IOException ignored){}
            System.err.println("[MaiMap] Model export failed: "+error);
        }
    }
    void write(String path,byte[] data)throws IOException{
        if(!written.add(path))return;
        ZipEntry entry=new ZipEntry(path);entry.setTime(0);zip.putNextEntry(entry);zip.write(data);zip.closeEntry();
    }
    // Retry empty or invalid models against an isolated block. Never create
    // a World, a tile entity or a chunk to answer a renderer query.
    private static final class Isolated implements IBlockAccess {
        static final BlockPos ORIGIN=new BlockPos(0,64,0);
        final IBlockState state;
        Isolated(IBlockState state){this.state=state;}
        public TileEntity getTileEntity(BlockPos pos){return null;}
        public int getCombinedLight(BlockPos pos,int min){return 0xf000f0;}
        public IBlockState getBlockState(BlockPos pos){return ORIGIN.equals(pos)?state:Blocks.AIR.getDefaultState();}
        public boolean isAirBlock(BlockPos pos){return !ORIGIN.equals(pos);}
        public Biome getBiome(BlockPos pos){return Biomes.PLAINS;}
        public int getStrongPower(BlockPos pos,EnumFacing side){return 0;}
        public WorldType getWorldType(){return WorldType.DEFAULT;}
        public boolean isSideSolid(BlockPos pos,EnumFacing side,boolean fallback){return ORIGIN.equals(pos)&&state.isFullCube();}
    }
    void export(Minecraft mc,Block b)throws IOException{
        if(b.getRegistryName()==null)return;
        String name=b.getRegistryName().toString();
        int id=Block.REGISTRY.getIDForObject(b);
        boolean any=false;
        for(int meta=0;meta<16;meta++){
            IBlockState state=Block.BLOCK_STATE_IDS.getByValue((id<<4)|meta);
            if(state==null||state.getBlock()!=b)continue;
            any=true;
            String render="unknown",model="",status="empty";boolean tile=false;int count=0;
            for(int pass=0;pass<2;pass++)try{
                IBlockState actual=state,extended=state;
                if(pass==1){
                    if(!render.equals("MODEL")||count!=0)break;
                    Isolated access=new Isolated(state);
                    actual=state.getActualState(access,Isolated.ORIGIN);
                    extended=b.getExtendedState(actual,access,Isolated.ORIGIN);
                    if(actual==state&&extended==state)break;
                }
                render=state.getRenderType().name();tile=b.hasTileEntity(state);
                IBakedModel baked=mc.getBlockRendererDispatcher().getModelForState(actual);
                model=baked.getClass().getName();
                if(state.getRenderType()!=EnumBlockRenderType.MODEL)status="custom";
                else if(baked==mc.getBlockRendererDispatcher().getBlockModelShapes().getModelManager().getMissingModel())status="missing-model";
                else{
                    List<Object> quads=new ArrayList<>();
                    EnumFacing[] sides=Arrays.copyOf(EnumFacing.values(),7);
                    Set<BakedQuad> seen=Collections.newSetFromMap(new IdentityHashMap<>());
                    boolean tinted=false;
                    for(BlockRenderLayer layer:BlockRenderLayer.values()){
                        if(!b.canRenderInLayer(state,layer))continue;
                        ForgeHooksClient.setRenderLayer(layer);
                        for(EnumFacing side:sides)for(BakedQuad q:baked.getQuads(extended,side,0L)){
                            if(!seen.add(q))continue;
                            if(quads.size()>=4096)throw new UnsupportedOperationException("oversize");
                            TextureAtlasSprite tex=q.getSprite();
                            if(tex==null||tex==mc.getTextureMapBlocks().getMissingSprite()||"missingno".equals(tex.getIconName()))
                                throw new UnsupportedOperationException("missing-sprite");
                            String sprite=texture(tex);
                            float[][] points=new float[4][3],uv=new float[4][2];
                            int j=0;
                            for(float[] v:Capture.vertices(q,tex)){
                                for(int k=0;k<5;k++){
                                    if(!Float.isFinite(v[k]))throw new UnsupportedOperationException("invalid");
                                    if(k<3)points[j][k]=v[k];else uv[j][k-3]=v[k];
                                }
                                j++;
                            }
                            int face=Arrays.asList(EnumFacing.EAST,EnumFacing.WEST,EnumFacing.UP,EnumFacing.DOWN,EnumFacing.SOUTH,EnumFacing.NORTH).indexOf(q.getFace());
                            int tint=-1;
                            if(q.hasTintIndex()){
                                tinted=true;
                                try{tint=mc.getBlockColors().colorMultiplier(state,null,null,q.getTintIndex());}
                                catch(RuntimeException ignored){}
                            }
                            quads.add(new Object[]{face,sprite,points,uv,layer==BlockRenderLayer.TRANSLUCENT,tint});
                        }
                    }
                    count=quads.size();
                    if(count>0){
                        Map<String,Object> row=new LinkedHashMap<>();
                        row.put("name",name);row.put("meta",meta);row.put("solid",state.isOpaqueCube()&&state.isFullCube());row.put("quads",quads);
                        write("models/"+name.replace(':','/')+"/"+meta+".json",json.toJson(row).getBytes(StandardCharsets.UTF_8));
                        status=(pass==0?"baked":"isolated")+(tinted?"-tinted":"");
                        break;
                    }
                }
            }catch(UnsupportedOperationException e){if(pass==0)status="unsupported-"+e.getMessage();}
            catch(RuntimeException|LinkageError e){if(pass==0)status=e.getClass().getSimpleName();}
            finally{ForgeHooksClient.setRenderLayer(null);}
            report.append(name).append('\t').append(meta).append('\t').append(render).append('\t').append(tile).append('\t')
                .append(status.replace('\n',' ').replace('\t',' ')).append('\t').append(count).append('\t').append(model).append('\n');
        }
        if(!any)report.append(name).append("\t-\tunknown\tunknown\tno-saved-state\t0\t\n");
    }
    String texture(TextureAtlasSprite s)throws IOException{
        String cached=sprites.get(s);if(cached!=null)return cached;
        int w=s.getIconWidth(),h=s.getIconHeight();
        if(w<1||h<1||w>4096||h>4096)throw new UnsupportedOperationException("size");
        int[] pixels=s.getFrameCount()>0&&s.getFrameTextureData(0)!=null?s.getFrameTextureData(0)[0]:null;
        if(pixels==null)try{pixels=Capture.readAtlasSprite(s,w,h);}catch(IOException e){throw new UnsupportedOperationException("atlas");}
        BufferedImage image=new BufferedImage(32,32,BufferedImage.TYPE_INT_ARGB);
        for(int y=0;y<32;y++)for(int x=0;x<32;x++)image.setRGB(x,y,pixels[((2*y+1)*h/64)*w+(2*x+1)*w/64]);
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        ImageIO.write(image,"PNG",out);byte[] data=out.toByteArray();
        String key=UUID.nameUUIDFromBytes(data).toString();
        write("sprites/"+key+".png",data);sprites.put(s,key);return key;
    }
}
