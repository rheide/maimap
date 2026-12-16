package local.maimap.engine;

import java.util.*;
import static local.maimap.engine.MeshTerrain.*;

/** Preserve openings and real facade materials when projecting a height grid.
 * Detail rows are tile-local, projected faces use scene coordinates. */
final class MeshSpans {
    final MeshTerrain t;
    final List<int[]> detail;
    final int dx,dz,step,minGap;
    final int[] palette;
    final Map<Long,List<int[]>> gaps=new LinkedHashMap<>();

    MeshSpans(MeshTerrain t,List<int[]> detail){
        this.t=t;this.detail=detail;
        dx=t.dx;dz=t.dz;step=t.step;palette=t.palette;minGap=step==2?4:16;
        List<List<int[]>> columns=new ArrayList<>(Collections.nCopies(16384,null));
        for(int[] r:detail)if(!wall(r[3])){
            for(int z=r[2];z<endZ(r);z++)for(int x=r[0];x<endX(r);x++)if(t.regions.get(region(x,z))){
                int i=z*128+x;
                if(columns.get(i)==null)columns.set(i,new ArrayList<>());
                columns.get(i).add(r);
            }
        }
        for(int i=0;i<columns.size();i++){
            List<int[]> col=columns.get(i);
            if(col==null||col.size()<2)continue;
            col.sort((a,b)->a[1]!=b[1]?b[1]-a[1]:a[3]-b[3]);
            int x=i%128&-step,z=i/128&-step;
            pair:for(int j=1;j<col.size();j++){
                int[] roof=col.get(j-1),floor=col.get(j);
                if(roof[3]==2||floor[3]==3||roof[1]-floor[1]<minGap)continue;
                List<int[]> list=gaps.computeIfAbsent(key(dx+x,dz+z),k->new ArrayList<>());
                for(int[] g:list)if(g[1]==floor[1]){
                    g[8]=Math.min(g[8],roof[1]);continue pair;
                }
                list.add(new int[]{dx+x,floor[1],dz+z,2,Math.min(step,t.width-x),
                    Math.min(step,t.depth-z),palette[floor[6]],floor[7],roof[1]});
            }
        }
        for(List<int[]> list:gaps.values()){
            list.removeIf(g->!clear(columns,g,false));
            list.sort((a,b)->b[1]-a[1]);
            for(int i=1;i<list.size();){
                int[] g=list.get(i),upper=list.get(i-1);
                int[] top=t.tops.get(key(upper[0],upper[2]));
                if(top!=null&&upper[8]>top[1]&&g[8]-upper[1]>=minGap)upper[8]=Math.min(upper[8],g[8]);
                if(!clear(columns,g,true)||g[8]>upper[1])list.remove(i);
                else i++;
            }
            Collections.reverse(list);
        }
        gaps.values().removeIf(List::isEmpty);
    }
    // Reject stacked placements. Lower gaps also need continuous support.
    boolean clear(List<List<int[]>> cols,int[] g,boolean lower){
        int needed=(g[8]-g[1]+1)/2;
        for(int z=g[2]-dz;z<endZ(g)-dz;z++)for(int x=g[0]-dx;x<endX(g)-dx;x++){
            List<int[]> column=cols.get(z*128+x);
            if(lower){
                if(column==null)return false;
                boolean floor=false;
                for(int[] r:column){
                    if(r[1]>=g[8])continue;
                    if(r[1]>g[1])g[8]=r[1];
                    // Match viewer.js. The highest exposed floor bounds the
                    // shared clearance over uneven ground.
                    else {floor=r[3]!=3;break;}
                }
                if(!floor||g[8]-g[1]<minGap)return false;
            }else if(column!=null&&column.size()>=needed){
                int occupied=0,last=g[8];
                for(int[] r:column){
                    if(r[1]<=g[1])break;
                    if(r[3]!=6||r[1]>=last)continue;
                    last=r[1];
                    if(++occupied>=needed)return false;
                }
            }
        }
        return true;
    }
    static <K> void extend(Map<K,int[]> map,K k,int low,int high){
        int[] b=map.computeIfAbsent(k,v->new int[]{low,high});
        b[0]=Math.min(low,b[0]);b[1]=Math.max(high,b[1]);
    }
    void project(int begin){
        wallStrips(begin);
        Map<Long,int[]> bands=new HashMap<>();
        Map<Long,Integer> decks=new HashMap<>();
        for(Map.Entry<Long,List<int[]>> e:gaps.entrySet()){
            int[] top=t.tops.get(e.getKey());
            if(top==null)continue;
            int y=e.getValue().get(0)[8];
            if(step==4&&top[1]>=y-step/2&&top[1]<=y+step)decks.put(e.getKey(),top[1]);
            for(int[] g:e.getValue())if(g[8]-g[1]>=20&&top[1]>=g[8]){
                for(int a=-2*step;a<=2*step;a+=step)for(int b=-2*step;b<=2*step;b+=step){
                    long k=key(g[0]+a,g[2]+b);
                    int[] near=t.tops.get(k);
                    if(near!=null&&near[1]>=g[8]-step)extend(bands,k,g[1],g[8]);
                }
            }
        }
        if(!bands.isEmpty())for(int[] r:detail)if(wall(r[3])){
            int f=r[3];
            for(int j=0;j<r[4];){
                int x=r[0]+(f<2?0:j),z=r[2]+(f<2?j:0);
                int[] b=bands.get(key(dx+(x&-step),dz+(z&-step)));
                int len=Math.min(r[4]-j,step-((f<2?z:x)&(step-1)));
                j+=len;
                if(b==null)continue;
                int start=Math.max(r[1],b[0]),end=Math.min(r[1]+r[5],b[1]);
                if(end>start)t.rows.add(new int[]{dx+x,start,dz+z,f,len,end-start,palette[r[6]],r[7]});
            }
        }
        if(!decks.isEmpty())for(int[] r:detail)if(r[3]!=6){
            int f=r[3];
            for(int a=r[0]&-step;a<endX(r);a+=step)for(int b=r[2]&-step;b<endZ(r);b+=step){
                Integer top=decks.get(key(dx+a,dz+b));
                if(top==null)continue;
                int start=Math.max(r[1],top+1),end=r[1]+(wall(f)?r[5]:1);
                if(end<=start)continue;
                int x=Math.max(r[0],a),z=Math.max(r[2],b);
                int w=Math.min(endX(r),a+step)-x,h=Math.min(endZ(r),b+step)-z;
                t.rows.add(new int[]{dx+x,start,dz+z,f,f<2?h:w,wall(f)?end-start:h,palette[r[6]],r[7]});
            }
        }
        for(Map.Entry<Long,List<int[]>> e:gaps.entrySet()){
            int[] top=t.tops.get(e.getKey());
            for(int[] g:e.getValue())if(top!=null&&top[1]>=g[8])t.rows.add(Arrays.copyOf(g,8));
        }
    }

