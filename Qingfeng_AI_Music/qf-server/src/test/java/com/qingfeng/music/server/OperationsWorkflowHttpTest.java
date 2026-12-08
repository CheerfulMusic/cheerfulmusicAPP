package com.qingfeng.music.server;

import com.qingfeng.music.cover.application.CoverFileStore;
import com.qingfeng.music.infrastructure.storage.CoverImageStore;
import com.qingfeng.music.distribution.DistributionChannels.Channel;
import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.media.application.ImportedAudioKey;
import com.qingfeng.music.operations.EditorialService;
import com.qingfeng.music.infrastructure.storage.LocalMediaFileStore;
import com.qingfeng.music.infrastructure.storage.OssMediaFileStore;
import com.qingfeng.music.infrastructure.storage.RoutingMediaFileStore;
import com.aliyun.oss.OSS;
import com.aliyun.oss.model.PutObjectRequest;
import com.aliyun.oss.model.PutObjectResult;
import com.qingfeng.music.server.operations.OperationsPreviewFixture;
import com.qingfeng.music.work.api.WorkApi;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.jdbc.Sql;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:operations_workflow;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "server.address=127.0.0.1", "qingfeng.operations.local-admin.enabled=true",
        "qingfeng.operations.enabled=true", "qingfeng.distribution.preview-enabled=true", "qingfeng.invite-gate.enabled=true",
        "qingfeng.operations.uploads.enabled=true", "qingfeng.media.staging-directory=target/editorial-test-staging",
        "qingfeng.operations.song-metrics.enabled=true",
        "qingfeng.cdn.enabled=true", "qingfeng.cdn.domain=https://cdn.example.test", "qingfeng.cdn.key-primary=editorial-test-key"
})
@ActiveProfiles("test")
@Import(OperationsPreviewFixture.class)
@Sql(scripts = {"classpath:db/migration/V54__song_share_statistics.sql", "classpath:db/optional/public_song_listening.sql"},
        executionPhase = Sql.ExecutionPhase.BEFORE_TEST_CLASS)
class OperationsWorkflowHttpTest {
    private static final java.util.Map<String, byte[]> CDN_OBJECTS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final com.qingfeng.music.server.web.SignedAudioCdnFixture CDN =
        new com.qingfeng.music.server.web.SignedAudioCdnFixture("editorial-test-key", CDN_OBJECTS::get);
    @org.junit.jupiter.api.AfterAll static void stopCdn() { CDN.close(); }
    private static final String PUBLIC = "/api/public/editorial?surface=discover";
    private static final String FEATURED = "/api/admin/placements/discover.featured";
    private static final String DISTRIBUTION = "/api/app/distribution/orders";
    private static final String STAFF_ORDERS = "/api/admin/distribution/orders";
    private static final String QUEUE = "/api/admin/distribution/queue";
    private static final List<String> REVIEW_CHECKS = List.of("AUDIO", "COVER", "CREDITS", "RIGHTS", "AI_DISCLOSURE");
    private final ObjectMapper json = new ObjectMapper();

    @Autowired WorkApi works;
    @Autowired MediaApi media;
    @Autowired JdbcTemplate jdbc;
    @Autowired EditorialService editorial;
    @MockitoSpyBean MediaFileStore mediaFiles;
    @MockitoSpyBean CoverFileStore coverFiles;
    @Value("${local.server.port}") int port;

    @DynamicPropertySource
    static void localAccount(DynamicPropertyRegistry registry) {
        registry.add("qingfeng.cdn.domain", CDN::origin);
        String hash = new BCryptPasswordEncoder().encode("operations-http-test-only");
        registry.add("qingfeng.operations.local-admin.password-hash", () -> hash);
        registry.add("qingfeng.video.ffmpeg", () -> System.getenv().getOrDefault("QF_EDITORIAL_TEST_FFMPEG", "ffmpeg"));
    }

    @Test void employeeSampleAudioUsesTheSignedMediaPath() throws Exception {
        var staff = loginStaff();
        var csrf = ok(get(staff, "/api/admin/session")).path("csrfToken").asText();
        for (String id : List.of("family", "vocal-zou-le-na-me-yuan", "prayer-beneath-the-stars", "nyc-summit-avenue-at-4-am")) {
            String path = "/api/admin/catalog/samples/" + id + "/audio";
            var resolved = ok(send(staff, "POST", "/api/admin/catalog/resolve",
                    List.of(Map.of("source", "SAMPLE", "id", id, "version", 0)), "X-CSRF-TOKEN", csrf));
            assertEquals(path, resolved.get(0).path("audio").asText());
            var search = ok(get(staff, "/api/admin/catalog/tracks?q=" + id
                    + (id.startsWith("nyc-summit-") ? "&placement=summit.new-york" : "")));
            assertEquals(path, search.get(0).path("audio").asText());
            var response = get(staff, path);
            assertEquals(302, response.statusCode(), response.body());
            assertTrue(location(response).startsWith(CDN.origin()+"/qingfeng/recommendation-samples/"));
            assertTrue(location(response).contains("?auth_key="));
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(401, get(browser(), path).statusCode());
        }
        assertEquals(404, get(staff, "/api/admin/catalog/samples/not-a-song/audio").statusCode());
    }

