package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import local.maimap.engine.Anvil.Tag;

/** Version boundary. Everything downstream consumes names, properties and world-space Y. */
abstract class WorldSource {
    final Path path;
    Path original;
    Structures structures;
    final int spawnX,spawnZ;
    final String version;
    final Long seed;
    final int bottom,top;
    final Map<String,State> intern=new ConcurrentHashMap<>();
    static final class State {
        final String name,key;
        final SortedMap<String,String> props;
        State(String name,SortedMap<String,String> props){
            this.name=name;this.props=Collections.unmodifiableSortedMap(props);
            this.key=name+props;
        }
        String prop(String key){return props.getOrDefault(key,"");}
    }
    State state(String name,SortedMap<String,String> props){
        if(name.isEmpty()||name.equals("minecraft:air")||name.equals("minecraft:cave_air")||name.equals("minecraft:void_air"))return null;
        String key=name+props;
        return intern.computeIfAbsent(key,k->new State(name,props));
    }
    static final class Section {
        final State[] blocks=new State[4096];
        final String[] biomes=new String[64];
        final byte[] sky,light;
        Section(Tag t){sky=(byte[])t.get("SkyLight");light=(byte[])t.get("BlockLight");}
    }
    static final class Chunk {
        final Map<Integer,Section> sections=new HashMap<>();
        final int[] roof=new int[256];
        final byte[] biome;
        final List<Tag> entities;
        Chunk(byte[] biome,List<Tag> entities){
            this.biome=biome;this.entities=entities;
            Arrays.fill(roof,Integer.MIN_VALUE);
        }
        void add(int sy,Section section){
            sections.put(sy,section);
            for(int i=0;i<4096;i++)if(section.blocks[i]!=null)
                roof[i&255]=Math.max(roof[i&255],sy*16+(i>>8));
        }
    }
    static int nibble(byte[] a,int i){return a==null?0:(a[i>>>1]>>((i&1)*4))&15;}
    WorldSource(Path path,Tag root,String version,int bottom,int top){
        this.path=path;this.version=version;this.bottom=bottom;this.top=top;
        Anvil.Tag data=root.tag("Data");
        Object value=data.containsKey("WorldGenSettings")?data.tag("WorldGenSettings").get("seed"):data.get("RandomSeed");
        seed=value instanceof Long?(Long)value:null;
        spawnX=root.tag("Data").number("SpawnX",0);spawnZ=root.tag("Data").number("SpawnZ",0);
    }
    static WorldSource open(Path path)throws IOException{
        return open(path,path);
    }
    static WorldSource open(Path path,Path rootSave)throws IOException{
        Tag root=Anvil.level(rootSave);
        int v=root.tag("Data").number("DataVersion",-1);
        if(v==3955)return new Paletted(path,root);
        if(v==1343||v<0&&root.containsKey("FML"))return new Legacy(path,root);
        throw new IOException("Unsupported save DataVersion "+v+" (expected 1.12.2 or 1.21.1)");
    }
    final Chunk read(int x,int z)throws IOException{return read(x,z,null);}
    final Chunk read(int x,int z,Anvil.PreviewBudget budget)throws IOException{
        Tag t=original==null?null:Anvil.chunk(original,x,z,budget);
        if(t==null)t=Anvil.chunk(path,x,z,budget);
        if(t==null)return null;
        if(t.containsKey("Level"))t=t.tag("Level");
        if(t.number("xPos",Integer.MIN_VALUE)!=x||t.number("zPos",Integer.MIN_VALUE)!=z)
            throw new IOException("Wrong coordinates at "+x+","+z);
        if(budget!=null)t.remove("TileEntities");
        else if(structures!=null)structures.chunk(t);
        return decode(t);
    }
    abstract Chunk decode(Tag t)throws IOException;

