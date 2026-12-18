package local.maimap;

import java.lang.reflect.Field;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.tileentity.*;
import net.minecraft.tileentity.TileEntity;
import net.minecraftforge.client.MinecraftForgeClient;

/** Scope a forwarding renderer to one frame and a small set of visible
 * positions. Never ask the game to render an object for the map. */
final class PassiveTiles {
    private final Map<TileEntity,Pending> requests=new IdentityHashMap<>();
    private final Set<Class<? extends TileEntity>> types=new HashSet<>();
    private WorldQuads atlas;
    private Field uploader;
    private boolean recording;
    private long remaining;
    private static final class Pending {
        final IntegratedModels.Batch batch;
        final String name;
        final int p,meta;
        final List<Object> faces=new ArrayList<>();
        int passes;
        boolean failed,observed;
        Pending(IntegratedModels.Batch batch,int p,String name,int meta,List<Object> baked){
            this.batch=batch;this.p=p;this.name=name;this.meta=meta;
            faces.addAll(baked);
        }
    }
    void request(TileEntity tile,IntegratedModels.Batch batch,int p,String name,int meta,List<Object> baked){
        if(tile instanceof net.minecraft.tileentity.TileEntitySign)return;
        requests.put(tile,new Pending(batch,p,name,meta,baked));
        types.add(tile.getClass());
    }
    boolean full(){return requests.size()>=4;}
    boolean pending(){return !requests.isEmpty();}
    private static Map<Class<? extends TileEntity>,TileEntitySpecialRenderer<? extends TileEntity>> registry(){
        return TileEntityRendererDispatcher.instance.renderers;
    }
    void start(){
        if(!pending())return;
        try{
            remaining=850000;
            if(atlas==null)atlas=new WorldQuads(Minecraft.getMinecraft());
            if(uploader==null)uploader=WorldQuads.field(Tessellator.class,"vboUploader","field_178182_b");
            for(Class<? extends TileEntity> type:types){
                TileEntitySpecialRenderer<?> renderer=registry().get(type);
                if(renderer!=null&&!(renderer instanceof Forward))registry().put(type,new Forward(renderer));
            }
        }catch(ReflectiveOperationException|RuntimeException|LinkageError ignored){finish(false);}
    }
    void finish(boolean keep){
        if(!pending())return;
        // Forge may cache a superclass renderer under a new subclass key.
        registry().replaceAll((type,r)->r instanceof Forward?((Forward)r).original:r);
        if(keep)for(Pending work:requests.values()){
            if(!work.failed&&work.passes!=0&&work.observed&&!work.faces.isEmpty()&&work.faces.size()<=4096&&
               work.batch.count+work.faces.size()<=20480)
                work.batch.record(work.p,work.name,work.meta,work.faces);
        }
        types.clear();requests.clear();
    }
    void reset(){finish(false);atlas=null;}

    private final class Forward extends TileEntitySpecialRenderer<TileEntity> {
        final TileEntitySpecialRenderer<TileEntity> original;
        @SuppressWarnings("unchecked")
        Forward(TileEntitySpecialRenderer<?> original){this.original=(TileEntitySpecialRenderer<TileEntity>)original;}
        @Override public boolean isGlobalRenderer(TileEntity t){return original.isGlobalRenderer(t);}
        @Override public void renderTileEntityFast(TileEntity t,double x,double y,double z,float ticks,int stage,float alpha,BufferBuilder buffer){
            original.renderTileEntityFast(t,x,y,z,ticks,stage,alpha,buffer);
        }
        @Override public void render(TileEntity t,double x,double y,double z,float ticks,int stage,float alpha){
            Pending task=requests.get(t);
            int pass=MinecraftForgeClient.getRenderPass();
            SpecialQuads.Observer tap=null;
            Tessellator tess=Tessellator.getInstance();
            if(task!=null&&!recording&&!task.failed&&stage<0&&pass>=0&&pass<=1&&(task.passes&(1<<pass))==0){
                if(remaining<=0)task.failed=true;
                else{
                    long start=System.nanoTime();
                    try{
                        WorldVertexBufferUploader before=(WorldVertexBufferUploader)uploader.get(tess);
                        SpecialQuads.Observer observer=new SpecialQuads.Observer(before,atlas,task.batch,x,y,z);
                        uploader.set(tess,observer);
                        tap=observer;
                        recording=true;
                    }catch(Exception|LinkageError ignored){task.failed=true;}
                    remaining-=System.nanoTime()-start;
                }
            }
            try{
                original.render(t,x,y,z,ticks,stage,alpha);
            }finally{
                if(tap!=null){
                    recording=false;
                    try{uploader.set(tess,tap.downstream);}
                    catch(IllegalAccessException failure){throw new IllegalStateException(failure);}
                    remaining-=tap.elapsed;
                    List<Object> faces=tap.result();
                    if(faces==null)task.failed=true;
                    else{
                        task.passes|=1<<pass;
                        task.observed|=!faces.isEmpty();
                        task.faces.addAll(faces);
                    }
                }
            }
        }
    }
}
