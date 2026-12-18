package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

/** Only names explicitly published by the map writer are accessible over HTTP.
 * A terrain URL and its scene reference share the very same compressed blob. */
final class Published {
    static Path database(Path site){return MvFiles.live(site);}
    static String put(MvDatabase db,String prefix,byte[] body)throws IOException{
        return put(db,prefix,body,hash(body));
    }
    static String put(MvDatabase db,String prefix,byte[] body,byte[] digest)throws IOException{
        String name=prefix+"-"+hex(digest)+".bin.gz";
        if(db.get("published",name)==null){
            if(db.get("blobs",hex(digest))==null)db.put("blobs",hex(digest),body);
            db.put("published",name,digest);
        }
        return name;
    }
    static void revision(MvDatabase db,String name,byte[] data)throws IOException{
        TreeMap<Long,String> prior=new TreeMap<>();
        db.scan("revisions","",(k,v)->prior.put(Long.parseLong(text(MvFormat.unpack(v,2)[1])),k));
        long seq=prior.isEmpty()?1:Math.addExact(prior.lastKey(),1);
        prior.values().remove(name);
        while(prior.size()>=4)db.put("revisions",prior.pollFirstEntry().getValue(),null);
        db.put("revisions",name,MvFormat.pack(data,bytes(Long.toString(seq))));
    }
    static byte[] read(MvDatabase db,Path site,String name)throws IOException{
        if(!AssetCleanup.ASSET.matcher(name).matches())throw new IOException("Invalid asset name");
        Path path=site.resolve(name);
        if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return Files.readAllBytes(path);
        boolean rev=name.startsWith("live-");
        byte[] ref=db.get(rev?"revisions":"published",name);
        byte[] body=ref==null?null:rev?MvFormat.unpack(ref,2)[0]:db.get("blobs",hex(ref));
        if(body==null)throw new FileNotFoundException(name);
        return body;
    }
    static synchronized void close(Path site){
        for(Path file:new Path[]{MvFiles.live(site),MvFiles.cache(site),MvFiles.history(site.resolve("snapshots"))})
            if(MvFiles.exists(file))MvFiles.at(file).close();
    }
    static byte[] find(Path site,String name)throws IOException{
        if(!AssetCleanup.ASSET.matcher(name).matches())return null;
        Path mv=MvFiles.live(site);
        if(MvFiles.exists(mv))return MvRead.asset(mv,name);
        return null;
    }
    static byte[] read(Path path)throws IOException{
        if(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return Files.readAllBytes(path);
        byte[] b=find(path.getParent(),path.getFileName().toString());
        if(b==null)throw new FileNotFoundException(path.toString());
        return b;
    }
    static void inventory(Path site,Set<String> names)throws IOException{
        Path file=database(site);
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return;
        try(MvFiles.View v=MvFiles.at(file).read()){v.scan("published","",(k,b)->names.add(k));}
    }
}
