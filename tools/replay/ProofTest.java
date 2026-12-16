package local.maimap.engine;

import java.nio.file.*;
import java.io.*;
import java.util.zip.*;
import static local.maimap.engine.IO.*;
import java.util.*;
import com.google.gson.*;
import static local.maimap.engine.Anvil.Tag;

/** Proof requires matching geometry and an owner, even if a tile contains many long values. */
public final class ProofTest {
    static void unobservedCube()throws Exception{
        // No prior captures and no shape hints in the registry name.
        String name="example:fixture";
        JsonObject cube=obj("name",name,"kind","cube","source","compatibility");
        JsonObject ordinary=obj("name","example:stone","kind","cube","source","native model");
        JsonObject inset=obj("name","example:alpha","kind","captured","variants",
            JsonParser.parseString("{\"0\":[[0,0,[[0.25,0.25,0.25],[0.75,0.75,0.75]]]]}"));
        byte[] rows=bytes(JSON.toJson(Arrays.asList(Arrays.asList(cube,ordinary,inset),Collections.emptyList())));
        RepairPlan plan=new RepairPlan(null);
        plan.catalog(new ByteArrayInputStream(gzip(buffer(8+rows.length).put(bytes("MC01"))
            .putInt(rows.length).put(rows).array())));
        if(!plan.suspect.get(0)||!plan.substitutes.get(0)||plan.suspect.get(1))
            throw new AssertionError("Unknown compatibility cube escaped audit");
        if(!plan.suspect.get(2))throw new AssertionError("Inset capture escaped audit");
        Path dir=Files.createTempDirectory("multipart"),jar=dir.resolve("models.jar");
        try{
            try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(jar))){
                out.putNextEntry(new ZipEntry("assets/example/blockstates/fixture.json"));
                out.write(bytes("{\"multipart\":[{\"apply\":{\"model\":\"example:frame\"}}]}"));
                out.closeEntry();
            }
            if(!RepairPlan.multipart(dir,new HashSet<>(plan.names)).equals(Collections.singleton(name)))
                throw new AssertionError("Lost multipart blockstate");
        }finally{Files.deleteIfExists(jar);Files.deleteIfExists(dir);}
        if(!AreaPlan.joinSensitive("sample:modern_window"))throw new AssertionError("Window omitted from district replay");
    }
    public static void main(String[] args)throws Exception{
        unobservedCube();
        AssemblyPlan plan=new AssemblyPlan();
        for(int dx=0;dx<15;dx++)for(int dy=0;dy<15;dy++)for(int dz=0;dz<15;dz++){
            Tag t=new Tag();
            t.put("x",160+dx);t.put("y",88+dy);t.put("z",-33+dz);
            t.put("arbitrary",AssemblyPlan.pack(-dx,-dy,-dz));
            plan.visit(t);
        }
        long core=AssemblyPlan.pack(160,88,-33);
        if(plan.groups.size()!=1||plan.groups.get(core).size()!=3374)
            throw new AssertionError("Lost cross-chunk supports");
        if(!RepairPlan.inset(JsonParser.parseString("{\"0\":[[0,0,[[0.25,0.25,0.25],[0.75,0.75,0.75]]]]}").getAsJsonObject())||
            RepairPlan.inset(JsonParser.parseString("{\"0\":[[0,0,[[0.25,0.25,0],[0.75,0.75,1]]]]}").getAsJsonObject()))
            throw new AssertionError("Connection bounds");
        Tag root=new Tag(),fml=new Tag(),registries=new Tag(),registry=new Tag(),entry=new Tag();
        root.put("FML",fml);fml.put("Registries",registries);registries.put("minecraft:blocks",registry);
        entry.put("K","test:owner");entry.put("V",1);registry.put("ids",Collections.singletonList(entry));
        WorldSource.Legacy world=new WorldSource.Legacy(Paths.get("."),root);
        WorldSource.Chunk chunk=new WorldSource.Chunk(null,Collections.emptyList());
        WorldSource.Section section=new WorldSource.Section(new Tag());
        chunk.sections.put(4,section);
        SupportProof proof=new SupportProof(world,Paths.get("."));
        proof.last=ArchiveUpdates.key(2,-1);proof.chunks.put(proof.last,chunk);
        proof.current=new HashMap<>();
        int p=64*256+5*16+5;
        Tag support=new Tag();proof.tiles.put(p,support);
        section.blocks[(p+2)&4095]=world.resolve(16);
        JsonArray row=JsonParser.parseString("["+(p+2)+",\"test:owner\",0,[[1,\"sprite.png\",[[-2,0,0],[1,0,0],[1,1,1],[-2,1,1]]]]]").getAsJsonArray();
        proof.current.put(p+2,row);
        if(proof.linked(2,-1,p,"test:part"))throw new AssertionError("Unlinked model");
        support.put("arbitrary",2L<<38);
        if(!proof.linked(2,-1,p,"test:part"))throw new AssertionError("Relative link");
        support.put("arbitrary",(39L<<38)|(64L<<26)|(-11L&0x3ffffffL));
        if(!proof.linked(2,-1,p,"test:part"))throw new AssertionError("Signed absolute link");
        // Two tiles reserved above the animated geometry. Without an
        // independently observed sibling the empty capture is insufficient.
        int upper=p+512;
        for(int i=0;i<2;i++){
            int q=upper+i;
            Tag t=new Tag();t.put("offset",AssemblyPlan.pack(2-i,-2,0));proof.tiles.put(q,t);
            section.blocks[q&4095]=world.resolve(16);
            proof.current.put(q,JsonParser.parseString("["+q+",\"test:owner\",0,[]]").getAsJsonArray());
            proof.observedEmpty.add("2 -1 "+q+" test:owner 0");
            if(proof.linked(2,-1,upper,"test:owner")!=(i==1))throw new AssertionError("Assembly corroboration");
        }
        row.set(2,new JsonPrimitive(1));
        if(proof.linked(2,-1,upper,"test:owner"))throw new AssertionError("Stale assembly");
        if(proof.linked(2,-1,p,"test:part"))throw new AssertionError("Stale metadata");
        row.set(2,new JsonPrimitive(0));
        support.clear();proof.tiles.put(p+1,support);
        if(!proof.linked(2,-1,p+1,"test:owner")||proof.linked(2,-1,p+1,"test:other"))
            throw new AssertionError("Paired owner identity");
        for(JsonElement v:row.get(3).getAsJsonArray().get(0).getAsJsonArray().get(2).getAsJsonArray())
            v.getAsJsonArray().set(0,new JsonPrimitive(0));
        if(proof.linked(2,-1,p+1,"test:owner"))throw new AssertionError("Non-spanning model");
        System.out.println("Verified paired and linked supports, stale metadata and model bounds");
    }
}
