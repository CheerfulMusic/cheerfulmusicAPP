package com.qingfeng.music.generation.application;

import com.qingfeng.music.generation.application.port.AudioDownloader.*;
import java.io.*;
import java.net.*;
import java.security.cert.CertificateException;
import java.util.*;
import java.util.concurrent.atomic.*;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AudioDownloadRecoveryTest {
    private final AtomicLong nanos=new AtomicLong();
    private final List<Long> waits=new ArrayList<>();
    private void sleep(long millis){waits.add(millis);nanos.addAndGet(millis*1_000_000L);}

    @Test void transientConnectFailureRecoversWithoutLosingTheFirstByte() throws Exception {
        var calls=new AtomicInteger();byte[] bytes={1,2,3,4};
        try(var input=AudioDownloadRecovery.open(()->{
            if(calls.incrementAndGet()<3)throw new DownloadFailure(Problem.IO,new UnknownHostException("private.example"));
            return new ByteArrayInputStream(bytes);
        },(n,d,e)->{},this::sleep,nanos::get)) {assertArrayEquals(bytes,input.readAllBytes());}
        assertEquals(3,calls.get());assertEquals(List.of(1000L,2000L),waits);
    }

    @Test void failureReadingTheFirstByteClosesTheFailedStreamBeforeReopening() throws Exception {
        var opens=new AtomicInteger();var closes=new AtomicInteger();
        try(var input=AudioDownloadRecovery.open(()->{
            if(opens.incrementAndGet()==1)return new InputStream(){
                public int read()throws IOException{throw new SocketException("reset");}
                public void close(){closes.incrementAndGet();}
            };
            assertEquals(1,closes.get());return new ByteArrayInputStream(new byte[]{7,8});
        },(n,d,e)->{},this::sleep,nanos::get)){assertArrayEquals(new byte[]{7,8},input.readAllBytes());}
        assertEquals(2,opens.get());
    }

    @Test void retriesAreBoundedEvenWhenEveryAttemptFails() {
        var calls=new AtomicInteger();
        assertThrows(SocketException.class,()->AudioDownloadRecovery.open(()->{
            calls.incrementAndGet();throw new SocketException("reset");
        },(n,d,e)->{},this::sleep,nanos::get));
        assertEquals(3,calls.get());assertEquals(List.of(1000L,2000L),waits);
    }

    @Test void slowFailureFallsBackToTheExistingArchiveRecovery() {
        var calls=new AtomicInteger();
        assertThrows(SocketTimeoutException.class,()->AudioDownloadRecovery.open(()->{
            calls.incrementAndGet();nanos.addAndGet(30_000_000_000L);throw new SocketTimeoutException("read");
        },(n,d,e)->{},this::sleep,nanos::get));
        assertEquals(1,calls.get());assertTrue(waits.isEmpty());
    }

    @Test void securityAndPermanentFailuresAreNeverShortRetried() {
        for(var problem:List.of(Problem.INVALID_URL,Problem.URL_NOT_REGISTERED,Problem.LINK_EXPIRED,
                Problem.HTTP_STATUS,Problem.SIZE_LIMIT,Problem.INCOMPLETE_BODY,Problem.DEADLINE)) {
            var calls=new AtomicInteger();
            assertThrows(DownloadFailure.class,()->AudioDownloadRecovery.open(()->{
                calls.incrementAndGet();throw new DownloadFailure(problem,new SocketException("not retryable"));
            },(n,d,e)->fail("permanent failure retried"),this::sleep,nanos::get));
            assertEquals(1,calls.get());
        }
        var tls=new SSLHandshakeException("certificate verification");tls.initCause(new CertificateException("untrusted"));
        assertFalse(AudioDownloadRecovery.transientNetworkFailure(new DownloadFailure(Problem.IO,tls)));
        assertFalse(AudioDownloadRecovery.transientNetworkFailure(new IOException("private network rejected")));
    }

    @Test void partialBodyIsNeverRestartedInsideTheSameArchiveStream() throws Exception {
        var opens=new AtomicInteger();var reads=new AtomicInteger();
        try(var input=AudioDownloadRecovery.open(()->{
            opens.incrementAndGet();return new InputStream(){
                public int read()throws IOException{if(reads.incrementAndGet()==1)return 42;throw new SocketException("body reset");}
            };
        },(n,d,e)->fail("body restarted"),this::sleep,nanos::get)) {
            assertEquals(42,input.read());assertThrows(SocketException.class,input::read);
        }
        assertEquals(1,opens.get());assertTrue(waits.isEmpty());
    }

    @Test void interruptionStopsRetriesAndPreservesTheInterruptFlag() {
        var calls=new AtomicInteger();
        try{
            assertThrows(InterruptedIOException.class,()->AudioDownloadRecovery.open(()->{
                calls.incrementAndGet();throw new SocketException("reset");
            },(n,d,e)->{},millis->{throw new InterruptedException();},nanos::get));
            assertTrue(Thread.currentThread().isInterrupted());assertEquals(1,calls.get());
        }finally{Thread.interrupted();}
    }

    @Test void exceptionDiagnosticsNeverIncludeSignedUrlsOrMessages() {
        var failure=new DownloadFailure(Problem.IO,new SocketException("https://audio.example/song?signature=secret"));
        assertEquals("DownloadFailure>SocketException",AudioDownloadRecovery.causeClasses(failure));
    }
}
