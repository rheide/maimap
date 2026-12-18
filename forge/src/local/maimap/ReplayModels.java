package local.maimap;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

/** File writer for the isolated replay tool. Never registered with Forge. */
final class ReplayModels {
    private final String share=System.getProperty("maimap.captureRendered","").trim();
    private final Set<String> blendedSprites=new HashSet<>();
    private final Map<TextureAtlasSprite,String> sprites=new IdentityHashMap<>();
    final class Batch extends HashSet<String> implements Runnable {
        final CapturePage page;
        final BitSet skipped=new BitSet();
        boolean last;
        final int x,z;
        final List<Object> rows=new ArrayList<>();
        final Map<String,int[]> pixels=new HashMap<>();
        int count;
        Batch(int x,int z,CapturePage page){this.page=page;this.x=x;this.z=z;}
        String sprite(TextureAtlasSprite s)throws IOException{
            String file=sprites.get(s);
            if(file!=null){
                return file;
            }
            if(s.getIconName().equals("missingno"))throw new IOException("Missing atlas sprite");
            int w=s.getIconWidth(),h=s.getIconHeight();
            int[] src=s.getFrameCount()>0?s.getFrameTextureData(0)[0]:null;
            if(src==null){
                src=Capture.readAtlasSprite(s,w,h);
            }
            file=image(java.nio.IntBuffer.wrap(src),w,h);sprites.put(s,file);
            return file;
        }
        String image(java.nio.IntBuffer src,int w,int h){
            int[] data=new int[1024];
            java.nio.ByteBuffer bytes=java.nio.ByteBuffer.allocate(4096);
            for(int i=0;i<1024;i++){
                int u=((i%32)*2+1)*w/64,v=((i/32)*2+1)*h/64;
                bytes.putInt(data[i]=src.get(v*w+u));
            }
            String file=UUID.nameUUIDFromBytes(bytes.array())+".png";
            // A texture with no opaque pixels loses its glass entirely in the
            // cutout pass. Binary alpha and fully invisible masks stay cutouts.
            int maxAlpha=0;
            for(int pixel:data)maxAlpha=Math.max(maxAlpha,pixel>>>24);
            if(maxAlpha>0&&maxAlpha<255)blendedSprites.add(file);
            pixels.put(file,data);return file;
        }
        void record(int p,String name,int meta,List<Object> faces){
            // Split before starting a block so even a 4096-quad model fits.
            count+=faces.size();
            List<Object> quads=new ArrayList<>();
            for(Object item:faces){
                Map<?,?> face=(Map<?,?>)item;
                float[][] v=(float[][])face.get("vertices"),points=new float[4][3],uv=new float[4][2];
                int side=Arrays.asList("east","west","up","down","south","north").indexOf(face.get("face"));
                for(int k=0;k<4;k++){
                    for(int j=0;j<5;j++){
                        if(!Float.isFinite(v[k][j]))return;
                        float value=Math.round(v[k][j]*4096f)/4096f;
                        if(j<3)points[k][j]=value;else uv[k][j-3]=value;
                    }
                }
                quads.add(new Object[]{side,face.get("png"),points,uv,"TRANSLUCENT".equals(face.get("layer"))||blendedSprites.contains(face.get("png")),null,face.get("litColors")});
            }
            rows.add(new Object[]{p,name,meta,quads});
            skipped.clear(p);
        }
        public void run(){
            try{
                if(page.failed)return;
                Path dir=Paths.get(share);
                Path file=dir.resolve(x+"_"+z+".json.gz");
                if(!dir.isAbsolute()||!Files.isDirectory(dir))throw new IOException("Mount the absolute captureRendered folder first");
                for(Map.Entry<String,int[]> e:pixels.entrySet()){
                    Path png=dir.resolve(e.getKey());
                    if(Files.exists(png))continue;
                    BufferedImage image=new BufferedImage(32,32,BufferedImage.TYPE_INT_ARGB);
                    image.setRGB(0,0,32,32,e.getValue(),0,32);
                    ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                    ImageIO.write(image,"PNG",bytes);write(png,bytes.toByteArray());
                }
                if(!last){page.append(rows,skipped);return;}
                byte[] compressed=page.finish(file,rows,skipped);
                if(compressed==null)return;
                boolean same=Files.exists(file)&&Arrays.equals(compressed,Files.readAllBytes(file));
                Path pending=dir.resolve(x+"_"+z+".pending");
                if(same&&!Files.exists(pending))return;
                Files.write(pending,new byte[0]);
                if(!same)write(file,compressed);
                CaptureInbox.signal(dir,x,z);
                Files.deleteIfExists(pending);
            }catch(IOException|RuntimeException error){
                page.failed=true;
                System.err.println("[MaiMap] Cannot publish client models: "+error);
            }
        }
        void write(Path file,byte[] data)throws IOException{
            Path tmp=Files.createTempFile(file.getParent(),"render-",".tmp");
            try{
                Files.write(tmp,data);
                Files.move(tmp,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            }finally{Files.deleteIfExists(tmp);}
        }
    }
}