    @Test
    @Sql(scripts={"classpath:db/operations/V12__song_management.sql", "classpath:db/migration/V60__song_finalization.sql"},
            statements="ALTER TABLE media_asset ALTER COLUMN finalization_required SET DEFAULT FALSE")
    void songManagementDetailWorksThroughAuthenticatedHttpWithTheMigratedSchema() throws Exception {
        var staff=loginStaff();
        String staffId=ok(get(staff,"/api/admin/session")).path("employee").path("id").asText();
        boolean managed=jdbc.queryForObject("SELECT COUNT(*) FROM ops_access_employee WHERE staff_id=?",Integer.class,staffId)>0;
        if(!managed)jdbc.update("INSERT INTO ops_access_employee(staff_id,revision) VALUES (?,0)",staffId);
        jdbc.update("INSERT INTO ops_access_employee_permission(staff_id,permission) VALUES (?,'SONGS_VIEW')",staffId);
        try {
            var creator=browser();String csrf=ok(get(creator,"/api/public/csrf")).path("token").asText();
            String owner=ok(send(creator,"POST","/api/public/session",Map.of(),"X-XSRF-TOKEN",csrf)).path("creatorId").asText();
            var work=works.create(owner,new WorkApi.Draft("","","","","","详情流程回归"));
            String detail="/api/admin/songs/WORK/"+work.id();
            assertTrue(ok(get(staff,"/api/admin/songs?source=WORK&user="+owner)).path("items").isEmpty());
            assertEquals(401,get(browser(),detail).statusCode());
            var empty=ok(get(staff,detail));
            assertEquals(work.id(),empty.path("song").path("id").asText());assertTrue(empty.path("recordings").isEmpty());
            assertTrue(empty.path("usage").isEmpty());assertTrue(empty.path("distributions").isEmpty());
            assertTrue(ok(get(staff,detail+"/tasks")).isEmpty());assertTrue(ok(get(staff,detail+"/audit")).isEmpty());
            var first=media.importAudio(owner,work.id(),new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
            var second=media.importAudio(owner,work.id(),new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
            jdbc.update("UPDATE media_asset SET duration_s=2.0 WHERE id=?",second.id());
            jdbc.update("UPDATE media_asset SET finalized_title=? WHERE id=?","第一版确认歌名",first.id());
            jdbc.update("UPDATE media_asset SET finalized_title=? WHERE id=?","第二版确认歌名",second.id());
            assertEquals(1,jdbc.update("UPDATE work_audio_selection SET asset_id=? WHERE work_id=?",first.id(),work.id()));
            String release=UUID.randomUUID().toString();
            jdbc.update("INSERT INTO artist_profile(creator_id,public_id,stage_name,tagline,published) VALUES (?,?,?,'',TRUE)",owner,UUID.randomUUID().toString(),"详情艺人");
            jdbc.update("INSERT INTO artist_song_release(id,creator_id,work_id,asset_id,title,version,show_on_profile,published_at,discover_published_at) VALUES (?,?,?,?,?,1,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",release,owner,work.id(),first.id(),"详情流程回归");
            String placement="detail-http-"+UUID.randomUUID();
            var layout=Map.of("enabled",true,"items",List.of(Map.of("source","PUBLIC_RELEASE","id",release,"version",0)));
            jdbc.update("INSERT INTO ops_placement(placement_key,published_version,draft_payload) VALUES (?,1,?)",placement,json.writeValueAsString(layout));
            jdbc.update("INSERT INTO ops_placement_release(placement_key,version,published_by,published_at,payload,request_id,expected_revision,expected_version) VALUES (?,1,?,CURRENT_TIMESTAMP,?,?,0,0)",placement,staffId,json.writeValueAsString(layout),UUID.randomUUID().toString());
            var result=ok(get(staff,detail));
            assertEquals(2,result.path("recordings").size());assertEquals("PUBLIC",result.path("song").path("status").asText());
            assertEquals("第一版确认歌名",result.path("song").path("title").asText());
            assertEquals(first.id(),result.path("song").path("selectedRecordingId").asText());
            assertEquals("第一版确认歌名",result.path("recordings").get(0).path("title").asText());
            var byUser=ok(get(staff,"/api/admin/songs?source=WORK&user="+URLEncoder.encode("详情艺人",StandardCharsets.UTF_8)
                    +"&q="+URLEncoder.encode("第二版确认歌名",StandardCharsets.UTF_8))).path("items");
            assertEquals(1,byUser.size());assertEquals(work.id(),byUser.get(0).path("id").asText());
            assertEquals("第一版确认歌名",byUser.get(0).path("title").asText());
            assertTrue(ok(get(staff,"/api/admin/songs?source=WORK&user=missing-user")).path("items").isEmpty());
            for(var recording:result.path("recordings")) {
                if(recording.path("id").asText().equals(first.id()))assertTrue(recording.path("duration").isNull());
                else assertEquals(2.0,recording.path("duration").asDouble());
            }
            assertEquals(placement,result.path("usage").get(0).path("placement").asText());
            assertTrue(result.path("usage").get(0).path("draft").asBoolean());assertTrue(result.path("usage").get(0).path("published").asBoolean());
            for(var recording:result.path("recordings")) {
                String path=detail+"/recordings/"+recording.path("id").asText();
                assertEquals(64,recording.path("fingerprint").asText().length());
                assertTrue(ok(get(staff,path+"/lyrics")).path("lines").isArray());
                assertEquals("AVAILABLE",ok(get(staff,path+"/storage")).path("audio").asText());
                var audio=staff.send(HttpRequest.newBuilder(uri(recording.path("audio").asText())).header("Range","bytes=0-43").GET().build(),HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(206,audio.statusCode());assertEquals("RIFF",new String(audio.body(),0,4,StandardCharsets.US_ASCII));
            }
            assertEquals(403,get(staff,detail+"/recordings/"+second.id()+"/audio?download=true").statusCode());
            assertEquals(404,get(staff,"/api/admin/songs/WORK/"+UUID.randomUUID()).statusCode());
            var sample=ok(get(staff,"/api/admin/songs/SAMPLE/after-midnight"));assertEquals(1,sample.path("recordings").size());
            assertTrue(ok(get(staff,"/api/admin/songs/SAMPLE/after-midnight/tasks")).isArray());
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name='ops_release'",Integer.class));
            assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM ops_song_audio_job",Integer.class));
        } finally {
            jdbc.update("DELETE FROM ops_access_employee_permission WHERE staff_id=? AND permission='SONGS_VIEW'",staffId);
            if(!managed)jdbc.update("DELETE FROM ops_access_employee WHERE staff_id=?",staffId);
        }
    }

    @Test void employeeSampleCoversUseTheSignedMediaPath() throws Exception {
        var staff = loginStaff();
        var csrf = ok(get(staff, "/api/admin/session")).path("csrfToken").asText();
        String coverPath = "/api/admin/catalog/samples/into-the-sun/cover";
        var search = ok(get(staff, "/api/admin/catalog/tracks?q=into-the-sun"));
        assertEquals(coverPath, search.get(0).path("cover").asText());
        var resolved = ok(send(staff, "POST", "/api/admin/catalog/resolve", List.of(
                Map.of("source", "SAMPLE", "id", "into-the-sun", "version", 0),
                Map.of("source", "SAMPLE", "id", "rain-disco", "version", 0)), "X-CSRF-TOKEN", csrf));
        assertEquals(coverPath, resolved.get(0).path("cover").asText());
        String original = resolved.get(1).path("cover").asText();
        assertEquals("/api/admin/catalog/samples/rain-disco/cover", original);
        var cover = get(staff, coverPath);
        assertEquals(302, cover.statusCode(), cover.body());
        assertTrue(location(cover).contains("/into-the-sun-297c430b1904-cover.jpg?auth_key="));
        assertEquals("no-store", cover.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(location(get(staff, original)).contains("/explore-disco-v1.jpg?auth_key="));
        assertEquals(404, get(staff, "/api/admin/catalog/samples/not-a-song/cover").statusCode());
        assertEquals(401, get(browser(), coverPath).statusCode());
    }

    @Test
    @Sql(scripts = "classpath:db/migration/V56__discover_song_community.sql")
    void songMetricAdjustmentPreservesRealEngagementAndSupportsOwnerSearchAuditAndReset() throws Exception {
        var browser = browser();
        var csrf = ok(get(browser, "/api/public/csrf")).path("token").asText();
        String owner = ok(send(browser, "POST", "/api/public/session", Map.of(), "X-XSRF-TOKEN", csrf)).path("creatorId").asText();
        var work = works.create(owner, new WorkApi.Draft("", "", "", "", "", "Counter test"));
        var asset = media.importAudio(owner, work.id(), new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
        String release = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO artist_profile (creator_id,public_id,stage_name,tagline,published) VALUES (?,?,?,?,TRUE)",
                owner, UUID.randomUUID().toString(), "Metric owner", "");
        jdbc.update("""
                INSERT INTO artist_song_release (id,creator_id,work_id,asset_id,title,version,show_on_profile,published_at,discover_published_at)
                VALUES (?,?,?,?,?,1,TRUE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, release, owner, work.id(), asset.id(), "Counter test");
        jdbc.update("INSERT INTO hot_song_metric (track_id,plays) VALUES (?,4)", "discover:" + release);
        jdbc.update("INSERT INTO discover_song_like (release_id,release_version,creator_id) VALUES (?,1,?)", release, owner);
        String share = "songCounterShareFixture00000000000000000000";
        assertEquals(43, share.length());
        String shareRow = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO share_link (id,work_id,token_hash,asset_id,title,recipient,message,lyrics,audio_origin,active,created_at,expires_at,
                                        public_song_id,playback_starts)
                VALUES (?,?,?,?,?,'','','','UPLOAD',TRUE,CURRENT_TIMESTAMP,?,?,7)
                """, shareRow, work.id(), shareRow, asset.id(), "Shared counter test",
                java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(3600)), share);
        jdbc.update("INSERT INTO listening_reaction (share_id,kind,creator_id) VALUES (?,'like',?)", shareRow, owner);

        var staff = loginStaff();
        var staffToken = ok(get(staff, "/api/admin/session")).path("csrfToken").asText();
        String metrics = "/api/admin/song-metrics";
        assertEquals(401, get(browser(), metrics).statusCode());
        var found = ok(get(staff, metrics + "?source=RELEASE&owner=" + owner + "&q=Counter")).path("songs");
        assertEquals(1, found.size());
        assertEquals(release, found.get(0).path("id").asText());
        assertEquals(owner, found.get(0).path("ownerId").asText());
        assertEquals(4, found.get(0).path("real").path("plays").asLong());

        var releaseEdit = Map.of("revision", 0, "plays", 80, "likes", 12, "reason", "Isolated test correction");
        assertEquals(403, send(staff, "PUT", metrics + "/RELEASE/" + release, releaseEdit, null, null).statusCode());
        var adjusted = ok(send(staff, "PUT", metrics + "/RELEASE/" + release, releaseEdit, "X-CSRF-TOKEN", staffToken));
        assertEquals(80, adjusted.path("displayed").path("plays").asLong());
        assertEquals(1, adjusted.path("real").path("likes").asLong());
        assertEquals(409, send(staff, "PUT", metrics + "/RELEASE/" + release, releaseEdit, "X-CSRF-TOKEN", staffToken).statusCode());
        var visitor = browser();
        var data = ok(get(visitor, "/api/public/discover/songs/" + release + "/1"));
        assertEquals(80, data.path("release").path("plays").asLong());
        assertEquals(12, data.path("likes").path("count").asLong());
        assertFalse(data.path("likes").path("liked").asBoolean());
        assertEquals(4L, jdbc.queryForObject("SELECT plays FROM hot_song_metric WHERE track_id=?", Long.class, "discover:" + release));
        assertEquals(1, ok(get(staff, metrics + "/RELEASE/" + release + "/history")).size());
        ok(send(staff, "PUT", metrics + "/RELEASE/" + release, Map.of("revision", 1, "reset", true, "reason", "Reset"),
                "X-CSRF-TOKEN", staffToken));
        assertEquals(4, ok(get(browser, "/api/public/discover/songs/" + release + "/1")).path("release").path("plays").asLong());

        assertEquals(1, ok(get(staff, metrics + "?source=SHARE&owner=" + owner + "&q=" + share)).path("songs").size());
        ok(send(staff, "PUT", metrics + "/SHARE/" + share, Map.of("revision", 0, "plays", 17, "likes", 3, "reason", "Share correction"),
                "X-CSRF-TOKEN", staffToken));
        data = ok(get(browser, "/api/songs/" + share + "/community"));
        assertEquals(17, data.path("plays").asLong());
        assertEquals(3, data.path("likes").asLong());
        assertEquals(7L, jdbc.queryForObject("SELECT playback_starts FROM share_link WHERE id=?", Long.class, shareRow));

        ok(send(staff, "PUT", metrics + "/SAMPLE/after-midnight", Map.of("revision", 0, "plays", 20, "likes", 2, "reason", "Sample correction"),
                "X-CSRF-TOKEN", staffToken));
        var sample = ok(send(browser, "POST", "/api/public/hot-songs/after-midnight/play", null, null, null));
        assertEquals(21, sample.path("plays").asLong());
        assertEquals(2, sample.path("likes").asLong());
    }

    @Test
    @Sql(executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD, statements = {
            "DELETE FROM ops_placement_release WHERE placement_key='home.trending.electronic'",
            "UPDATE ops_placement SET draft_revision=0,published_version=0,draft_payload='{\"enabled\":true,\"items\":[]}' WHERE placement_key='home.trending.electronic'",
            "DELETE FROM ops_placement_release WHERE placement_key='summit.new-york'",
            "UPDATE ops_placement SET draft_revision=0,published_version=0,draft_payload='{\"enabled\":true,\"items\":[]}' WHERE placement_key='summit.new-york'",
            "DELETE FROM ops_uploaded_track"
    })
    void uploadedSongsUsePrivateOssAndOnlyPublishedTracksRedirectPublicly(@TempDir Path temporary) throws Exception {
        var client = mock(OSS.class);
        var actualObjects = new java.util.concurrent.ConcurrentHashMap<String, Long>();
        when(client.putObject(any(PutObjectRequest.class))).thenAnswer(invocation -> {
            PutObjectRequest request = invocation.getArgument(0);
            assertEquals("private", request.getMetadata().getRawMetadata().get("x-oss-object-acl"));
            assertEquals("true", request.getHeaders().get("x-oss-forbid-overwrite"));
            assertTrue(ImportedAudioKey.matches(request.getKey().substring("qingfeng/audio/".length())));
            long uploadedBytes = request.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
            assertEquals(uploadedBytes, request.getMetadata().getContentLength());
            actualObjects.put(request.getKey(), uploadedBytes);
            return new PutObjectResult();
        });
        var local = new LocalMediaFileStore(temporary.resolve("local"));
        var cloud = new OssMediaFileStore(client, "qingfeng-test", "qingfeng/audio/", new LocalMediaFileStore(temporary.resolve("staging")));
        var routing = new RoutingMediaFileStore(local, cloud, false, true);
        doReturn(true).when(mediaFiles).ossAvailable();
        doAnswer(invocation -> routing.saveImportedToOss(invocation.getArgument(0), invocation.getArgument(1)))
                .when(mediaFiles).saveImportedToOss(any(), anyLong());
        when(client.doesObjectExist(eq("qingfeng-test"), anyString())).thenAnswer(invocation -> actualObjects.containsKey(invocation.getArgument(1)));
        doAnswer(invocation -> routing.exists(invocation.getArgument(0))).when(mediaFiles).exists(anyString());

        var coverClient = mock(OSS.class);
        var actualCovers = new java.util.concurrent.ConcurrentHashMap<String, byte[]>();
        when(coverClient.putObject(eq("qingfeng-test"), anyString(), any(java.io.InputStream.class),
                any(com.aliyun.oss.model.ObjectMetadata.class))).thenAnswer(invocation -> {
            com.aliyun.oss.model.ObjectMetadata metadata = invocation.getArgument(3);
            assertEquals("private", metadata.getRawMetadata().get("x-oss-object-acl"));
            java.io.InputStream contents = invocation.getArgument(2);
            actualCovers.put(invocation.getArgument(1), contents.readAllBytes());
            return new PutObjectResult();
        });
        when(coverClient.doesObjectExist(eq("qingfeng-test"), anyString())).thenAnswer(invocation -> actualCovers.containsKey(invocation.getArgument(1)));
        doAnswer(invocation -> { actualCovers.remove(invocation.getArgument(1)); return null; })
                .when(coverClient).deleteObject(eq("qingfeng-test"), anyString());
        var cloudCovers = new CoverImageStore(temporary.resolve("covers"), coverClient, "qingfeng-test", "qingfeng/covers/", false);
        doAnswer(invocation -> cloudCovers.saveToOss(invocation.getArgument(0))).when(coverFiles).saveToOss(any());
        doAnswer(invocation -> cloudCovers.existsOnOss(invocation.getArgument(0))).when(coverFiles).existsOnOss(anyString());
        doAnswer(invocation -> { cloudCovers.discard(invocation.getArgument(0)); return null; })
                .when(coverFiles).discard(anyString());
        var visitor = browser();
        var employee = loginStaff();
        var csrf = ok(get(employee, "/api/admin/session")).path("csrfToken").asText();
        var uploadId = UUID.randomUUID();

        byte[] wav = new byte[48];
        System.arraycopy("RIFF0000WAVEfmt ".getBytes(StandardCharsets.US_ASCII), 0, wav, 0, 16);
        assertEquals(403, uploadTrack(employee, uploadId, "probe.wav", wav, null).statusCode());
        assertEquals(422, uploadTrack(employee, uploadId, "probe.wav", new byte[]{1, 2}, csrf).statusCode());
        assertTrue(actualObjects.isEmpty());
        int maxAudioBytes = 80 * 1024 * 1024;
        var largeWav = new byte[maxAudioBytes];
        var header = java.nio.ByteBuffer.wrap(largeWav).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(maxAudioBytes - 8)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(44_100).putInt(88_200)
                .putShort((short) 2).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(maxAudioBytes - 44);
        var track = ok(uploadTrack(employee, uploadId, "probe.wav", largeWav, csrf));
        assertEquals("UPLOADED", track.path("ref").path("source").asText());
        assertEquals("first line\nsecond line", track.path("lyrics").asText());
        assertEquals(uploadId.toString(), track.path("ref").path("id").asText());
        ok(uploadTrack(employee, uploadId, "probe.wav", wav, csrf));
        assertEquals(1, actualObjects.size());
        assertEquals((long) maxAudioBytes, actualObjects.values().iterator().next());
        var oversized = uploadTrack(employee, UUID.randomUUID(), "probe.wav",
                java.util.Arrays.copyOf(largeWav, maxAudioBytes + 1), csrf);
        assertEquals(413, oversized.statusCode(), oversized.body());
        assertEquals(1, actualObjects.size());
        try (var localFiles = Files.list(temporary.resolve("local"))) {
            assertTrue(localFiles.findAny().isEmpty());
        }
        var catalog = ok(get(employee, "/api/admin/catalog/tracks?q=editorial"));
        assertEquals(uploadId.toString(), catalog.get(0).path("ref").path("id").asText());
        var preview = get(employee, track.path("audio").asText());
        assertEquals(302, preview.statusCode());
        assertTrue(location(preview).startsWith(CDN.origin()+"/qingfeng/audio/imports/v1/"));
        assertTrue(location(preview).contains(".wav?auth_key="));
        assertEquals("no-store", preview.headers().firstValue("Cache-Control").orElseThrow());

        String audio = "/api/public/editorial/uploads/" + uploadId + "/audio";
        assertEquals(404, get(visitor, audio).statusCode());
        var placement = "/api/admin/placements/home.trending.electronic";
        var layout = Map.of("enabled", true, "items", List.of(Map.of("source", "UPLOADED", "id", uploadId.toString(), "version", 0)));
        ok(send(employee, "POST", placement + "/import", Map.of("expectedDraftRevision", 0, "layout", Map.of("enabled", true, "items", List.of())), "X-CSRF-TOKEN", csrf));
        ok(send(employee, "PUT", placement + "/draft", Map.of("expectedDraftRevision", 1, "expectedPublishedVersion", 0, "layout", layout), "X-CSRF-TOKEN", csrf));
        assertEquals(404, get(visitor, audio).statusCode());
        ok(send(employee, "POST", placement + "/publish", publish(2, 0, null), "X-CSRF-TOKEN", csrf));
        assertEquals(302, get(visitor, audio).statusCode());
        var live = ok(get(visitor, "/api/public/editorial?surface=home")).path("home.trending.electronic").path("tracks").get(0);
        assertEquals(audio, live.path("audio").asText());
        assertEquals("first line\nsecond line", live.path("lyrics").asText());

        String library = "/api/admin/catalog/library";
        String detail = library + "/" + uploadId;
        assertEquals(401, get(visitor, library).statusCode());
        assertEquals(1, ok(get(employee, library + "?q=test%20artist")).path("tracks").size());
        assertTrue(ok(get(employee, library + "?q=%25")).path("tracks").isEmpty());
        assertEquals(0, ok(get(employee, detail)).path("revision").asLong());

        String summit = "/api/admin/placements/summit.new-york";
        String summitFeed = "/api/public/editorial?surface=summit&publicAudience=true";
        var empty = Map.of("enabled", true, "items", List.of());
        ok(send(employee, "POST", summit + "/import", Map.of("expectedDraftRevision", 0, "layout", empty), "X-CSRF-TOKEN", csrf));
        ok(send(employee, "PUT", summit + "/draft", Map.of("expectedDraftRevision", 1, "expectedPublishedVersion", 0,
                "layout", layout), "X-CSRF-TOKEN", csrf));
        var used = ok(get(employee, detail)).path("usage");
        assertEquals(2, used.size());
        assertTrue(used.get(0).path("published").asBoolean());
        assertFalse(used.get(1).path("published").asBoolean());
        ok(send(employee, "POST", summit + "/publish", publish(2, 0, null), "X-CSRF-TOKEN", csrf));

        var png = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB), "png", png));
        assertEquals(403, editTrack(employee, detail, 0, "two fresh lines", png.toByteArray(), null).statusCode());
        assertEquals(422, editTrack(employee, detail, 0, "invalid cover", new byte[]{1}, csrf).statusCode());
        var edited = ok(editTrack(employee, detail, 0, "[00:01.00]新版歌词\r\n[00:02.00]第二句", png.toByteArray(), csrf));
        assertEquals(1, edited.path("revision").asInt());
        assertEquals(1, actualCovers.size());
        var adminCover = get(employee, edited.path("track").path("cover").asText());
        assertEquals(302, adminCover.statusCode());
        assertTrue(location(adminCover).startsWith(CDN.origin()+"/qingfeng/covers/"));
        assertEquals(401, get(visitor, edited.path("track").path("cover").asText()).statusCode());
        assertEquals(409, editTrack(employee, detail, 0, "stale write", png.toByteArray(), csrf).statusCode());
        assertEquals(1, actualCovers.size());

        var status = ok(get(employee, detail + "/storage"));
        assertEquals("AVAILABLE", status.path("audio").path("oss").asText());
        assertEquals("SIGNABLE", status.path("audio").path("cdn").asText());
        assertEquals("AVAILABLE", status.path("cover").path("oss").asText());
        assertEquals("SIGNABLE", status.path("cover").path("cdn").asText());
        var updatedHome = ok(get(visitor, "/api/public/editorial?surface=home")).path("home.trending.electronic").path("tracks").get(0);
        var updatedSummit = ok(get(visitor, summitFeed)).path("summit.new-york").path("tracks").get(0);
        assertEquals(updatedHome.path("cover"), updatedSummit.path("cover"));
        assertEquals("[00:01.00]新版歌词\n[00:02.00]第二句", updatedSummit.path("lyrics").asText());
        assertEquals(updatedHome.path("lyrics"), updatedSummit.path("lyrics"));
        String publicCover = updatedSummit.path("cover").asText();
        assertEquals(location(adminCover).split("\\?")[0], location(get(visitor, publicCover)).split("\\?")[0]);

        ok(send(employee, "PUT", placement + "/draft", Map.of("expectedDraftRevision", 3, "expectedPublishedVersion", 1,
                "layout", empty), "X-CSRF-TOKEN", csrf));
        var homeUsage = ok(get(employee, detail)).path("usage").get(0);
        assertFalse(homeUsage.path("draft").asBoolean());
        assertTrue(homeUsage.path("published").asBoolean());
        ok(send(employee, "POST", placement + "/publish", withEmptyConfirmation(publish(4, 1, null)), "X-CSRF-TOKEN", csrf));
        var retained = ok(get(employee, detail)).path("usage");
        assertEquals(1, retained.size());
        assertEquals("summit.new-york", retained.get(0).path("key").asText());
        assertTrue(ok(get(visitor, "/api/public/editorial?surface=home")).path("home.trending.electronic").path("tracks").isEmpty());
        assertEquals(updatedSummit, ok(get(visitor, summitFeed)).path("summit.new-york").path("tracks").get(0));
        assertEquals(302, get(visitor, audio).statusCode());
        assertEquals(302, get(visitor, publicCover).statusCode());
        assertEquals(1, actualObjects.size());
        assertEquals(1, actualCovers.size());

        ok(send(employee, "POST", summit + "/restore", withEmptyConfirmation(publish(3, 1, 0L)), "X-CSRF-TOKEN", csrf));
        assertEquals(404, get(visitor, audio).statusCode());
        assertEquals(404, get(visitor, publicCover).statusCode());
        assertEquals(302, get(employee, track.path("audio").asText()).statusCode());
        assertTrue(ok(get(employee, detail)).path("usage").get(0).path("draft").asBoolean());

        var ffmpeg = System.getenv("QF_EDITORIAL_TEST_FFMPEG");
        if (ffmpeg != null) {
            for (String extension : List.of("mp3", "mp4")) {
                var source = temporary.resolve("recording." + extension);
                var encoder = extension.equals("mp3") ? "libmp3lame" : "aac";
                var process = new ProcessBuilder(ffmpeg, "-nostdin", "-y", "-v", "error", "-f", "lavfi",
                        "-i", "sine=frequency=440:duration=1", "-c:a", encoder, source.toString()).inheritIO().start();
                assertEquals(0, process.waitFor());
                var result = ok(uploadTrack(employee, UUID.randomUUID(), source.getFileName().toString(), Files.readAllBytes(source), csrf));
                assertTrue(location(get(employee, result.path("audio").asText())).contains(".mp3?auth_key="));
            }
            assertEquals(3, actualObjects.size());
        }
    }

