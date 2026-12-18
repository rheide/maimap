package local.maimap.engine;
/** Standalone viewer without a parent process. */
public final class MvReader {
    public static void main(String[] args)throws Exception{
        if(args.length>0&&(args[0].equals("--export")||args[0].equals("--screenshot"))){Engine.main(args);return;}
        if(args.length<1)throw new IllegalArgumentException("Supply the map data directory and optional port");
        Engine app=new Engine(new String[]{"dataDir="+args[0],"readOnly=true","structureLayers=true","geometryCacheMiB=256","bind=127.0.0.1","port="+(args.length>1?Integer.parseInt(args[1]):"8139")});
        if(!MvFiles.exists(MvFiles.live(app.site)))throw new IllegalArgumentException("Missing MV map");
        Runtime.getRuntime().addShutdownHook(new Thread(app.stop::countDown));
        app.run();
    }
}
