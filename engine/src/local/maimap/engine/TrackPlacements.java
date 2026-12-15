package local.maimap.engine;

import java.util.*;
import com.google.gson.*;

/** A track builder distributes transforms across cells, including enclosed
 * cells. They cannot be reconstructed by testing ordinary block faces. */
final class TrackPlacements {
    final Map<Integer,Integer> ids=new HashMap<>();
    final Map<Integer,String> names=new HashMap<>();

    static TrackPlacements read(JsonObject tile,int[] palette,ArchiveCatalog catalog){
        if(!tile.has("rails"))return null;
        TrackPlacements tracks=new TrackPlacements();
        for(JsonElement e:tile.getAsJsonArray("rails")){
            JsonArray r=e.getAsJsonArray();
            int id=palette[r.get(3).getAsInt()];
            if(!"rail".equals(catalog.kind(id)))throw new IllegalStateException("Invalid track palette slot");
            tracks.put(r.get(0).getAsInt(),r.get(1).getAsInt(),r.get(2).getAsInt(),id,catalog.name(id));
        }
        return tracks;
    }

    void put(int x,int y,int z,int id,String name){
        ids.put((y*Tile.N+z)*Tile.N+x,id);
        names.put(id,name);
    }

    boolean emit(Tile tile,int x,int y,int z,WorldSource.State state,WorldSource world){
        int key=(y*Tile.N+z)*Tile.N+x;
        Integer id=ids.get(key);
        if(id==null)return false;
        String name=world instanceof WorldSource.Legacy?
            ((WorldSource.Legacy)world).registryNames.getOrDefault(state,state.name):state.name;
        if(!name.equals(names.get(id)))return false;
        tile.observed.put(key,id);
        tile.face(x,y,z,6,id,0);
        return true;
    }
}