    // Index original walls once. Score in source order to resolve equal distances.
    void wallStrips(int begin){
        int remaining=65536;
        Map<Integer,List<int[]>> byCell=new HashMap<>();
        List<int[]> rows=t.rows,extra=new ArrayList<>();
        for(int i=begin;i<rows.size();i++){
            int[] r=rows.get(i);
            int f=r[3],h=r[5],dir=f%2==0?1:-1;
            if(!wall(f)||h<12||r[4]*h>remaining)continue;
            if(byCell.isEmpty())for(int[] p:detail)if(wall(p[3])||p[3]==6){
                for(int j=0;j<(p[3]==6?1:p[4]);j++){
                    int k=(p[0]+(p[3]==4||p[3]==5?j:0))*128+p[2]+(p[3]<2?j:0);
                    byCell.computeIfAbsent(k,v->new ArrayList<>()).add(p);
                }
            }
            remaining-=r[4]*h;rows.set(i,null);
            for(int j=0;j<r[4];j++){
                int a=r[0]+(f<2?0:j),b=r[2]+(f<2?j:0);
                int[][] cells=new int[h+1][];
                for(int d=-1;d<step;d++){
                    int x=a-dx-(f<2?dir*d:0),z=b-dz-(f<2?0:dir*d);
                    if(x<0||x>=128||z<0||z>=128)continue;
                    List<int[]> src=byCell.get(x*128+z);
                    if(src==null)continue;
                    for(int pass:new int[]{f,6})for(int[] p:src)if(p[3]==pass){
                        int end=Math.min(h,p[1]+(pass==6?1:p[5])-r[1]);
                        for(int k=Math.max(0,p[1]-r[1]);k<end;k++)if(cells[k]==null)cells[k]=p;
                    }
                }
                int start=0;
                for(int k=1;k<=h;k++){
                    int[] p=cells[start],q=cells[k];
                    if(k<h&&(p==q||p!=null&&q!=null&&p[6]==q[6]&&p[7]==q[7]))continue;
                    extra.add(new int[]{a,r[1]+start,b,f,1,k-start,p==null?r[6]:palette[p[6]],p==null?r[7]:p[7]});
                    start=k;
                }
            }
        }
        rows.removeIf(Objects::isNull);rows.addAll(extra);
    }
    boolean glass(int id){
        MeshCatalog.Model m=t.catalog.models.get(id);
        return m!=null&&m.glass();
    }
    int cell(int[] r,int i){return (r[0]-dx+(r[3]<2?0:i))*128+r[2]-dz+(r[3]<2?i:0);}
    void interiors(){
        Map<Integer,int[]> strips=new HashMap<>(),bounds=new HashMap<>(),replaced=new HashMap<>();
        for(int[] r:t.rows)if(wall(r[3])&&glass(r[6]))for(int i=0;i<r[4];i++){
            int k=cell(r,i)*8+r[3];
            int[] s=strips.computeIfAbsent(k,v->new int[]{r[1],r[1],0});
            s[0]=Math.min(s[0],r[1]);s[1]=Math.max(s[1],r[1]+r[5]);s[2]+=r[5];
        }
        for(Map.Entry<Integer,int[]> e:strips.entrySet()){
            int[] s=e.getValue();
            if(s[2]<6)continue;
            int c=e.getKey()/8,f=e.getKey()%8,dir=f%2==1?1:-1;
            for(int d=-step;d<=5;d++){
                int x=c/128+(f<2?dir*d:0),z=c%128+(f<2?0:dir*d);
                if(x>=0&&x<128&&z>=0&&z<128)extend(bounds,x*128+z,s[0],s[1]);
            }
        }
        if(bounds.isEmpty())return;
        List<int[]> extra=new ArrayList<>();
        for(int[] r:detail)if(r[3]!=6){
            int f=r[3];boolean floor=!wall(f);
            for(int j=0;j<(floor?r[5]:1);j++){
                int start=-1;
                for(int i=0;i<=r[4];i++){
                    int a=r[0]+(f<2?0:i),b=r[2]+(f<2?i:j);
                    int[] range=i<r[4]?bounds.get(a*128+b):null;
                    if(range!=null&&r[1]>=range[0]&&r[1]<range[1]){
                        if(start<0)start=i;
                        if(!floor&&glass(palette[r[6]]))replaced.put((a*128+b)*8+f,range);
                    }else if(start>=0){
                        extra.add(new int[]{dx+r[0]+(f<2?0:start),r[1],dz+r[2]+(f<2?start:j),f,i-start,floor?1:r[5],palette[r[6]],r[7]});
                        start=-1;
                    }
                }
            }
        }
        t.rows.removeIf(r->{
            if(!wall(r[3])||!glass(r[6]))return false;
            for(int i=0;i<r[4];i++){
                int[] range=replaced.get(cell(r,i)*8+r[3]);
                if(range==null||r[1]<range[0]||r[1]+r[5]>range[1])return false;
            }
            return true;
        });
        t.rows.addAll(merge(extra));
    }
}
