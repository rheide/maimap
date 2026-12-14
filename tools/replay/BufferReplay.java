package local.maimap;

import java.nio.*;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;

/** Adapt interleaved float VBOs to the existing tessellator recorder in private capture mode. */
public final class BufferReplay {
    private static int stride,pos,uv,color;
    private static ByteBuffer bytes;
    public static void glVertexPointer(int size,int type,int step,long offset){
        GL11.glVertexPointer(size,type,step,offset);
        if(!SavedReplay.recording)return;
        stride=step;uv=color=-1;
        pos=size==3&&type==GL11.GL_FLOAT&&offset>=0&&offset+12<=step?(int)offset:-1;
    }
    public static void glTexCoordPointer(int size,int type,int step,long offset){
        GL11.glTexCoordPointer(size,type,step,offset);
        if(SavedReplay.recording&&size==2&&type==GL11.GL_FLOAT&&step==stride&&offset>=0&&offset+8<=step)uv=(int)offset;
    }
    public static void glColorPointer(int size,int type,int step,long offset){
        GL11.glColorPointer(size,type,step,offset);
        if(SavedReplay.recording&&size>=3&&type==GL11.GL_FLOAT&&step==stride&&offset>=0&&offset+12<=step)color=(int)offset;
    }
    public static void glDrawArrays(int mode,int first,int count){
        if(!SavedReplay.recording){GL11.glDrawArrays(mode,first,count);return;}
        if(first<0||count<3||count>32768||pos<0||uv<0||stride<20||stride>256)return;
        if(mode!=GL11.GL_TRIANGLE_STRIP&&mode!=GL11.GL_TRIANGLES&&mode!=GL11.GL_QUADS)return;
        int length=count*stride;
        if(((long)first+count)*stride>GL15.glGetBufferParameteri(GL15.GL_ARRAY_BUFFER,GL15.GL_BUFFER_SIZE))return;
        if(bytes==null||bytes.capacity()<length)bytes=ByteBuffer.allocateDirect(length).order(ByteOrder.nativeOrder());
        bytes.clear();bytes.limit(length);GL15.glGetBufferSubData(GL15.GL_ARRAY_BUFFER,(long)first*stride,bytes);
        boolean strip=mode==GL11.GL_TRIANGLE_STRIP;
        int step=strip?1:mode==GL11.GL_QUADS?4:3;
        Tessellator tess=Tessellator.getInstance();BufferBuilder out=tess.getBuffer();
        out.begin(strip?GL11.GL_TRIANGLES:mode,DefaultVertexFormats.POSITION_TEX_COLOR);
        for(int i=0;i+(strip?3:step)<=count;i+=step){
            if(strip&&(same(i,i+1)||same(i,i+2)||same(i+1,i+2)))continue;
            for(int j=0;j<(strip?3:step);j++){
                int index=i+(strip&&(i&1)==1&&j<2?1-j:j),base=index*stride;
                out.pos(bytes.getFloat(base+pos),bytes.getFloat(base+pos+4),bytes.getFloat(base+pos+8));
                out.tex(bytes.getFloat(base+uv),bytes.getFloat(base+uv+4));
                if(color<0)out.color(255,255,255,255);
                else out.color(bytes.getFloat(base+color),bytes.getFloat(base+color+4),bytes.getFloat(base+color+8),1f);
                out.endVertex();
            }
        }
        tess.draw();
    }
    static boolean same(int a,int b){
        for(int j=pos;j<pos+12;j+=4)if(bytes.getFloat(a*stride+j)!=bytes.getFloat(b*stride+j))return false;
        return true;
    }
}
