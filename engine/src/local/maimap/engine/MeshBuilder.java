package local.maimap.engine;

import java.io.*;
import java.nio.*;
import java.util.*;
import java.util.zip.*;
import com.google.gson.*;
import local.maimap.engine.MeshCatalog.Model;
import local.maimap.engine.MeshCatalog.Surface;
import static local.maimap.engine.IO.*;
import static local.maimap.engine.MeshCatalog.*;

/** Encode compact WebGL buffers. Keep the vertex layout and draw order in
 * sync with packMesh in viewer.js, including transparent quad centers. */
final class MeshBuilder {
    static final int LIMIT=64<<20;
    final MeshCatalog catalog;
    final Stream solid=new Stream(),blend=new Stream(),rect=new Stream(),centers=new Stream();
    final List<Stream> arrays=new ArrayList<>(Arrays.asList(solid,blend,rect,centers));
    final Map<Long,List<int[]>> instances=new LinkedHashMap<>();
    final Map<Long,Template> counts=new HashMap<>();
    final JsonArray ranges=new JsonArray(),rectRanges=new JsonArray(),groups=new JsonArray(),rails=new JsonArray();
    Model model;
    int aux,x,y,z,used;
    // Headless still images consume quads directly, without encoding or
    // retaining GPU buffers. Both paths use identical models and materials.
    interface Sink {
        void vertex(double x,double y,double z,double u,double v,int tex,double[] rgb,int side,
                    double alpha,int ctm,int mask,byte[] light,int off);
        void transform(double[] matrix);
    }
    final Sink sink;
    MeshBuilder(MeshCatalog catalog){this(catalog,null);}
    MeshBuilder(MeshCatalog catalog,Sink sink){this.catalog=catalog;this.sink=sink;}
    void draw(MeshTerrain tile){
        Objects.requireNonNull(sink);
        for(int[] r:tile.rows)place(r);
        tracks(tile.tracks);
    }

