package com.qingfeng.music.infrastructure.provider;

import java.io.*;
import java.util.concurrent.*;

/** HttpClient's InputStream body needs its own deadline after the response headers arrive. */
final class ProviderResponseBody {
    private ProviderResponseBody() {}
    static byte[] read(InputStream input,int limit,int seconds)throws IOException {
        var guard=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"lyrics-result-deadline");t.setDaemon(true);return t;});
        var timeout=guard.schedule(()->{try{input.close();}catch(IOException ignored){}},seconds,TimeUnit.SECONDS);
        try {
            var bytes=input.readNBytes(limit+1);if(bytes.length>limit)throw new IOException("供应商结果过大");return bytes;
        }finally{timeout.cancel(false);guard.shutdownNow();}
    }
}
