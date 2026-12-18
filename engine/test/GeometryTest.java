package local.maimap.engine;

import java.nio.file.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.IO.*;

public final class GeometryTest {
    static void check(boolean v){if(!v)throw new AssertionError();}
    static void publish(Path site,int y)throws Exception{
        byte[] model=bytes("[{\"kind\":\"solid\",\"name\":\"test:block\",\"faces\":[0,0,0,0,0,0]}]");
        String page=blob(site,"models",gzip(buffer(4+model.length).putInt(model.length).put(model).array()));
        String grid=blob(site,"lod-2",gzip(new byte[]{76,2,2,(byte)y,1,0,0,0}));
        JsonObject tile=obj("x",8,"z",-10,"width",2,"depth",2,"ymin",0,"ymax",100,"palette",new int[]{0},"files",obj("2",grid));
        JsonObject catalog=obj("pages",new String[]{page},"sprites",new String[0],"pageSize",256,"imageCount",1);
        JsonObject scene=obj("x",0,"z",-100,"tiles",Collections.singletonList(tile));
        LiveIndexTest.publishDb(site,obj("scenes",Collections.singletonList(scene),"catalogFiles",catalog));
    }
    static JsonArray waitFor(BrowserCache store,int count)throws Exception{
        for(int i=0;i<200;i++){
            byte[] index=store.geometryIndex();
            if(index!=null){
                JsonArray keys=JSON.fromJson(text(unzip(index)),JsonArray.class);
                if(keys.size()==count)return keys;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Expected "+count+" shared meshes");
    }
    static void splitMesh()throws Exception{
        // Words span both the caller's chunks and the encoder's flush boundary.
        java.nio.ByteBuffer raw=buffer(400004);
        Random random=new Random(271);
        while(raw.hasRemaining()){
            int p=raw.position();
            raw.putInt(p>=32&&p%20==0?raw.getInt(p-32):p%12==0?17:random.nextInt());
        }
        java.io.ByteArrayOutputStream bytes=new java.io.ByteArrayOutputStream();
        MeshEncoder encoder=new MeshEncoder(bytes,raw.capacity());
        for(int offset=0;offset<raw.capacity();){
            int n=Math.min(raw.capacity()-offset,1+random.nextInt(83));
            encoder.write(raw.array(),offset,n);offset+=n;
        }
        encoder.finish();
        java.nio.ByteBuffer in=java.nio.ByteBuffer.wrap(bytes.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        check(in.getInt()==raw.capacity());
        int[] words=new int[raw.capacity()/4],dict=new int[16384];
        int flags=0;
        for(int i=0;i<words.length;i++){
            if(i%4==0)flags=in.get()&255;
            switch(flags&3){
                case 0:words[i]=i<8?0:words[i-8];break;
                case 1:words[i]=words[i-(in.get()&255)];break;
                case 2:words[i]=dict[in.getShort()&65535];break;
                default:words[i]=in.getInt();dict[words[i]*0x9e3779b1>>>18]=words[i];
            }
            check(words[i]==raw.getInt(i*4));flags>>>=2;
        }
        check(!in.hasRemaining());
    }
    // Exercise the compact wire format independently of the disk cache.
    static void nativeMesh(Path dir)throws Exception{
        byte[] model=bytes("[{\"kind\":\"solid\",\"faces\":[3,3,3,3,3,3]},{\"kind\":\"glass\",\"faces\":[4,4,4,4,4,4]}]");
        String page=blob(dir,"models",gzip(buffer(4+model.length).putInt(model.length).put(model).array()));
        MeshCatalog catalog=new MeshCatalog(dir,obj("pages",new String[]{page},"pageSize",256,"imageCount",5));
        byte[] faces={'S',1,2,64,64,3,4,2,0,3,1,2,1,0,1,0,0,7,0,0,0};
        String file=blob(dir,"lod-1",gzip(faces));
        JsonObject tile=obj("width",8,"depth",8,"palette",new int[]{0,1},"files",obj("1",file));
        MeshTerrain terrain=new MeshTerrain(catalog,obj("tile",tile,"step",1,"dx",-10,"dz",20));
        String grid=blob(dir,"lod-2",gzip(new byte[]{76,2,2,(byte)201,1,0,0,0}));
        JsonObject patch=obj("x",0,"z",0,"width",2,"depth",2,"palette",new int[]{0},"files",obj("2",grid));
        MeshTerrain coarse=new MeshTerrain(new MeshCatalog(dir,catalog.files),obj("tile",patch,"step",2,"autoGrid",true,
            "neighbors",new JsonArray(),"dx",-10,"dz",20));
        coarse.regions.set(0);
        List<int[]> hull=Arrays.asList(new int[]{0,66,0,2,1,2,0,0},new int[]{1,72,0,2,1,2,0,0},
            new int[]{0,181,0,3,1,2,0,0},new int[]{1,189,0,3,1,2,0,0},
            new int[]{0,181,0,2,1,1,0,0},new int[]{0,201,0,3,1,1,0,0});
        List<int[]> gaps=new MeshSpans(coarse,hull).gaps.get(MeshTerrain.key(-10,20));
        check(gaps.size()==2&&gaps.get(0)[1]==72&&gaps.get(0)[8]==181);
        MeshBuilder mesh=new MeshBuilder(catalog);
        mesh.build(terrain);
        check(mesh.solid.size()==0&&mesh.blend.size()==128&&mesh.rect.size()==32);
        java.nio.ByteBuffer r=mesh.rect.data;
        check(r.getFloat(0)==-9&&r.getFloat(4)==65&&r.getFloat(8)==23);
        check(r.getFloat(12)==-6&&r.getFloat(16)==25&&r.getShort(20)==3&&r.get(25)==10&&r.getShort(30)==7);
        check(mesh.blend.data.getShort(20)==4&&(mesh.blend.data.getShort(26)&65535)==42598);
        check(mesh.centers.data.getFloat(0)==-7&&mesh.centers.data.getFloat(8)==24.5f);
    }
    public static void main(String[] args)throws Exception{
        splitMesh();
        Path dir=Files.createTempDirectory(Paths.get("."),"geometry");
        nativeMesh(dir);
        // A template is safe only at placements that preserve world rounding.
        double v=.50000012;
        while((float)(v+3)==(float)v+3&&v<.51)v+=.000013;
        check(v<.51);
        JsonArray quads=new JsonArray();
        for(int i=0;i<5;i++)quads.add(JSON.toJsonTree(new Object[]{0,1,new double[][]{{v,0,1}},
            new double[][]{{0,0}},i==1}));
        MeshBuilder.Template template=new MeshBuilder.Template(quads);
        check(template.mixed&&template.opaque==4&&template.fits(new int[]{0,0,0}));
        check(!template.fits(new int[]{3,0,0}));
        Properties p=new Properties();
        p.setProperty("geometryCacheMiB","1");
        publish(dir,12);
        LiveIndex index=new LiveIndex(dir);
        try(BrowserCache store=new BrowserCache(dir,p);GeometryCache cache=new GeometryCache(store,p,index)){
            store.start();cache.start();index.page();
            cache.demand("2a.../foo");cache.demand("9m.0");cache.demand("1a.0");cache.demand("2a.999999999999");
            check(waitFor(store,0).size()==0);
            cache.demand("2a.0.0");
            String first=waitFor(store,1).get(0).getAsString();
            check(unzip(store.get(first,-1,8388608)).length>32);
            publish(dir,23);cache.changed();
            String second=waitFor(store,2).get(1).getAsString();
            check(!first.equals(second));
            check(!Arrays.equals(store.get(first,-1,8388608),store.get(second,-1,8388608)));
        }
        for(String setting:new String[]{"readOnly","geometryCacheMiB"}){
            Properties o=new Properties();
            o.setProperty(setting,setting.equals("readOnly")?"true":"0");
            try(BrowserCache store=new BrowserCache(dir,o);GeometryCache cache=new GeometryCache(store,o,new LiveIndex(dir))){check(!cache.enabled());}
        }
        System.out.println("Automatic geometry, live invalidation and read-only checks passed");
    }
}