    static final class Legacy extends WorldSource {
        final Map<Integer,String> ids=new HashMap<>();
        final Map<Integer,State> states=new ConcurrentHashMap<>();
        final Map<State,String> registryNames=new ConcurrentHashMap<>();
        Legacy(Path path,Tag root)throws IOException{
            super(path,root,"1.12.2",0,256);
            Tag registry=root.tag("FML").tag("Registries").tag("minecraft:blocks");
            for(Tag entry:registry.<Tag>list("ids"))
                ids.put(entry.number("V",-1),entry.str("K"));
            if(ids.isEmpty())throw new IOException("No Forge block registry in level.dat");
            // Forge installs BlockDummyAir when a previously saved block is removed.
            Set<String> air=new HashSet<>(registry.<String>list("dummied"));
            ids.values().removeIf(air::contains);
            ids.forEach((id,name)->{if(name.equals("minecraft:double_plant"))doublePlantId=id;});
        }
        private int doublePlantId=-1;
        // Negative palette codes cannot collide with packed Forge block IDs.
        // Keep actual states in the same reverse lookup used by prediction export.
        private State upperPlant(int meta,int species){
            int code=~(meta*16+species);
            return states.computeIfAbsent(code,k->{
                State upper=resolve(doublePlantId*16+meta);
                SortedMap<String,String> props=new TreeMap<>(upper.props);
                props.put("lower",Integer.toString(species));
                return state(upper.name,props);
            });
        }
        State predictedState(int code)throws IOException{
            if(code>=0){
                State raw=resolve(code);
                if(raw!=null)return raw;
            }else{
                int meta=(~code)>>>4,species=(~code)&15;
                if(doublePlantId>=0&&meta>=8&&meta<=15&&species<6)return upperPlant(meta,species);
            }
            throw new IOException("Unknown predicted block state "+code);
        }
        State resolve(int code){
            // BlockStateContainer.get returns air for an unregistered state.
            // Preserve registered names even when map assets are unavailable.
            String name=ids.get(code>>4);
            if(name==null)return null;
            String path=name.substring(name.indexOf(':')+1);
            if(path.equals("air")||path.endsWith("_air")||path.contains("breatheable_air"))return null;
            int meta=code&15;
            SortedMap<String,String> p=new TreeMap<>();
            p.put("meta",Integer.toString(meta));
            if(name.startsWith("minecraft:")){
                String n=name.substring(10);
                if(n.equals("log")||n.equals("log2")||n.equals("planks")||n.equals("leaves")||n.equals("leaves2")){
                    int wood=n.equals("planks")?meta:(meta&3)+(n.endsWith("2")?4:0);
                    String species="oak spruce birch jungle acacia dark_oak".split(" ")[Math.min(wood,5)];
                    n=species+"_"+(n.startsWith("log")?"log":n.startsWith("leaves")?"leaves":"planks");
                    p.put("axis",new String[]{"y","x","z","none"}[meta>>2]);
                }else if(Arrays.asList("wool","stained_glass","stained_glass_pane","carpet","concrete","concrete_powder").contains(n)){
                    n="white orange magenta light_blue yellow lime pink gray silver cyan purple blue brown green red black".split(" ")[meta]+"_"+n;
                }else if(n.equals("stone")&&meta<=6)n="stone granite smooth_granite diorite smooth_diorite andesite smooth_andesite".split(" ")[meta];
                else if(n.equals("dirt")&&meta<=2)n="dirt coarse_dirt podzol".split(" ")[meta];
                else if(n.equals("grass"))p.put("snowy","false");
                else if(n.endsWith("_stairs")){
                    p.put("facing",new String[]{"east","west","south","north"}[meta&3]);
                    p.put("half",(meta&4)==0?"bottom":"top");p.put("shape","straight");
                }else if(n.endsWith("trapdoor")){
                    p.put("open",String.valueOf((meta&4)!=0));p.put("half",(meta&8)==0?"bottom":"top");
                    p.put("facing",new String[]{"north","south","west","east"}[meta&3]);
                }else if(n.equals("snow_layer"))p.put("layers",Integer.toString(1+(meta&7)));
                name="minecraft:"+n;
            }
            State result=state(name,p);
            if(result!=null)registryNames.put(result,ids.getOrDefault(code>>4,name));
            return result;
        }
        Chunk decode(Tag t)throws IOException{
            Chunk c=new Chunk((byte[])t.get("Biomes"),t.list("TileEntities"));
            BitSet uppers=new BitSet();
            for(Tag sec:t.<Tag>list("Sections")){
                int sy=sec.number("Y",-1);if(sy<0||sy>=16)continue;
                Section s=new Section(sec);
                byte[] ids=(byte[])sec.get("Blocks"),data=(byte[])sec.get("Data"),add=(byte[])sec.get("Add"),add2=(byte[])sec.get("Add2");
                if(ids==null||ids.length!=4096)throw new IOException("Invalid legacy section");
                for(int i=0;i<4096;i++){
                    int id=(ids[i]&255)|(nibble(add,i)<<8)|(nibble(add2,i)<<12);
                    if(id==0)continue;
                    int meta=nibble(data,i);
                    s.blocks[i]=states.computeIfAbsent(id*16+meta,this::resolve);
                    if(id==doublePlantId&&meta>=8)uppers.set(sy*4096+i);
                }
                c.add(sy,s);
            }
            // BlockDoublePlant.getActualState reads the lower half's species.
            // Saved upper metadata only encodes the upper bit and direction.
            for(int pos=uppers.nextSetBit(0);pos>=0;pos=uppers.nextSetBit(pos+1)){
                Section s=c.sections.get(pos>>12),below=c.sections.get((pos-256)>>12);
                State upper=s.blocks[pos&4095],base=below==null?null:below.blocks[(pos-256)&4095];
                if(base==null||!base.name.equals(upper.name))continue;
                int species=Integer.parseInt(base.prop("meta"));
                if(species>=6)continue;
                s.blocks[pos&4095]=upperPlant(Integer.parseInt(upper.prop("meta")),species);
            }
            return c;
        }
    }
    static final class Paletted extends WorldSource {
        Paletted(Path p,Tag root){super(p,root,"1.21.1",-64,320);}
        static <T> void unpack(T[] dest,List<T> palette,long[] data,int minBits)throws IOException{
            if(palette.isEmpty())return;
            if(palette.size()==1){Arrays.fill(dest,palette.get(0));return;}
            int bits=Math.max(minBits,32-Integer.numberOfLeadingZeros(palette.size()-1)),per=64/bits;
            if(data==null||data.length<(dest.length+per-1)/per)throw new IOException("Truncated palette");
            for(int i=0;i<dest.length;i++){
                int k=(int)(data[i/per]>>>((i%per)*bits))&((1<<bits)-1);
                if(k>=palette.size())throw new IOException("Invalid palette index");
                dest[i]=palette.get(k);
            }
        }
        Chunk decode(Tag t)throws IOException{
            if(!t.str("Status").equals("minecraft:full")&&!t.str("Status").equals("full"))return null;
            Chunk c=new Chunk(null,t.list("block_entities"));
            for(Tag sec:t.<Tag>list("sections")){
                int sy=sec.number("Y",0);
                Section s=new Section(sec);
                Tag b=sec.tag("block_states"),biomes=sec.tag("biomes");
                List<State> palette=new ArrayList<>();
                for(Tag e:b.<Tag>list("palette")){
                    SortedMap<String,String> props=new TreeMap<>();
                    e.tag("Properties").forEach((k,v)->props.put(k,v.toString()));
                    palette.add(state(e.str("Name"),props));
                }
                unpack(s.blocks,palette,(long[])b.get("data"),4);
                unpack(s.biomes,biomes.list("palette"),(long[])biomes.get("data"),1);
                c.add(sy,s);
            }
            return c;
        }
    }
}
