package com.qingfeng.music.generation.application;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ArchiveReadAheadTest {
    @Test void saturatedReaderFallsBackAndSpoolDisappearsAfterConsumption(@TempDir Path dir) throws Exception {
        Path source=Files.writeString(dir.resolve("source"),"archived audio bytes");
        Path spool=dir.resolve("spool");
        var entered=new CountDownLatch(1);
        var resume=new CountDownLatch(1);
        try(var readers=new ArchiveReadAhead(spool,1);
            var pending=readers.tryStart(()->{
                entered.countDown();
                try { if (!resume.await(5,TimeUnit.SECONDS)) throw new java.io.IOException("timeout"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new java.io.InterruptedIOException(); }
                return Files.newInputStream(source);
            })) {
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            assertNull(readers.tryStart(()->Files.newInputStream(source)));
            resume.countDown();
            assertNotNull(pending);
            try(var audio=pending.open(()->Files.newInputStream(dir.resolve("unexpected-direct-read")))){
                assertArrayEquals(Files.readAllBytes(source),audio.readAllBytes());
            }
        }
        try(var files=Files.list(spool)){assertEquals(0,files.count());}
    }
}
