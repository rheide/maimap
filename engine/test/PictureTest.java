package local.maimap.engine;

import com.google.gson.*;
import java.nio.file.*;
import java.util.*;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import static local.maimap.engine.IO.*;

/** Headless PNG from a tiny published map, including coplanar translucent layers. */
public final class PictureTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory(Paths.get("."),"picture");
        byte[] cells=new byte[8192];
        for(int i=0;i<4096;i+=4){
            cells[i+2]=(byte)255;cells[i+3]=(byte)180;
            for(int j=0;j<3;j++)cells[i+4096+j]=(byte)128;
            cells[i+4099]=(byte)255;
        }
        String sprite=blob(dir,"sprites",gzip(cells));
        JsonArray layers=new JsonArray();
        for(int i=0;i<2;i++)layers.add(JSON.toJsonTree(new Object[]{2,i,
            new int[][]{{0,1,0},{0,1,1},{1,1,1},{1,1,0}},
            new int[][]{{0,0},{0,1},{1,1},{1,0}},true}));
        JsonObject row=obj("kind","captured","variants",obj("0",layers));
        byte[] json=bytes(JSON.toJson(Collections.singletonList(row)));
        String page=blob(dir,"models",gzip(buffer(4+json.length).putInt(json.length).put(json).array()));
        JsonObject catalog=obj("pages",new String[]{page},"sprites",new String[]{sprite},"rgba",true,"imageCount",2,"pageSize",256);
        String detail=blob(dir,"lod-1",gzip(new byte[]{'S',0,0,0,6,1,1,0,0,0,0}));
        JsonObject tile=obj("x",0,"z",0,"width",1,"depth",1,"ymin",0,"ymax",1,"palette",new int[]{0},"files",obj("1",detail));
        JsonObject scene=obj("x",0,"z",0,"height",1,"size",1,"tiles",Collections.singletonList(tile));
        publishIndex(dir.resolve("index.html"),Engine.template(),obj("scenes",Collections.singletonList(scene),"catalogFiles",catalog));
        Path png=dir.resolve("render.png");
        Picture.main(new String[]{"--site",dir.toString(),"--view","http://localhost/?x=0.5&y=1&z=0.5&span=2",
            "--pixels","96","64","--world-time","6000","-o",png.toString()});
        BufferedImage result=ImageIO.read(png.toFile());
        check(result.getWidth()==96&&result.getHeight()==64);
        check((result.getRGB(50,31)&0xffffff)==0x808080);
        Picture grid=new Picture(new String[]{"--site",dir.toString(),"--center","0","0","0",
            "--dynmap-grid","--tiles","8","4","--zoom","2","--world-time","18000"});
        check(grid.width==2048&&grid.height==1024&&grid.span==256&&!grid.shadows);
        check(Math.abs(grid.y+24*Math.cos(Math.PI/6))<1e-8);
        System.out.println("PNG layering, URL camera, lighting and grid alignment passed");
    }
}
