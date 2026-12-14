package local.maimap;

import java.util.*;

/** Repack neighboring triangles with an identical directed diagonal, UV and color.
 * The viewer draws 0-1-2 and 0-2-3 so neither triangle changes. */
final class FacePairs {
    static void compact(List<Object> faces){
        int next=0;
        for(int i=0;i<faces.size();i++){
            Object current=faces.get(i);
            if(i+1<faces.size()&&pair(current,faces.get(i+1)))i++;
            faces.set(next++,current);
        }
        faces.subList(next,faces.size()).clear();
    }
    @SuppressWarnings("unchecked")
    static boolean pair(Object first,Object second){
        Map<String,Object> a=(Map<String,Object>)first,b=(Map<String,Object>)second;
        for(String key:new String[]{"face","layer","png","tint"})if(!Objects.equals(a.get(key),b.get(key)))return false;
        float[][] v=(float[][])a.get("vertices"),w=(float[][])b.get("vertices");
        float[][] c=(float[][])a.get("litColors"),d=(float[][])b.get("litColors");
        if(c==null||d==null||!Arrays.equals(v[2],v[3])||!Arrays.equals(w[2],w[3]))return false;
        for(int i=0;i<3;i++)for(int j=0;j<3;j++){
            int k=(i+2)%3,l=(j+1)%3;
            if(!Arrays.equals(v[i],w[j])||!Arrays.equals(v[k],w[l])||
               !Arrays.equals(c[i],d[j])||!Arrays.equals(c[k],d[l]))continue;
            a.put("vertices",new float[][]{v[i],v[(i+1)%3],v[k],w[(j+2)%3]});
            a.put("litColors",new float[][]{c[i],c[(i+1)%3],c[k],d[(j+2)%3]});
            return true;
        }
        return false;
    }
}
