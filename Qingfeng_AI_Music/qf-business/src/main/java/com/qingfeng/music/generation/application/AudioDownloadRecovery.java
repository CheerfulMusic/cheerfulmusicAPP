package com.qingfeng.music.generation.application;

import com.qingfeng.music.generation.application.port.AudioDownloader;
import java.io.*;
import java.net.*;
import java.security.cert.CertificateException;
import java.util.function.LongSupplier;
import javax.net.ssl.SSLPeerUnverifiedException;

/** Retries only a download that has not delivered any bytes to the archive. */
final class AudioDownloadRecovery {
    private static final long WINDOW_NANOS = 5_000_000_000L;
    @FunctionalInterface interface Source { InputStream open() throws IOException; }
    @FunctionalInterface interface Pause { void sleep(long millis) throws InterruptedException; }
    @FunctionalInterface interface Retry { void scheduled(int attempt,long delayMillis,IOException failure); }

    static InputStream open(Source source,Retry retry) throws IOException {
        return open(source,retry,Thread::sleep,System::nanoTime);
    }

    static InputStream open(Source source,Retry retry,Pause pause,LongSupplier nanos) throws IOException {
        long started=nanos.getAsLong();
        for(int attempt=0;;attempt++) {
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("音频读取已中断");
            try {
                InputStream input=source.open();
                try {
                    int first=input.read();
                    if(first<0)return input;
                    var ready=new PushbackInputStream(input,1);
                    ready.unread(first);
                    return ready;
                } catch(IOException|RuntimeException failure) {
                    try{input.close();}catch(IOException close){failure.addSuppressed(close);}
                    throw failure;
                }
            } catch(IOException failure) {
                long delay=attempt==0?1000:2000;
                if(attempt>=2 || !transientNetworkFailure(failure)
                        || nanos.getAsLong()-started+delay*1_000_000L>WINDOW_NANOS)throw failure;
                retry.scheduled(attempt+1,delay,failure);
                try{pause.sleep(delay);}
                catch(InterruptedException interrupted){
                    Thread.currentThread().interrupt();
                    var stopped=new InterruptedIOException("音频下载重试已中断");
                    stopped.initCause(interrupted);throw stopped;
                }
            }
        }
    }

    static boolean transientNetworkFailure(Throwable failure) {
        boolean network=false;
        for(int depth=0;failure!=null&&depth<8;failure=failure.getCause(),depth++) {
            if(failure instanceof CertificateException || failure instanceof SSLPeerUnverifiedException)return false;
            if(failure instanceof AudioDownloader.DownloadFailure download
                    && download.problem()!=AudioDownloader.Problem.IO
                    && download.problem()!=AudioDownloader.Problem.CONNECT_TIMEOUT
                    && download.problem()!=AudioDownloader.Problem.READ_TIMEOUT)return false;
            if(failure instanceof InterruptedIOException && !(failure instanceof SocketTimeoutException))return false;
            network|=failure instanceof SocketException || failure instanceof UnknownHostException
                    || failure instanceof EOFException || failure instanceof SocketTimeoutException;
        }
        return network;
    }

    /** Exception messages can contain signed URLs, so only record class names. */
    static String causeClasses(Throwable failure) {
        var result=new StringBuilder();
        for(int depth=0;failure!=null&&depth<8;failure=failure.getCause(),depth++) {
            if(depth>0)result.append('>');
            result.append(failure.getClass().getSimpleName());
        }
        return result.toString();
    }
}