    private static Map<String, Object> withEmptyConfirmation(Map<String, Object> publication) {
        publication.put("confirmEmpty", true);
        return publication;
    }

    @Test
    @Sql(executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD, statements = {
            "DELETE FROM ops_placement_release WHERE placement_key='summit.new-york'",
            "UPDATE ops_placement SET draft_revision=0,published_version=0,draft_payload='{\"enabled\":true,\"items\":[]}' WHERE placement_key='summit.new-york'",
            "DELETE FROM ops_uploaded_track WHERE id='29650fee-19f2-4e66-b536-0faa04e92835'"
    })
    void summitPlaylistKeepsItsOriginalsAndPublishesTheEditedOrderForVisitors() throws Exception {
        var visitor = browser();
        var staff = loginStaff();
        var session = ok(get(staff, "/api/admin/session"));
        String csrf = session.path("csrfToken").asText();
        String guestFeed = "/api/public/editorial?surface=summit&publicAudience=true";
        String slot = "/api/admin/placements/summit.new-york";
        assertTrue(ok(get(visitor, guestFeed)).isEmpty());
        var originals = ok(get(staff, "/api/admin/catalog/tracks?q=&placement=summit.new-york"));
        assertEquals("Avenue at 4 AM", originals.get(0).path("title").asText());
        assertEquals("Crosstown at Three", originals.get(1).path("title").asText());
        assertEquals("Iron and Steam", originals.get(2).path("title").asText());
        assertEquals("Ace007", originals.get(2).path("artist").asText());
        var originalRefs = new ArrayList<JsonNode>();
        for (var song : originals) {
            String trackId = song.path("ref").path("id").asText();
            if (!trackId.startsWith("nyc-summit-")) break;
            assertFalse(song.path("artist").asText().isBlank());
            String prefix = "/media/recommendations/" + trackId;
            assertEquals("/api/admin/catalog/samples/" + trackId + "/audio", song.path("audio").asText());
            assertTrue(song.path("cover").asText().matches(prefix + "(?:-artwork)?-[a-f0-9]{12}-cover\\.jpg"));
            originalRefs.add(song.path("ref"));
        }
        var baseline = Map.of("enabled", true, "items", originalRefs);
        ok(send(staff, "POST", slot + "/import", Map.of("expectedDraftRevision", 0, "layout", baseline), "X-CSRF-TOKEN", csrf));
        var undisclosed = Map.of("enabled", true, "items", List.of(Map.of("source", "SAMPLE", "id", "after-midnight", "version", 0)));
        assertEquals(422, send(staff, "PUT", slot + "/draft", Map.of("expectedDraftRevision", 1,
                "expectedPublishedVersion", 0, "layout", undisclosed), "X-CSRF-TOKEN", csrf).statusCode());

        UUID uploadId = UUID.fromString("29650fee-19f2-4e66-b536-0faa04e92835");
        jdbc.update("INSERT INTO ops_uploaded_track (id,title,artist,lyrics,storage_key,uploaded_by,uploaded_at) VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP)",
                uploadId.toString(), "Summit upload", "Test artist", "A line", "oss:" + uploadId + ".mp3",
                session.path("employee").path("id").asText());
        var replacement = Map.of("enabled", true, "items", List.of(originalRefs.get(1),
                Map.of("source", "UPLOADED", "id", uploadId.toString(), "version", 0), originalRefs.get(0)));
        ok(send(staff, "PUT", slot + "/draft", Map.of("expectedDraftRevision", 1,
                "expectedPublishedVersion", 0, "layout", replacement), "X-CSRF-TOKEN", csrf));
        assertTrue(ok(get(visitor, guestFeed)).isEmpty());
        assertFalse(editorial.uploadedTrackVisible(uploadId, true));
        String check = slot + "/publication-check?expectedDraftRevision=";
        assertEquals(401, get(visitor, check + "2&expectedPublishedVersion=0").statusCode());
        var review = ok(get(staff, check + "2&expectedPublishedVersion=0"));
        assertTrue(review.path("error").isNull());
        assertEquals("Summit upload", review.path("invited").path("entries").get(1).path("title").asText());
        assertEquals(409, get(staff, check + "1&expectedPublishedVersion=0").statusCode());
        ok(send(staff, "POST", slot + "/publish", publish(2, 0, null), "X-CSRF-TOKEN", csrf));
        var published = ok(get(visitor, guestFeed)).path("summit.new-york").path("tracks");
        assertEquals(3, published.size());
        assertEquals("Crosstown at Three", published.get(0).path("title").asText());
        assertEquals("Avenue at 4 AM", published.get(2).path("title").asText());
        assertTrue(editorial.uploadedTrackVisible(uploadId, true));
        var audio = get(visitor, published.get(1).path("audio").asText());
        assertEquals(302, audio.statusCode());
        assertTrue(location(audio).startsWith(CDN.origin()+"/"));
        assertFalse(ok(get(visitor, PUBLIC)).has("summit.new-york"));
        ok(send(staff, "PUT", slot + "/draft", Map.of("expectedDraftRevision", 3,
                "expectedPublishedVersion", 1, "layout", baseline), "X-CSRF-TOKEN", csrf));
        ok(send(staff, "POST", slot + "/publish", publish(4, 1, null), "X-CSRF-TOKEN", csrf));
        assertFalse(editorial.uploadedTrackVisible(uploadId, true));
        assertEquals(404, get(visitor, published.get(1).path("audio").asText()).statusCode());
        var restore = ok(get(staff, check + "5&expectedPublishedVersion=2&targetVersion=1"));
        assertEquals(1, restore.path("targetVersion").asInt());
        assertEquals("Summit upload", restore.path("invited").path("entries").get(1).path("title").asText());
        ok(send(staff, "POST", slot + "/restore", publish(5, 2, 1L), "X-CSRF-TOKEN", csrf));
        assertEquals(published, ok(get(visitor, guestFeed)).path("summit.new-york").path("tracks"));
        assertTrue(editorial.uploadedTrackVisible(uploadId, true));
        ok(send(staff, "POST", slot + "/restore", publish(6, 3, 0L), "X-CSRF-TOKEN", csrf));
        var restored = ok(get(visitor, guestFeed)).path("summit.new-york").path("tracks");
        assertEquals(originalRefs.size(), restored.size());
        for (int i = 0; i < originalRefs.size(); i++) assertEquals(originalRefs.get(i).path("id"), restored.get(i).path("ref").path("id"));
        assertFalse(editorial.uploadedTrackVisible(uploadId, true));
    }

