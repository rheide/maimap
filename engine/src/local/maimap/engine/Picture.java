package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static local.maimap.engine.IO.*;
import static java.lang.Math.*;

/** Headless command. The map footprint is selected before loading any models. */
final class Picture {
    int width,height;
    double x,y,z,az,pitch,span,bearing,alt;
    boolean shadows;
    Path site,output;
    StaticExport source;

    static final String HELP="java -jar mods/maimap.jar --screenshot --site MAP_FOLDER\n"+
        "  [--center X Y Z | --view URL] [--pixels W H] [--span N] [--az N] [--pitch N]\n"+
        "  [--dynmap-grid --tiles W H --zoom 0..8] [--sun-az N --sun-alt N | --world-time TICKS]\n"+
        "  [--no-shadows] [-o FILE.png]   Defaults: 1920x1080, surface.png";
    static double number(String s){
        double v=Double.parseDouble(s);
        if(!Double.isFinite(v))throw new IllegalArgumentException("Non-finite argument");
        return v;
    }
    static int positive(String s){
        int n=Integer.parseInt(s);
        if(n<1||n>32768)throw new IllegalArgumentException("Invalid dimension "+s);
        return n;
    }
    StaticExport area(int size)throws IOException{
        return new StaticExport(site,null,new String[]{"","",Long.toString(round(x)),Long.toString(round(z)),""+size},true);
    }
    Picture(String[] args)throws IOException{
        Map<String,String> options=new HashMap<>(),view=new HashMap<>();
        Deque<String> input=new ArrayDeque<>(Arrays.asList(args));
        while(!input.isEmpty()){
            String key=input.remove();
            int eq=key.indexOf('=');
            if(eq>0){input.addFirst(key.substring(eq+1));key=key.substring(0,eq);}
            if(key.equals("-o"))key="--output";
            if(!key.startsWith("--"))throw new IllegalArgumentException(key);
            key=key.substring(2);
            if(key.equals("no-shadows")||key.equals("dynmap-grid")){options.put(key,"yes");continue;}
            if(!key.matches("site|output|view|center|tiles|pixels|zoom|az|pitch|span|sun-az|sun-alt|world-time"))
                throw new IllegalArgumentException("Unknown option --"+key);
            int n=key.equals("center")?3:key.matches("tiles|pixels")?2:1;
            for(int i=0;i<n;i++){
                if(input.isEmpty())throw new IllegalArgumentException("Missing --"+key+" value");
                options.put(i==0?key:key+i,input.remove());
            }
        }
        String path=options.getOrDefault("site",System.getenv("MAP_SITE"));
        if(path==null)throw new IllegalArgumentException("Specify --site");
        site=Paths.get(path).toRealPath();
        output=Paths.get(options.getOrDefault("output","surface.png")).toAbsolutePath();
        if(!output.toString().toLowerCase(Locale.ROOT).endsWith(".png"))throw new IOException("Expected .png output");
        boolean grid=options.containsKey("dynmap-grid"),tiles=options.containsKey("tiles");
        if(options.containsKey("view")){
            if(tiles||options.containsKey("zoom")||options.containsKey("center"))
                throw new IllegalArgumentException("Use --view alone to set the center");
            URI u=URI.create(options.get("view"));
            for(String q:new String[]{u.getQuery(),u.getFragment()})if(q!=null)
                for(String entry:q.split("&")){
                    String[] pair=entry.split("=",2);
                    if(pair.length==2)view.put(pair[0],pair[1]);
                }
            if(!view.keySet().containsAll(Arrays.asList("x","y","z","span")))throw new IOException("Missing view coordinates or span");
        }
        JsonObject defaults=options.containsKey("center")||!view.isEmpty()?obj():area(0).scene;
        double cx=0,cy=0,cz=0;
        if(defaults.has("size")){
            double radius=num(defaults,"size")*.5;
            cx=num(defaults,"x")+radius;cz=num(defaults,"z")+radius;cy=num(defaults,"height");
            if(defaults.has("home")){
                JsonArray home=defaults.getAsJsonArray("home");
                cx=home.get(0).getAsDouble();cz=home.get(1).getAsDouble();
            }
        }
        x=number(options.getOrDefault("center",view.getOrDefault("x",""+cx)));
        y=number(options.getOrDefault("center1",view.getOrDefault("y",""+cy)));
        z=number(options.getOrDefault("center2",view.getOrDefault("z",""+cz)));
        az=number(options.getOrDefault("az",view.getOrDefault("az","45")));
        pitch=number(options.getOrDefault("pitch",view.getOrDefault("pitch","30")));
        int zoom=Integer.parseInt(options.getOrDefault("zoom","0"));
        int w=tiles?256*positive(options.get("tiles")):1920,h=tiles?256*positive(options.get("tiles1")):1080;
        width=positive(options.getOrDefault("pixels",""+w));height=positive(options.getOrDefault("pixels1",""+h));
        double fallback=tiles||options.containsKey("zoom")?(tiles?h:height)*pow(2,zoom)/16:
            defaults.has("focusSpan")?defaults.get("focusSpan").getAsDouble():192;
        span=number(options.getOrDefault("span",view.getOrDefault("span",""+fallback)));
        if(pitch<12||pitch>85||zoom<0||zoom>8||span<=0||span>60000000||abs(x)>30000000||abs(z)>30000000)
            throw new IOException("Invalid camera");
        if(grid){
            if(!tiles||!options.containsKey("zoom")||options.containsKey("span"))
                throw new IOException("--dynmap-grid needs --tiles and --zoom without --span");
            align(zoom);
        }
        if(options.containsKey("world-time")){
            if(options.containsKey("sun-az")||options.containsKey("sun-alt"))throw new IOException("Choose time or sun angles");
            double phase=floorMod(Long.parseLong(options.get("world-time")),24000L)/24000.-.25;
            if(phase<0)phase++;
            double angle=2*PI*(phase*2+(1-cos(phase*PI))/2)/3;
            bearing=sin(angle)<0?90:270;alt=toDegrees(asin(cos(angle)));
        }else{
            bearing=number(options.getOrDefault("sun-az",view.getOrDefault("sunAz","225")));
            alt=number(options.getOrDefault("sun-alt",view.getOrDefault("sunAlt","49")));
            if(alt<0||alt>90)throw new IOException("Invalid sun altitude");
        }
        shadows=alt>0&&!options.containsKey("no-shadows");
        source=area((int)min(120000000,ceil(span*(width/(double)height+1/sin(toRadians(pitch)))+2048)));
    }
    void align(int zoom){
        double a=toRadians(az),p=toRadians(pitch),s=sin(a),c=cos(a),t=sin(p),r=cos(p),stride=128<<zoom;
        boolean iso=(az%360+360)%360==45&&pitch==30;
        double u=iso?11.31370849898476*x-11.313708498984761*z:16*(x*c-z*s);
        double v=iso?-5.6568542494923815*x+13.856406460551018*y-5.656854249492381*z:16*(-x*s*t+y*r-z*c*t);
        double du=(ceil(u/stride)*stride-u)/16,dv=(ceil((v-128)/stride)*stride+128-stride-v)/16;
        x+=du*c-dv*s*t;y+=dv*r;z-=du*s+dv*c*t;
    }

