package local.maimap.engine;

import java.util.*;
import static local.maimap.engine.IO.*;

public class PregenTest {
    public static void main(String[] args)throws Exception{
        Tile saved=new Tile(-1,0,4,1);
        saved.covered[1]=saved.covered[2]=true;
        saved.face(1,90,0,2,33,0);
        Tile predicted=new Tile(-2,0,6,1);
        for(int x=0;x<6;x++){
            predicted.covered[x]=true;
            predicted.face(x,60,0,2,42,0);
        }
        Predictions.fill(saved,predicted);
        Predictions.fill(saved,predicted);
        if(saved.rows.size()!=3||saved.heights[0]!=60||saved.heights[1]!=90||
            saved.heights[2]!=Integer.MIN_VALUE||saved.heights[3]!=60)
            throw new AssertionError("Saved blocks and air must override overlapping predictions");
        saved.predicted=true;
        if(!str(saved.metadata(),"coverage","").equals("full"))throw new AssertionError("Coverage");
        saved.covered[2]=false;
        BitSet mask=BitSet.valueOf(Base64.getDecoder().decode(str(saved.metadata(),"coverage","")));
        if(mask.cardinality()!=3||mask.get(2))throw new AssertionError("Partial coverage");

        List<int[]> parts=ArchiveUpdates.subtract(Collections.singletonList(new int[]{-3,-3,3,3}),
            obj("x",-1,"z",-2,"width",3,"depth",4));
        Set<Long> seen=new HashSet<>();
        for(int[] r:parts)for(int x=r[0];x<r[2];x++)for(int z=r[1];z<r[3];z++)
            if(x>=-1&&x<2&&z>=-2&&z<2||!seen.add(ArchiveUpdates.key(x,z)))
                throw new AssertionError("Overlapping archive coverage");
        if(seen.size()!=24)throw new AssertionError("Lost archive columns");
        try{
            Pregen.number("3",1,2);
            throw new AssertionError("Excess workers");
        }catch(IllegalArgumentException expected){}
        System.out.println("Pregen merge and worker limit checks passed");
    }
}
