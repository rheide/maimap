package local.maimap.engine;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import static local.maimap.engine.IO.*;

public final class TileStreamTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static final class Client implements AutoCloseable {
        final Socket socket;
        final DataInputStream input;
        final DataOutputStream output;
        Client(int port,String origin)throws Exception{
            socket=new Socket("127.0.0.1",port);
            socket.setSoTimeout(4000);socket.setTcpNoDelay(true);
            input=new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            output=new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
            output.writeBytes("GET /_maimap/_ HTTP/1.1\r\nHost: 127.0.0.1:"+port+
                "\r\nOrigin: http://"+origin+":"+port+"\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"+
                "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"+
                "Sec-WebSocket-Protocol: maimap.v1\r\n\r\n");
            output.flush();
        }
        void handshake()throws Exception{
            StringBuilder s=new StringBuilder();
            while(!s.toString().endsWith("\r\n\r\n")&&s.length()<512)s.append((char)input.readUnsignedByte());
            check(s.toString().startsWith("HTTP/1.1 101")&&s.indexOf("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")>0);
        }
        void send(byte[] msg)throws Exception{
            output.writeByte(130);output.writeByte(128+msg.length);
            output.writeInt(0x10111213);
            for(int i=0;i<msg.length;i++)output.writeByte(msg[i]^(16+i%4));
            output.flush();
        }
        byte[] read(int id,int size)throws Exception{
            check(input.readUnsignedByte()==130);
            int n=input.readUnsignedByte();
            if(n==126)n=input.readUnsignedShort();
            check(n>=8&&n<=61448&&input.readInt()==id&&input.readInt()==size);
            byte[] payload=new byte[n-8];input.readFully(payload);
            return payload;
        }
        public void close()throws IOException{socket.close();}
    }
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory(Paths.get("."),"stream");
        Properties p=new Properties();
        p.setProperty("port","0");p.setProperty("geometryCacheMiB","4");p.setProperty("webSocketEnabled","true");
        try(Web web=new Web(dir,dir,p)){
            web.start();
            int port=web.streams.get(0).port();
            byte[] body=new byte[1048579];new Random(18).nextBytes(body);
            byte[] key=hash(body);
            check(web.browserCache.put(hex(key),body,true));
            LiveIndexTest.waitFor(web.browserCache,hex(key),-1);
            try(Client c=new Client(port,"other.invalid")){check(c.input.read()==-1);}
            try(Client c=new Client(port,"127.0.0.1")){
                c.handshake();
                c.send(new byte[]{5});
                for(int i=0;i<100&&web.changes.listeners.isEmpty();i++)Thread.sleep(10);
                check(web.changes.listeners.size()==1);
                web.changes.preview("[[0,0,0,0,0,0]]");
                check(c.read(0,0).length==0);
                c.send(ByteBuffer.allocate(37).put((byte)1).putInt(1).put(key).array());
                ByteArrayOutputStream full=new ByteArrayOutputStream();
                while(full.size()<body.length){full.write(c.read(1,body.length));c.send(new byte[]{4});}
                check(Arrays.equals(full.toByteArray(),body));
                // Pause at the window, cancel the unfinished member and request a miss.
                c.send(ByteBuffer.allocate(37).put((byte)1).putInt(2).put(key).array());
                for(int i=0;i<12;i++)c.read(2,body.length);
                c.send(new byte[]{3,0,0,0,2});
                c.send(ByteBuffer.allocate(37).put((byte)1).putInt(3).array());
                c.send(new byte[]{4});
                check(c.read(3,0).length==0);
                c.send(new byte[]{9,0,0,0,4});
                check(c.input.read()==-1);
            }
            check(Arrays.equals(body,web.browserCache.get(hex(key),-1,body.length)));
        }
        System.out.println("WebSocket origin, mask, read-only commands, multi-frame delivery and cancellation passed");
    }
}
