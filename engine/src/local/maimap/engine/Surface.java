package local.maimap.engine;

import java.io.IOException;
import java.util.*;
import local.maimap.engine.WorldSource.*;
import local.maimap.engine.Models.Material;

/** Saved chunks only. Daylit air is extended ten blocks under bridges and overhangs. */
final class Surface {
    static final int H=11,W=Tile.N+2*H,PLANE=W*W;
    static final int[] DIR={1,-1,PLANE,-PLANE,W,-W};
    final WorldSource world;
    final Models models;
    RenderSamples samples;
    Surface(WorldSource world,Models models){this.world=world;this.models=models;}

    // A saved Java palette has no separate FluidState. The always-submerged
    // vanilla blocks have no waterlogged property, but share the same water.
    static boolean submerged(State s){
        if("true".equals(s.prop("waterlogged")))return true;
        switch(s.name){
            case "minecraft:kelp":case "minecraft:kelp_plant":
            case "minecraft:seagrass":case "minecraft:tall_seagrass":
            case "minecraft:bubble_column":return true;
            default:return false;
        }
    }

    static boolean connected(Material m,Material other){
        return other!=null&&(other.solid||m.kind.equals(other.kind)||m.kind.equals("pane")&&other.kind.equals("glass"));
    }
    static boolean exposed(Material m,Material other,boolean fluid){
        if(other!=null&&other.solid||!m.model&&m==other)return false;
        return !m.kind.equals("water")||!fluid&&(other==null||!other.kind.equals("water"));
    }
    static int connections(int mask){return (mask&3)|((mask>>2)&12)|((mask&4)<<2);}
    Tile render(int x,int z,int width,int depth)throws IOException{
        Tile tile=extract(x,z,width,depth);
        if(tile==null||tile.rows.isEmpty())return null;
        if(models.legacy){
            BitSet crossed=new BitSet();
            synchronized(models){
                tile.palette.forEach((id,slot)->{if(Models.crossed(models.rows.get(id)))crossed.set(slot);});
            }
            if(!crossed.isEmpty())tile.resampleTops(crossed::get);
        }
        tile.encode();return tile;
    }
    Tile extract(int x,int z,int width,int depth)throws IOException{
        return extract(x,z,width,depth,null);
    }
    Tile extract(int x,int z,int width,int depth,TrackPlacements tracks)throws IOException{
        Tile tile=new Tile(x,z,width,depth);
        Map<Integer,Chunk> chunks=new TreeMap<>();
        int lo=Integer.MAX_VALUE,hi=Integer.MIN_VALUE;
        int originX=x-H,originZ=z-H;
        boolean any=false;
        for(int cz=originZ>>4;cz<=(z+depth+H-1)>>4;cz++)for(int cx=originX>>4;cx<=(x+width+H-1)>>4;cx++){
            Chunk c=world.read(cx,cz);
            if(c==null)continue;
            chunks.put(((cz-(originZ>>4))<<8)+(cx-(originX>>4)),c);
            if(cx*16<x+width&&cx*16+16>x&&cz*16<z+depth&&cz*16+16>z)any=true;
            for(int sy:c.sections.keySet()){
                lo=Math.min(lo,sy*16);hi=Math.max(hi,sy*16+16);
            }
        }
        if(!any||lo>=hi)return null;
        if(hi-lo>4096)throw new IOException("Vertical range exceeds extraction budget");
        int length=(hi-lo+2)*PLANE;
        Material[] grid=new Material[length];
        byte[] lit=new byte[length];
        Map<State,Material> known=new IdentityHashMap<>();
        BitSet fluids=new BitSet();
        Material water=null;
        for(Map.Entry<Integer,Chunk> e:chunks.entrySet()){
            Chunk c=e.getValue();
            int dx=(e.getKey()&255)*16-(originX&15),dz=(e.getKey()>>8)*16-(originZ&15);
            for(int j=Math.max(0,-dz);j<Math.min(16,W-dz);j++)for(int i=Math.max(0,-dx);i<Math.min(16,W-dx);i++){
                int a=dx+i,b=dz+j,col=b*W+a;
                if(a>=H&&a<width+H&&b>=H&&b<depth+H)tile.covered[(b-H)*Tile.N+a-H]=true;
                int src=j*16+i;
                for(int y=Math.max(lo,c.roof[src]+1);y<=hi;y++)lit[(y-lo+1)*PLANE+col]=1;
            }
            Map<Integer,Material> captured=samples==null?Collections.emptyMap():
                samples.resolve((originX>>4)+(e.getKey()&255),(originZ>>4)+(e.getKey()>>8),c,world);
            for(Map.Entry<Integer,Section> entry:c.sections.entrySet()){
                int base=(entry.getKey()*16-lo+1)*PLANE;Section sec=entry.getValue();
                for(int k=0;k<4096;k++){
                    int a=dx+(k&15),b=dz+((k>>>4)&15);
                    if(a<0||a>=W||b<0||b>=W)continue;
                    int p=base+(k>>8)*PLANE+b*W+a;
                    if(WorldSource.nibble(sec.sky,k)>0)lit[p]=1;
                    State state=sec.blocks[k];
                    if(state==null)continue;
                    // Resolve saved track paths before cube culling and generic samples.
                    if(tracks!=null&&a>=H&&a<width+H&&b>=H&&b<depth+H&&
                       tracks.emit(tile,a-H,entry.getKey()*16+(k>>8),b-H,state,world))continue;
                    Material sample=captured.isEmpty()?null:captured.get((entry.getKey()<<12)|k);
                    if(sample!=null){
                        if(a>=H&&a<width+H&&b>=H&&b<depth+H)
                            tile.observed.put(((entry.getKey()*16+(k>>8))*Tile.N+b-H)*Tile.N+a-H,sample.id);
                        if(sample!=RenderSamples.EMPTY)grid[p]=sample;
                        continue;
                    }
                    Material mat=known.get(state);
                    if(mat==null){mat=models.resolve(state);known.put(state,mat);}
                    grid[p]=mat;
                    if(submerged(state)){
                        if(water==null)water=models.resolve(world.state("minecraft:water",new TreeMap<>()));
                        fluids.set(p);
                        if(state.name.equals("minecraft:bubble_column"))grid[p]=water;
                    }
                }
            }
        }
        chunks.clear();
        // A section without saved SkyLight still has direct sky through non-full
        // models. Keep the supporting surface visible through glass and stairs.
        for(int col=0;col<PLANE;col++){
            for(int p=length-PLANE+col;p>=2*PLANE&&lit[p]!=0;p-=PLANE){
                Material below=grid[p-PLANE];
                if(below!=null&&below.solid)break;
                lit[p-PLANE]=1;
            }
        }
        // Traverse only the frontier of unlit air. Never cross a solid block.
        int[] queue=new int[length];int end=0;
        for(int p=PLANE;p<length-PLANE;p++){
            if(lit[p]!=0||grid[p]!=null)continue;
            for(int d:DIR)if(lit[p+d]!=0&&grid[p+d]==null){queue[end++]=p;break;}
        }
        for(int i=0;i<end;i++)lit[queue[i]]=1;
        int start=0;
        for(int r=1;r<10&&start<end;r++){
            int stop=end;
            while(start<stop){
                int p=queue[start++];
                for(int d:DIR){
                    int q=p+d;
                    if(q>=PLANE&&q<length-PLANE&&grid[q]==null&&lit[q]==0){lit[q]=1;queue[end++]=q;}
                }
            }
        }
        for(int y=lo;y<hi;y++)for(int b=0;b<depth;b++)for(int a=0;a<width;a++){
            int p=(y-lo+1)*PLANE+(b+H)*W+a+H;
            Material m=grid[p];if(m==null)continue;
            int visible=0,mask=0;
            for(int f=0;f<6;f++){
                int q=p+DIR[f];Material other=grid[q];
                if(connected(m,other))mask|=1<<f;
                if(lit[q]==0&&lit[p]==0)continue;
                if(!exposed(m,other,fluids.get(q)))continue;
                visible|=1<<f;
            }
            if(visible==0)continue;
            if(m.kind.equals("captured")){tile.face(a,y,b,6,m.id,0);continue;}
            if(m.model)tile.face(a,y,b,6,m.id,connections(mask));
            boolean wet=fluids.get(p)&&m!=water;
            for(int f=0;f<6;f++)if((visible&(1<<f))!=0){
                if(!m.model)tile.face(a,y,b,f,m.id,0);
                int q=p+DIR[f];
                if(wet&&!fluids.get(q)&&(grid[q]==null||!grid[q].kind.equals("water")))tile.face(a,y,b,f,water.id,0);
            }
            if((visible&8)!=0&&grid[p-PLANE]==null){
                int gap=1;
                while(gap<y-lo&&grid[p-(gap+1)*PLANE]==null)gap++;
                if((gap>=8||gap>=4&&m.solid)&&gap<y-lo)tile.spans.merge(a/16+(b/16)*8,gap,Math::max);
            }
        }
        return tile;
    }
}
