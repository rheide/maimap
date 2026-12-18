package local.maimap.engine;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.*;
import javax.net.ssl.*;

/** Load an ordered certificate chain and an unencrypted PKCS#8 key. */
final class Tls {
    static SSLContext context(Properties p)throws Exception{
        Path root=Paths.get(p.getProperty("server","."));
        Certificate[] chain;
        try(InputStream in=Files.newInputStream(root.resolve(p.getProperty("httpsCert","")))){
            chain=CertificateFactory.getInstance("X.509").generateCertificates(in).toArray(new Certificate[0]);
        }
        if(chain.length==0)throw new IOException("Empty certificate chain");
        String pem=IO.text(Files.readAllBytes(root.resolve(p.getProperty("httpsKey","")))).trim();
        String begin="-----BEGIN PRIVATE KEY-----",end="-----END PRIVATE KEY-----";
        if(!pem.startsWith(begin)||!pem.endsWith(end))throw new IOException("Expected an unencrypted PKCS#8 PEM key");
        byte[] der=Base64.getMimeDecoder().decode(pem.substring(begin.length(),pem.length()-end.length()));
        PublicKey pub=chain[0].getPublicKey();
        PrivateKey key=KeyFactory.getInstance(pub.getAlgorithm()).generatePrivate(new PKCS8EncodedKeySpec(der));
        Signature check=Signature.getInstance("EC".equals(pub.getAlgorithm())?"SHA256withECDSA":"SHA256with"+pub.getAlgorithm());
        check.initSign(key);check.update(der);
        byte[] proof=check.sign();
        check.initVerify(pub);check.update(der);
        if(!check.verify(proof))throw new IOException("Key does not match certificate");
        KeyStore store=KeyStore.getInstance("JKS");
        store.load(null,null);
        store.setKeyEntry("maimap",key,new char[0],chain);
        KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        km.init(store,new char[0]);
        SSLContext context=SSLContext.getInstance("TLS");
        context.init(km.getKeyManagers(),null,null);
        return context;
    }
}
