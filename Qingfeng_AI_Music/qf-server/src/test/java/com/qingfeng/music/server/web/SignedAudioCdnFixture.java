package com.qingfeng.music.server.web;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import javax.net.ssl.*;

/** Loopback HTTPS origin: validates fixture signatures and serves actual stored object ranges. */
public final class SignedAudioCdnFixture implements AutoCloseable {
    private final HttpsServer server;
    private final SSLContext tls;

    public SignedAudioCdnFixture(String key, Function<String, byte[]> objects) {
        try {
            Path directory=Files.createTempDirectory("signed-audio-cdn-");
            Path store=directory.resolve("fixture.p12");
            String keytool=Path.of(System.getProperty("java.home"),"bin","keytool"+ (System.getProperty("os.name").startsWith("Windows")?".exe":"")).toString();
            var process=new ProcessBuilder(keytool,"-genkeypair","-alias","fixture","-keyalg","RSA","-storetype","PKCS12",
                "-keystore",store.toString(),"-storepass","fixture-only","-keypass","fixture-only","-dname","CN=localhost",
                "-ext","SAN=ip:127.0.0.1,dns:localhost","-validity","2","-noprompt").redirectErrorStream(true)
                .redirectOutput(directory.resolve("keytool.log").toFile()).start();
            if(!process.waitFor(30,java.util.concurrent.TimeUnit.SECONDS)){process.destroyForcibly();throw new IOException("Fixture certificate timed out");}
            if(process.exitValue()!=0)throw new IOException("Fixture certificate failed");
            var keys=KeyStore.getInstance("PKCS12");try(var input=Files.newInputStream(store)){keys.load(input,"fixture-only".toCharArray());}
            var km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());km.init(keys,"fixture-only".toCharArray());
            var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(keys);
            tls=SSLContext.getInstance("TLS");tls.init(km.getKeyManagers(),tm.getTrustManagers(),null);
            server=HttpsServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.setHttpsConfigurator(new HttpsConfigurator(tls));
            server.createContext("/",exchange->{
                try {
                    URI uri=exchange.getRequestURI();String query=uri.getRawQuery();
                    if(query==null||!query.startsWith("auth_key=")){exchange.sendResponseHeaders(403,-1);return;}
                    String[] auth=query.substring(9).split("-",4);
                    if(auth.length!=4){exchange.sendResponseHeaders(403,-1);return;}
                    long timestamp=Long.parseLong(auth[0]),now=Instant.now().getEpochSecond();
                    String raw=uri.getPath()+"-"+auth[0]+"-"+auth[1]+"-"+auth[2]+"-"+key;
                    String digest=HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(raw.getBytes(StandardCharsets.UTF_8)));
                    if(timestamp>now||now-timestamp>600||!digest.equals(auth[3])){exchange.sendResponseHeaders(403,-1);return;}
                    byte[] data=objects.apply(uri.getPath());
                    if(data==null){exchange.sendResponseHeaders(404,-1);return;}
                    int start=0,end=data.length-1;String range=exchange.getRequestHeaders().getFirst("Range");
                    if(range!=null){
                        if(!range.matches("bytes=[0-9]+-[0-9]*")){exchange.sendResponseHeaders(416,-1);return;}
                        String[] bounds=range.substring(6).split("-",-1);start=Integer.parseInt(bounds[0]);
                        if(!bounds[1].isEmpty())end=Math.min(end,Integer.parseInt(bounds[1]));
                        if(start>end){exchange.getResponseHeaders().set("Content-Range","bytes */"+data.length);exchange.sendResponseHeaders(416,-1);return;}
                        exchange.getResponseHeaders().set("Content-Range","bytes "+start+"-"+end+"/"+data.length);
                    }
                    exchange.getResponseHeaders().set("Content-Type",uri.getPath().endsWith(".wav")?"audio/wav":"audio/mpeg");
                    exchange.getResponseHeaders().set("Accept-Ranges","bytes");
                    exchange.sendResponseHeaders(range==null?200:206,end-start+1);
                    exchange.getResponseBody().write(data,start,end-start+1);
                } catch(Exception failure){throw new IOException("CDN fixture failed",failure);}
                finally{exchange.close();}
            });server.start();
        }catch(Exception failure){throw new IllegalStateException(failure);}
    }
    public String origin(){return "https://localhost:"+server.getAddress().getPort();}
    /** Trusts this fixture certificate only, retaining normal hostname verification. */
    public HttpClient client(){return HttpClient.newBuilder().sslContext(tls).followRedirects(HttpClient.Redirect.NORMAL).build();}
    @Override public void close(){server.stop(0);}
}
