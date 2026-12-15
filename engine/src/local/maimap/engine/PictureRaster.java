package local.maimap.engine;

import com.google.gson.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import javax.imageio.ImageIO;
import static java.lang.Math.*;
import static local.maimap.engine.IO.*;

/** Orthographic software rasterizer for machines with no display or GPU.
 * Vertices arrive as quads in world coordinates from the normal mesh builder.
 * Keep two transparent layers per pixel in addition to opaque depth. */
final class PictureRaster implements MeshBuilder.Sink {
    static final int SHADOW=2048;
    final Picture p;
    final MeshCatalog catalog;
    final StaticCatalog assets;
    final int width;
    final double scale;
    final Camera camera,sun;
    final int[][] sprites;
    final float[] light;
    float[] depth,glassDepth,behindDepth;
    int[] solid,glass,behind;
    int top,rows,count;
    double[] transform;
    final Point[] points={new Point(),new Point(),new Point(),new Point()};

    static final class Camera {
        final double c,s,h,v;
        Camera(double az,double pitch){
            c=cos(toRadians(az));s=sin(toRadians(az));
            h=cos(toRadians(pitch));v=sin(toRadians(pitch));
        }
        double right(double x,double z){return x*c-z*s;}
        double down(double x,double y,double z){return (s*x+c*z)*v-y*h;}
        double near(double x,double y,double z){return (s*x+c*z)*h+y*v;}
    }
    static final class Point {
        double x,y,d,sx,sy,sd,u,v,r,g,b,a;
    }
    final double lightScale;
    PictureRaster(Picture p){
        this.p=p;width=p.width;scale=p.height/p.span;
        JsonObject files=p.source.map.getAsJsonObject("catalogFiles");
        catalog=new MeshCatalog(p.site,files,p.source);
        assets=new StaticCatalog(p.source,files);
        sprites=new int[catalog.images][];
        camera=new Camera(p.az,p.pitch);sun=new Camera(180-p.bearing,max(1,p.alt));
        light=p.shadows?new float[SHADOW*SHADOW]:null;
        lightScale=SHADOW/(p.span*(width/(double)p.height+1/camera.v)+64);
    }
    int[] texture(int id){
        if(id<0||id>=sprites.length)return null;
        if(sprites[id]==null)try{
            int page=id/64;
            ByteBuffer b=assets.page("sprites",page);
            boolean raw=catalog.files.has("rgba")&&catalog.files.get("rgba").getAsBoolean()&&!assets.png.contains(page);
            for(int i=page*64;i<min(page*64+64,sprites.length)&&b.hasRemaining();i++){
                int[] pixels=sprites[i]=new int[1365];
                int size=raw?-4096:b.getInt();
                if(size==-4096){
                    for(int j=0;j<1024;j++){
                        int r=b.get()&255,g=b.get()&255,blue=b.get()&255;
                        pixels[j]=b.get()<<24|r<<16|g<<8|blue;
                    }
                }else{
                    byte[] data=new byte[size];b.get(data);
                    BufferedImage img=ImageIO.read(new ByteArrayInputStream(data));
                    if(img==null)throw new IOException("Unreadable sprite "+i);
                    for(int j=0;j<1024;j++)pixels[j]=img.getRGB(j%32*img.getWidth()/32,j/32*min(img.getWidth(),img.getHeight())/32);
                }
                mips(pixels);
            }
        }catch(IOException e){throw new UncheckedIOException(e);}
        return sprites[id];
    }
    public void transform(double[] matrix){transform=matrix;}
    public void vertex(double x,double y,double z,double u,double v,int tex,double[] rgb,int side,
                       double alpha,int ctm,int mask,byte[] lighting,int off){
        if(transform!=null){
            double[] m=transform;
            double a=x,b=y;
            x=a*m[0]+b*m[1]+z*m[2]+m[3];y=a*m[4]+b*m[5]+z*m[6]+m[7];z=a*m[8]+b*m[9]+z*m[10]+m[11];
        }
        x-=p.x;y-=p.y;z-=p.z;
        Point q=points[count++];
        q.x=camera.right(x,z)*scale+width*.5;
        q.y=camera.down(x,y,z)*scale+p.height*.5-top;
        q.d=camera.near(x,y,z);
        if(side==-3){q.x+=ctm*scale/1024;q.y-=(mask-32768)*scale/1024;ctm=-1;}
        if(light!=null){
            q.sx=sun.right(x,z)*lightScale+SHADOW*.5;q.sy=sun.down(x,y,z)*lightScale+SHADOW*.5;
            q.sd=sun.near(x,y,z);
        }
        double shade=side<0?1:side<2?.6:side==2?1:side==3?.5:.8;
        q.r=shade*(lighting==null?rgb[0]:(lighting[off]&255)/255.);
        q.g=shade*(lighting==null?rgb[1]:(lighting[off+1]&255)/255.);
        q.b=shade*(lighting==null?rgb[2]:(lighting[off+2]&255)/255.);
        q.u=u;q.v=v;q.a=alpha;
        if(count<4)return;
        count=0;
        int[] pixels=texture(tex),joined=ctm>=0&&mask!=0?texture(ctm):null;
        for(int i=1;i<=2;i++){
            triangle(points[0],points[i],points[i+1],pixels,joined,mask,ctm==-2,false);
            if(light!=null&&alpha>=1)triangle(points[0],points[i],points[i+1],pixels,joined,mask,false,true);
        }
    }
    // Store all six levels contiguously. Weight color by alpha so empty
    // pixels around foliage and glass never darken the visible pixels.
    static final int[] LEVEL={0,1024,1280,1344,1360,1364};
    static void mips(int[] pixels){
        for(int level=1;level<6;level++){
            int w=32>>level;
            for(int y=0;y<w;y++)for(int x=0;x<w;x++){
                int start=LEVEL[level-1]+4*y*w+2*x,r=0,g=0,b=0,a=0;
                for(int j=0;j<4;j++){
                    int argb=pixels[start+(j>>1)*2*w+(j&1)],weight=argb>>>24;
                    a+=weight;r+=weight*(argb>>16&255);g+=weight*(argb>>8&255);b+=weight*(argb&255);
                }
                if(a>0)pixels[LEVEL[level]+y*w+x]=((a+2)/4)<<24|((r+a/2)/a)<<16|((g+a/2)/a)<<8|(b+a/2)/a;
            }
        }
    }
    static int mip(int[] pixels,int x,int y,int level){
        return pixels[LEVEL[level]+(y>>level)*(32>>level)+(x>>level)];
    }
    static int sample(int[] pixels,int[] joined,int mask,double u,double v,int level){
        if(pixels==null)return 0xffd5cab6;
        int x=(int)floor(u*32)&31,y=(int)floor(v*32)&31;
        if(joined!=null){
            int a=x>>4,b=y>>4;
            boolean h=(mask&1<<a)!=0,t=(mask&4<<b)!=0,diag=(mask&16<<(a+2*b))!=0;
            if(h||t){
                int k=a+4*b+(h&&t&&diag?0:(h?8:0)+(t?2:0));
                return mip(joined,(k%4)*8+((x&15)>>1),(k/4)*8+((y&15)>>1),min(level,3));
            }
        }
        return mip(pixels,x,y,level);
    }
    void triangle(Point a,Point b,Point c,int[] pixels,int[] joined,int mask,boolean cull,boolean shadow){
        double ax=shadow?a.sx:a.x,ay=shadow?a.sy:a.y,bx=shadow?b.sx:b.x,by=shadow?b.sy:b.y;
        double cx=shadow?c.sx:c.x,cy=shadow?c.sy:c.y;
        int w=shadow?SHADOW:width,h=shadow?SHADOW:rows;
        int left=max(0,(int)ceil(min(ax,min(bx,cx))-.5)),right=min(w-1,(int)floor(max(ax,max(bx,cx))-.5));
        int low=max(0,(int)ceil(min(ay,min(by,cy))-.5)),high=min(h-1,(int)floor(max(ay,max(by,cy))-.5));
        if(right<left||high<low)return;
        double det=(bx-ax)*(cy-ay)-(by-ay)*(cx-ax);
        // Y increases downward in the PNG, reversing WebGL winding.
        if(abs(det)<1e-10||cull&&det>0)return;
        double du=b.u-a.u,dv=b.v-a.v,eu=c.u-a.u,ev=c.v-a.v;
        double ux=du*(cy-ay)-eu*(by-ay),vx=dv*(cy-ay)-ev*(by-ay);
        double uy=eu*(bx-ax)-du*(cx-ax),vy=ev*(bx-ax)-dv*(cx-ax);
        double footprint=max(ux*ux+vx*vx,uy*uy+vy*vy)*1024/(det*det);
        int level=0;
        while(level<5&&footprint>2){level++;footprint/=4;}
        double ad=shadow?a.sd:a.d,bd=shadow?b.sd:b.d,cd=shadow?c.sd:c.d;
        float[] z=shadow?light:depth;
        for(int y=low;y<=high;y++)for(int x=left;x<=right;x++){
            double dx=x+.5-ax,dy=y+.5-ay;
            double j=(dx*(cy-ay)-dy*(cx-ax))/det,k=(dy*(bx-ax)-dx*(by-ay))/det,i=1-j-k;
            if(i< -1e-8||j< -1e-8||k< -1e-8)continue;
            int n=y*w+x;
            float d=(float)(i*ad+j*bd+k*cd);
            if(d<=z[n])continue;
            int argb=sample(pixels,joined,mask,i*a.u+j*b.u+k*c.u,i*a.v+j*b.v+k*c.v,level);
            double alpha=a.a==1&&b.a==1&&c.a==1?1:i*a.a+j*b.a+k*c.a;
            if(alpha>=1&&(argb>>>24)<82)continue;
            if(shadow){z[n]=d;continue;}
            int color=min(255,(int)round((argb>>16&255)*(i*a.r+j*b.r+k*c.r)))<<16|
                min(255,(int)round((argb>>8&255)*(i*a.g+j*b.g+k*c.g)))<<8|
                min(255,(int)round((argb&255)*(i*a.b+j*b.b+k*c.b)));
            if(alpha>=1){solid[n]=color;z[n]=d;}
            else if(d>=behindDepth[n]&&(argb>>>24)>0){
                color|=(int)round(alpha*(argb>>>24))<<24;
                // At equal depth Minecraft layers are painted in source order.
                if(d>=glassDepth[n]){
                    behind[n]=glass[n];behindDepth[n]=glassDepth[n];
                    glass[n]=color;glassDepth[n]=d;
                }else{
                    behind[n]=color;behindDepth[n]=d;
                }
            }
        }
    }
    boolean visible(JsonObject tile){
        double a=num(tile,"x")-p.x,b=num(tile,"z")-p.z;
        double l=Double.POSITIVE_INFINITY,r=-l,t=l,u=r;
        for(double x:new double[]{a,a+num(tile,"width")})for(double z:new double[]{b,b+num(tile,"depth")})
            for(int y:new int[]{num(tile,"ymin"),num(tile,"ymax")}){
                double px=camera.right(x,z)*scale+width*.5,py=camera.down(x,y-p.y,z)*scale+p.height*.5-top;
                l=min(l,px);r=max(r,px);t=min(t,py);u=max(u,py);
            }
        double margin=(p.shadows?32:8)*scale;
        return l<width+margin&&r>=-margin&&t<rows+margin&&u>=-margin;
    }
    double shadow(int x,int y,float d){
        if(light==null||!Float.isFinite(d))return 1;
        double a=(x+.5-width*.5)/scale,b=(y+.5+top-p.height*.5)/scale;
        double h=camera.v*b+camera.h*d;
        double X=camera.c*a+camera.s*h,Y=camera.v*d-camera.h*b,Z=-camera.s*a+camera.c*h;
        int u=(int)floor(sun.right(X,Z)*lightScale+SHADOW*.5),v=(int)floor(sun.down(X,Y,Z)*lightScale+SHADOW*.5);
        if(u<0||u>=SHADOW||v<0||v>=SHADOW)return 1;
        return light[v*SHADOW+u]>sun.near(X,Y,Z)+.05+.7/lightScale?.66:1;
    }
    void band(int start,int height,OutputStream zip)throws IOException{
        top=start;rows=height;
        int n=width*height;
        solid=new int[n];glass=new int[n];depth=new float[n];glassDepth=new float[n];
        behind=new int[n];behindDepth=new float[n];Arrays.fill(behindDepth,Float.NEGATIVE_INFINITY);
        Arrays.fill(depth,Float.NEGATIVE_INFINITY);Arrays.fill(glassDepth,Float.NEGATIVE_INFINITY);
        Arrays.fill(solid,0xdde5ea);
        if(light!=null)Arrays.fill(light,Float.NEGATIVE_INFINITY);
        for(JsonElement e:p.source.scene.getAsJsonArray("tiles")){
            JsonObject t=e.getAsJsonObject();
            if(!visible(t))continue;
            JsonObject job=obj("tile",t,"step",1,"dx",num(t,"x"),"dz",num(t,"z"));
            MeshTerrain tile=new MeshTerrain(catalog,job);
            new MeshBuilder(catalog,this).draw(tile);
        }
        byte[] scan=new byte[1+3*width];
        for(int y=0;y<height;y++){
            int cursor=1;
            for(int x=0;x<width;x++){
                int k=y*width+x;
                double f=glassDepth[k]>depth[k]?(glass[k]>>>24)/255.:0,shade=shadow(x,y,depth[k]);
                double g=behindDepth[k]>depth[k]?(behind[k]>>>24)/255.:0;
                for(int shift=16;shift>=0;shift-=8)
                    scan[cursor++]=(byte)round((1-f)*(shade*(1-g)*(solid[k]>>shift&255)+g*(behind[k]>>shift&255))+f*(glass[k]>>shift&255));
            }
            zip.write(scan);
        }
    }
}
