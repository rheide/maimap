// Loaded only in the disposable browser VM. Both profiles run the installed generator.
import java.io.*;
import java.lang.instrument.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.security.ProtectionDomain;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

public final class SeedAgent {
    private static final Path exchange = Paths.get(System.getProperty("atlas.exchange", "/exchange"));
    public static void premain(String ignored, Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClassFileTransformer() {
            public byte[] transform(ClassLoader loader, String name, Class<?> prior, ProtectionDomain domain, byte[] bytes) {
                boolean vanilla=Boolean.getBoolean("atlas.vanillaSurface");
                boolean advancements=vanilla && "ns".equals(name);
                boolean network="oz".equals(name)||"net/minecraft/network/NetworkSystem".equals(name);
                if (!advancements && !network && !"net/minecraft/server/MinecraftServer".equals(name)) return null;
                ClassNode server = new ClassNode();
                new ClassReader(bytes).accept(server, 0);
                for (MethodNode m : server.methods) {
                    // The headless vanilla exporter has no players to award advancements.
                    if (advancements) {
                        if (m.name.equals("a") && m.desc.equals("()V")) {
                            m.instructions.clear();
                            m.tryCatchBlocks.clear();
                            if (m.localVariables!=null) m.localVariables.clear();
                            m.instructions.add(new InsnNode(Opcodes.RETURN));
                        }
                        continue;
                    }
                    if (!network && m.desc.startsWith("(Ljava/lang/String;Ljava/lang/String;J") && Arrays.asList("a","func_71247_a","loadAllWorlds").contains(m.name)) {
                        InsnList seed = new InsnList();
                        seed.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"SeedAgent","worldSeed","()J",false));
                        seed.add(new VarInsnNode(Opcodes.LSTORE,3));
                        m.instructions.insert(seed);
                        if (vanilla) for (AbstractInsnNode op : m.instructions.toArray()) {
                            if (!(op instanceof MethodInsnNode)) continue;
                            MethodInsnNode target=(MethodInsnNode)op;
                            // The complete, spawn-initialized overworld is available here.
                            if (target.owner.equals("oo") && target.name.equals("a") && target.desc.equals("(Lamx;)V")) {
                                InsnList start=new InsnList();
                                start.add(new VarInsnNode(Opcodes.ALOAD,0));
                                start.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"SeedAgent","serve","(Ljava/lang/Object;)V",false));
                                m.instructions.insert(op,start);
                            }
                        }
                    }
                    if (network && !(m.desc.equals("(Ljava/net/InetAddress;I)V") && Arrays.asList("a","func_151265_a","addLanEndpoint").contains(m.name))) continue;
                    if (!network && !m.desc.equals("()V")) continue;
                    if (network || Arrays.asList("l","func_71222_d","initialWorldChunkLoad").contains(m.name)) {
                        m.instructions.clear();
                        m.tryCatchBlocks.clear();
                        if (m.localVariables != null) m.localVariables.clear();
                        m.instructions.add(new InsnNode(Opcodes.RETURN));
                    }
                    if (Arrays.asList("D","func_71190_q","updateTimeLightAndEntities").contains(m.name)) {
                        InsnList call = new InsnList();
                        call.add(new VarInsnNode(Opcodes.ALOAD,0));
                        call.add(new MethodInsnNode(Opcodes.INVOKESTATIC,"SeedAgent","serve","(Ljava/lang/Object;)V",false));
                        m.instructions.insert(call);
                    }
                }
                ClassWriter out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
                server.accept(out);
                return out.toByteArray();
            }
        });
    }
    public static long worldSeed() throws IOException,InterruptedException {
        if(!Files.exists(exchange.resolve("prepare-world")))return Long.parseLong(System.getProperty("atlas.seed"));
        Path request=exchange.resolve("world-seed");
        System.out.println("ATLAS_SEED_GATE");
        while(!Files.exists(request))Thread.sleep(20);
        return Long.parseLong(new String(Files.readAllBytes(request),"US-ASCII").trim());
    }
    private static Method method(Class<?> owner, String obf, String srg, Class<?>... args) throws Exception {
        try { return owner.getMethod(srg,args); }
        catch (NoSuchMethodException ignored) { return owner.getMethod(obf,args); }
    }
    private static String materialKey(Object state,Object meta){
        String text=state.toString();
        int start=text.indexOf('[');
        if(start<0)return text+" "+meta;
        String key=text.substring(0,start)+" "+meta;
        return Boolean.getBoolean("atlas.publicAssets")?key+" "+text.substring(start+1,text.length()-1):key;
    }
    private static void chunk(Object world, int cx, int cz) throws Exception {
        Method provide = method(world.getClass(),"a","func_72964_e",int.class,int.class);
        // Population may decorate across a boundary. Give the provider neighboring chunks.
        for (int z=cz-1;z<=cz+1;z++) for(int x=cx-1;x<=cx+1;x++) provide.invoke(world,x,z);
        Object chunk = provide.invoke(world,cx,cz);
        Method stateAt = method(chunk.getClass(),"a","func_186032_a",int.class,int.class,int.class);
        Method getBlock = method(stateAt.getReturnType(),"u","func_177230_c");
        Method getMeta = method(getBlock.getReturnType(),"e","func_176201_c",stateAt.getReturnType());
        IdentityHashMap<Object,Integer> ids = new IdentityHashMap<>();
        ArrayList<String> palette = new ArrayList<>();
        byte[] biomes = (byte[])method(chunk.getClass(),"l","func_76605_m").invoke(chunk);
        int[] heights = (int[])method(chunk.getClass(),"r","func_177445_q").invoke(chunk);
        int top=0;
        for(int height:heights) top=Math.max(top,height);
        // HeightMap ignores transparent models. Inspect the whole column above it too.
        short[] states = new short[65536];
        Object[] sections=(Object[])method(chunk.getClass(),"h","func_76587_i").invoke(chunk);
        for(int y=0;y<256;y++) if(sections[y>>4]!=null) for(int z=0;z<16;z++) for(int x=0;x<16;x++) {
            Object state = stateAt.invoke(chunk,x,y,z);
            Integer id=ids.get(state);
            if(id==null) {
                String block=state.toString().split("\\[",2)[0];
                if(block.equals("minecraft:air")) id=0;
                else {
                    palette.add(materialKey(state,getMeta.invoke(getBlock.invoke(state),state)));
                    id=palette.size();
                }
                ids.put(state,id);
            }
            states[y*256+z*16+x]=id.shortValue();
            if(id!=0)top=Math.max(top,y+1);
        }
        try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(exchange.resolve("draft")))))) {
            out.writeInt(cx);out.writeInt(cz);out.writeShort(top);out.writeShort(palette.size());
            for(String key:palette)out.writeUTF(key);
            out.write(biomes);
            for(int i=0;i<top*256;i++)out.writeShort(states[i]);
        }
        Files.move(exchange.resolve("draft"),exchange.resolve("chunk.gz"),StandardCopyOption.REPLACE_EXISTING);
        System.out.println("ATLAS_CHUNK "+cx+" "+cz);
    }
    // Sample the unpopulated generator directly. Generated sample chunks never enter
    // the world's chunk provider cache. Each tile includes a shared east/south edge.
    private static void sample(Object world,int tileX,int tileZ,int step) throws Exception {
        if(step<4 || step>128 || (step & (step-1))!=0)throw new IOException("Invalid sample spacing");
        Object provider=method(world.getClass(),"r","getChunkProvider").invoke(world);
        Field field=provider.getClass().getDeclaredField("c");
        field.setAccessible(true);
        Object generator=field.get(provider);
        Method generate=method(field.getType(),"a","generateChunk",int.class,int.class);
        Map<Long,Object> chunks=new HashMap<>();
        try(DataOutputStream out=new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(exchange.resolve("sample.gz"))))){
            out.writeInt(tileX);out.writeInt(tileZ);out.writeInt(step);
            for(int z=0;z<=8;z++)for(int x=0;x<=8;x++){
                int wx=(tileX*8+x)*step,wz=(tileZ*8+z)*step;
                int cx=wx>>4,cz=wz>>4;
                long key=((long)cx<<32)^(cz&0xffffffffL);
                Object c=chunks.get(key);
                if(c==null){c=generate.invoke(generator,cx,cz);chunks.put(key,c);}
                Method stateAt=method(c.getClass(),"a","func_186032_a",int.class,int.class,int.class);
                int column=(wz&15)*16+(wx&15);
                int y=Math.min(255,((int[])method(c.getClass(),"r","func_177445_q").invoke(c))[column]-1);
                Object state=stateAt.invoke(c,wx&15,Math.max(0,y),wz&15);
                Method block=method(stateAt.getReturnType(),"u","func_177230_c");
                Method meta=method(block.getReturnType(),"e","func_176201_c",stateAt.getReturnType());
                out.writeByte(Math.max(0,y));out.writeByte(((byte[])method(c.getClass(),"l","func_76605_m").invoke(c))[column]);
                out.writeUTF(materialKey(state,meta.invoke(block.invoke(state),state)));
            }
        }
        System.out.println("ATLAS_SAMPLE "+tileX+" "+tileZ);
    }
    public static void serve(Object server) {
        try {
            Object world=method(server.getClass(),"a","func_71218_a",int.class).invoke(server,0);
            System.out.println("ATLAS_READY");
            for(;;) {
                Path request=exchange.resolve("request");
                if(!Files.exists(request)){Thread.sleep(50);continue;}
                String[] parts=new String(Files.readAllBytes(request),"US-ASCII").trim().split(" ");
                Files.delete(request);
                int x=Integer.parseInt(parts[0]),z=Integer.parseInt(parts[1]);
                if(parts.length==3)sample(world,x,z,Integer.parseInt(parts[2]));
                else chunk(world,x,z);
            }
        }catch(Throwable error){error.printStackTrace();System.out.println("ATLAS_FAILED "+error);Runtime.getRuntime().halt(2);}
    }
}
