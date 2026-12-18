package local.maimap;

import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.client.renderer.vertex.VertexFormatElement;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.MinecraftForgeClient;

/** Records tessellator submissions made by the registered tile-entity renderer in the private client. */
final class SpecialQuads extends WorldVertexBufferUploader {
    private final Minecraft mc;
    private final WorldQuads terrain;
    private final Set<String> textures;
    private IOException unsupported;
    private final List<Object> faces=new ArrayList<>();
    private final Map<Integer,String> textureFiles=new HashMap<>();
    private SpecialQuads(Minecraft mc,WorldQuads terrain,Set<String> textures){
        this.mc=mc;this.terrain=terrain;this.textures=textures;
    }
    static List<Object> capture(Minecraft mc,TileEntity tile,WorldQuads terrain,Set<String> textures)
            throws ReflectiveOperationException, IOException {
        TileEntityRendererDispatcher dispatcher=TileEntityRendererDispatcher.instance;
        if(tile==null || dispatcher.getRenderer(tile)==null)return Collections.emptyList();
        // Render only the board and post. Never pass player text to the capture renderer.
        if(tile instanceof net.minecraft.tileentity.TileEntitySign){
            TileEntity blank=new net.minecraft.tileentity.TileEntitySign();
            blank.setWorld(tile.getWorld());blank.setPos(tile.getPos());tile=blank;
        }
        List<Object> faces=recordTile(mc,tile,terrain,textures,false);
        // Some renderers submit geometry only on the normal client path.
        // Never combine passes: that would duplicate translucent faces.
        if(faces.isEmpty()&&mc.gameSettings.useVbo)return recordTile(mc,tile,terrain,textures,true);
        return faces;
    }
    private static List<Object> recordTile(Minecraft mc,TileEntity tile,WorldQuads terrain,Set<String> textures,boolean useVbo)
            throws ReflectiveOperationException, IOException {
        TileEntityRendererDispatcher dispatcher=TileEntityRendererDispatcher.instance;
        Tessellator tess=Tessellator.getInstance();
        Field uploader=WorldQuads.field(Tessellator.class,"vboUploader","field_178182_b");
        Object original=uploader.get(tess);
        SpecialQuads recorder=new SpecialQuads(mc,terrain,textures);
        int mode=GlStateManager.glGetInteger(0x0BA0);
        GlStateManager.matrixMode(0x1700);GlStateManager.pushMatrix();GlStateManager.loadIdentity();
        // A cached VBO can draw without ever visiting the tessellator. Ask for
        // the ordinary CPU vertex path during this render-thread call only.
        boolean vbo=mc.gameSettings.useVbo;
        try {
            mc.gameSettings.useVbo=useVbo;
            uploader.set(tess,recorder);
            int previous=MinecraftForgeClient.getRenderPass();
            try {
                for(int pass=0;pass<2;pass++){
                    ForgeHooksClient.setRenderPass(pass);
                    if(tile.shouldRenderInPass(pass))dispatcher.render(tile,0,0,0,0);
                }
            } finally { ForgeHooksClient.setRenderPass(previous); }
        }catch(UncheckedIOException error){throw error.getCause();}
        finally{
            mc.gameSettings.useVbo=vbo;
            uploader.set(tess,original);
            GlStateManager.matrixMode(0x1700);GlStateManager.popMatrix();GlStateManager.matrixMode(mode);
        }
        if(recorder.unsupported!=null)throw recorder.unsupported;
        return recorder.faces;
    }
    private static float[] values(int key){
        FloatBuffer data=ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
        GlStateManager.getFloat(key,data);float[] out=new float[16];data.get(out);return out;
    }
    private String textureFile(int id) throws IOException {
        if(textureFiles.containsKey(id))return textureFiles.get(id);
        int w=GlStateManager.glGetTexLevelParameteri(3553,0,4096);
        int h=GlStateManager.glGetTexLevelParameteri(3553,0,4097);
        if(w<1||h<1||w>8192||h>8192)throw new IOException("Unreadable tile renderer texture "+w+" x "+h);
        if(textures instanceof IntegratedModels.Batch&&w*h>2097152)throw new IOException("Oversized renderer texture");
        if(textures instanceof IntegratedModels.Batch){
            IntBuffer pixels=terrain.textureBuffer(w*h);
            GlStateManager.glGetTexImage(3553,0,0x80E1,0x8367,pixels);
            String file=((IntegratedModels.Batch)textures).image(pixels,w,h);
            textureFiles.put(id,file);return file;
        }
        ByteBuffer bytes=ByteBuffer.allocateDirect(w*h*4).order(ByteOrder.nativeOrder());
        IntBuffer data=bytes.asIntBuffer();
        GlStateManager.glGetTexImage(3553,0,0x80E1,0x8367,data);
        byte[] raw=new byte[bytes.capacity()];bytes.get(raw);
        String file=UUID.nameUUIDFromBytes(raw)+"-"+w+"x"+h+".png";
        Path path=Paths.get("maimap-capture").resolve(file);
        if(!Files.exists(path)){
            int[] pixels=new int[w*h];data.get(pixels);
            BufferedImage image=new BufferedImage(w,h,BufferedImage.TYPE_INT_ARGB);
            image.setRGB(0,0,w,h,pixels,0,w);ImageIO.write(image,"PNG",path.toFile());
        }
        textureFiles.put(id,file);return file;
    }
    @Override public void draw(BufferBuilder buffer){
        // Let third-party renderers finish their GL cleanup even when a texture or
        // model exceeds the map budget. Report the failure after the renderer returns.
        try { if(unsupported==null)record(buffer); }
        catch(IOException error){unsupported=error;}
        finally{buffer.reset();}
    }
    private void record(BufferBuilder buffer) throws IOException {
        read(buffer,values(0x0BA6),false);
    }

