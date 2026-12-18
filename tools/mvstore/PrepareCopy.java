package local.maimap.engine;
import java.nio.file.*;
import java.sql.*;
/** Run the release migration ONLY on an offline, disposable clone. */
public class PrepareCopy {
    public static void main(String[] args)throws Exception{
        if(args.length!=2||!args[0].equals("--disposable-copy"))throw new IllegalArgumentException("--disposable-copy PATH");
        Path root=Paths.get(args[1]).toRealPath();
        prepare(root.resolve("overworld"));
        if(!Files.isDirectory(root.resolve("overworld-dimensions")))return;
        try(DirectoryStream<Path> dims=Files.newDirectoryStream(root.resolve("overworld-dimensions"),"*.sqlite")){
            for(Path db:dims)if(!db.toString().endsWith("-cache.sqlite"))prepare(Paths.get(db.toString().replaceFirst("[.]sqlite$","")));
        }
    }
    static void prepare(Path site)throws Exception{
        MapMigration.run(site);
        if(!MapStore.visible(site))throw new IllegalStateException("Unpublished "+site);
        System.out.println("Prepared "+site.getFileName());
    }
}
