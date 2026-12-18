package local.maimap.engine;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;

/** The JDK HTTP exchange API cannot upgrade sockets. Only inspect the prefix
 * of the first request. Forward ordinary HTTP unchanged to a loopback JDK
 * listener, including keep-alive. TLS terminates once, at this listener. */
final class StreamHost implements AutoCloseable {
    private static final String PREFIX="GET /_maimap/";
    private final Web root;
    private final ServerSocket listener;
    private final InetSocketAddress backend;
    private final Set<Socket> open=ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers=new ThreadPoolExecutor(0,96,15,TimeUnit.SECONDS,
        new SynchronousQueue<>(),r->{Thread t=new Thread(r,"MaiMap transport");t.setDaemon(true);return t;});
    private final Semaphore sessions=new Semaphore(16);
    private final boolean secure;

    StreamHost(Web root,InetSocketAddress bind,InetSocketAddress backend,SSLContext tls)throws IOException{
        this.root=root;this.backend=backend;secure=tls!=null;
        listener=secure?tls.getServerSocketFactory().createServerSocket():new ServerSocket();
        try{
            listener.bind(bind,64);
            Thread thread=new Thread(this::accept,"MaiMap accept");
            thread.setDaemon(true);thread.start();
        }catch(Throwable ex){listener.close();throw ex;}
    }
    int port(){return listener.getLocalPort();}
    private void accept(){
        while(!listener.isClosed())try{
            Socket client=listener.accept();
            open.add(client);
            try{workers.execute(()->serve(client));}
            catch(RejectedExecutionException full){drop(client);}
        }catch(IOException e){
            if(!listener.isClosed())System.err.println("[MaiMap] Transport accept: "+e);
            return;
        }
    }
    private void drop(Socket socket){
        try{socket.close();}catch(IOException ignored){}
        open.remove(socket);
    }
    private void serve(Socket client){
        try{
            client.setTcpNoDelay(true);client.setSoTimeout(10000);
            InputStream in=new BufferedInputStream(client.getInputStream(),16384);
            in.mark(PREFIX.length()+1);
            for(int i=0;i<PREFIX.length();i++)if(in.read()!=PREFIX.charAt(i)){
                in.reset();
                forward(client,in);return;
            }
            if(!sessions.tryAcquire())return;
            try{
                Web site=upgrade(in,client.getOutputStream());
                if(site==null)return;
                client.setSoTimeout(75000);
                client.setSendBufferSize(131072);
                new TileStream(site,client,in).run(workers);
            }finally{sessions.release();}
        }catch(IOException|RejectedExecutionException disconnected){
            // A navigation or cancellation can close either half first.
        }finally{drop(client);}
    }
    private void forward(Socket client,InputStream in)throws IOException{
        Socket http=new Socket();
        open.add(http);
        try{
            http.setTcpNoDelay(true);http.connect(backend,3000);
            client.setSoTimeout(90000);
            workers.execute(()->{
                try{copy(http.getInputStream(),client.getOutputStream());}
                catch(IOException ignored){}
                finally{drop(client);drop(http);}
            });
            copy(in,http.getOutputStream());
        }finally{drop(http);}
    }
    private static void copy(InputStream in,OutputStream out)throws IOException{
        byte[] block=new byte[32768];
        for(int n;(n=in.read(block))!=-1;)out.write(block,0,n);
    }
    private Web upgrade(InputStream in,OutputStream out)throws IOException{
        StringBuilder header=new StringBuilder();
        while(header.length()<8192){
            int c=in.read();
            if(c<0||c>126||(c<32&&c!=13&&c!=10))return null;
            header.append((char)c);
            int n=header.length();
            if(c==10&&n>=4&&header.substring(n-4).equals("\r\n\r\n"))break;
        }
        String[] lines=header.toString().split("\r\n");
        if(header.length()>=8192||lines.length<2||!lines[0].matches("[a-zA-Z0-9_-]{1,96} HTTP/1[.]1"))return null;
        String dimension=lines[0].split(" ")[0];
        Map<String,String> fields=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for(int i=1;i<lines.length;i++){
            int split=lines[i].indexOf(':');
            if(split<1||fields.put(lines[i].substring(0,split),lines[i].substring(split+1).trim())!=null)return null;
        }
        String key=fields.getOrDefault("Sec-WebSocket-Key","");
        String host=fields.get("Host"),origin=fields.get("Origin");
        if(host==null||!((secure?"https://":"http://")+host).equalsIgnoreCase(origin)||
            !"websocket".equalsIgnoreCase(fields.get("Upgrade"))||
            !Arrays.asList(fields.getOrDefault("Connection","").toLowerCase(Locale.ROOT).split(", *")).contains("upgrade")||
            !"13".equals(fields.get("Sec-WebSocket-Version"))||!"maimap.v1".equals(fields.get("Sec-WebSocket-Protocol"))||
            fields.containsKey("Content-Length")||fields.containsKey("Transfer-Encoding")||
            !key.matches("[a-zA-Z0-9+/]{22}=="))return null;
        Web site=dimension.equals("_")?root:root.dimensions==null?null:root.dimensions.lookup(dimension);
        if(site==null)return null;
        String accept;
        try{
            accept=Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(
                (key+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
        }catch(java.security.NoSuchAlgorithmException e){throw new IOException(e);}
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"+
            "Sec-WebSocket-Protocol: maimap.v1\r\nSec-WebSocket-Accept: "+accept+"\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        return site;
    }
    public void close(){
        try{listener.close();}catch(IOException ignored){}
        workers.shutdownNow();
        for(Socket socket:open)drop(socket);
    }
}
