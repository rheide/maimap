package local.maimap.engine;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.*;
import java.util.*;

/**
 * JDK HttpsServer calls getHostName() on every accepted peer before the
 * handshake. Keep that blocking PTR lookup off the LAN by passing encrypted
 * bytes through a loopback connection. Only HttpsServer terminates TLS.
 * No client address is used for authorization or forwarded in headers.
 */
final class TlsRelay implements AutoCloseable {
    private final Selector selector;
    private final ServerSocketChannel listener;
    private final InetSocketAddress destination;
    private volatile boolean stopped;
    private final Thread thread;
    private static final int MAX_PAIRS=64;

    TlsRelay(InetSocketAddress bind,InetSocketAddress destination)throws IOException{
        this.destination=destination;
        selector=Selector.open();
        try{
            listener=ServerSocketChannel.open();
            try{
                listener.configureBlocking(false);
                listener.bind(bind,64);
                listener.register(selector,SelectionKey.OP_ACCEPT);
                thread=new Thread(this::run,"MaiMap TLS relay");
                thread.setDaemon(true);
                thread.start();
            }catch(Throwable e){listener.close();throw e;}
        }catch(Throwable e){selector.close();throw e;}
    }
    int port(){return listener.socket().getLocalPort();}

    private static final class End {
        final SocketChannel socket;
        final SelectionKey key;
        final ByteBuffer input=ByteBuffer.allocate(16384);
        End peer;
        boolean eof;
        End(SocketChannel socket,Selector selector)throws IOException{
            this.socket=socket;
            socket.configureBlocking(false);
            socket.setOption(StandardSocketOptions.TCP_NODELAY,true);
            key=socket.register(selector,0,this);
        }
        void update(){
            if(!socket.isConnected()){key.interestOps(SelectionKey.OP_CONNECT);return;}
            int events=!eof&&input.hasRemaining()?SelectionKey.OP_READ:0;
            if(peer.input.position()>0)events|=SelectionKey.OP_WRITE;
            key.interestOps(events);
        }
        void transfer()throws IOException{
            if(key.isConnectable())socket.finishConnect();
            if(key.isReadable()&&socket.read(input)<0)eof=true;
            if(key.isWritable()){
                ByteBuffer pending=peer.input;
                pending.flip();socket.write(pending);pending.compact();
            }
            // Drain bytes already read before closing either side.
            if((eof&&input.position()==0)||(peer.eof&&peer.input.position()==0)){
                closePair();return;
            }
            update();peer.update();
        }
        void closePair(){
            discard(socket);discard(peer.socket);
        }
    }
    private static void discard(Closeable c){
        if(c!=null)try{c.close();}catch(IOException ignored){}
    }
    private void accept()throws IOException{
        SocketChannel incoming=listener.accept(),outgoing=null;
        if(incoming==null)return;
        if(selector.keys().size()>=MAX_PAIRS*2+1){discard(incoming);return;}
        try{
            outgoing=SocketChannel.open();
            End a=new End(incoming,selector),b=new End(outgoing,selector);
            a.peer=b;b.peer=a;
            outgoing.connect(destination);
            a.update();b.update();
        }catch(IOException e){discard(incoming);discard(outgoing);}
    }
    private void run(){
        try{
            while(!stopped){
                selector.select();
                Iterator<SelectionKey> it=selector.selectedKeys().iterator();
                while(it.hasNext()){
                    SelectionKey k=it.next();it.remove();
                    if(!k.isValid())continue;
                    if(k.isAcceptable()){accept();continue;}
                    End end=(End)k.attachment();
                    try{end.transfer();}catch(IOException e){end.closePair();}
                }
            }
        }catch(IOException e){
            if(!stopped)System.err.println("[MaiMap] TLS relay stopped: "+e);
        }finally{
            for(SelectionKey k:selector.keys())discard(k.channel());
            discard(selector);
        }
    }
    public void close(){
        stopped=true;selector.wakeup();
        try{thread.join(2000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
    }
}
