package local.maimap.engine;

import com.sun.net.httpserver.*;
import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static local.maimap.engine.IO.*;

/** Serve published files only. There is deliberately no generation endpoint. */
final class Web implements AutoCloseable {
    static final String DATE="\\d{4}-\\d\\d-\\d\\dT\\d\\d-\\d\\d-\\d\\dZ";
    static final String ASSET="(?:(?:lod-\\d+|models|sprites|structure)-[0-9a-f]{64}\\.bin|(?:catalog|live)-[0-9a-f]{64}\\.json)\\.gz";
    final Path site,bridge,history;
    final Biomes biomes;
    final BrowserCache browserCache;
    LiveIndex.Batch geometryBatch(String names)throws IOException{
        if(names.length()>1040||!names.matches("[a-f0-9]{64}(-[a-f0-9]{64}){0,15}"))return null;
        String[] keys=names.split("-");
        byte[][] files=new byte[keys.length][];
        int[] ends=new int[keys.length];
        long length=4L*keys.length;
        for(int i=0;i<keys.length;i++){
            files[i]=browserCache.get(keys[i],-1,(int)Math.min(8388608,16777216-length));
            if(files[i]==null)return null;
            length+=files[i].length;ends[i]=(int)length;
        }
        return new LiveIndex.Batch(new Path[files.length],files,ends);
    }
    final Properties config;
    Closeable secure;
    final LiveIndex liveIndex;
    final MeshCache meshCache;
    final GeometryCache geometry;
    final LegacyRegions legacy=new LegacyRegions();
    final List<HttpServer> servers=new ArrayList<>();
    final ExecutorService pool=new ThreadPoolExecutor(4,4,0,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(64),new ThreadPoolExecutor.CallerRunsPolicy());
    volatile String status="Waiting for saved terrain";
    Web(Path site,Path bridge,Properties config){
        this.site=site;this.bridge=bridge;this.config=config;
        biomes=new Biomes(config);
        history=site.resolve("snapshots");liveIndex=new LiveIndex(site);
        browserCache=new BrowserCache(site,config);meshCache=new MeshCache(browserCache,config);
        liveIndex.serveParts=meshCache.limit>0;geometry=new GeometryCache(browserCache,config,liveIndex);
    }
    // Resolve once so both listeners bind exactly the addresses checked here.
    final List<InetAddress> addresses=new ArrayList<>();
    void checkAddresses()throws IOException{
        boolean remote=false;
        for(String name:config.getProperty("bind","127.0.0.1").split(",",-1)){
            if(name.trim().isEmpty())throw new IOException("Missing bind address");
            InetAddress address=InetAddress.getByName(name.trim());
            remote|=!address.isLoopbackAddress();
            addresses.add(address);
        }
        if(remote){
            if(!Boolean.parseBoolean(config.getProperty("allowRemote","false")))
                throw new IOException("Non-loopback bind requires allowRemote=true. MaiMap has no login. Prefer a local authenticated proxy.");
            System.err.println("[MaiMap] WARNING: No viewer authentication. Restrict network access to trusted users. Terrain, pins and history can be visible.");
        }
    }
    void start()throws IOException{
        if(!Boolean.parseBoolean(config.getProperty("webEnabled","true")))return;
        checkAddresses();
        browserCache.start();geometry.start();
        boolean plain=Boolean.parseBoolean(config.getProperty("httpEnabled","true"));
        if(Boolean.parseBoolean(config.getProperty("httpsEnabled","false"))){
            // Export-only tools compile the core without the optional transport.
            try{
                secure=(Closeable)Class.forName("local.maimap.engine.Http2Server").getConstructor(Web.class).newInstance(this);
            }catch(ReflectiveOperationException|LinkageError failure){
                Throwable cause=failure.getCause()==null?failure:failure.getCause();
                if(!plain)throw new IOException("HTTPS unavailable",cause);
                System.err.println("[MaiMap] HTTPS unavailable, check httpsCert, httpsKey and httpsPort");
                cause.printStackTrace();
            }
        }
        if(!plain)return;
        // Set before the JDK HTTP server initializes. A delayed ACK on a
        // small split header/body response can otherwise stall every tile batch.
        if(System.getProperty("sun.net.httpserver.nodelay")==null)
            System.setProperty("sun.net.httpserver.nodelay","true");
        int port=Integer.parseInt(config.getProperty("port","8139"));
        for(InetAddress address:addresses){
            HttpServer server=HttpServer.create(new InetSocketAddress(address,port),64);
            servers.add(server);
            server.createContext("/",this::handle);
            server.setExecutor(pool);server.start();
            String host=server.getAddress().getHostString();
            if(host.contains(":"))host="["+host+"]";
            System.out.println("[MaiMap] Listening on http://"+host+":"+server.getAddress().getPort()+"/");
        }
    }
    List<String> dates()throws IOException{
        List<String> result=new ArrayList<>();
        if(Files.isDirectory(history))try(DirectoryStream<Path> paths=Files.newDirectoryStream(history)){
            for(Path path:paths){
                String name=path.getFileName().toString();
                if(name.matches(DATE+"\\.json\\.gz"))result.add(name.substring(0,20));
            }
        }
        Timeline.dates(history,result);
        Collections.sort(result);return result;
    }
    JsonObject clock(){
        try{
            JsonObject c=parse(text(Files.readAllBytes(bridge.resolve("clock-"+config.getProperty("dimensionClock","0")+".json"))));
            long age=System.currentTimeMillis()-c.get("sampledAt").getAsLong();
            if(age>=-1000&&age<=30000){
                c.addProperty("connected",true);c.addProperty("ageMs",Math.max(0,age));return c;
            }
        }catch(IOException|RuntimeException ignored){}
        return obj("connected",false);
    }
    long checked;
    JsonObject sample;
    synchronized JsonObject players(){
        String feed=config.getProperty("playersUrl","");
        long now=System.currentTimeMillis();
        if(feed.isEmpty())return obj("enabled",false,"players",new JsonArray());
        if(sample!=null&&now-checked<1500)return sample;
        checked=now;
        try{
            URL url=new URL(feed.replace("{time}",""+now));
            HttpURLConnection conn=(HttpURLConnection)url.openConnection();
            conn.setReadTimeout(2000);conn.setConnectTimeout(2000);
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            try(InputStream in=conn.getInputStream()){
                int n;byte[] buf=new byte[8192];
                while((n=in.read(buf))!=-1){
                    if(out.size()+n>4194304)throw new IOException("Feed too large");
                    out.write(buf,0,n);
                }
            }
            JsonArray players=new JsonArray();
            for(JsonElement e:parse(text(out.toByteArray())).getAsJsonArray("players")){
                JsonObject p=e.getAsJsonObject();
                if(!config.getProperty("playersWorld","world").equals(str(p,"world","")))continue;
                players.add(obj("name",str(p,"account",str(p,"name","")),"dimension",0,
                    "x",p.get("x").getAsDouble(),"y",p.get("y").getAsDouble(),"z",p.get("z").getAsDouble()));
            }
            return sample=obj("enabled",true,"connected",true,"players",players);
        }catch(Exception e){return sample=obj("enabled",true,"connected",false,"players",new JsonArray());}
    }
    volatile Dimensions dimensions;
    void handle(HttpExchange req)throws IOException{
        String route=req.getRequestURI().getPath().substring(1);
        Dimensions maps=dimensions;
        if(maps!=null&&route.startsWith("d/")){
            int end=route.indexOf('/',2);
            Web child=end<0?null:maps.lookup(route.substring(2,end));
            if(child==null){try{req.sendResponseHeaders(404,-1);}finally{req.close();}return;}
            child.serve(req,route.substring(end+1));return;
        }
        serve(req,route);
    }
    private void serve(HttpExchange req,String route)throws IOException{
        try{

            boolean head=req.getRequestMethod().equals("HEAD");
            String type="application/json";
            byte[] body=null;
            LiveIndex.Batch batch=null;
            Path file=null;
            int code=200;
            Headers headers=req.getResponseHeaders();
            headers.set("Cache-Control","no-store");
            headers.set("X-Content-Type-Options","nosniff");
            if(!head&&!req.getRequestMethod().equals("GET"))code=404;
            else if(route.equals("dimensions.json"))body=dimensions==null?bytes("[]"):dimensions.menu();
            else if((route.isEmpty()||route.equals("index.html"))&&req.getRequestURI().getRawQuery()!=null&&
                    Arrays.stream(req.getRequestURI().getRawQuery().split("&")).anyMatch(v->v.matches("at="+DATE))){
                type="text/html; charset=utf-8";
                body=bytes(Engine.template().replace("/*DATASET*/","{\"scenes\":[]}"));
            }else if(route.isEmpty()||route.equals("index.html")){
                type="text/html; charset=utf-8";
                file=site.resolve("index.html");
                headers.set("Vary","Accept-Encoding");
                String encoding=req.getRequestHeaders().getFirst("Accept-Encoding");
                if(Files.isRegularFile(file)&&encoding!=null&&encoding.matches("(?i).*(^|[, ])gzip(,| |$).*")){
                    body=liveIndex.page();
                    if(body!=null){file=null;headers.set("Content-Encoding","gzip");}
                }
                if(file!=null&&!Files.isRegularFile(file)){
                    file=null;code=503;
                    body=bytes("<!doctype html><meta http-equiv=refresh content=4><title>MaiMap</title>"+status);
                }
            }else if(route.equals("timeline.json"))body=bytes(JSON.toJson(dates()));
            else if(route.matches("history-region/"+DATE+"/-?[0-9]{1,19}")){
                String[] parts=route.split("/");
                Path old=history.resolve(parts[1]+".json.gz");
                body=Files.isRegularFile(old)?legacy.get(old,parts[1],parts[2]):Timeline.region(history,parts[1],parts[2]);
                type="application/octet-stream";
                if(body==null)code=404;
                else headers.set("Cache-Control","private,max-age=3600");
            }else if(route.matches("timeline/"+DATE)){
                file=history.resolve(route.substring(9)+".json.gz");
                headers.set("Content-Encoding","gzip");
                if(!Files.isRegularFile(file)){
                    if(Timeline.serve(history,route.substring(9),req,head))return;
                }else if("packed=1".equals(req.getRequestURI().getRawQuery())){
                    body=legacy.get(file,route.substring(9),null);
                    if(body!=null)file=null;
                }
            }else if(route.equals("clock.json"))body=bytes(JSON.toJson(clock()));
            else if(route.startsWith("biomes/"))body=biomes.page(route.substring(7));
            else if(route.equals("players.json"))body=bytes(JSON.toJson(players()));
            else if(route.equals("places.json")){
                if(Files.isRegularFile(site.resolve(route),LinkOption.NOFOLLOW_LINKS))file=site.resolve(route);
                else body=bytes("[]");
            }else if(route.equals("structures.json")&&Boolean.parseBoolean(config.getProperty("structureLayers","false"))){
                file=site.resolve("structures.json.gz");
                headers.set("Content-Encoding","gzip");
            }
            else if(route.equals("geometry/view")){
                if(!head)geometry.demand(req.getRequestURI().getRawQuery());
                body=bytes("{}");
            }
            else if(route.equals("geometry/index")){
                body=browserCache.geometryIndex();
                if(body==null)body=bytes("[]");
                else{
                    String tag="\""+hex(hash(body))+"\"";
                    headers.set("ETag",tag);
                    if(tag.equals(req.getRequestHeaders().getFirst("If-None-Match"))){
                        req.sendResponseHeaders(304,-1);return;
                    }
                    headers.set("Content-Encoding","gzip");
                }
            }
            else if(route.startsWith("batch/geometry/")){
                batch=geometryBatch(route.substring(15));
                if(batch==null)code=404;
                else type="application/octet-stream";
            }
            else if(route.equals("live-revision.json"))file=site.resolve(route);
            else if(route.startsWith("batch/")||route.matches("region-[a-f0-9]{64}[.]json[.]gz")){
                if(route.startsWith("batch/"))batch=LiveIndex.plan(site,route,meshCache,liveIndex);
                else body=liveIndex.region(route);
                if(body==null&&batch==null)code=404;
                else{
                    type="application/octet-stream";
                    if(batch==null||batch.cacheable)headers.set("Cache-Control","public,max-age=31536000,immutable");
                }
            }
            else if(route.matches(ASSET)||route.matches("pack-[0-9a-f]{64}[.]bin")){
                file=site.resolve(route);type="application/octet-stream";
                headers.set("Cache-Control","public,max-age=31536000,immutable");
            }else code=404;
            if(file!=null&&!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)){
                body=Published.find(site,route);file=null;
                if(body==null)body=HistoryDetail.restore(history,route);
                if(body==null)code=404;
            }
            if(code==404){req.sendResponseHeaders(code,-1);return;}
            headers.set("Content-Type",type);
            // Open once so the length and contents agree across atomic index replacements.
            try(FileInputStream in=file==null?null:new FileInputStream(file.toFile())){
                long length=batch!=null?batch.length():in==null?body.length:in.getChannel().size();
                headers.set("Content-Length",""+length);
                req.sendResponseHeaders(code,head?-1:length);
                if(!head){
                    OutputStream out=req.getResponseBody();
                    if(batch!=null)batch.write(out);
                    else if(in==null)out.write(body);
                    else{
                        byte[] buf=new byte[32768];int n;
                        while((n=in.read(buf))!=-1)out.write(buf,0,n);
                    }
                }
            }
        }finally{req.close();}
    }
    public void close(){
        if(secure!=null)try{secure.close();}catch(IOException e){System.err.println("[MaiMap] HTTPS shutdown: "+e);}
        for(HttpServer s:servers)s.stop(0);
        pool.shutdownNow();geometry.close();meshCache.close();browserCache.close();Published.close(site);
    }
}
