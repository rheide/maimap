package local.surfaceatlas;

import com.google.gson.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.nbt.JsonToNBT;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;

/** Optional private-client exporter for rails drawn in a separate OBJ/VBO pass. */
final class RailPaths {
    static void poll(Minecraft mc, Path root) {
        Path request=root.resolve("rail-path-request.json");
        if(mc.world==null || !Files.isRegularFile(request))return;
        try {
            Class<?> tag=Class.forName("cam72cam.mod.serialization.TagCompound");
            Class<?> tile=Class.forName("cam72cam.immersiverailroading.tile.TileRail");
            Class<?> world=Class.forName("cam72cam.mod.world.World");
            Object context=world.getMethod("get",World.class).invoke(null,mc.world);
            Method deserialize=Class.forName("cam72cam.mod.serialization.TagSerializer").getMethod("deserialize",tag,Object.class);
            Class<?> type=Class.forName("cam72cam.immersiverailroading.library.TrackItems");
            List<Object> paths=new ArrayList<>();
            for(JsonElement element:new JsonParser().parse(new String(Files.readAllBytes(request),StandardCharsets.UTF_8)).getAsJsonArray()){
                NBTTagCompound data=JsonToNBT.getTagFromJson(element.toString());
                NBTTagCompound settings=data.getCompoundTag("info").getCompoundTag("settings");
                Enum<?> item=(Enum<?>)type.getEnumConstants()[settings.getInteger("type")];
                if(item.name().equals("SWITCH"))
                    for(Object choice:type.getEnumConstants())if(((Enum<?>)choice).name().equals("STRAIGHT"))settings.setInteger("type",((Enum<?>)choice).ordinal());
                Object t=tile.newInstance();
                deserialize.invoke(null,tag.getConstructor(NBTTagCompound.class).newInstance(data),t);
                Object info=tile.getField("info").get(t);
                Object builder=info.getClass().getMethod("getBuilder",world).invoke(info,context);
                Object position=info.getClass().getField("placementInfo").get(info);
                Object origin=position.getClass().getField("placementPosition").get(position);
                List<Object> segments=new ArrayList<>();
                Class<?> base=Class.forName("cam72cam.immersiverailroading.track.BuilderBase");
                for(Object segment:(List<?>)base.getMethod("getRenderData").invoke(builder)){
                    Class<?> c=segment.getClass();
                    List<Object> row=new ArrayList<>();
                    for(String axis:new String[]{"x","y","z"})
                        row.add(c.getField(axis).getDouble(segment)+origin.getClass().getField(axis).getDouble(origin));
                    for(String field:new String[]{"yaw","pitch","length","groups"})row.add(c.getField(field).get(segment));
                    segments.add(row);
                }
                paths.add(segments);
            }
            Files.write(root.resolve("rail-path-result.tmp"),new Gson().toJson(paths).getBytes(StandardCharsets.UTF_8));
            Files.move(root.resolve("rail-path-result.tmp"),root.resolve("rail-path-result.json"),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        } catch(Exception ex){
            ex.printStackTrace();
            try{Files.write(root.resolve("rail-path-result.json"),new Gson().toJson(ex.toString()).getBytes(StandardCharsets.UTF_8));}catch(Exception ignored){}
        } finally{try{Files.delete(request);}catch(Exception ignored){}}
    }
}