    // Stream scanlines in bands. Large grid screenshots need no full-size framebuffer.
    void save()throws IOException{
        Path tmp=Files.createTempFile(output.getParent(),".maimap-",".tmp");
        try{
            try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))){
                out.writeLong(0x89504e470d0a1a0aL);
                chunk(out,"IHDR",java.nio.ByteBuffer.allocate(13).putInt(width).putInt(height)
                    .put(new byte[]{8,2,0,0,0}).array());
                PictureRaster raster=new PictureRaster(this);
                ByteArrayOutputStream data=new ByteArrayOutputStream();
                try(DeflaterOutputStream zip=new DeflaterOutputStream(data)){
                    int lines=max(1,8000000/width);
                    for(int top=0;top<height;top+=lines){
                        raster.band(top,min(lines,height-top),zip);
                        if(data.size()>0){chunk(out,"IDAT",data.toByteArray());data.reset();}
                    }
                }
                chunk(out,"IDAT",data.toByteArray());
                chunk(out,"IEND",new byte[0]);
            }
            Files.move(tmp,output,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(tmp);}
        System.out.println("Saved "+width+" x "+height+" to "+output);
    }
    static void chunk(DataOutputStream out,String key,byte[] data)throws IOException{
        CRC32 crc=new CRC32();
        crc.update(bytes(key));crc.update(data);
        out.writeInt(data.length);out.writeBytes(key);out.write(data);out.writeInt((int)crc.getValue());
    }
    public static void main(String[] args)throws IOException{
        if(args.length==0||Arrays.asList(args).contains("--help")){System.out.println(HELP);return;}
        new Picture(args).save();
    }
}