    private HttpResponse<String> uploadTrack(HttpClient account, UUID id, String filename, byte[] bytes, String csrf)
            throws Exception {
        return multipart(account, "/api/admin/catalog/uploads", Map.of("uploadId", id.toString(), "title", "Editorial upload",
                "artist", "Test artist", "lyrics", "first line\nsecond line"), "file", filename, bytes, csrf);
    }

    private HttpResponse<String> editTrack(HttpClient account, String library, long revision, String lyrics, byte[] cover,
                                           String csrf) throws Exception {
        return multipart(account, library + "/metadata", Map.of("revision", Long.toString(revision), "lyrics", lyrics),
                "cover", "cover.png", cover, csrf);
    }

    private HttpResponse<String> multipart(HttpClient account, String path, Map<String, String> fields, String fileField,
                                           String filename, byte[] bytes, String csrf) throws Exception {
        String boundary = UUID.randomUUID().toString();
        var body = new ByteArrayOutputStream();
        fields.forEach((key, value) -> body.writeBytes(
                ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + key + "\"\r\n\r\n" + value + "\r\n")
                        .getBytes(StandardCharsets.UTF_8)));
        body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + fileField + "\"; filename=\"" + filename
                + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        var finish = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        var request = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary);
        if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
        var payload = HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()),
                HttpRequest.BodyPublishers.ofByteArray(bytes), HttpRequest.BodyPublishers.ofByteArray(finish));
        return account.send(request.POST(payload).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void localPasswordLoginUsesCsrfAndTheStaffPermissionsFromTheDatabase() throws Exception {
        var browser = browser();
        String path = "/api/admin/auth/local";
        assertEquals(404, send(browser, "GET", path, null, "X-Forwarded-Host", "admin.example.test").statusCode());
        assertEquals(403, send(browser, "POST", path, null, null, null).statusCode());
        var form = get(browser, path);
        assertEquals(200, form.statusCode());
        assertTrue(form.body().contains("<h1 id=\"login-heading\">员工登录</h1>"));
        assertFalse(form.body().contains("role=\"alert\""));
        var token = java.util.regex.Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"").matcher(form.body());
        assertTrue(token.find());
        String csrf = URLEncoder.encode(token.group(1), StandardCharsets.UTF_8);
        assertTrue(localForm(browser, path, csrf, "incorrect").headers().firstValue("Location").orElseThrow().endsWith("?error=true"));
        var failedForm = get(browser, path + "?error=true");
        assertEquals(200, failedForm.statusCode());
        assertTrue(failedForm.body().contains("role=\"alert\">账号或密码错误，请重试。"));
        assertEquals(302, localForm(browser, path, csrf, "operations-http-test-only").statusCode());
        assertEquals(403, get(browser, "/api/admin/session").statusCode());

        String identity = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest("urn:qingfeng:operations:local-idea\nadmin".getBytes(StandardCharsets.UTF_8)));
        jdbc.update("""
                INSERT INTO ops_staff (id,identity_key,display_name,can_edit,can_publish,can_view_payments,can_review_distribution)
                VALUES (?,?,?,TRUE,TRUE,TRUE,TRUE)
                """, UUID.randomUUID().toString(), identity, "本机管理员");
        var employee = ok(get(browser, "/api/admin/session")).path("employee");
        for (String permission : List.of("canEdit", "canPublish", "canViewPayments", "canReviewDistribution"))
            assertTrue(employee.path(permission).asBoolean());
        assertEquals(200, get(browser, "/api/admin/placements").statusCode());
    }

    private HttpResponse<String> localForm(HttpClient client, String path, String csrf, String password) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username=admin&password=" + password + "&_csrf=" + csrf));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void employeePublishesFromDraftAndPublicReadsTheDatabaseVersion() throws Exception {
        var visitor = browser();
        assertEquals(401, get(visitor, "/api/admin/session").statusCode());
        assertTrue(ok(get(visitor, PUBLIC)).isEmpty());

        var staff = loginStaff();
        var session = ok(get(staff, "/api/admin/session"));
        String csrf = session.path("csrfToken").asText();
        String staffId = session.path("employee").path("id").asText();
        assertFalse(csrf.isBlank());
        assertTrue(session.path("employee").path("canPublish").asBoolean());
        var layout = Map.of("enabled", true, "items", List.of(Map.of("source", "SAMPLE", "id", "after-midnight", "version", 0)));
        var save = Map.of("expectedDraftRevision", 0, "expectedPublishedVersion", 0, "layout", layout);
        assertEquals(403, send(staff, "PUT", FEATURED + "/draft", save, null, null).statusCode());
        assertEquals(1, ok(send(staff, "PUT", FEATURED + "/draft", save, "X-CSRF-TOKEN", csrf)).path("revision").asLong());
        assertTrue(ok(get(visitor, PUBLIC)).isEmpty());
        assertEquals(0L, jdbc.queryForObject("SELECT published_version FROM ops_placement WHERE placement_key='discover.featured'", Long.class));

        assertEquals(422, send(staff, "POST", FEATURED + "/publish", publish(1, 0, null), "X-CSRF-TOKEN", csrf).statusCode());
        var baseline = Map.of("expectedDraftRevision", 1, "layout", layout);
        assertEquals(403, send(staff, "POST", FEATURED + "/import", baseline, null, null).statusCode());
        assertEquals(2, ok(send(staff, "POST", FEATURED + "/import", baseline, "X-CSRF-TOKEN", csrf)).path("revision").asLong());
        assertTrue(ok(get(visitor, PUBLIC)).isEmpty());
        assertEquals(0, ok(get(staff, FEATURED + "/releases")).get(0).path("version").asLong());
        var request = publish(2, 0, null);
        assertEquals(1, ok(send(staff, "POST", FEATURED + "/publish", request, "X-CSRF-TOKEN", csrf)).path("version").asLong());
        assertEquals(1, ok(send(staff, "POST", FEATURED + "/publish", request, "X-CSRF-TOKEN", csrf)).path("version").asLong());
        assertEquals(staffId, jdbc.queryForObject("SELECT published_by FROM ops_placement_release WHERE placement_key='discover.featured' AND version=1", String.class));
        assertEquals("after-midnight", ok(get(visitor, PUBLIC)).path("discover.featured").path("tracks").get(0).path("ref").path("id").asText());
        assertTrue(ok(get(visitor, "/api/public/editorial?surface=home")).isEmpty());

        var original = ok(get(visitor, PUBLIC)).path("discover.featured").path("tracks").get(0);
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB), "png", bytes);
        String bannerUpload = "/api/admin/carousel/banner-images";
        String coverUpload = bannerUpload + "?trackCover=true";
        int coverLimit = 20 * 1024 * 1024;
        // Padding keeps the PNG readable while exercising the multipart size boundary.
        byte[] atLimit = java.util.Arrays.copyOf(bytes.toByteArray(), coverLimit);
        assertEquals(422, uploadBanner(staff, bannerUpload, atLimit, csrf).statusCode());
        assertEquals(422, uploadBanner(staff, coverUpload, java.util.Arrays.copyOf(atLimit, coverLimit + 1), csrf).statusCode());
        String imageId = ok(uploadBanner(staff, coverUpload, atLimit, csrf)).path("id").asText();
        String imageUrl = "/api/public/editorial/banner-images/" + imageId;
        assertEquals(404, get(visitor, imageUrl).statusCode());

        var editedTrack = Map.of("source", "SAMPLE", "id", "after-midnight", "version", 0,
                "displayTitle", "新的推荐名称", "coverImage", imageId);
        var editedLayout = Map.of("enabled", true, "items", List.of(editedTrack));
        var edited = Map.of("expectedDraftRevision", 3, "expectedPublishedVersion", 1, "layout", editedLayout);
        assertEquals(4, ok(send(staff, "PUT", FEATURED + "/draft", edited, "X-CSRF-TOKEN", csrf)).path("revision").asLong());
        assertEquals(original.path("title"), ok(get(visitor, PUBLIC)).path("discover.featured").path("tracks").get(0).path("title"));
        assertEquals(404, get(visitor, imageUrl).statusCode());

        var review = ok(get(staff, FEATURED + "/publication-check?expectedDraftRevision=4&expectedPublishedVersion=1"));
        String previewCover = "/api/admin/carousel/banner-images/" + imageId;
        assertEquals(previewCover, review.path("invited").path("entries").get(0).path("cover").asText());
        assertEquals(previewCover, review.path("guest").path("entries").get(0).path("cover").asText());
        assertEquals(200, get(staff, previewCover).statusCode());
        assertEquals(401, get(visitor, previewCover).statusCode());

        ok(send(staff, "POST", FEATURED + "/publish", publish(4, 1, null), "X-CSRF-TOKEN", csrf));
        var displayed = ok(get(visitor, PUBLIC)).path("discover.featured").path("tracks").get(0);
        assertEquals("新的推荐名称", displayed.path("title").asText());
        assertEquals(imageUrl, displayed.path("cover").asText());
        assertEquals(original.path("audio"), displayed.path("audio"));
        assertEquals(original.path("artist"), displayed.path("artist"));
        assertEquals(200, get(visitor, imageUrl).statusCode());

        var empty = Map.of("expectedDraftRevision", 5, "expectedPublishedVersion", 2,
                "layout", Map.of("enabled", true, "items", List.of()));
        ok(send(staff, "PUT", FEATURED + "/draft", empty, "X-CSRF-TOKEN", csrf));
        var emptyPublication = publish(6, 2, null);
        assertEquals(422, send(staff, "POST", FEATURED + "/publish", emptyPublication, "X-CSRF-TOKEN", csrf).statusCode());
        emptyPublication.put("confirmEmpty", true);
        ok(send(staff, "POST", FEATURED + "/publish", emptyPublication, "X-CSRF-TOKEN", csrf));
        var hidden = ok(get(visitor, PUBLIC)).path("discover.featured");
        assertEquals(3, hidden.path("version").asLong());
        assertTrue(hidden.path("tracks").isEmpty());
        assertEquals(404, get(visitor, imageUrl).statusCode());
        ok(send(staff, "POST", FEATURED + "/restore", publish(7, 3, 0L), "X-CSRF-TOKEN", csrf));
        var restored = ok(get(visitor, PUBLIC)).path("discover.featured");
        assertEquals(4, restored.path("version").asLong());
        assertEquals(1, restored.path("tracks").size());
        assertEquals(original.path("title"), restored.path("tracks").get(0).path("title"));
        assertEquals(original.path("cover"), restored.path("tracks").get(0).path("cover"));

        assertEquals(200, send(staff, "POST", "/api/admin/auth/logout", null, "X-CSRF-TOKEN", csrf).statusCode());
        assertEquals(401, get(staff, "/api/admin/session").statusCode());
    }

    @Test void carouselPublishesSongsAndManagedEventsForEveryVisitorWithoutPublishingDrafts() throws Exception {
        String key = "/api/admin/placements/discover.carousel";
        var visitor = browser();
        var staff = loginStaff();
        String csrf = ok(get(staff, "/api/admin/session")).path("csrfToken").asText();
        var first = Map.of("source", "SAMPLE", "id", "vocal-zou-le-na-me-yuan", "version", 0, "artwork", "walked-far");
        var middle = Map.of("source", "SAMPLE", "id", "after-midnight", "version", 0, "artwork", "slot-0");
        var last = Map.of("source", "SAMPLE", "id", "prayer-beneath-the-stars", "version", 0, "artwork", "prayer");
        var baseline = Map.of("enabled", true, "items", List.of(first, middle, last));
        ok(send(staff, "POST", key + "/import", Map.of("expectedDraftRevision", 0, "layout", baseline), "X-CSRF-TOKEN", csrf));
        var preview = ok(get(staff, key + "/publication-check?expectedDraftRevision=1&expectedPublishedVersion=0"));
        assertEquals("/api/admin/catalog/samples/vocal-zou-le-na-me-yuan/audio",
                preview.path("invited").path("entries").get(0).path("audio").asText());
        assertEquals("/api/admin/catalog/samples/prayer-beneath-the-stars/audio",
                preview.path("invited").path("entries").get(2).path("audio").asText());
        assertTrue(ok(get(visitor, PUBLIC)).path("discover.carousel").isMissingNode());
        String upload = "/api/admin/carousel/banner-images";
        String publicImage = "/api/public/editorial/banner-images/";
        var image = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(30, 10, BufferedImage.TYPE_INT_RGB), "png", image));
        assertEquals(403, uploadBanner(staff, upload, image.toByteArray(), null).statusCode());
        assertEquals(422, uploadBanner(staff, upload, "<html>invalid</html>".getBytes(StandardCharsets.UTF_8), csrf).statusCode());
        String desktop = ok(uploadBanner(staff, upload, image.toByteArray(), csrf)).path("id").asText();
        String mobile = ok(uploadBanner(staff, upload, image.toByteArray(), csrf)).path("id").asText();
        assertEquals(200, get(staff, upload + "/" + desktop).statusCode());
        assertEquals(401, get(visitor, upload + "/" + desktop).statusCode());
        assertEquals(404, get(visitor, publicImage + desktop).statusCode());
        var settings = Map.of("desktopImage", desktop, "mobileImage", mobile, "jump", "URL", "url", "/newyork");
        var events = ok(get(staff, "/api/admin/catalog/tracks?q=new-york-summit&placement=discover.carousel"));
        assertEquals("EVENT", events.get(0).path("ref").path("source").asText());
        assertTrue(events.get(0).path("audio").asText().isEmpty());
        assertEquals("/newyork", events.get(0).path("ref").path("banner").path("url").asText());
        var replacement = Map.of("source", "EVENT", "id", "new-york-summit", "version", 0, "banner", settings);
        var edit = Map.of("expectedDraftRevision", 1, "expectedPublishedVersion", 0,
                "layout", Map.of("enabled", true, "items", List.of(first, replacement, last)));
        ok(send(staff, "PUT", key + "/draft", edit, "X-CSRF-TOKEN", csrf));
        ok(send(staff, "POST", key + "/publish", publish(2, 0, null), "X-CSRF-TOKEN", csrf));
        var published = ok(get(visitor, PUBLIC)).path("discover.carousel");
        assertEquals(3, published.path("tracks").size());
        assertEquals("new-york-summit", published.path("tracks").get(1).path("ref").path("id").asText());
        assertEquals(published.path("tracks"), ok(get(visitor, PUBLIC + "&publicAudience=true")).path("discover.carousel").path("tracks"));

        var managed = ok(get(staff, key + "/publication-check?expectedDraftRevision=3&expectedPublishedVersion=1&targetVersion=1"))
                .path("invited").path("entries");
        assertEquals(3, managed.size());
        assertEquals("walked-far", managed.get(0).path("ref").path("artwork").asText());
        assertEquals("new-york-summit", managed.get(1).path("ref").path("id").asText());
        assertEquals("/newyork", managed.get(1).path("ref").path("banner").path("url").asText());
        assertEquals(mobile, managed.get(1).path("ref").path("banner").path("mobileImage").asText());
        assertEquals("image/jpeg", get(staff, upload + "/" + desktop).headers().firstValue("Content-Type").orElseThrow());
        assertEquals(200, get(visitor, publicImage + desktop).statusCode());
        assertEquals(200, get(visitor, publicImage + mobile).statusCode());
        assertEquals("prayer", managed.get(2).path("ref").path("artwork").asText());

        ok(send(staff, "POST", key + "/restore", publish(3, 1, 0L), "X-CSRF-TOKEN", csrf));
        var restored = ok(get(staff, key + "/publication-check?expectedDraftRevision=4&expectedPublishedVersion=2&targetVersion=2"))
                .path("invited").path("entries");
        assertEquals(managed.get(0), restored.get(0));
        assertEquals(managed.get(2), restored.get(2));
        assertEquals("after-midnight", restored.get(1).path("ref").path("id").asText());
        assertEquals("slot-0", restored.get(1).path("ref").path("artwork").asText());
        assertEquals(404, get(visitor, publicImage + desktop).statusCode());
        assertEquals(404, get(visitor, publicImage + mobile).statusCode());
    }

    @Test void releaseArtworkUsesTheConfirmedCropAndTheSameBytesForReviewDownloadAndZip() throws Exception {
        var creator = browser();
        String csrf = ok(get(creator, "/api/public/csrf")).path("token").asText();
        String owner = ok(send(creator, "POST", "/api/public/session", Map.of(), "X-XSRF-TOKEN", csrf)).path("creatorId").asText();
        var work = works.create(owner, new WorkApi.Draft("", "", "", "", "", "Artwork flow"));
        var asset = media.importAudio(owner, work.id(), new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
        jdbc.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());
        var started = ok(send(creator, "POST", DISTRIBUTION, Map.of("requestKey", UUID.randomUUID().toString(),
                "workId", work.id(), "assetId", asset.id(), "platforms", List.of("spotify"), "termsVersion", DistributionService.TERMS), "X-XSRF-TOKEN", csrf));
        String id = started.path("id").asText(), path = DISTRIBUTION + "/" + id;
        var paid = ok(send(creator, "POST", path + "/simulate-payment", null, "X-XSRF-TOKEN", csrf));
        var tiny = new BufferedImage(1024, 1024, BufferedImage.TYPE_INT_RGB);
        var tinyBytes = new ByteArrayOutputStream(); ImageIO.write(tiny, "png", tinyBytes); tiny.flush();
        var low = ok(uploadBanner(creator, path + "/files/COVER?revision=" + paid.path("revision").asLong(), tinyBytes.toByteArray(), csrf));
        assertEquals(3000, low.path("cover").path("width").asInt());
        assertEquals(400, send(creator, "POST", path + "/submit", Map.of("revision", low.path("revision").asLong()), "X-XSRF-TOKEN", csrf).statusCode());
        var image = new BufferedImage(4000, 3000, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics(); g.setColor(java.awt.Color.RED); g.fillRect(0, 0, 4000, 3000);
        g.setColor(java.awt.Color.BLUE); g.fillRect(1000, 0, 3000, 3000); g.dispose();
        var original = new ByteArrayOutputStream(); ImageIO.write(image, "png", original); image.flush();
        String upload = path + "/files/COVER?revision=" + low.path("revision").asLong();
        assertEquals(400, uploadBanner(creator, upload + "&cropX=999999&cropY=0&cropSize=3000", original.toByteArray(), csrf).statusCode());
        var cropped = ok(uploadBanner(creator, upload + "&cropX=1000&cropY=0&cropSize=3000", original.toByteArray(), csrf));
        assertEquals(3000, cropped.path("cover").path("width").asInt());
        var delivery = creator.send(HttpRequest.newBuilder(uri(path + "/files/COVER")).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, delivery.statusCode());
        var artwork = ImageIO.read(new ByteArrayInputStream(delivery.body()));
        assertEquals(3000, artwork.getWidth()); assertEquals(3000, artwork.getHeight());
        assertTrue(new java.awt.Color(artwork.getRGB(20, 20)).getBlue() > 240); artwork.flush();
        String hash = com.qingfeng.music.distribution.DistributionArtwork.digest(delivery.body());
        assertArrayEquals(original.toByteArray(), jdbc.queryForObject("SELECT original_data FROM distribution_cover_source WHERE order_id=? AND delivery_digest=?", byte[].class, id, hash));
        var saved = ok(send(creator, "PUT", path + "/draft", Map.of("revision", cropped.path("revision").asLong(), "draft", draft("封面验证")), "X-XSRF-TOKEN", csrf));
        long submitted = ok(send(creator, "POST", path + "/submit", Map.of("revision", saved.path("revision").asLong()), "X-XSRF-TOKEN", csrf)).path("revision").asLong();
        var staff = loginStaff();
        String staffCsrf = ok(get(staff, "/api/admin/session")).path("csrfToken").asText();
        String staffPath = STAFF_ORDERS + "/" + id;
        var download = staff.send(HttpRequest.newBuilder(uri(staffPath + "/files/COVER?submission=" + submitted + "&download=true")).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertArrayEquals(delivery.body(), download.body());
        var approved = ok(send(staff, "PUT", staffPath + "/review", Map.of("revision", submitted, "review", "APPROVED",
                "checks", List.of("AUDIO", "CREDITS", "RIGHTS", "AI_DISCLOSURE")), "X-CSRF-TOKEN", staffCsrf));
        assertTrue(approved.path("artworkPending").asBoolean());
        assertEquals(400, get(staff, staffPath + "/platforms/spotify/package?submission=" + submitted).statusCode());
        String confirm = artworkConfirmation(staffPath, approved, submitted, "SUBMITTED_CROP");
        var confirmed = ok(confirmSubmittedArtwork(staff, staffCsrf, confirm));
        assertFalse(confirmed.path("artworkPending").asBoolean());
        assertEquals(409, confirmSubmittedArtwork(staff, staffCsrf, confirm).statusCode());
        var finalArt = staff.send(HttpRequest.newBuilder(uri(confirmed.path("finalArtwork").asString())).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertArrayEquals(delivery.body(), finalArt.body());
        var zip = staff.send(HttpRequest.newBuilder(uri(staffPath + "/platforms/spotify/package?submission=" + submitted)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, zip.statusCode());
        boolean found = false;
        try (var entries = new java.util.zip.ZipInputStream(new ByteArrayInputStream(zip.body()))) {
            for (var entry = entries.getNextEntry(); entry != null; entry = entries.getNextEntry()) {
                if (entry.getName().equals("release-cover.jpg")) { found = true; assertArrayEquals(delivery.body(), entries.readAllBytes()); }
            }
        }
        assertTrue(found);
    }

    @Test void submittedRecordingIsReviewedAndTheCreatorSeesIndependentPlatformProgress() throws Exception {
        var creator = browser();
        String creatorCsrf = ok(get(creator, "/api/public/csrf")).path("token").asText();
        String owner = ok(send(creator, "POST", "/api/public/session", Map.of(), "X-XSRF-TOKEN", creatorCsrf))
                .path("creatorId").asText();
        var work = works.create(owner, new WorkApi.Draft("", "", "隔离联调", "", "", "发行联调曲目"));
        var audio = new GiftWorkflowIntegrationTest().wav();
        var asset = media.importAudio(owner, work.id(), new ByteArrayInputStream(audio));
        jdbc.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());
        var started = ok(send(creator, "POST", DISTRIBUTION, Map.of("requestKey", UUID.randomUUID().toString(),
                "workId", work.id(), "assetId", asset.id(), "platforms", List.of("spotify", "apple"),
                "termsVersion", DistributionService.TERMS), "X-XSRF-TOKEN", creatorCsrf));
        String id = started.path("id").asText();
        String creatorOrder = DISTRIBUTION + "/" + id;
        String staffOrder = STAFF_ORDERS + "/" + id;

        var staff = loginStaff();
        String staffCsrf = ok(get(staff, "/api/admin/session")).path("csrfToken").asText();
        var paid = ok(send(creator, "POST", creatorOrder + "/simulate-payment", null, "X-XSRF-TOKEN", creatorCsrf));
        assertEquals("SIMULATED_PAID", paid.path("payment").asText());
        String todos = "/api/admin/distribution/todos";
        assertTrue(ok(get(staff, todos)).path("queues").path("PAID_DRAFT").asInt() >= 1);
        var draftList = ok(get(staff, QUEUE + "?q=" + id + "&stage=PAID_DRAFT")).path("items");
        assertEquals(id, draftList.get(0).path("id").asText());
        assertEquals(owner, draftList.get(0).path("userId").asText());
        var unsubmitted = ok(get(staff, staffOrder));
        assertTrue(unsubmitted.path("draft").isNull());
        assertTrue(unsubmitted.path("audio").isNull());
        assertEquals(404, get(staff, staffOrder + "/files/AUDIO?submission=1").statusCode());
        jdbc.update("UPDATE ops_staff SET can_view_payments=FALSE");
        try {
            var redacted = ok(get(staff, QUEUE + "?q=" + id)).path("items").get(0);
            assertTrue(redacted.path("totalMinor").isNull());
            assertEquals("SIMULATED_PAID", redacted.path("payment").asText());
            assertEquals(403, get(staff, "/api/admin/payments").statusCode());
        } finally {
            jdbc.update("UPDATE ops_staff SET can_view_payments=TRUE");
        }
        assertEquals(401, get(creator, QUEUE).statusCode());

        var first = submit(creator, creatorCsrf, creatorOrder, paid.path("revision").asLong(), "第一次送审");
        assertTrue(ok(get(staff, todos)).path("queues").path("SUBMITTED").asInt() >= 1);
        assertEquals(id, ok(get(staff, QUEUE + "?q=" + id + "&stage=SUBMITTED")).path("items").get(0).path("id").asText());
        var detail = ok(get(staff, staffOrder));
        assertEquals("第一次送审", detail.path("draft").path("title").asText());
        String firstAudio = detail.path("audio").asText();
        var recording = staff.send(HttpRequest.newBuilder(uri(firstAudio)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, recording.statusCode());
        assertArrayEquals(audio, recording.body());
        var download = get(staff, firstAudio + "&download=true");
        assertEquals(200, download.statusCode());
        var disposition = download.headers().firstValue("Content-Disposition").orElseThrow();
        assertTrue(disposition.startsWith("attachment"));
        assertTrue(disposition.contains("release-audio.wav"));
        for (String format : List.of("wav", "mp3")) {
            String url = firstAudio + "&download=true&format=" + format;
            var formatted = staff.send(HttpRequest.newBuilder(uri(url)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, formatted.statusCode());
            assertEquals(format.equals("wav") ? "audio/wav" : "audio/mpeg",
                    formatted.headers().firstValue("Content-Type").orElseThrow());
            assertTrue(formatted.headers().firstValue("Content-Disposition").orElseThrow().contains("release-audio." + format));
            assertEquals("no-store", formatted.headers().firstValue("Cache-Control").orElseThrow());
            assertTrue(formatted.body().length > 44);
            assertEquals(401, get(creator, url).statusCode());
            var partial = staff.send(HttpRequest.newBuilder(uri(url)).header("Range", "bytes=0-11").GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(206, partial.statusCode());
            assertEquals(12, partial.body().length);
        }
        assertEquals(400, get(staff, firstAudio + "&download=true&format=flac").statusCode());
        assertEquals(400, get(staff, firstAudio + "&format=mp3").statusCode());
        String lyricsUrl = staffOrder + "/lyrics?submission=" + detail.path("submissionRevision").asLong();
        var missingLyrics = ok(get(staff, lyricsUrl));
        assertEquals("NOT_REQUESTED", missingLyrics.path("status").asText());
        assertFalse(missingLyrics.path("canPrepare").asBoolean());
        assertTrue(missingLyrics.path("downloadUrl").isNull());
        assertEquals(409, get(staff, lyricsUrl + "&download=true").statusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM media_lyrics_timeline WHERE asset_id=?", Integer.class, asset.id()));
        assertEquals(403, staff.send(HttpRequest.newBuilder(uri(staffOrder + "/lyrics/prepare?submission=" + first))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(409, send(staff, "POST", staffOrder + "/lyrics/prepare?submission=" + first, null,
                "X-CSRF-TOKEN", staffCsrf).statusCode());
        jdbc.update("INSERT INTO media_lyrics_timeline(asset_id,work_id,state,words_json,updated_at) VALUES(?,?,'READY',?,CURRENT_TIMESTAMP)",
                asset.id(), work.id(), json.writeValueAsString(List.of(
                        new com.qingfeng.music.lyrics.playback.PlaybackLyrics.Word("送审歌词第一句\n", 12.350, 16),
                        new com.qingfeng.music.lyrics.playback.PlaybackLyrics.Word("English chorus\n", 18.720, 22))));
        var lyricsState = ok(get(staff, lyricsUrl));
        assertEquals("READY", lyricsState.path("status").asText());
        String lyricsDownload = lyricsState.path("downloadUrl").asText();
        assertEquals(lyricsUrl + "&download=true", lyricsDownload);
        var timedText = staff.send(HttpRequest.newBuilder(uri(lyricsDownload)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, timedText.statusCode());
        assertEquals("text/plain;charset=UTF-8", timedText.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("[00:12.350] 送审歌词第一句\r\n[00:18.720] English chorus\r\n", new String(timedText.body(), StandardCharsets.UTF_8));
        assertEquals("no-store", timedText.headers().firstValue("Cache-Control").orElseThrow());
        var lyricsDisposition = org.springframework.http.ContentDisposition.parse(timedText.headers().firstValue("Content-Disposition").orElseThrow());
        assertEquals("第一次送审-v" + detail.path("recording").path("version").asInt() + "-时间轴歌词.txt", lyricsDisposition.getFilename());
        assertEquals(401, get(creator, lyricsDownload).statusCode());
        jdbc.update("UPDATE ops_staff SET can_review_distribution=FALSE");
        try { assertEquals(403, get(staff, lyricsDownload).statusCode()); }
        finally { jdbc.update("UPDATE ops_staff SET can_review_distribution=TRUE"); }
        assertEquals(401, get(creator, firstAudio).statusCode());

        var returned = ok(send(staff, "PUT", staffOrder + "/review", Map.of("revision", first, "review", "NEEDS_CHANGES",
                "note", "请补齐作曲署名", "returnReasons", List.of("METADATA")), "X-CSRF-TOKEN", staffCsrf));
        var afterReturn = ok(get(creator, creatorOrder));
        assertEquals("NEEDS_CHANGES", afterReturn.path("review").asText());
        assertTrue(ok(get(staff, todos)).path("queues").path("NEEDS_CHANGES").asInt() >= 1);
        assertEquals("请补齐作曲署名", afterReturn.path("reviewNote").asText());
        var edited = ok(send(creator, "PUT", creatorOrder + "/draft", Map.of("revision", returned.path("revision").asLong(),
                "draft", draft("补充后的资料")), "X-XSRF-TOKEN", creatorCsrf));
        assertEquals("第一次送审", ok(get(staff, staffOrder)).path("draft").path("title").asText());
        long second = ok(send(creator, "POST", creatorOrder + "/submit", Map.of("revision", edited.path("revision").asLong()),
                "X-XSRF-TOKEN", creatorCsrf)).path("revision").asLong();
        assertEquals(409, get(staff, firstAudio).statusCode());
        assertEquals(409, get(staff, firstAudio + "&download=true&format=mp3").statusCode());
        assertEquals(409, get(staff, lyricsUrl + "&download=true").statusCode());
        assertEquals(409, send(staff, "POST", staffOrder + "/lyrics/prepare?submission=" + first, null,
                "X-CSRF-TOKEN", staffCsrf).statusCode());
        assertEquals(409, send(staff, "PUT", staffOrder + "/review", Map.of("revision", first, "review", "APPROVED"),
                "X-CSRF-TOKEN", staffCsrf).statusCode());
        var approved = ok(send(staff, "PUT", staffOrder + "/review", Map.of("revision", second, "review", "APPROVED", "checks", REVIEW_CHECKS),
                "X-CSRF-TOKEN", staffCsrf));
        assertEquals("补充后的资料", approved.path("draft").path("title").asText());
        assertEquals(400, send(staff, "PUT", staffOrder + "/platforms/spotify", Map.of("revision", approved.path("revision").asLong(),
                "progress", "DELIVERED"), "X-CSRF-TOKEN", staffCsrf).statusCode());
        var confirmed = ok(confirmSubmittedArtwork(staff, staffCsrf,
                artworkConfirmation(staffOrder, approved, second, "SUBMITTED_CROP")));
        String sentAt = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString();
        var delivered = ok(send(staff, "PUT", staffOrder + "/platforms/spotify", Map.of("revision", confirmed.path("revision").asLong(),
                "progress", "DELIVERED", "recipient", "spotify@example.test", "receipt", "mail-001", "sentAt", sentAt), "X-CSRF-TOKEN", staffCsrf));
        assertTrue(ok(get(staff, QUEUE + "?q=" + id + "&stage=TO_DELIVER&platform=spotify")).path("items").isEmpty());
        assertEquals(1, ok(get(staff, QUEUE + "?q=" + id + "&stage=TO_DELIVER&platform=apple")).path("items").size());
        var live = ok(send(staff, "PUT", staffOrder + "/platforms/spotify", Map.of("revision", delivered.path("revision").asLong(),
                "progress", "LIVE", "url", "https://example.test/music/preview"), "X-CSRF-TOKEN", staffCsrf));
        var failed = ok(send(staff, "PUT", staffOrder + "/platforms/apple", Map.of("revision", live.path("revision").asLong(),
                "progress", "FAILED", "note", "封面需要补充信息", "receipt", "apple-ack-001"), "X-CSRF-TOKEN", staffCsrf));
        var visible = ok(get(creator, creatorOrder));
        assertEquals("APPROVED", visible.path("review").asText());
        assertEquals("LIVE", visible.path("platforms").get(0).path("progress").asText());
        assertEquals("FAILED", visible.path("platforms").get(1).path("progress").asText());
        assertEquals("封面需要补充信息", visible.path("platforms").get(1).path("note").asText());
        assertFalse(visible.toString().contains("apple-ack-001"));
        assertEquals("APPROVED", failed.path("stage").asText());

        String failedDeliveries = "/api/admin/distribution/failed-deliveries";
        assertEquals(401, get(creator, failedDeliveries).statusCode());
        var queue = ok(get(staff, failedDeliveries)).path("items");
        assertEquals(1, queue.size());
        assertEquals(id, queue.get(0).path("orderId").asText());
        assertEquals("apple", queue.get(0).path("platform").asText());
        assertEquals("封面需要补充信息", queue.get(0).path("reason").asText());
        assertEquals(failed.path("history").get(0).path("at"), queue.get(0).path("failedAt"));
        assertEquals(1, ok(get(staff, todos)).path("failedDeliveries").asInt());
        jdbc.update("UPDATE ops_staff SET can_review_distribution=FALSE");
        try {
            assertEquals(403, get(staff, todos).statusCode());
            assertEquals(403, get(staff, failedDeliveries).statusCode());
        } finally {
            jdbc.update("UPDATE ops_staff SET can_review_distribution=TRUE");
        }

        var retried = ok(send(staff, "PUT", staffOrder + "/platforms/apple", Map.of("revision", failed.path("revision").asLong(),
                "progress", "CHECKING"), "X-CSRF-TOKEN", staffCsrf));
        assertEquals("TO_DELIVER", retried.path("stage").asText());
        assertEquals("LIVE", retried.path("platforms").get(0).path("progress").asText());
        assertEquals("CHECKING", retried.path("platforms").get(1).path("progress").asText());
        assertEquals(0, ok(get(staff, todos)).path("failedDeliveries").asInt());
        assertTrue(ok(get(staff, failedDeliveries)).path("items").isEmpty());
        assertTrue(ok(get(staff, todos)).path("queues").path("TO_DELIVER").asInt() >= 1);
        var history = retried.path("history");
        assertEquals(7, history.size());
        assertEquals("COVER_CONFIRMED", history.get(4).path("type").asText());
        assertEquals("CHECKING", history.get(0).path("type").asText());
        assertEquals("apple-ack-001", history.get(1).path("receipt").asText());
        assertEquals("封面需要补充信息", history.get(1).path("note").asText());
        assertEquals("https://example.test/music/preview", history.get(2).path("url").asText());
        assertEquals("spotify@example.test", history.get(3).path("recipient").asText());
        assertEquals("mail-001", history.get(3).path("receipt").asText());
        assertEquals(sentAt, history.get(3).path("sentAt").asText());
        assertEquals("演示运营员工", history.get(3).path("operator").asText());
        assertEquals(7L, jdbc.queryForObject("SELECT COUNT(*) FROM distribution_review_audit WHERE order_id=?", Long.class, id));
    }

    @Test void queueFiltersBeforePaginationByOwnerTitleAndChannel() throws Exception {
        var creator = browser();
        String csrf = ok(get(creator, "/api/public/csrf")).path("token").asText();
        String owner = ok(send(creator, "POST", "/api/public/session", Map.of(), "X-XSRF-TOKEN", csrf)).path("creatorId").asText();
        var work = works.create(owner, new WorkApi.Draft("", "", "", "", "", "Queue title 100%"));
        var asset = media.importAudio(owner, work.id(), new ByteArrayInputStream(new GiftWorkflowIntegrationTest().wav()));
        jdbc.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());
        for (int i = 0; i < 22; i++) {
            var order = ok(send(creator, "POST", DISTRIBUTION, Map.of("requestKey", UUID.randomUUID().toString(),
                    "workId", work.id(), "assetId", asset.id(), "platforms", List.of(i == 0 ? "apple" : "spotify"),
                    "termsVersion", DistributionService.TERMS), "X-XSRF-TOKEN", csrf));
            ok(send(creator, "POST", DISTRIBUTION + "/" + order.path("id").asText() + "/simulate-payment",
                    null, "X-XSRF-TOKEN", csrf));
        }
        var staff = loginStaff();
        String scope = QUEUE + "?q=" + owner + "&stage=PAID_DRAFT&platform=spotify";
        var first = ok(get(staff, scope));
        assertEquals(20, first.path("items").size());
        assertTrue(first.path("hasMore").asBoolean());
        var second = ok(get(staff, scope + "&page=1"));
        assertEquals(1, second.path("items").size());
        assertFalse(second.path("hasMore").asBoolean());
        assertEquals(1, ok(get(staff, QUEUE + "?q=100%25&platform=apple")).path("items").size());
        assertEquals(400, get(staff, QUEUE + "?stage=INVALID").statusCode());
    }

    @Test void channelChangesUpdateNewQuotesWhileAnExistingDisabledChannelCanStillBeDelivered() throws Exception {
        String channels = "/api/admin/distribution/channels";
        String catalog = "/api/app/distribution/catalog";
        var staff = loginStaff();
        var staffSession = ok(get(staff, "/api/admin/session"));
        String staffCsrf = staffSession.path("csrfToken").asText();
        assertEquals(401, get(browser(), channels).statusCode());
        assertEquals(403, get(staff, channels).statusCode());
        OperationsPreviewFixture.grantChannelManagement(jdbc);
        try {
            var creator = browser();
            String csrf = ok(get(creator, "/api/public/csrf")).path("token").asText();
            String owner = ok(send(creator, "POST", "/api/public/session", Map.of(), "X-XSRF-TOKEN", csrf)).path("creatorId").asText();
            var work = works.create(owner, new WorkApi.Draft("", "", "", "", "", "渠道配置验收"));
            var audio = new GiftWorkflowIntegrationTest().wav();
            var asset = media.importAudio(owner, work.id(), new ByteArrayInputStream(audio));
            jdbc.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());

            var oldRequest = channelOrder(work.id(), asset.id(), "apple", 0);
            var oldOrder = ok(send(creator, "POST", DISTRIBUTION, oldRequest, "X-XSRF-TOKEN", csrf));
            String id = oldOrder.path("id").asText();
            assertEquals(3355, oldOrder.path("totalMinor").asInt());

            var config = ok(get(staff, channels));
            assertEquals(9, config.path("channels").size());
            assertTrue(config.path("channels").valueStream().allMatch(row -> row.path("usdPriceMinor").asInt() == 500));
            var rows = new ArrayList<Channel>();
            for (var row : config.path("channels")) {
                var channel = json.treeToValue(row, Channel.class);
                switch (channel.id()) {
                    case "spotify" -> rows.add(new Channel(
                            "spotify", true, 7300, "spotify-delivery@example.test", 625));
                    case "apple" -> rows.add(new Channel(
                            "apple", false, 8100, "apple-delivery@example.test", null));
                    case "qq" -> rows.add(0, channel);
                    default -> rows.add(channel);
                }
            }
            var change = Map.of("expectedRevision", 0, "channels", rows);
            assertEquals(403, send(staff, "PUT", channels, change, null, null).statusCode());
            var saved = ok(send(staff, "PUT", channels, change, "X-CSRF-TOKEN", staffCsrf));
            assertEquals(1, saved.path("revision").asLong());
            assertEquals(staffSession.path("employee").path("id"), saved.path("updatedBy"));
            assertEquals(409, send(staff, "PUT", channels, change, "X-CSRF-TOKEN", staffCsrf).statusCode());
            assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM distribution_channel_change", Long.class));

            var response = get(creator, catalog);
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            var active = ok(response);
            assertEquals(1, active.path("revision").asLong());
            assertEquals("qq", active.path("platforms").get(0).path("id").asText());
            assertEquals(7300, active.path("platforms").valueStream().filter(item -> item.path("id").asText().equals("spotify"))
                    .findFirst().orElseThrow().path("priceMinor").asInt());
            assertFalse(active.toString().contains("apple"));
            assertFalse(active.toString().contains("@example.test"));

            var stale = send(creator, "POST", DISTRIBUTION, channelOrder(work.id(), asset.id(), "spotify", 0),
                    "X-XSRF-TOKEN", csrf);
            assertEquals(409, stale.statusCode());
            assertEquals("DISTRIBUTION_CHANNEL_CONFLICT", json.readTree(stale.body()).path("code").asText());
            assertEquals(400, send(creator, "POST", DISTRIBUTION, channelOrder(work.id(), asset.id(), "apple", 1),
                    "X-XSRF-TOKEN", csrf).statusCode());
            var fresh = ok(send(creator, "POST", DISTRIBUTION, channelOrder(work.id(), asset.id(), "spotify", 1),
                    "X-XSRF-TOKEN", csrf));
            assertEquals(7300, fresh.path("totalMinor").asInt());
            assertEquals(625, fresh.path("platforms").get(0).path("usdPriceMinor").asInt());
            var retry = ok(send(creator, "POST", DISTRIBUTION, oldRequest, "X-XSRF-TOKEN", csrf));
            assertEquals(id, retry.path("id").asText());
            assertEquals(3355, retry.path("totalMinor").asInt());
            assertEquals(3355, retry.path("platforms").get(0).path("priceMinor").asInt());
            assertEquals(500, retry.path("platforms").get(0).path("usdPriceMinor").asInt());

            var paid = ok(send(creator, "POST", DISTRIBUTION + "/" + id + "/simulate-payment", null, "X-XSRF-TOKEN", csrf));
            var withoutCover = json.valueToTree(draft("停用前已下单"));
            ((tools.jackson.databind.node.ObjectNode) withoutCover).put("coverRights", "operator");
            var savedDraft = ok(send(creator, "PUT", DISTRIBUTION + "/" + id + "/draft",
                    Map.of("revision", paid.path("revision").asLong(), "draft", withoutCover), "X-XSRF-TOKEN", csrf));
            var submittedOrder = ok(send(creator, "POST", DISTRIBUTION + "/" + id + "/submit",
                    Map.of("revision", savedDraft.path("revision").asLong()), "X-XSRF-TOKEN", csrf));
            assertTrue(submittedOrder.path("cover").isNull());
            long submitted = submittedOrder.path("revision").asLong();
            String staffOrder = STAFF_ORDERS + "/" + id;
            var reviewed = ok(send(staff, "PUT", staffOrder + "/review", Map.of("revision", submitted, "review", "APPROVED", "checks", REVIEW_CHECKS),
                    "X-CSRF-TOKEN", staffCsrf));
            String recipient = reviewed.path("platforms").get(0).path("recipient").asText();
            assertEquals("apple-delivery@example.test", recipient);
            assertTrue(reviewed.path("artworkPending").asBoolean());
            assertTrue(reviewed.path("originalArtwork").isNull());
            var miniature = new BufferedImage(100, 200, BufferedImage.TYPE_INT_RGB);
            var artwork = new ByteArrayOutputStream(); ImageIO.write(miniature, "png", artwork); miniature.flush();
            var confirmed = ok(uploadBanner(staff, artworkConfirmation(staffOrder, reviewed, submitted, "UPLOAD"),
                    artwork.toByteArray(), staffCsrf));
            assertFalse(confirmed.path("artworkPending").asBoolean());
            var finalImage = staff.send(HttpRequest.newBuilder(uri(staffOrder + "/artwork/FINAL?submission=" + submitted)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertTrue(com.qingfeng.music.distribution.DistributionArtwork.inspect(finalImage.body()).ready());
            assertEquals("operator", confirmed.path("draft").path("coverRights").asText());
            assertEquals("owned", confirmed.path("finalArtworkRights").asText());
            assertEquals(404, get(staff, staffOrder + "/files/COVER?submission=" + submitted).statusCode());
            var delivered = ok(send(staff, "PUT", staffOrder + "/platforms/apple", Map.of(
                    "revision", confirmed.path("revision").asLong(), "progress", "DELIVERED", "recipient", recipient,
                    "sentAt", java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()),
                    "X-CSRF-TOKEN", staffCsrf));
            assertEquals("DELIVERED", delivered.path("platforms").get(0).path("progress").asText());
            assertEquals(recipient, delivered.path("history").get(0).path("recipient").asText());
        } finally {
            jdbc.update("DELETE FROM distribution_channel_change");
            jdbc.update("UPDATE distribution_channel_revision SET revision=0 WHERE id=1");
            jdbc.update("DELETE FROM distribution_channel_staff");
        }
    }

    private static String artworkConfirmation(String path, JsonNode order, long submission, String source) {
        return path + "/artwork?revision=" + order.path("revision").asLong() + "&submission=" + submission
                + "&source=" + source + "&rights=owned&ai=false";
    }

    private HttpResponse<String> confirmSubmittedArtwork(HttpClient staff, String csrf, String path) throws Exception {
        String boundary = "artwork-test-" + UUID.randomUUID();
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"confirm\"\r\n\r\ntrue\r\n--"
                + boundary + "--\r\n";
        return staff.send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("X-CSRF-TOKEN", csrf).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, Object> channelOrder(String work, String asset, String platform, long revision) {
        return Map.of("workId", work, "assetId", asset, "platforms", List.of(platform),
                "termsVersion", DistributionService.TERMS, "requestKey", UUID.randomUUID().toString(), "catalogRevision", revision);
    }

    private long submit(HttpClient creator, String csrf, String order, long revision, String title) throws Exception {
        var image = new BufferedImage(3000, 3000, BufferedImage.TYPE_INT_RGB);
        var bytes = new ByteArrayOutputStream(); ImageIO.write(image, "png", bytes); image.flush();
        revision = ok(uploadBanner(creator, order + "/files/COVER?revision=" + revision, bytes.toByteArray(), csrf)).path("revision").asLong();
        var saved = ok(send(creator, "PUT", order + "/draft", Map.of("revision", revision, "draft", draft(title)), "X-XSRF-TOKEN", csrf));
        return ok(send(creator, "POST", order + "/submit", Map.of("revision", saved.path("revision").asLong()),
                "X-XSRF-TOKEN", csrf)).path("revision").asLong();
    }

    private static DistributionOrder.Draft draft(String title) {
        return new DistributionOrder.Draft(title, "演示艺人", "zh", "pop", "词作者", "作曲者", false,
                "", "演示申请人", "creator@example.test", "CN", "owned", "owned", "演示权利人", "演示权利人",
                List.of("production"), DistributionService.AUTHORIZATION, "male", null, Map.of());
    }

    private static Map<String, Object> publish(long revision, long version, Long target) {
        var request = new java.util.LinkedHashMap<String, Object>();
        request.put("expectedDraftRevision", revision);
        request.put("expectedPublishedVersion", version);
        request.put("requestId", UUID.randomUUID().toString());
        if (target != null) request.put("targetVersion", target);
        return request;
    }

    private HttpClient loginStaff() throws Exception {
        var staff = browser();
        var start = get(staff, "/api/admin/auth/start/operations");
        assertEquals(302, start.statusCode());
        var authorized = get(staff, location(start));
        assertEquals(302, authorized.statusCode());
        var callback = get(staff, location(authorized));
        assertEquals(302, callback.statusCode(), callback.body());
        assertFalse(location(callback).contains("signIn=failed"), location(callback));
        return staff;
    }

    private static String location(HttpResponse<?> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    private static HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port).resolve(path);
    }

    @Test
    void creatorImportStoresPrivateAudioAndSignsOnlyForTheOwner(@TempDir Path temporary) throws Exception {
        var client = mock(OSS.class);
        var objects = new java.util.concurrent.ConcurrentHashMap<String, byte[]>();
        when(client.putObject(any(PutObjectRequest.class))).thenAnswer(invocation -> {
            PutObjectRequest request = invocation.getArgument(0);
            assertEquals("private", request.getMetadata().getRawMetadata().get("x-oss-object-acl"));
            assertEquals("true", request.getHeaders().get("x-oss-forbid-overwrite"));
            assertNull(objects.putIfAbsent(request.getKey(), request.getInputStream().readAllBytes()));
            return new PutObjectResult();
        });
        when(client.doesObjectExist(eq("qingfeng-test"), anyString()))
                .thenAnswer(invocation -> objects.containsKey(invocation.getArgument(1)));
        when(client.getObject(any(com.aliyun.oss.model.GetObjectRequest.class))).thenAnswer(invocation -> {
            com.aliyun.oss.model.GetObjectRequest request = invocation.getArgument(0);
            var bytes = objects.get(request.getKey());
            int offset = Math.toIntExact(request.getRange()[0]);
            var result = new com.aliyun.oss.model.OSSObject();
            result.setObjectContent(new ByteArrayInputStream(bytes, offset, bytes.length - offset));
            return result;
        });
        when(client.getObject(eq("qingfeng-test"), anyString())).thenAnswer(invocation -> {
            var result = new com.aliyun.oss.model.OSSObject();
            result.setObjectContent(new ByteArrayInputStream(objects.get(invocation.getArgument(1))));
            return result;
        });
        var local = new LocalMediaFileStore(temporary.resolve("staging"));
        var routing = new RoutingMediaFileStore(local, new OssMediaFileStore(client, "qingfeng-test", "qingfeng/audio/", local), true, true);
        doAnswer(invocation -> routing.saveImported(invocation.getArgument(0))).when(mediaFiles).saveImported(any());
        doAnswer(invocation -> routing.exists(invocation.getArgument(0))).when(mediaFiles).exists(anyString());
        doAnswer(invocation -> routing.open(invocation.getArgument(0))).when(mediaFiles).open(anyString());
        doAnswer(invocation -> routing.open(invocation.getArgument(0), invocation.getArgument(1))).when(mediaFiles).open(anyString(), anyLong());
        var owner = browser();
        String csrf = ok(get(owner, "/api/public/csrf")).path("token").asText();
        String creator = ok(send(owner, "POST", "/api/public/session", Map.of(), "X-XSRF-TOKEN", csrf)).path("creatorId").asText();
        String work = works.create(creator, new WorkApi.Draft("", "", "", "", "", "Private import")).id();
        String path = "/api/app/works/" + work + "/audio";
        var wav = java.nio.ByteBuffer.allocate(48).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        wav.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(40).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII))
                .putInt(16).putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2)
                .putShort((short) 16).put("data".getBytes(StandardCharsets.US_ASCII)).putInt(4).putInt(0);
        assertEquals(403, uploadFile(owner, path, "song.wav", "audio/wav", wav.array(), null).statusCode());
        var asset = ok(uploadFile(owner, path, "song.wav", "audio/wav", wav.array(), csrf));
        assertEquals("IMPORTED", asset.path("origin").asText());
        String assetId = asset.path("id").asText();
        String key = jdbc.queryForObject("SELECT storage_key FROM media_asset WHERE id=?", String.class, assetId);
        assertTrue(key.startsWith("oss:") && ImportedAudioKey.matches(key.substring(4)));
        assertArrayEquals(wav.array(), objects.get("qingfeng/audio/" + key.substring(4)));
        CDN_OBJECTS.put("/qingfeng/audio/"+key.substring(4), wav.array());
        var preview = get(owner, path + "/" + assetId);
        assertEquals(302, preview.statusCode());
        assertEquals("/qingfeng/audio/" + key.substring(4), URI.create(location(preview)).getPath());
        var other = browser();
        String otherCsrf = ok(get(other, "/api/public/csrf")).path("token").asText();
        ok(send(other, "POST", "/api/public/session", Map.of(), "X-XSRF-TOKEN", otherCsrf));
        assertEquals(404, uploadFile(other, path, "song.wav", "audio/wav", wav.array(), otherCsrf).statusCode());
        var forbidden = get(other, path + "/" + assetId);
        assertEquals(404, forbidden.statusCode());
        assertTrue(forbidden.headers().firstValue("location").isEmpty());
        assertEquals(1, objects.size());
        String workApi = "/api/app/works/" + work;
        String revision = ok(send(owner, "POST", workApi + "/lyrics", Map.of("workVersion", 0, "title", "Song",
                "lyrics", "A quiet chorus"), "X-XSRF-TOKEN", csrf)).path("id").asText();
        ok(send(owner, "POST", workApi + "/lyrics/" + revision + "/confirm", Map.of(), "X-XSRF-TOKEN", csrf));
        String token = ok(send(owner, "POST", workApi + "/shares", Map.of("revisionId", revision,
                "assetId", assetId), "X-XSRF-TOKEN", csrf)).path("token").asText();
        var range = HttpRequest.newBuilder(uri("/api/public/gifts/" + token + "/audio"))
                .header("Range", "bytes=4-15").GET().build();
        var anonymous = browser();
        // This profile has guest previews disabled and serves shared OSS audio through the CDN.
        var played = anonymous.send(range, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(302, played.statusCode());
        URI sharedAudio=URI.create(played.headers().firstValue("location").orElseThrow());
        assertEquals(CDN.origin(),sharedAudio.getScheme()+"://"+sharedAudio.getAuthority());
        assertEquals("/qingfeng/audio/"+key.substring(4),sharedAudio.getPath());
        assertTrue(sharedAudio.getRawQuery().startsWith("auth_key="));
        assertEquals("no-store",played.headers().firstValue("cache-control").orElseThrow());
        // The application authorizes and redirects; the CDN must serve the requested bytes.
        var delivered = CDN.client().send(range, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(302, delivered.previousResponse().orElseThrow().statusCode());
        assertEquals(206, delivered.statusCode());
        assertEquals("audio/wav", delivered.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("bytes 4-15/48", delivered.headers().firstValue("Content-Range").orElseThrow());
        assertArrayEquals(java.util.Arrays.copyOfRange(wav.array(),4,16), delivered.body());
        var unsigned = HttpRequest.newBuilder(URI.create(CDN.origin()+sharedAudio.getPath())).GET().build();
        assertEquals(403,CDN.client().send(unsigned,HttpResponse.BodyHandlers.discarding()).statusCode());
        ok(send(owner, "DELETE", workApi + "/shares", null, "X-XSRF-TOKEN", csrf));
        var revoked = anonymous.send(range, HttpResponse.BodyHandlers.discarding());
        assertEquals(404, revoked.statusCode());
        assertTrue(revoked.headers().firstValue("Location").isEmpty());
    }

    private HttpResponse<String> uploadBanner(HttpClient client, String path, byte[] bytes, String csrf) throws Exception {
        return uploadFile(client,path,"banner.png","image/png",bytes,csrf);
    }

    private HttpResponse<String> uploadFile(HttpClient client, String path, String filename, String type, byte[] bytes, String csrf) throws Exception {
        String boundary = "carousel-test-" + UUID.randomUUID();
        var body = new ByteArrayOutputStream();
        body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: " + type + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.writeBytes(bytes);
        body.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(uri(path)).header("Content-Type", "multipart/form-data; boundary=" + boundary);
        if (csrf != null) request.header(path.startsWith("/api/app/") ? "X-XSRF-TOKEN" : "X-CSRF-TOKEN", csrf);
        return client.send(request.POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return send(client, "GET", path, null, null, null);
    }

    private HttpResponse<String> send(HttpClient client, String method, String path, Object payload, String header, String csrf) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Accept", "application/json");
        if (header != null) request.header(header, csrf);
        if (payload != null) request.header("Content-Type", "application/json");
        var body = payload == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload));
        return client.send(request.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(HttpResponse<String> result) {
        assertEquals(200, result.statusCode(), result.body());
        return json.readTree(result.body());
    }
}
