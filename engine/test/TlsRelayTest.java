package local.maimap.engine;

import java.io.*;
import java.net.*;
import java.util.concurrent.*;

/** Exercise the remote TLS path locally with the same certificate checks as a direct connection. */
public final class TlsRelayTest {
    public static void main(String[] args)throws Exception{
        InetAddress local=InetAddress.getByName("127.0.0.1");
        InetSocketAddress server=new InetSocketAddress(local,Integer.parseInt(args[0]));
        try(TlsRelay relay=new TlsRelay(new InetSocketAddress(local,0),server)){
            ProcessBuilder curl=new ProcessBuilder("curl","--http1.1","--cacert","cert.pem",
                "-fsS","--max-time","10","https://127.0.0.1:"+relay.port()+"/");
            Process[] clients=new Process[6];
            for(int i=0;i<clients.length;i++)
                clients[i]=curl.redirectOutput(new File("response"+i)).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            for(int i=0;i<clients.length;i++){
                if(!clients[i].waitFor(15,TimeUnit.SECONDS)||clients[i].exitValue()!=0)
                    throw new AssertionError("TLS transfer failed");
                if(!java.util.Arrays.equals(java.nio.file.Files.readAllBytes(new File("page").toPath()),
                        java.nio.file.Files.readAllBytes(new File("response"+i).toPath())))
                    throw new AssertionError("Relayed content differs");
            }
        }
    }
}
