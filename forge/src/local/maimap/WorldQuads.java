package local.maimap;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.*;
import java.util.*;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.EntityRenderer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.util.BlockRenderLayer;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.client.ForgeHooksClient;


/** The same dispatcher and vertex layout used by the 1.12 terrain chunk builder. */
public final class WorldQuads {
    private static final int GL_QUADS=7;
    private static final BlockRenderLayer[] LAYERS=BlockRenderLayer.values();
    private final BufferBuilder buffer=new BufferBuilder(4096);
    private final Map<Integer,List<TextureAtlasSprite>> buckets=new HashMap<>();
    private final int[] lightmap;
    private IntBuffer scratch;
    IntBuffer textureBuffer(int pixels){
        if(scratch==null||scratch.capacity()<pixels)
            scratch=ByteBuffer.allocateDirect(4*pixels).order(ByteOrder.nativeOrder()).asIntBuffer();
        scratch.clear();scratch.limit(pixels);return scratch;
    }

    @SuppressWarnings("unchecked")
    WorldQuads(Minecraft mc) throws ReflectiveOperationException {
        lightmap=lightColors(mc);
        Map<String,TextureAtlasSprite> sprites=(Map<String,TextureAtlasSprite>)
            field(TextureMap.class,"mapUploadedSprites","field_94252_e").get(mc.getTextureMapBlocks());
        for(TextureAtlasSprite sprite:sprites.values()) {
            for(int u=bin(sprite.getMinU());u<=bin(sprite.getMaxU());u++)
                for(int v=bin(sprite.getMinV());v<=bin(sprite.getMaxV());v++)
                    buckets.computeIfAbsent(u+v*128,k->new ArrayList<>()).add(sprite);
        }
    }
    static Field field(Class<?> type,String name,String srg) throws NoSuchFieldException {
        Field f;
        try{f=type.getDeclaredField(srg);}catch(NoSuchFieldException ignored){f=type.getDeclaredField(name);}
        f.setAccessible(true);return f;
    }
    static int[] lightColors(Minecraft mc) throws ReflectiveOperationException {
        return (int[])field(EntityRenderer.class,"lightmapColors","field_78504_Q").get(mc.entityRenderer);
    }
    private static int bin(float v){return Math.max(0,Math.min(127,(int)(128*v)));}
    TextureAtlasSprite sprite(Minecraft mc,float u,float v){
        for(TextureAtlasSprite s:buckets.getOrDefault(bin(u)+128*bin(v),Collections.emptyList()))
            if(s.getMinU()<=u&&u<=s.getMaxU()&&s.getMinV()<=v&&v<=s.getMaxV())return s;
        return mc.getTextureMapBlocks().getMissingSprite();
    }
    List<Object> build(Minecraft mc,BlockPos pos,IBlockState state,Set<String> images) throws IOException {
        return build(mc,pos,state,images,mc.world);
    }

    List<Object> build(Minecraft mc,BlockPos pos,IBlockState state,Set<String> images,net.minecraft.world.IBlockAccess view) throws IOException {
        if ((lightmap[255]&0xffffff)==0) throw new IOException("Wait for the client to finish lighting the world");
        List<Object> out=new ArrayList<>();
        try{
            for(BlockRenderLayer layer:LAYERS){
                if(!state.getBlock().canRenderInLayer(state,layer))continue;
                ForgeHooksClient.setRenderLayer(layer);
                buffer.begin(GL_QUADS,DefaultVertexFormats.BLOCK);
                buffer.setTranslation(-pos.getX(),-pos.getY(),-pos.getZ());
                try{mc.getBlockRendererDispatcher().renderBlock(state,pos,view,buffer);}
                finally{buffer.finishDrawing();}
                if(buffer.getVertexCount()==0)continue;
                ByteBuffer data=buffer.getByteBuffer().duplicate().order(ByteOrder.nativeOrder());
                VertexFormat fmt=DefaultVertexFormats.BLOCK;
                int stride=fmt.getNextOffset(),uv=fmt.getUvOffsetById(0);
                if(images instanceof IntegratedModels.Batch&&buffer.getVertexCount()>16384)
                    throw new IOException("Too many model vertices");
                for(int i=0;i+3<buffer.getVertexCount();i+=4){
                    int start=i*stride;
                    float u=0,v=0;
                    for(int k=0;k<4;k++){u+=data.getFloat(start+k*stride+uv);v+=data.getFloat(start+k*stride+uv+4);}
                    TextureAtlasSprite tex=sprite(mc,u/4,v/4);
                    Map<String,Object> q=new LinkedHashMap<>();
                    q.put("layer",layer.name());q.put("sprite",tex.getIconName());
                    q.put("png",Capture.spriteFile(tex,images));q.put("tint",0xffffff);
                    float[][] vertices=new float[4][5],colors=new float[4][];
                    for(int k=0;k<4;k++){
                        int base=start+k*stride,c=base+fmt.getColorOffset(),l=base+fmt.getUvOffsetById(1);
                        int alpha=data.get(c+3)&255;
                        colors[k]=new float[alpha==255?3:4];
                        if(alpha!=255)colors[k][3]=alpha/255f;
                        int block=(data.getShort(l)&255)>>4,sky=(data.getShort(l+2)&255)>>4;
                        int light=images instanceof IntegratedModels.Batch?0xffffff:lightmap[sky*16+block];
                        for(int j=0;j<3;j++){
                            vertices[k][j]=data.getFloat(base+j*4);
                            colors[k][j]=(data.get(c+j)&255)*((light>>(16-j*8))&255)/65025f;
                        }
                        vertices[k][3]=(data.getFloat(base+uv)-tex.getMinU())/(tex.getMaxU()-tex.getMinU());
                        vertices[k][4]=(data.getFloat(base+uv+4)-tex.getMinV())/(tex.getMaxV()-tex.getMinV());
                    }
                    float[] a=vertices[0],b=vertices[1],c=vertices[2];
                    float ax=b[0]-a[0],ay=b[1]-a[1],az=b[2]-a[2];
                    float bx=c[0]-a[0],by=c[1]-a[1],bz=c[2]-a[2];
                    q.put("face",EnumFacing.getFacingFromVector(ay*bz-az*by,az*bx-ax*bz,ax*by-ay*bx).getName());
                    q.put("vertices",vertices);q.put("litColors",colors);out.add(q);
                }
            }
        } finally{ForgeHooksClient.setRenderLayer(null);}
        return out;
    }
}
