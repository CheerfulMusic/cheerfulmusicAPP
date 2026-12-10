package com.qingfeng.music.server.sharing;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

class SongShareVideoJobsTest {
    JdbcTemplate db;
    SongShareVideoJobs nodeA, nodeB;
    @BeforeEach void setup() throws Exception {
        db=new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:share_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        String schema=new String(getClass().getResourceAsStream("/db/migration/V89__song_share_video_jobs.sql").readAllBytes());
        db.execute(schema);
        nodeA=new SongShareVideoJobs(db); nodeB=new SongShareVideoJobs(db);
    }

    @Test void concurrentNodesClaimOneIdempotentJob() throws Exception {
        nodeA.submit("key","payload"); nodeB.submit("key","payload");
        var executor=Executors.newFixedThreadPool(2);
        try {
            var a=executor.submit(nodeA::claim); var b=executor.submit(nodeB::claim);
            var first=a.get(); var second=b.get();
            assertTrue((first==null) != (second==null));
            var claim=first!=null?first:second;
            nodeA.finish(claim,true,"upload");
            assertEquals("READY",nodeB.state("key"));
            nodeB.submit("key","payload");
            assertNull(nodeB.claim());
            assertNull(db.queryForObject("SELECT payload FROM song_share_video_job",String.class));
        } finally { executor.shutdownNow(); }
    }

    @Test void expiredNodeLeaseIsRecoveredAndOldCompletionIsFenced() {
        nodeA.submit("key","payload");
        var abandoned=nodeA.claim();
        db.update("UPDATE song_share_video_job SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP)");
        var recovered=nodeB.claim();
        assertEquals(2,recovered.attempt());
        nodeA.finish(abandoned,true,"upload");
        assertEquals("RUNNING",nodeA.state("key"));
        nodeB.finish(recovered,true,"upload");
        assertEquals("READY",nodeA.state("key"));
    }

    @Test void downloadFailureRetriesAtMostThreeTimesAndExplicitRetryStartsANewCycle() {
        nodeA.submit("key","payload");
        for(int attempt=1;attempt<=3;attempt++) {
            var claim=nodeA.claim();
            assertEquals(attempt,claim.attempt());
            nodeA.finish(claim,false,"download");
            db.update("UPDATE song_share_video_job SET next_attempt_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP)");
        }
        assertEquals("FAILED",nodeB.state("key"));
        assertNull(nodeB.claim());
        nodeB.submit("key","new-payload");
        assertEquals(1,nodeA.claim().attempt());
    }

    @Test void deterministicTranscodeFailureDoesNotRetryAndFinalExpiredLeaseTerminates() {
        nodeA.submit("encode","payload");
        nodeA.finish(nodeA.claim(),false,"encode");
        assertEquals("FAILED",nodeA.state("encode"));
        nodeA.submit("timeout","payload");
        nodeA.claim();
        db.update("UPDATE song_share_video_job SET attempts=3,lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE job_key='timeout'");
        assertNull(nodeB.claim());
        assertEquals("FAILED",nodeB.state("timeout"));
    }

    @Test void stripsSignedQueriesAndCredentialsButPreservesExceptionStack() {
        var original=new java.io.IOException("https://media.cheerfulmusic.com/a?auth_key=SECRET Signature=SECRET LTAIabc123");
        var safe=ShareVideoDiagnostics.safe(original);
        assertFalse(safe.getMessage().contains("SECRET"));
        assertFalse(safe.getMessage().contains("LTAI"));
        assertArrayEquals(original.getStackTrace(),safe.getStackTrace());
    }

    @Test void encoderFailureReportsExitAndSanitizedStderr() throws Exception {
        Path dir=Files.createTempDirectory("share-encoder");
        var ff=java.util.List.of(Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString(),
                "-cp",Path.of(FakeEncoder.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(),FakeEncoder.class.getName());
        try {
            byte[] png;
            var output=new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1080,1920,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",output);
            png=output.toByteArray();
            var audio=new com.qingfeng.music.media.api.MediaApi.Content(10,"audio/mpeg","audio.mp3",
                    ()->new java.io.ByteArrayInputStream(new byte[10]));
            var failure=assertThrows(java.io.IOException.class,()->new SongShareVideoRenderer(ff,ff)
                    .renderCard(dir,audio,png,"Title","Artist",0));
            assertTrue(failure.getMessage().contains("exit=8"));
            assertFalse(failure.getMessage().contains("SECRET"));
            assertTrue(failure.getMessage().contains("Unknown encoder"));
        } finally {
            try(var paths=Files.list(dir)) { for(Path file:paths.toList())Files.delete(file); }
            Files.delete(dir);
        }
    }

    public static class FakeEncoder {
        public static void main(String[] arguments) {
            if(java.util.Arrays.asList(arguments).contains("-encoders")) {
                System.out.println(" V libopenh264 encoder");return;
            }
            System.err.println("Signature=SECRET Unknown encoder");System.exit(8);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"N/A","0","-1","NaN","20\n21"})
    void invalidDurationStopsFullExportBeforeEncoding(String duration) throws Exception {
        Path dir=Files.createTempDirectory("share-duration");
        var command=java.util.List.of(Path.of(System.getProperty("java.home"),"bin",
                System.getProperty("os.name").startsWith("Windows")?"java.exe":"java").toString(),
                "-cp",Path.of(FakeProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(),
                FakeProbe.class.getName(),duration);
        try {
            var audio=new com.qingfeng.music.media.api.MediaApi.Content(10,"audio/mpeg","audio.mp3",
                    ()->new java.io.ByteArrayInputStream(new byte[10]));
            var failure=assertThrows(java.io.IOException.class,()->new SongShareVideoRenderer(java.util.List.of("must-not-run"),command)
                    .render(dir,audio,null,"Title","Artist",null,0,true));
            assertEquals("Invalid full song duration",failure.getMessage());
            assertFalse(Files.exists(dir.resolve("audio-duration.txt")));
            assertFalse(Files.exists(dir.resolve("video.mp4")));
        } finally {
            try(var paths=Files.list(dir)) { for(Path file:paths.toList())Files.delete(file); }
            Files.delete(dir);
        }
    }

    public static class FakeProbe {
        public static void main(String[] arguments) { System.out.println(arguments[0]); }
    }

    @Test void incompleteOriginalAudioIsRejectedBeforeEncoding() throws Exception {
        Path dir=Files.createTempDirectory("share-incomplete");
        try {
            var audio=new com.qingfeng.music.media.api.MediaApi.Content(20,"audio/mpeg","audio.mp3",
                    ()->new java.io.ByteArrayInputStream(new byte[10]));
            assertThrows(java.io.IOException.class,()->SongShareVideoRenderer.materialize(dir,audio));
        } finally { Files.deleteIfExists(dir.resolve("source-audio"));Files.deleteIfExists(dir); }
    }
}
