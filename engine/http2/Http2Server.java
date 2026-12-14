package local.maimap.engine;

import com.sun.net.httpserver.*;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.*;
import io.netty.handler.ssl.*;
import io.netty.handler.timeout.ReadTimeoutHandler;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Optional TLS listener, isolated in the map process. Handles only the HTTP/2
 * stream transport. Both transports use Web's identical read-only routes. */
public final class Http2Server implements Closeable {
    final Web web;
    final EventLoopGroup loop=new NioEventLoopGroup(2);
    final ThreadPoolExecutor requests=new ThreadPoolExecutor(4,4,0,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(128),new ThreadPoolExecutor.AbortPolicy());
    final List<Channel> sockets=new ArrayList<>();

    public Http2Server(Web web)throws IOException{
        this.web=web;
        try{
            Properties p=web.config;
            Path server=Paths.get(p.getProperty("server","."));
            File cert=server.resolve(p.getProperty("httpsCert","")).toFile();
            File key=server.resolve(p.getProperty("httpsKey","")).toFile();
            if(!cert.isFile()||!key.isFile())throw new IOException("Set httpsCert and httpsKey to PEM files");
            SslContext tls=SslContextBuilder.forServer(cert,key).sslProvider(SslProvider.JDK)
                .protocols("TLSv1.3","TLSv1.2")
                .applicationProtocolConfig(new ApplicationProtocolConfig(ApplicationProtocolConfig.Protocol.ALPN,
                    ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE,
                    ApplicationProtocolConfig.SelectedListenerFailureBehavior.FATAL_ALERT,"h2")).build();
            ServerBootstrap b=new ServerBootstrap().group(loop).channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY,true)
                .childHandler(new ChannelInitializer<Channel>(){
                    protected void initChannel(Channel ch){
                        ch.pipeline().addLast(tls.newHandler(ch.alloc()),new ReadTimeoutHandler(90),
                            new ApplicationProtocolNegotiationHandler(""){
                                protected void configurePipeline(ChannelHandlerContext ctx,String proto){
                                    if(!"h2".equals(proto)){ctx.close();return;}
                                    Http2Settings settings=new Http2Settings().maxConcurrentStreams(64).maxHeaderListSize(16384);
                                    ctx.pipeline().addLast(Http2FrameCodecBuilder.forServer().initialSettings(settings).build(),
                                        new Http2MultiplexHandler(new ChannelInitializer<Channel>(){
                                            protected void initChannel(Channel stream){stream.pipeline().addLast(new Request());}
                                        }));
                                }
                            });
                    }
                });
            int port=Integer.parseInt(p.getProperty("httpsPort","8140"));
            for(String address:p.getProperty("bind","127.0.0.1").split(",",-1)){
                if(address.trim().isEmpty())throw new IOException("Missing bind address");
                Channel c=b.bind(address.trim(),port).syncUninterruptibly().channel();
                sockets.add(c);
                InetSocketAddress a=(InetSocketAddress)c.localAddress();
                String host=a.getHostString();
                System.out.println("[MaiMap] Listening on https://"+(host.contains(":")?"["+host+"]":host)+":"+a.getPort()+"/ (HTTP/2)");
            }
        }catch(Exception|LinkageError e){
            close();
            throw new IOException("Cannot start HTTP/2 listener",e);
        }
    }
    public void close(){
        for(Channel c:sockets)c.close();
        requests.shutdownNow();
        loop.shutdownGracefully(0,2,TimeUnit.SECONDS).syncUninterruptibly();
    }
    final class Request extends SimpleChannelInboundHandler<Http2StreamFrame>{
        boolean received;
        protected void channelRead0(ChannelHandlerContext ctx,Http2StreamFrame frame){
            if(received||!(frame instanceof Http2HeadersFrame)||!((Http2HeadersFrame)frame).isEndStream()){
                ctx.close();return;
            }
            received=true;
            Http2Headers h=((Http2HeadersFrame)frame).headers();
            if(h.path()==null||h.method()==null){ctx.close();return;}
            try{
                Exchange x=new Exchange(ctx,h);
                requests.execute(()->{
                    if(!ctx.channel().isActive())return;
                    try{web.handle(x);}catch(IOException e){ctx.close();}
                    catch(RuntimeException e){ctx.close();System.err.println("[MaiMap] HTTP/2 request failed: "+e);}
                });
            }catch(RejectedExecutionException busy){
                ctx.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers().status("503"),true));
            }catch(IllegalArgumentException malformed){
                ctx.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers().status("400"),true));
            }
        }
        public void exceptionCaught(ChannelHandlerContext ctx,Throwable error){ctx.close();}
    }

    // The publisher and disk readers must never block Netty's event loops.
    // Pipeline short writes without blocking once per frame. Bound each
    // producer to 256 KiB and 32 frames behind HTTP/2 flow control.
    static final class Exchange extends HttpExchange {
        final ChannelHandlerContext ctx;
        final URI uri;
        final String method;
        final Headers request=new Headers(),response=new Headers();
        int status=-1;
        boolean ended;
        final OutputStream body=new OutputStream(){
            public void write(int b)throws IOException{write(new byte[]{(byte)b});}
            public void write(byte[] b,int off,int len)throws IOException{
                if(ended)throw new EOFException();
                while(len>0){
                    int n=Math.min(len,65536);
                    send(new DefaultHttp2DataFrame(Unpooled.copiedBuffer(b,off,n),false));
                    off+=n;len-=n;
                }
            }
        };
        Exchange(ChannelHandlerContext ctx,Http2Headers h){
            this.ctx=ctx;uri=URI.create(h.path().toString());method=h.method().toString();
            if(uri.isAbsolute()||uri.getRawAuthority()!=null||!uri.getPath().startsWith("/"))throw new IllegalArgumentException();
            for(Map.Entry<CharSequence,CharSequence> e:h)if(e.getKey().charAt(0)!=':')
                request.add(e.getKey().toString(),e.getValue().toString());
        }
        ChannelFuture tail;
        int queued,frames;
        void send(Object frame)throws IOException{
            if(frame instanceof Http2DataFrame)queued+=((Http2DataFrame)frame).content().readableBytes();
            tail=ctx.writeAndFlush(frame);
            tail.addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            if(queued>=262144||++frames>=32)drain();
        }
        void drain()throws IOException{
            if(tail==null)return;
            ChannelFuture write=tail;
            queued=frames=0;tail=null;
            try{
                if(!write.await(15,TimeUnit.SECONDS)||!write.isSuccess()){
                    ctx.close();throw new IOException("HTTP/2 stream closed or timed out",write.cause());
                }
            }catch(InterruptedException ex){Thread.currentThread().interrupt();ctx.close();throw new InterruptedIOException();}
        }
        public void sendResponseHeaders(int code,long length)throws IOException{
            if(status!=-1)throw new IOException("Headers already sent");
            status=code;
            Http2Headers h=new DefaultHttp2Headers().status(Integer.toString(code));
            response.forEach((k,values)->values.forEach(v->h.add(k.toLowerCase(Locale.ROOT),v)));
            ended=length<0;
            send(new DefaultHttp2HeadersFrame(h,ended));
        }
        public void close(){
            try{drain();}catch(IOException failure){ctx.close();return;}
            if(!ended&&ctx.channel().isActive()){
                ended=true;
                if(status==-1)ctx.close();
                else ctx.writeAndFlush(new DefaultHttp2DataFrame(true));
            }
        }
        public Headers getRequestHeaders(){return request;}
        public Headers getResponseHeaders(){return response;}
        public URI getRequestURI(){return uri;}
        public String getRequestMethod(){return method;}
        public int getResponseCode(){return status;}
        public OutputStream getResponseBody(){return body;}
        public InputStream getRequestBody(){return new ByteArrayInputStream(new byte[0]);}
        public InetSocketAddress getRemoteAddress(){return (InetSocketAddress)ctx.channel().parent().remoteAddress();}
        public InetSocketAddress getLocalAddress(){return (InetSocketAddress)ctx.channel().parent().localAddress();}
        public String getProtocol(){return "HTTP/2";}
        public HttpPrincipal getPrincipal(){return null;}
        public HttpContext getHttpContext(){return null;}
        public Object getAttribute(String name){return null;}
        public void setAttribute(String name,Object value){throw new UnsupportedOperationException();}
        public void setStreams(InputStream input,OutputStream output){throw new UnsupportedOperationException();}
    }
}
