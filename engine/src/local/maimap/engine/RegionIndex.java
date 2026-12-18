package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Compact directory for a pinned map publication. Ordinals are shared with the
 * browser and geometry worker. Reuse unchanged 512-block regions between edits. */
final class RegionIndex {
    final String version;
    final Bin[] bins;
    final int[] ids,groups;
    final JsonElement levels;
    final int count;

    private RegionIndex(String version,Bin[] bins,int[] ids,int[] groups,int count,JsonElement levels){
        this.version=version;this.bins=bins;this.ids=ids;this.groups=groups;this.count=count;this.levels=levels;
    }
    static final class Bin {
        final long location;
        final int[] ordinals,coords;
        final String[] versions;
        final String name,encoded;
        final byte[] blob;
        Bin(Builder b)throws IOException{
            location=b.location;
            ordinals=Arrays.copyOf(b.ordinals,b.size);
            coords=Arrays.copyOf(b.coords,b.size*4);
            versions=Arrays.copyOf(b.versions,b.size);
            encoded=b.text.toString();
            b.raw.write(']');
            byte[] json=b.raw.toByteArray();
            name="region-"+hex(hash(json))+".json.gz";
            blob=gzip(json);
        }
    }
    private static final class Builder {
        final ByteArrayOutputStream raw=new ByteArrayOutputStream();
        final StringBuilder text=new StringBuilder();
        final long location;
        int[] ordinals=new int[16],coords=new int[64];
        String[] versions=new String[16];
        int size;
        Builder(long location){this.location=location;}
        void add(int ordinal,JsonObject tile)throws IOException{
            if(size==ordinals.length){
                ordinals=Arrays.copyOf(ordinals,size*2);
                coords=Arrays.copyOf(coords,size*8);
                versions=Arrays.copyOf(versions,size*2);
            }
            raw.write(size==0?'[':',');
            raw.write(bytes(JSON.toJson(tile)));
            int x=num(tile,"x"),z=num(tile,"z");
            if(size==0)text.append(x>>9).append(',').append(z>>9);
            text.append(',').append(ordinal-(size==0?0:ordinals[size-1]));
            text.append(',').append(x-(size==0?0:coords[size*4-4]));
            text.append(',').append(z-(size==0?0:coords[size*4-3]));
            ordinals[size]=ordinal;
            coords[size*4]=x;coords[size*4+1]=z;
            for(int j=2;j<6;j++){
                String field=LiveIndex.BOUNDS[j];
                int v=tile.has(field)?num(tile,field):0;
                text.append(',').append(v);
                if(j<4)coords[size*4+j]=v;
            }
            text.append(',');
            if(tile.has("liveVersion")){
                versions[size]=tile.get("liveVersion").getAsString();
                text.append(JSON.toJson(tile.get("liveVersion")));
            }else text.append('0');
            size++;
        }
    }
    static RegionIndex build(MvFiles.View v)throws IOException{
        class Directory implements MvRead.Indexed {
            final Map<Long,Integer> locations=new HashMap<>();
            final List<Builder> builders=new ArrayList<>();
            int[] ids=new int[256],groups=new int[256];
            int count;
            JsonElement levels;
            public void tile(int id,JsonObject t)throws IOException{
                if(count==0)levels=JSON.toJsonTree(t.getAsJsonObject("files").keySet());
                if(count==ids.length){ids=Arrays.copyOf(ids,count*2);groups=Arrays.copyOf(groups,count*2);}
                long location=GeometryScene.bin(num(t,"x"),num(t,"z"));
                int group=locations.computeIfAbsent(location,k->{builders.add(new Builder(k));return builders.size()-1;});
                // MV keys sort unsigned. Flip the sign bit for binarySearch.
                ids[count]=id^Integer.MIN_VALUE;groups[count]=group;
                builders.get(group).add(count++,t);
            }
        }
        Directory d=new Directory();
        MvRead.tiles(v,d);
        Bin[] bins=new Bin[d.builders.size()];
        for(int i=0;i<bins.length;i++)bins[i]=new Bin(d.builders.set(i,null));
        return new RegionIndex(v.version,bins,d.ids,d.groups,d.count,d.levels);
    }
    RegionIndex refresh(MvFiles.View v)throws IOException{
        Set<Integer> changed=v.changedScenes(version,4096);
        if(changed==null)return build(v);
        BitSet dirty=new BitSet();
        for(int id:changed){
            int i=Arrays.binarySearch(ids,0,count,id^Integer.MIN_VALUE);
            // Inserts and removals can change all subsequent ordinals.
            if(i<0)return build(v);
            dirty.set(groups[i]);
        }
        Bin[] next=bins.clone();
        JsonElement updatedLevels=levels;
        for(int g=dirty.nextSetBit(0);g>=0;g=dirty.nextSetBit(g+1)){
            Bin old=bins[g];
            Builder b=new Builder(old.location);
            for(int ordinal:old.ordinals){
                JsonObject t=MvRead.tile(v,ids[ordinal]^Integer.MIN_VALUE);
                if(t==null||GeometryScene.bin(num(t,"x"),num(t,"z"))!=old.location)return build(v);
                if(ordinal==0)updatedLevels=JSON.toJsonTree(t.getAsJsonObject("files").keySet());
                b.add(ordinal,t);
            }
            next[g]=new Bin(b);
        }
        return new RegionIndex(v.version,next,ids,groups,count,updatedLevels);
    }
}
