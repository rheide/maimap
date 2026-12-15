package local.maimap.engine;

import java.io.IOException;
import java.util.*;
import local.maimap.engine.Structures.Point;
import local.maimap.engine.WorldSource.*;

/** Evidence in saved terrain only. Never request a chunk from Minecraft. */
final class StructureEvidence {
    static String kind(Point p){
        return (p.subtype==null?p.type:p.subtype).replace("minecraft:","").toLowerCase(Locale.ROOT);
    }
    static boolean ring(Set<Long> frames,int x,int z){
        for(int i=-1;i<=1;i++)for(int s=-2;s<=2;s+=4)
            if(!frames.contains(ArchiveUpdates.key(x+i,z+s))||!frames.contains(ArchiveUpdates.key(x+s,z+i)))return false;
        return true;
    }
    static boolean check(WorldSource world,Point p)throws IOException{
        String type=kind(p);
        if(type.startsWith("village_"))type="village";
        if(type.equals("mineshaft_mesa"))type="mineshaft";
        boolean portal=type.equals("stronghold"),hut=type.equals("witch_hut")||type.equals("swamp_hut");
        int x=p.sampleX,z=p.sampleZ,r=portal?10:hut||type.equals("igloo")?12:8;
        Map<Integer,Set<Long>> frames=new HashMap<>();
        int wood=0,stone=0,glass=0,bed=0,table=0,furnace=0,clay=0,stairs=0,tnt=0;
        int cauldron=0,pot=0,prism=0,wire=0,trap=0,web=0,rail=0,fence=0,dark=0,door=0;
        int ax=x,az=z;
        for(int cx=(x-r)>>4;cx<=(x+r)>>4;cx++)for(int cz=(z-r)>>4;cz<=(z+r)>>4;cz++){
            Chunk c=world.read(cx,cz);
            if(c==null)continue;
            for(Map.Entry<Integer,Section> entry:c.sections.entrySet()){
                int base=entry.getKey()*16;
                if(portal&&(base>p.sampleY+9||base+15<p.sampleY-9))continue;
                State[] blocks=entry.getValue().blocks;
                for(int i=0;i<4096;i++){
                    State s=blocks[i];if(s==null)continue;
                    int a=cx*16+(i&15),b=base+(i>>8),d=cz*16+((i>>4)&15);
                    if(Math.abs(a-x)>r||Math.abs(d-z)>r)continue;
                    if(portal){
                        if(s.name.equals("minecraft:end_portal_frame")){
                            Set<Long> layer=frames.computeIfAbsent(b,k->new HashSet<>());
                            layer.add(ArchiveUpdates.key(a,d));
                            if(layer.size()>=12)for(int j=-1;j<=1;j++)for(int k=-2;k<=2;k+=4){
                                if(ring(layer,a+j,d+k)){p.x=a+j;p.y=b;p.z=d+k;return true;}
                                if(ring(layer,a+k,d+j)){p.x=a+k;p.y=b;p.z=d+j;return true;}
                            }
                        }
                        continue;
                    }
                    if(type.equals("mineshaft")&&Math.abs(b-p.sampleY)>12)continue;
                    String n=s.name;
                    if(!n.startsWith("minecraft:"))continue;
                    switch(n.substring(10)){
                        case "cauldron":cauldron++;if(hut){ax=a;az=d;}break;
                        case "flower_pot":pot++;break;
                        case "bed":case "red_bed":case "white_bed":bed++;if(type.equals("igloo")){ax=a;az=d;}break;
                        case "crafting_table":table++;break;
                        case "furnace":furnace++;break;
                        case "tnt":tnt++;break;
                        case "sandstone_stairs":stairs++;break;
                        case "stained_hardened_clay":case "orange_terracotta":clay++;break;
                        case "redstone_wire":wire++;break;
                        case "dispenser":case "tripwire_hook":trap++;break;
                        case "prismarine":case "prismarine_bricks":case "dark_prismarine":prism++;break;
                        case "glass_pane":case "glass":glass++;break;
                        case "cobblestone":case "mossy_cobblestone":stone++;break;
                        case "web":case "cobweb":web++;break;
                        case "rail":rail++;break;
                        default:
                            if(n.endsWith("_planks")){wood++;if(n.contains("dark_oak"))dark++;}
                            else if(n.endsWith("_fence")||n.equals("minecraft:fence"))fence++;
                            else if(n.endsWith("_door"))door++;
                    }
                }
            }
        }
        boolean ok;
        switch(type){
            case "witch_hut":case "swamp_hut":ok=cauldron>0&&(pot+table>0);break;
            case "igloo":ok=bed>=2&&table>0&&furnace>0;break;
            case "desert_pyramid":ok=tnt>=8||stairs>=10&&clay>=20;break;
            case "jungle_pyramid":case "jungle_temple":ok=stone>=32&&wire>0&&trap>0;break;
            case "monument":ok=prism>=32;break;
            case "village":ok=(wood+stone>=16)&&(door+glass+bed>0);break;
            case "mansion":ok=dark>=64&&glass+wood-dark+door>0;break;
            case "mineshaft":return wood>=6&&fence>=2&&rail+web>0;
            default:return false;
        }
        if(!ok)return false;
        Chunk surface=world.read(ax>>4,az>>4);
        if(surface==null)return false;
        int top=surface.roof[(az&15)*16+(ax&15)];
        if(top==Integer.MIN_VALUE)return false;
        p.x=ax;p.z=az;p.y=top;
        return true;
    }
}
