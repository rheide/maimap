import java.util.*;
import java.lang.reflect.*;
class TileEntity {}
class TileEntitySign extends TileEntity {}
class BufferBuilder {}
class Minecraft {static Minecraft getMinecraft(){return new Minecraft();}}
class MinecraftForgeClient {static int getRenderPass(){return 0;}}
class WorldVertexBufferUploader {int calls;void draw(BufferBuilder b){calls++;}}
class Tessellator {
 static final Tessellator value=new Tessellator();
 static Tessellator getInstance(){return value;}
 WorldVertexBufferUploader vboUploader=new WorldVertexBufferUploader();
}
class WorldQuads {
 WorldQuads(Minecraft mc){}
 static Field field(Class<?> c,String n,String b)throws ReflectiveOperationException{return c.getDeclaredField(n);}
}
class IntegratedModels { static class Batch {
 int count;
 void record(int p,String n,int meta,List<Object> faces){count+=faces.size();}
}}
class TileEntityRendererDispatcher {
 static final TileEntityRendererDispatcher instance=new TileEntityRendererDispatcher();
 final Map<Class<? extends TileEntity>,TileEntitySpecialRenderer<? extends TileEntity>> renderers=new HashMap<>();
}
class TileEntitySpecialRenderer<T extends TileEntity>{
 int calls;boolean throwing;
 public void renderTileEntityFast(T t,double x,double y,double z,float ticks,int stage,float alpha,BufferBuilder buffer){}
 public boolean isGlobalRenderer(T t){return false;}
 public void render(T t,double x,double y,double z,float ticks,int stage,float alpha){
  calls++;Tessellator.value.vboUploader.draw(new BufferBuilder());if(throwing)throw new IllegalArgumentException();
 }
}
class SpecialQuads {
 static class Observer extends WorldVertexBufferUploader{
  long elapsed;WorldVertexBufferUploader downstream;
  Observer(WorldVertexBufferUploader o,WorldQuads q,IntegratedModels.Batch b,double x,double y,double z){downstream=o;}
  void draw(BufferBuilder b){calls++;downstream.draw(b);}
  List<Object> result(){return calls>0?Arrays.asList("quad"):null;}
 }
}
@SuppressWarnings({"rawtypes","unchecked"})
class PassiveTilesTest {
 public static void main(String[] args){
  PassiveTiles observer=new PassiveTiles();
  IntegratedModels.Batch b=new IntegratedModels.Batch();
  TileEntity t=new TileEntity();TileEntitySpecialRenderer<TileEntity> original=new TileEntitySpecialRenderer<>();
  Map registry=TileEntityRendererDispatcher.instance.renderers;
  registry.put(t.getClass(),original);
  WorldVertexBufferUploader uploader=Tessellator.value.vboUploader;
  for(int i=0;i<4;i++){
   observer.request(t,b,1,"model",0,Collections.emptyList());
   observer.start();
   assert registry.get(t.getClass())!=original;
   original.throwing=i==2;
   if(i!=3)try{
    ((TileEntitySpecialRenderer)registry.get(t.getClass())).render(i==1?new TileEntity():t,0,0,0,0,-1,1);
    assert i!=2;
   }catch(IllegalArgumentException e){assert i==2;}
   assert Tessellator.value.vboUploader==uploader;
   observer.finish(i!=2);
   assert registry.get(t.getClass())==original;
   assert b.count==1;
  }
  assert original.calls==3&&uploader.calls==3;
  System.out.println("forwarding, unrelated tile, exception, offscreen passed");
 }
}