    final class Stream {
        ByteBuffer data=buffer(256);
        final List<ByteBuffer> full=new ArrayList<>();
        int prior;
        int size(){return prior+data.position();}
        void encode(MeshEncoder encoder)throws IOException{
            for(ByteBuffer b:full)encoder.write(b.array(),0,b.position());
            encoder.write(data.array(),0,data.position());
        }
        int vertices(){return size()/32;}
        void reserve(int n){
            if((used+=n)>LIMIT)throw new IllegalArgumentException("Large tile");
            if(data.remaining()>=n)return;
            // Segment large buffers so growth never duplicates a whole tile.
            full.add(data);prior+=data.position();
            data=buffer(Math.min(65536,data.capacity()*2));
        }
        void position(double x,double y,double z){
            reserve(12);data.putFloat((float)x).putFloat((float)y).putFloat((float)z);
        }
        void vertex(double x,double y,double z,double u,double v,int tex,double[] rgb,int side,
                    double alpha,int ctm,int mask,byte[] light,int off){
            if(sink!=null){
                sink.vertex(x,y,z,u,v,tex,rgb,side,alpha,ctm,mask,light,off);
                return;
            }
            reserve(32);
            data.putFloat((float)x).putFloat((float)y).putFloat((float)z).putFloat((float)u).putFloat((float)v);
            data.putShort((short)Math.max(0,tex));
            if(light!=null)data.put(light,off,3);
            else for(int i=0;i<3;i++)data.put((byte)Math.round(rgb[i]*255));
            data.put((byte)side).putShort((short)Math.round(alpha*65535)).putShort((short)ctm).putShort((short)mask);
        }
    }
    static boolean flag(JsonElement a,int i){
        JsonElement v=at(a,i);
        return v!=null&&(v.getAsJsonPrimitive().isNumber()?v.getAsInt()!=0:v.getAsBoolean());
    }
    static double[][] vectors(JsonElement e){
        if(e==null)return null;
        double[][] out=new double[4][];
        for(int i=0;i<4;i++)out[i]=vector(at(e,i));
        return out;
    }
    // A local float plus an integer placement must round exactly as the
    // expanded world vertex. Check only components that lose precision locally.
    static final class Template {
        int opaque,copies;
        boolean mixed;
        final List<double[]> checks=new ArrayList<>();
        Template(JsonArray faces){
            if(faces==null||faces.size()<4)return;
            for(JsonElement q:faces){
                if(flag(q,4)||at(q,7)!=null){mixed=true;continue;}
                if(at(q,3)==null){opaque=0;return;}
                opaque++;
                for(JsonElement p:at(q,2).getAsJsonArray()){
                    int axis=0;
                    for(JsonElement n:p.getAsJsonArray()){
                        double v=n.getAsDouble();
                        if(v< -1||v>2){opaque=0;return;}
                        if((float)v!=v)checks.add(new double[]{axis,v});
                        axis++;
                    }
                }
            }
        }
        boolean fits(int[] r){
            if(opaque<4)return false;
            for(double[] c:checks){
                int t=r[(int)c[0]];
                if((float)c[1]+t!=(float)(c[1]+t))return false;
            }
            return true;
        }
    }
    static final double[][][] PLANES={
        {{0,0,0},{0,1,0},{0,1,1},{0,0,1}},
        {{0,0,0},{1,0,0},{1,0,1},{0,0,1}},
        {{0,0,0},{1,0,0},{1,1,0},{0,1,0}}};
    void quad(double[][] points,int f,double[][] uv,int tex,double[] tint,double alpha,double[][] lit,
              double a,double b,double c,double w,double h,double d,byte[] light,int offset){
        Stream out=alpha<1?blend:solid;
        if(out==blend)centers.position(a+(points[0][0]+points[2][0])*w/2,
            b+(points[0][1]+points[2][1])*h/2,c+(points[0][2]+points[2][2])*d/2);
        int ctm=model.kind.equals("captured")&&alpha<1?-2:model.ctm;
        for(int i=0;i<4;i++){
            double[] p=points[i],color=lit!=null?lit[i]:tint;
            double X=a+p[0]*w,Y=b+p[1]*h,Z=c+p[2]*d;
            int off=offset+4*i;
            double opacity=light!=null?(light[off+3]&255)/255.:lit!=null&&color.length>3?color[3]:1;
            out.vertex(X,Y,Z,uv!=null?uv[i][0]:f<2?Z:X,uv!=null?uv[i][1]:f==2||f==3?Z:-Y,
                tex,color,lit!=null||light!=null?-1:f,alpha*opacity,ctm,aux,light,off);
        }
    }
    void face(double a,double b,double c,double A,double B,double C,int f,Integer texture){
        Surface s=model.surface(f,aux,texture==null);
        int tex=texture==null?s.tex:texture;
        double X=f==0?A:a,Y=f==2?B:b,Z=f==4?C:c;
        if(sink==null&&s.alpha==1)rect.vertex(X,Y,Z,f<2?B:A,f<4?C:B,tex,s.tint,f+8,1,model.ctm,aux,null,0);
        else quad(PLANES[f>>1],f,null,tex,s.tint,s.alpha,null,X,Y,Z,A-a,B-b,C-c,null,0);
    }
    void captures(JsonArray faces,boolean nativeModel){
        captures(faces,nativeModel,0);
    }
    void captures(JsonArray faces,boolean nativeModel,int pass){
        byte[] light=nativeModel?null:model.light;
        int offset=0;
        for(JsonElement q:faces){
            if(pass!=0&&(flag(q,4)||at(q,7)!=null)!=(pass==2)){offset+=16;continue;}
            int f=at(q,0).getAsInt(),tex=at(q,1).getAsInt();
            double[][] uv=vectors(at(q,3)),lit=vectors(at(q,6));
            double[] tint=vector(at(q,5));
            JsonElement sprite=at(q,7);
            if(sprite!=null){
                double[] center=vector(at(sprite,0));
                double[][] shifts=vectors(at(sprite,1));
                double a=x+center[0],b=y+center[1],c=z+center[2];
                centers.position(a,b,c);
                for(int i=0;i<4;i++){
                    int off=offset+i*4;
                    blend.vertex(a,b,c,uv[i][0],uv[i][1],tex,lit!=null?lit[i]:tint!=null?tint:WHITE,-3,
                        .999*(light==null?1:(light[off+3]&255)/255.),(int)Math.round(shifts[i][0]*1024),
                        32768+(int)Math.round(shifts[i][1]*1024),light,off);
                }
            }else{
                Surface s=model.surface(f,aux,false);
                double alpha=nativeModel?s.alpha:!flag(q,4)?1:model.kind.equals("captured")?.999:.93;
                quad(vectors(at(q,2)),f,uv,tex<0&&!nativeModel?catalog.images:tex,tint!=null?tint:s.tint,
                    alpha,lit,x,y,z,1,1,1,light,offset);
            }
            offset+=16;
        }
    }
    void box(double a,double b,double c,double A,double B,double C){
        for(int f=0;f<6;f++)face(x+a,y+b,z+c,x+A,y+B,z+C,f,null);
    }
    void arm(int side,double b,double B,double radius){
        double l=.5-radius,h=.5+radius;
        switch(side){
            case 0:box(.5,b,l,1,B,h);break;
            case 1:box(0,b,l,.5,B,h);break;
            case 2:box(l,b,.5,h,B,1);break;
            case 3:box(l,b,0,h,B,.5);break;
        }
    }
    void beam(double a,double b,double c,double A,double B,double C){
        if((model.meta&1)==0)box(a,b,c,A,B,C);else box(c,b,a,C,B,A);
    }
    static long code(int id,int aux){return id*65536L+aux;}
    void place(int[] r){
        x=r[0];y=r[1];z=r[2];aux=r[7];model=catalog.models.get(r[6]);
        int f=r[3],w=r[4],h=r[5],meta=model.meta;
        String kind=model.kind;
        if(f<6){
            double drop=f!=3&&(kind.equals("water")||kind.equals("lava"))?(1+(meta<8?meta:0))/9.:0;
            face(x,y,z,x+(f<2?1:w),y+(f==2||f==3?1:h)-drop,z+(f<2?w:f<4?h:1),f,null);
            return;
        }
        JsonObject row=model.row;
        if(model.captured()&&(row.has("variants")||row.has("geometryRef"))){
            long key=code(model.id,aux);
            Template t=counts.get(key);
            if(t!=null&&(t.copies>1||t.opaque>=256)&&t.fits(r)){
                instances.computeIfAbsent(key,k->new ArrayList<>()).add(r);
                if(t.mixed)captures(model.variant(aux),false,2);
            }
            else captures(model.variant(aux),false);
            return;
        }
        switch(kind){
            case "native":
                if(sink!=null){nativeQuads();break;}
                int mask=0;
                if(model.ctm!=-1||row.has("biomeColors")||row.has("textureVariants"))mask=aux;
                else if(row.has("parts"))for(JsonElement p:row.getAsJsonArray("parts"))mask|=aux&(1<<at(p,0).getAsInt());
                instances.computeIfAbsent(code(model.id,mask),k->new ArrayList<>()).add(r);
                break;
            case "model":
                for(JsonElement part:row.getAsJsonArray("boxes"))for(int i=0;i<6;i++){
                    int tex=at(at(part,6),i).getAsInt();
                    if(tex>=0)face(x+at(part,0).getAsDouble(),y+at(part,1).getAsDouble(),z+at(part,2).getAsDouble(),
                        x+at(part,3).getAsDouble(),y+at(part,4).getAsDouble(),z+at(part,5).getAsDouble(),i,tex);
                }
                break;
            case "wall":case "pane":case "fence":
                boolean wall=kind.equals("wall"),pane=kind.equals("pane");
                double radius=wall?.25:pane?.0625:.125;
                if(!wall||aux!=3&&aux!=12)box(.5-radius,0,.5-radius,.5+radius,1,.5+radius);
                for(int i=0;i<4;i++)if((aux&(1<<i))!=0){
                    if(wall)arm(i,0,.8125,.1875);
                    else if(pane)arm(i,0,1,.0625);
                    else{arm(i,.375,.5625,.0625);arm(i,.75,.9375,.0625);}
                }
                break;
            case "stairs":
                boolean up=(meta&4)!=0;
                box(0,up?.5:0,0,1,up?1:.5,1);
                for(int i=0;i<4;i++)if((aux&(1<<i))!=0){
                    double a=(i&1)/2.,c=(i>>1)/2.;
                    box(a,up?0:.5,c,a+.5,up?.5:1,c+.5);
                }
                break;
            case "slab":double bottom=(meta&8)!=0?.5:0;box(0,bottom,0,w,bottom+.5,h);break;
            case "layer":box(0,0,0,w,model.name.endsWith("snow_layer")?(1+(meta&7))/8.:.0625,h);break;
            case "torch":box(.43,0,.43,.57,.65,.57);break;
            case "gate":
                for(double a:new double[]{0,.875})beam(a,.3,.42,a+.125,1,.58);
                for(double b:new double[]{.4,.8}){
                    if((meta&4)!=0)for(double a:new double[]{.06,.81}){
                        double c=(meta&2)!=0?0:.5;
                        beam(a,b,c,a+.12,b+.12,c+.5);
                    }else beam(.125,b,.45,.875,b+.12,.55);
                }
                break;
            default:
                for(int i=0;i<2;i++){
                    Surface s=model.surface(i+4,aux,true);
                    quad(new double[][]{{0,0,i},{1,0,1-i},{1,1,1-i},{0,1,i}},4+i,null,
                        s.tex,s.tint,s.alpha,null,x,y,z,1,1,1,null,0);
                }
        }
    }
    static int bucket(int v){return Math.floorDiv(v,24);}
    static JsonObject bounds(int start,int count,double[] center,double[] radius){
        return obj("start",start,"count",count,"center",center,"radius",radius);
    }
    void batch(List<int[]> rows){
        int first=solid.vertices(),base=rect.vertices();
        int a=Integer.MAX_VALUE,b=a,c=a,A=Integer.MIN_VALUE,B=A,C=A;
        for(int[] r:rows){
            place(r);
            int f=r[3];
            a=Math.min(a,x);b=Math.min(b,y);c=Math.min(c,z);
            A=Math.max(A,x+(f<2?1:r[4]));B=Math.max(B,y+(f==2||f==3?1:r[5]));
            C=Math.max(C,z+(f<2?r[4]:f<4?r[5]:1));
        }
        double[] center={(a+A)/2.,(b+B)/2.,(c+C)/2.},radius={(A-a)/2.+2,(B-b)/2.+2,(C-c)/2.+2};
        if(first<solid.vertices())ranges.add(bounds(first,solid.vertices()-first,center,radius));
        if(base<rect.vertices())rectRanges.add(bounds(base,rect.vertices()-base,center,radius));
    }
    void nativeQuads(){
        captures(model.row.getAsJsonArray("quads"),true);
        if(model.row.has("parts"))for(JsonElement p:model.row.getAsJsonArray("parts"))
            if(((aux&(1<<at(p,0).getAsInt()))!=0)==flag(p,1))captures(at(p,2).getAsJsonArray(),true);
    }
    void group(long key,List<int[]> rows){
        model=catalog.models.get((int)(key>>16));aux=(int)key&65535;x=y=z=0;
        int start=solid.vertices();
        if(model.kind.equals("captured"))captures(model.variant(aux),false,1);
        else nativeQuads();
        Stream offsets=new Stream();arrays.add(offsets);
        JsonArray runs=new JsonArray();
        for(int i=0;i<rows.size();){
            int[] first=rows.get(i);
            int bx=bucket(first[0]),bz=bucket(first[2]),low=first[1],high=low,end=i;
            while(end<rows.size()){
                int[] p=rows.get(end);
                if(bucket(p[0])!=bx||bucket(p[2])!=bz)break;
                offsets.position(p[0],p[1],p[2]);low=Math.min(low,p[1]);high=Math.max(high,p[1]);end++;
            }
            runs.add(bounds(i,end-i,new double[]{bx*24+12,(low+high+1)/2.,bz*24+12},new double[]{14,(high-low+1)/2.+2,14}));
            i=end;
        }
        groups.add(obj("modelKey",key,"start",start,"count",solid.vertices()-start,"copies",rows.size(),"runs",runs));
    }
    void tracks(List<int[]> tracks){
        Map<String,Stream> transforms=new HashMap<>();
        for(int[] r:tracks){
            Model m=catalog.models.get(r[3]);
            for(JsonElement e:m.row.getAsJsonArray("railParts")){
                double[] p=vector(e);
                String key=m.source+":"+(int)p[0];
                Stream out=transforms.get(key);
                if(out==null){
                    transforms.put(key,out=new Stream());arrays.add(out);
                    rails.add(obj("key",key,"faces",m.variant((int)p[0])));
                }
                double yaw=p[4]*Math.PI/180,pitch=p[5]*Math.PI/180,len=p[6],scale=p[7];
                double cy=Math.cos(yaw),sy=Math.sin(yaw),cp=Math.cos(pitch),sp=Math.sin(pitch);
                double[] matrix={sy*cp*len,sy*sp*scale,-cy*scale,r[0]+p[1],-sp*len,cp*scale,0,r[1]+p[2],
                        cy*cp*len,cy*sp*scale,sy*scale,r[2]+p[3]};
                if(sink==null){
                    out.reserve(48);
                    for(double v:matrix)out.data.putFloat((float)v);
                }else{
                    sink.transform(matrix);
                    model=catalog.new Model(m.source,obj("kind","captured"),null);
                    x=y=z=aux=0;
                    captures(m.variant((int)p[0]),false);
                    sink.transform(null);
                }
            }
        }
    }
    byte[] build(MeshTerrain tile)throws IOException{
        if(catalog.images>=32767)throw new IOException("Non-compact catalog");
        Map<Long,List<int[]>> buckets=new LinkedHashMap<>();
        for(int[] r:tile.rows){
            buckets.computeIfAbsent(MeshTerrain.key(bucket(r[0]),bucket(r[2])),k->new ArrayList<>()).add(r);
            if(r[3]==6&&catalog.models.get(r[6]).kind.equals("captured")){
                Template t=counts.computeIfAbsent(code(r[6],r[7]),k->new Template(catalog.models.get(r[6]).variant(r[7])));
                if(t.fits(r))t.copies++;
            }
        }
        for(List<int[]> rows:buckets.values())batch(rows);
        int opaque=solid.vertices();
        instances.forEach(this::group);
        tracks(tile.tracks);
        JsonArray lengths=new JsonArray();lengths.add(solid.size()+blend.size());
        for(int i=2;i<arrays.size();i++)lengths.add(arrays.get(i).size());
        byte[] header=bytes(JSON.toJson(obj("rectRanges",rectRanges,"compact",true,"ranges",ranges,
            "countOpaque",opaque,"transparentStart",solid.vertices(),"groups",groups,"rails",rails,"lengths",lengths)));
        int size=4+((header.length+3)&~3);
        if(size>LIMIT-used)throw new IOException("Large tile");
        ByteArrayOutputStream compressed=new ByteArrayOutputStream();
        try(GZIPOutputStream zip=new GZIPOutputStream(compressed)){
            MeshEncoder encoder=new MeshEncoder(zip,used+size);
            encoder.write(buffer(size).putInt(header.length).put(header).array(),0,size);
            for(Stream s:arrays)s.encode(encoder);
            encoder.finish();
        }
        return compressed.toByteArray();
    }
}
