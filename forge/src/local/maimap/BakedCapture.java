package local.maimap;

import java.io.IOException;
import java.util.*;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.*;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.vertex.*;
import net.minecraft.util.*;
import net.minecraft.util.math.*;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.MinecraftForgeClient;
import net.minecraftforge.client.model.pipeline.LightUtil;

/** Player-side sampling reads the baked model. Never issue a draw, bind a
 * texture, run a tile renderer or use the game's tessellator in this path. */
final class BakedCapture {
    private static final EnumFacing[] SIDES=Arrays.copyOf(EnumFacing.values(),7);
    private static final BlockRenderLayer[] LAYERS=BlockRenderLayer.values();

    static List<Object> build(Minecraft mc,BlockPos pos,IBlockState state,IntegratedModels.Batch batch)throws IOException{
        if(state.getRenderType()!=EnumBlockRenderType.MODEL)return Collections.emptyList();
        IBlockState actual=state.getActualState(mc.world,pos);
        IBakedModel model=mc.getBlockRendererDispatcher().getModelForState(actual);
        IBlockState extended=actual.getBlock().getExtendedState(actual,mc.world,pos);
        List<Object> faces=new ArrayList<>();
        BlockRenderLayer previous=MinecraftForgeClient.getRenderLayer();
        try{
            for(BlockRenderLayer layer:LAYERS){
                if(!actual.getBlock().canRenderInLayer(actual,layer))continue;
                ForgeHooksClient.setRenderLayer(layer);
                for(EnumFacing side:SIDES){
                    if(side!=null&&!actual.shouldSideBeRendered(mc.world,pos,side))continue;
                    for(BakedQuad q:model.getQuads(extended,side,MathHelper.getPositionRandom(pos))){
                        if(faces.size()>=4096)throw new IOException("Oversized baked model");
                        int tint=q.hasTintIndex()?mc.getBlockColors().colorMultiplier(actual,mc.world,pos,q.getTintIndex()):0xffffff;
                        faces.add(face(q,batch,layer,tint));
                    }
                }
            }
        }finally{ForgeHooksClient.setRenderLayer(previous);}
        return faces;
    }
    private static Object face(BakedQuad q,IntegratedModels.Batch batch,BlockRenderLayer layer,int tint)throws IOException{
        TextureAtlasSprite sprite=q.getSprite();
        String png=batch.sprite(sprite);
        VertexFormat format=q.getFormat();
        int[] data=q.getVertexData();
        int stride=format.getIntegerSize();
        if(stride<=0||data.length%4!=0||data.length<stride*4)throw new IOException("Incompatible baked vertex format");
        // Shader packs can append extra attributes to each of the four vertices.
        if(data.length!=stride*4){
            int[] compact=new int[stride*4];
            for(int i=0;i<4;i++)System.arraycopy(data,i*(data.length/4),compact,i*stride,stride);
            data=compact;
        }
        float[][] vertices=new float[4][5],colors=new float[4][4];
        float[] value=new float[4];
        for(int i=0;i<4;i++){
            Arrays.fill(colors[i],1);
            for(int j=0;j<format.getElementCount();j++){
                VertexFormatElement e=format.getElement(j);
                if(e.getUsage()==VertexFormatElement.EnumUsage.POSITION){
                    LightUtil.unpack(data,value,format,i,j);
                    System.arraycopy(value,0,vertices[i],0,3);
                }else if(e.getUsage()==VertexFormatElement.EnumUsage.UV&&e.getIndex()==0){
                    LightUtil.unpack(data,value,format,i,j);
                    vertices[i][3]=(value[0]-sprite.getMinU())/(sprite.getMaxU()-sprite.getMinU());
                    vertices[i][4]=(value[1]-sprite.getMinV())/(sprite.getMaxV()-sprite.getMinV());
                }else if(e.getUsage()==VertexFormatElement.EnumUsage.COLOR){
                    LightUtil.unpack(data,colors[i],format,i,j);
                }
            }
            for(int c=0;c<3;c++)colors[i][c]*=((tint>>(16-c*8))&255)/255f;
        }
        Map<String,Object> face=new LinkedHashMap<>();
        face.put("face",q.getFace().getName());face.put("png",png);face.put("layer",layer.name());
        face.put("vertices",vertices);face.put("litColors",colors);
        return face;
    }
}
