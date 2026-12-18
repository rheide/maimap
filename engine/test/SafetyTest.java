package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.util.Properties;

public class SafetyTest {
    interface Action {void run()throws Exception;}
    static void rejects(Action action,String message)throws Exception{
        try{action.run();throw new AssertionError("Expected "+message);}
        catch(IOException expected){if(!expected.getMessage().contains(message))throw expected;}
    }
    public static void main(String[] args)throws Exception{
        Properties players=new Properties();
        if(Web.localPlayers(players))throw new AssertionError("Markers defaulted on");
        players.setProperty("playersUrl","http://example.invalid/up/world/world/{time}");
        if(Web.localPlayers(players))throw new AssertionError("Remote player URL accepted");
        players.setProperty("playersUrl","http://127.0.0.1:8123/up/world/world/{time}");
        if(!Web.localPlayers(players))throw new AssertionError("Local feed disabled");
        players.setProperty("localPlayerMarkers","false");
        if(Web.localPlayers(players))throw new AssertionError("Marker opt-out ignored");
        players.setProperty("localPlayerMarkers","true");
        if(!Web.localPlayers(players))throw new AssertionError("Marker opt-in ignored");
        java.net.HttpURLConnection feed=Web.playerConnection(123);
        if(feed.getInstanceFollowRedirects()||!feed.getURL().toString().equals("http://127.0.0.1:8123/up/world/world/123"))
            throw new AssertionError("Player feed must stay local");
        feed.disconnect();
        Path root=Files.createTempDirectory(Paths.get("."),"identity").toRealPath();
        Path site=Files.createDirectory(root.resolve("site")),save=Files.createDirectory(root.resolve("world"));
        rejects(()->SaveIdentity.verify(site,save,null,""),"Missing world seed");
        SaveIdentity.verify(site,save,12L,"");
        SaveIdentity.verify(site,save,12L,"");
        rejects(()->SaveIdentity.verify(site,save,13L,""),"mismatch");
        Files.move(save,root.resolve("old"));
        Files.createDirectory(save);
        rejects(()->SaveIdentity.verify(site,save,12L,""),"mismatch");
        Path old=Files.createDirectory(root.resolve("archive"));
        Path db=MvFiles.live(old);MvFiles.at(db).initialize();
        String approval=SaveIdentity.confirmation(db,SaveIdentity.fingerprint(save,12L));
        rejects(()->SaveIdentity.verify(old,save,12L,"true"),"Unverified");
        rejects(()->SaveIdentity.verify(old,save,13L,approval),"Unverified");
        SaveIdentity.verify(old,save,12L,approval);
        rejects(()->SaveIdentity.verify(old,save,13L,approval),"mismatch");
        Properties p=new Properties();
        try(Web web=new Web(site,root,p)){
            web.checkAddresses();
            if(!web.addresses.get(0).isLoopbackAddress())throw new AssertionError();
        }
        p.setProperty("bind","127.0.0.1,0.0.0.0");
        try(Web web=new Web(site,root,p)){
            rejects(web::start,"allowRemote");
            if(!web.servers.isEmpty())throw new AssertionError();
        }
        p.setProperty("allowRemote","true");
        try(Web web=new Web(site,root,p)){web.checkAddresses();}
        System.out.println("Save identity, scoped migration and listener policy passed");
    }
}