    // Observe the draw the game was about to submit. All reads use absolute
    // offsets into a duplicate buffer. Never reset the original or bind a texture.
    static final class Observer extends WorldVertexBufferUploader {
        final WorldVertexBufferUploader downstream;
        final SpecialQuads reader;
        final javax.vecmath.Matrix4f inverse;
        final float x,y,z;
        long elapsed;
        boolean failed;
        Observer(WorldVertexBufferUploader downstream,WorldQuads terrain,IntegratedModels.Batch batch,
                 double x,double y,double z){
            this.downstream=downstream;
            this.x=(float)x;this.y=(float)y;this.z=(float)z;
            reader=new SpecialQuads(Minecraft.getMinecraft(),terrain,batch);
            inverse=new javax.vecmath.Matrix4f(values(0x0BA6));
            inverse.transpose();inverse.invert();
        }
        List<Object> result(){return failed?null:reader.faces;}
        @Override public void draw(BufferBuilder buffer){
            long begin=System.nanoTime();
            try{
                if(elapsed>=850000||buffer.getVertexCount()>4096)failed=true;
                if(!failed){
                    javax.vecmath.Matrix4f m=new javax.vecmath.Matrix4f(values(0x0BA6));
                    m.transpose();m.mul(inverse,m);
                    m.m03-=x;m.m13-=y;m.m23-=z;
                    m.transpose();
                    float[] local=new float[16];
                    for(int i=0;i<16;i++)local[i]=m.getElement(i/4,i%4);
                    reader.read(buffer,local,true);
                }
            }catch(Exception|LinkageError ignored){failed=true;}
            finally{
                elapsed+=System.nanoTime()-begin;
                downstream.draw(buffer);
            }
        }
    }
    private void read(BufferBuilder buffer,float[] matrix,boolean passive) throws IOException {
        int mode=buffer.getDrawMode(),count=mode==7?4:mode==4?3:0;
        VertexFormat format=buffer.getVertexFormat();
        if(count==0||!format.hasUvOffset(0)){
            if(passive)throw new IOException("Unsupported vertex format");
            return;
        }
        if(textures instanceof IntegratedModels.Batch&&faces.size()+buffer.getVertexCount()/count>4096)
            throw new IOException("Too many tile renderer vertices");
        int xyz=-1;
        for(int i=0;i<format.getElementCount();i++){
            VertexFormatElement e=format.getElement(i);
            if(e.getUsage()==VertexFormatElement.EnumUsage.POSITION && e.getType()==VertexFormatElement.EnumType.FLOAT)
                xyz=format.getOffset(i);
        }
        if(xyz<0){
            if(passive)throw new IOException("Missing vertex positions");
            return;
        }
        float[] current=values(0x0B00);
        int id=GlStateManager.glGetInteger(0x8069);
        boolean atlas=id==mc.getTextureMapBlocks().getGlTextureId();
        if(passive&&!atlas)throw new IOException("Not a terrain atlas draw");
        ByteBuffer bytes=buffer.getByteBuffer().duplicate().order(ByteOrder.nativeOrder());
        for(int start=0;start+count<=buffer.getVertexCount();start+=count){
            float[][] points=new float[4][5],colors=new float[4][4];
            float u=0,v=0;
            for(int j=0;j<4;j++){
                int offset=(start+Math.min(j,count-1))*format.getNextOffset();
                float x=bytes.getFloat(offset+xyz),y=bytes.getFloat(offset+xyz+4),z=bytes.getFloat(offset+xyz+8);
                for(int k=0;k<3;k++)points[j][k]=matrix[k]*x+matrix[4+k]*y+matrix[8+k]*z+matrix[12+k];
                int uv=offset+format.getUvOffsetById(0);
                u+=points[j][3]=bytes.getFloat(uv);v+=points[j][4]=bytes.getFloat(uv+4);
                for(int k=0;k<4;k++)colors[j][k]=format.hasColor()?(bytes.get(offset+format.getColorOffset()+k)&255)/255f:current[k];
            }
            String file;
            if(atlas){
                TextureAtlasSprite sprite=terrain.sprite(mc,u/4,v/4);
                file=Capture.spriteFile(sprite,textures);
                for(float[] p:points){
                    p[3]=(p[3]-sprite.getMinU())/(sprite.getMaxU()-sprite.getMinU());
                    p[4]=(p[4]-sprite.getMinV())/(sprite.getMaxV()-sprite.getMinV());
                }
            }else{file=textureFile(id);textures.add(file);}
            float[] a=points[0],b=points[1],c=points[2];
            float ax=b[0]-a[0],ay=b[1]-a[1],az=b[2]-a[2],bx=c[0]-a[0],by=c[1]-a[1],bz=c[2]-a[2];
            Map<String,Object> q=new LinkedHashMap<>();
            q.put("face",EnumFacing.getFacingFromVector(ay*bz-az*by,az*bx-ax*bz,ax*by-ay*bx).getName());
            q.put("layer",colors[0][3]<1?"TRANSLUCENT":"CUTOUT");q.put("tint",0xffffff);
            q.put("vertices",points);q.put("litColors",colors);q.put("sprite",file);q.put("png",file);faces.add(q);
        }
    }
}
